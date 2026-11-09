package com.yingju.service.assistant;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yingju.common.ApiException;
import com.yingju.entity.AssistantConversation;
import com.yingju.entity.AssistantMessage;
import com.yingju.entity.ModelCatalog;
import com.yingju.entity.Project;
import com.yingju.mapper.AssistantConversationMapper;
import com.yingju.mapper.AssistantMessageMapper;
import com.yingju.mapper.ModelCatalogMapper;
import com.yingju.mapper.ProjectMapper;
import com.yingju.security.LoginUser;
import com.yingju.service.ModelGatewayService;
import com.yingju.service.SysConfigService;
import com.yingju.util.Secure;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/**
 * [v247] AI 助手 Agent 循环。
 *
 * <p>一轮对话 = 最多 {@value #MAX_STEPS} 次「模型 ⇄ 工具」往返。为什么要设上限：
 * 用户说「重新生成第三集」时模型可能理解成几十次生成调用，每一步都是真金白银的 token。
 *
 * <p>🔴 写操作会<strong>中止循环</strong>：模型发起 {@code update_project_fields} 后只落一条
 * pending 记录并发 {@code confirm_required} 事件，等用户在界面上点确认才真正写库
 * （{@link AssistantToolService#confirm}）。模型自己说「已改好」不算数。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AssistantService {

    private static final int MAX_STEPS = 5;
    private static final int HISTORY_LIMIT = 6;
    private static final String DEFAULT_MODEL = "deepseek-v4.1-flash";
    public static final String KEY_MODEL = SysConfigService.KEY_ASSISTANT_MODEL;

    /** 请求体 */
    public record ChatReq(String conversationId, String message, String projectId, String pageContext) {
    }

    /** SSE 事件 */
    public record Event(String name, Object data) {
    }

    private final ModelGatewayService gateway;
    private final ModelCatalogMapper modelCatalogMapper;
    private final SysConfigService sysConfig;
    private final AssistantToolService toolService;
    private final AssistantBilling billing;
    private final AssistantConversationMapper convMapper;
    private final AssistantMessageMapper msgMapper;
    /** [v254] 只用来把「当前项目名」写进系统提示，省掉模型一次 query_projects 往返 */
    private final ProjectMapper projectMapper;
    private final ObjectMapper om;

    /** 助手对话专用线程池：不占用 Tomcat 工作线程（流式调用会阻塞几十秒） */
    private final ExecutorService pool = Executors.newFixedThreadPool(8, r -> {
        Thread t = new Thread(r, "assistant-chat");
        t.setDaemon(true);
        return t;
    });

    @PreDestroy
    public void shutdown() {
        pool.shutdownNow();
    }

    public void chatAsync(LoginUser user, ChatReq req, Consumer<Event> sink) {
        pool.submit(() -> {
            try {
                chat(user, req, sink);
            } catch (ApiException e) {
                /* 走到这里说明异常发生在 chat 的 try/finally 之外（如预扣失败、模型未配置），
                   finally 里的 done 没机会发 → 这里必须补一个，否则 SSE 连接会挂到超时。 */
                safeEmit(sink, new Event("error", Map.of("message", e.getMessage())));
                safeEmit(sink, new Event("done", Map.of("latencyMs", 0)));
            } catch (Throwable t) {
                log.error("[assistant] 对话异常", t);
                safeEmit(sink, new Event("error", Map.of("message", "助手内部错误：" + t.getClass().getSimpleName())));
                safeEmit(sink, new Event("done", Map.of("latencyMs", 0)));
            }
        });
    }

    private void chat(LoginUser user, ChatReq req, Consumer<Event> sink) {
        long t0 = System.currentTimeMillis();
        String msg = req.message() == null ? "" : req.message().trim();
        if (msg.isEmpty()) {
            safeEmit(sink, new Event("error", Map.of("message", "消息不能为空")));
            safeEmit(sink, new Event("done", Map.of("latencyMs", 0)));
            return;
        }
        if (msg.length() > 500) {
            msg = msg.substring(0, 500);
        }

        /* ① 历史消息要在写入本次用户消息之前取，避免把自己也算进上下文 */
        String convId = req.conversationId();
        AssistantConversation existing = null;
        if (convId != null && !convId.isBlank()) {
            AssistantConversation c = convMapper.selectById(convId);
            if (c != null && user.id().equals(c.getUserId())) {
                existing = c;
            }
        }
        List<String[]> history = existing == null ? List.of() : recentHistory(existing.getId());

        AssistantConversation conv = existing != null ? existing : createConversation(user, req, msg);
        safeEmit(sink, new Event("meta", Map.of("conversationId", conv.getId())));

        saveMessage(conv.getId(), "user", msg, null, null, null, 0, 0, "");

        List<Map<String, Object>> messages = new ArrayList<>();
        /* [v254] 系统提示里带上「用户当前选中的项目」——这是省掉一整轮 query_projects 的关键：
           以前模型只知道有个 projectId，得先查一次列表才知道名字，用户说「这个项目」时还要反问你指哪个。 */
        String liveProjectId = resolveProjectId(req, conv);
        String liveProjectName = projectNameOf(liveProjectId);
        messages.add(Map.of("role", "system", "content", systemPrompt(liveProjectId, liveProjectName)));
        for (String[] h : history) {
            messages.add(Map.of("role", h[0], "content", h[1]));
        }
        messages.add(Map.of("role", "user", "content", msg));

        ModelCatalog model = pickModel();
        /* [v253] 按页面注入新增工具（43 个缺口工具），基础 19 个永远注入。
           🔴 取 pageContext 的顺序：本次请求 > 会话里存的上次页面 > 空。
           全都为空时 definitions(?, null) 会**返回全部工具** —— 宁可多烧点 token，
           也不能因为页面识别失败让用户「这个功能没有了」。 */
        String pageCtx = req.pageContext() != null && !req.pageContext().isBlank()
                ? req.pageContext()
                : (conv.getPageContext() == null || conv.getPageContext().isBlank()
                        ? null : conv.getPageContext());
        if (existing != null && req.pageContext() != null && !req.pageContext().isBlank()
                && !req.pageContext().equals(existing.getPageContext())) {
            /* 会话里记下最新所在页面，下次请求万一没带 pageContext 也有兜底 */
            convMapper.update(null, new LambdaUpdateWrapper<AssistantConversation>()
                    .eq(AssistantConversation::getId, conv.getId())
                    .set(AssistantConversation::getPageContext, req.pageContext()));
        }
        List<Map<String, Object>> tools = AssistantToolRegistry.definitions(liveProjectId, pageCtx);

        /* ② 预扣（默认开关关闭 → 不扣钱，只落台账记 token） */
        String ledgerId = billing.reserve(user.id(), conv.getId());

        int totalIn = 0;
        int totalOut = 0;
        boolean awaitingConfirm = false;
        String finishReasonNote = null;

        try {
            for (int step = 1; step <= MAX_STEPS; step++) {
                final boolean[] emittedAny = {false};
                ModelGatewayService.StreamResult r = gateway.invokeChatStream(
                        model, messages, tools, user.id(), "AI助手",
                        new ModelGatewayService.StreamSink() {
                            @Override
                            public void onContent(String delta) {
                                emittedAny[0] = true;
                                safeEmit(sink, new Event("delta", Map.of("text", delta)));
                            }

                            @Override
                            public void onReasoning(String delta) {
                                safeEmit(sink, new Event("reasoning", Map.of("text", delta)));
                            }
                        });
                totalIn += r.tokensIn();
                totalOut += r.tokensOut();

                if (!r.ok()) {
                    String why = r.reason() == null ? "模型调用失败" : r.reason();
                    safeEmit(sink, new Event("error", Map.of("message", why)));
                    /* 已经吐过字的话，保留已显示内容，只补一句失败说明 */
                    saveMessage(conv.getId(), "assistant",
                            emittedAny[0] ? null : "（调用失败：" + why + "）",
                            null, null, null, r.tokensIn(), r.tokensOut(), model.getModelCode());
                    break;
                }

                /* 无工具调用 → 正常收尾 */
                if (r.toolCalls().isEmpty()) {
                    saveMessage(conv.getId(), "assistant", r.content(), r.reasoning(),
                            null, null, r.tokensIn(), r.tokensOut(), model.getModelCode());
                    break;
                }

                /* 有工具调用：先把 assistant 这一轮（含 tool_calls）存档并回灌 */
                saveMessage(conv.getId(), "assistant", r.content(), r.reasoning(),
                        toolCallsJson(r.toolCalls()), null, r.tokensIn(), r.tokensOut(), model.getModelCode());
                messages.add(assistantToolCallMessage(r.content(), r.toolCalls()));

                for (ModelGatewayService.ToolCall tc : r.toolCalls()) {
                    safeEmit(sink, new Event("tool_start",
                            Map.of("name", tc.name(), "args", brief(tc.arguments(), 200))));
                    AssistantToolService.Outcome o =
                            /* [v307 自检] 把 pageContext 一起传下去：audit_project 要用它标注
                               「这条在当前页面能不能修」。不传的后果是模型以为能修、直接调，
                               而工具是按页注入的 → 调不到 → 只能回「工具没接通」。 */
                            toolService.run(tc.name(), tc.arguments(), user, conv.getId(), liveProjectId, pageCtx);
                    if (o.confirm() != null) {
                        /* 🔴 写操作：发确认卡并中止循环，等用户点确认。
                           先补一句正文，否则界面上只有一张卡、没有任何文字，用户不知道发生了什么。
                           [v249b] 花钱类操作单独措辞：说「写入」会让用户以为免费。 */
                        String note = "credits".equals(o.confirm().get("kind"))
                                ? "这次操作会消耗积分，需要你确认后才会执行。"
                                : "这次改动需要你确认后才会写入。";
                        safeEmit(sink, new Event("delta", Map.of("text", note)));
                        safeEmit(sink, new Event("confirm_required", o.confirm()));
                        saveMessage(conv.getId(), "assistant",
                                note, null, null, null, 0, 0, model.getModelCode());
                        awaitingConfirm = true;
                        break;
                    }
                    safeEmit(sink, new Event("tool_result", Map.of(
                            "name", tc.name(), "ok", o.ok(), "summary", brief(o.forModel(), 300))));
                    messages.add(Map.of("role", "tool", "tool_call_id", tc.id(), "content", o.forModel()));
                }
                if (awaitingConfirm) {
                    break;
                }
                if (step == MAX_STEPS) {
                    finishReasonNote = "推理步数达到上限（" + MAX_STEPS + " 步），已中止。请把问题拆小一点再问。";
                }
            }
            if (finishReasonNote != null) {
                safeEmit(sink, new Event("error", Map.of("message", finishReasonNote)));
            }
        } finally {
            int cost = billing.settle(ledgerId, totalIn, totalOut, model.getModelCode());
            safeEmit(sink, new Event("usage", Map.of(
                    "tokensIn", totalIn, "tokensOut", totalOut, "credits", cost,
                    "awaitingConfirm", awaitingConfirm)));
            safeEmit(sink, new Event("done", Map.of("latencyMs", System.currentTimeMillis() - t0)));
        }
    }

    /* ==================== 会话 / 消息 ==================== */

    public List<AssistantConversation> listConversations(LoginUser user, int limit) {
        return convMapper.selectList(new LambdaQueryWrapper<AssistantConversation>()
                .eq(AssistantConversation::getUserId, user.id())
                .orderByDesc(AssistantConversation::getUpdatedAt)
                .last("limit " + Math.min(Math.max(limit, 1), 50)));
    }

    /** 读消息：校验归属，别人的会话一律当不存在 */
    public List<AssistantMessage> listMessages(LoginUser user, String conversationId, int limit) {
        AssistantConversation c = convMapper.selectById(conversationId);
        if (c == null || !user.id().equals(c.getUserId())) {
            throw ApiException.notFound("会话不存在");
        }
        List<AssistantMessage> rows = msgMapper.selectList(new LambdaQueryWrapper<AssistantMessage>()
                .eq(AssistantMessage::getConversationId, conversationId)
                .orderByDesc(AssistantMessage::getCreatedAt)
                .last("limit " + Math.min(Math.max(limit, 1), 100)));
        Collections.reverse(rows);
        return rows;
    }

    public void deleteConversation(LoginUser user, String conversationId) {
        AssistantConversation c = convMapper.selectById(conversationId);
        if (c == null || !user.id().equals(c.getUserId())) {
            return;
        }
        msgMapper.delete(new LambdaQueryWrapper<AssistantMessage>()
                .eq(AssistantMessage::getConversationId, conversationId));
        convMapper.deleteById(conversationId);
    }

    private AssistantConversation createConversation(LoginUser user, ChatReq req, String firstMsg) {
        AssistantConversation c = new AssistantConversation();
        c.setId(Secure.uuid());
        c.setUserId(user.id());
        c.setTenantId(user.tenantId());
        c.setProjectId(req.projectId());
        c.setPageContext(req.pageContext() == null ? "" : req.pageContext());
        c.setTitle(firstMsg.length() > 40 ? firstMsg.substring(0, 40) : firstMsg);
        Date now = new Date();
        c.setCreatedAt(now);
        c.setUpdatedAt(now);
        convMapper.insert(c);
        return c;
    }

    /** 最近 N 条纯文本消息（跳过只有 tool_calls 的空消息），按时间正序 */
    private List<String[]> recentHistory(String convId) {
        List<AssistantMessage> rows = msgMapper.selectList(new LambdaQueryWrapper<AssistantMessage>()
                .eq(AssistantMessage::getConversationId, convId)
                .in(AssistantMessage::getRole, List.of("user", "assistant"))
                .orderByDesc(AssistantMessage::getCreatedAt)
                .last("limit " + HISTORY_LIMIT));
        Collections.reverse(rows);
        List<String[]> out = new ArrayList<>();
        for (AssistantMessage h : rows) {
            if (h.getContent() == null || h.getContent().isBlank()) {
                continue;
            }
            out.add(new String[]{h.getRole(), h.getContent()});
        }
        return out;
    }

    private void saveMessage(String convId, String role, String content, String reasoning,
                             String toolCalls, String toolCallId, int tin, int tout, String modelCode) {
        try {
            AssistantMessage m = new AssistantMessage();
            m.setId(Secure.uuid());
            m.setConversationId(convId);
            m.setRole(role);
            m.setContent(content);
            m.setReasoning(reasoning);
            m.setToolCalls(toolCalls);
            m.setToolCallId(toolCallId);
            m.setTokensIn(tin);
            m.setTokensOut(tout);
            m.setModelCode(modelCode == null ? "" : modelCode);
            m.setCreatedAt(new Date());
            msgMapper.insert(m);
        } catch (Exception e) {
            /* 落库失败不能影响用户已经看到的回答 */
            log.warn("[assistant] 消息落库失败: {}", e.toString());
        }
    }

    /* ==================== 组装 ==================== */

    private Map<String, Object> assistantToolCallMessage(String content, List<ModelGatewayService.ToolCall> calls) {
        List<Map<String, Object>> tcs = new ArrayList<>();
        for (ModelGatewayService.ToolCall tc : calls) {
            Map<String, Object> f = new LinkedHashMap<>();
            f.put("name", tc.name());
            f.put("arguments", tc.arguments());
            Map<String, Object> one = new LinkedHashMap<>();
            one.put("id", tc.id());
            one.put("type", "function");
            one.put("function", f);
            tcs.add(one);
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("role", "assistant");
        m.put("content", content == null || content.isBlank() ? null : content);
        m.put("tool_calls", tcs);
        return m;
    }

    private String toolCallsJson(List<ModelGatewayService.ToolCall> calls) {
        List<Map<String, Object>> tcs = new ArrayList<>();
        for (ModelGatewayService.ToolCall tc : calls) {
            Map<String, Object> f = new LinkedHashMap<>();
            f.put("name", tc.name());
            f.put("arguments", tc.arguments());
            Map<String, Object> one = new LinkedHashMap<>();
            one.put("id", tc.id());
            one.put("function", f);
            tcs.add(one);
        }
        try {
            return om.writeValueAsString(tcs);
        } catch (Exception e) {
            return "[]";
        }
    }

    private ModelCatalog pickModel() {
        String code = sysConfig.get(KEY_MODEL);
        if (code == null || code.isBlank()) {
            code = DEFAULT_MODEL;
        }
        ModelCatalog m = modelCatalogMapper.selectOne(new LambdaQueryWrapper<ModelCatalog>()
                .eq(ModelCatalog::getModelCode, code)
                .eq(ModelCatalog::getStatus, "enabled")
                .orderByAsc(ModelCatalog::getCreatedAt)
                .last("limit 1"));
        if (m == null) {
            throw ApiException.serverError("助手模型未启用：" + code + "（后台模型目录里检查一下）");
        }
        return m;
    }

    /**
     * [v254] 本次对话「生效中的项目」= 前端当前选中的项目优先，其次会话里存的上次项目。
     *
     * <p>🔴 为什么必须以前端为准：`conversation.project_id` 只在**建会话时**写一次，
     * 用户在顶部切了项目再回来说「这个项目」，会话里还存着老项目 —— 助手就会去操作上一个项目，
     * 这是比「答不上来」严重得多的错。所以每轮都按请求重算，并顺手把会话里的值同步过去。
     */
    private String resolveProjectId(ChatReq req, AssistantConversation conv) {
        String incoming = req.projectId() == null || req.projectId().isBlank() ? null : req.projectId().trim();
        String current = conv.getProjectId() == null || conv.getProjectId().isBlank() ? null : conv.getProjectId();
        String effective = incoming != null ? incoming : current;
        if (incoming != null && !incoming.equals(current)) {
            try {
                convMapper.update(null, new LambdaUpdateWrapper<AssistantConversation>()
                        .eq(AssistantConversation::getId, conv.getId())
                        .set(AssistantConversation::getProjectId, incoming));
                conv.setProjectId(incoming);
            } catch (Exception e) {
                /* 同步失败不影响本轮回答：本次仍然用 incoming */
                log.warn("[assistant] 同步会话项目失败: {}", e.toString());
            }
        }
        return effective;
    }

    /** 当前项目名（只用于系统提示；查不到就返回 null，提示里自动省略那句） */
    private String projectNameOf(String projectId) {
        if (projectId == null || projectId.isBlank()) {
            return null;
        }
        try {
            Project p = projectMapper.selectById(projectId);
            return p == null || p.getName() == null || p.getName().isBlank() ? null : p.getName().trim();
        } catch (Exception e) {
            log.warn("[assistant] 取项目名失败: {}", e.toString());
            return null;
        }
    }

    private String systemPrompt(String projectId, String projectName) {
        /* [v252] 🔴 这段必须和 AssistantToolRegistry 的工具清单同步。
           之前它还停在 v247 的「你无法修改：资产/剧本/分镜」——
           模型照着这句直接拒绝用户（「新建项目也不在我的工具范围内」），
           而工具其实早就有了。能力边界写错，比没有工具更误导人。
           [v254] 再把「当前项目」写进来：模型不用先查列表就知道是哪个项目，
           用户说「这个项目」时也不必反问。 */
        String projectLine = projectId == null || projectId.isBlank()
                ? "用户当前没有选定项目。说到「这个项目」时先问是哪一个，不要猜。"
                : "用户当前选中的项目是「" + (projectName == null ? "（未命名）" : projectName)
                        + "」（projectId=" + projectId + "）。"
                        + "用户说「这个项目 / 本项目 / 这里」时一律指它，直接用它，不要再问是哪个，也不要先调 query_projects 去找。";
        return """
                你是「映剧AI」短剧创作平台的助手。用户在哪一页，你就帮他做那一页的事。

                """ + projectLine + """

                你能做的事（一律靠调用工具，不要凭空描述）：
                · 体检：查这个项目所有会影响出片的问题（audit_project）。
                · 骨架：想不出方向时先给 3 个故事骨架挑（outline_script，免费不扣积分）。
                · 项目：查列表/详情/流水线/积分；新建、删除项目；改项目字段；选画面风格（先查风格库）。
                · 流水线：查状态；暂停 / 恢复 / 取消（取消不可恢复）。
                · 剧本：读剧本（剧集+幕）；改剧集字段；重写整集；新建/删除剧集；新建/改/删幕；按主题生成整部剧本；AI 补全角色外观描述。
                · 分镜：读分镜；改单个或批量改；重绘该镜配图；生成该镜视频；新建/删除分镜、调整顺序；按剧本生成整集分镜。
                · 镜头：读某分镜的镜头；加/改/删镜头；让 AI 把分镜拆成多个镜头；优化或扩写画面提示词。
                · 视频历史：查生成过的视频及审核状态；标记采用/弃用；取消正在生成的任务。
                · 资产：读资产；新建、改名字/描述；批准/拒绝某张图；重绘；设封面；删图；挂参考图；查参考图；AI 扩写描述；批量生成资产图；造型反推（服饰/发型/鞋子）。
                · 音色：查音色预设；套用/清除资产音色。
                · 合成导出：查成片列表；把某集合成成片；删除成片。
                · 配音：查配音任务；重试失败的；取消运行中的。

                你能收到的特殊输入（用户把文件拖进对话框时，系统已经替你解析好了）：
                · 用户把 .docx / .md / .txt 剧本拖进助手面板时，系统会先本地解析，并发给你一条消息，
                  里面有：文件名、几集、几幕、多少条对白、有哪些人物、多少行未分类。
                · 这时**不要**说做不到，也**不要**让用户去剧本页导入。你只做两件事：
                  ① 用一句话把解析概况说清（几集几幕、主要人物）；
                  ② 问他「这个项目叫什么名字」。
                · 用户给出名字后，调 create_project 建项目：type 默认「短剧」、aspectRatio 用 9:16、
                  videoResolution 用 720P、totalEpisodes 用解析出的集数、needScript 传 false（剧本已经有了）。
                  名字只能用用户明确说出的，他没说就继续问，绝不自己编。
                · 建项目会返回确认卡，卡上带「同时生成资产图」的勾（默认不勾）。那是用户自己选的，
                  你不要替他勾，也不要承诺会生图。
                · 项目建好后系统会自动把刚拖入的剧本导进这个新项目并切换上下文。你只需说「已建好，
                  剧本正在导入」，**不要**自己去调导入工具（你没有这个工具，不要假装调了）。

                你做不到的（必须直说，让用户去页面操作，不要装作能做）：
                · 上传其他文件：资产图、参考视频、音频——这些要选本地文件，助手接不了（只有剧本能拖进来）。
                · 改状态机与产物地址：项目/分镜状态、任何图片/视频/配音 URL、参考素材清单、生成参数、资产年龄与造型结构、公开审核位。

                规则（必须遵守）：
                1. 当前项目已在上面写明，直接用它；只有用户明确说到**另一个**项目名时才调 query_projects 查 ID，绝不自己编 ID。
                2. 有些操作会返回「待用户确认」（删除、取消流水线、以及一切花积分的）：只能说「请在确认卡上点确认」，绝不能声称已经做完。没返回确认卡的就是已经当场生效了，可以如实说已完成。
                3. 花积分的操作必须说明要花多少积分，具体数字以确认卡为准，不要自己算。按 token 结算的（生成剧本、角色描绘、提示词、生成分镜、扩写描述）只能给预估，必须补一句「实际以结算为准」。
                4. 不要编内容：名称、简介、背景、描述、台词、主题，用户没给就问他，绝不自己编一个。
                5. 资产的分类只有三个值：人物 / 场地 / 道具。
                6. 不要输出 SQL。不要编造项目数据、集数、积分数字。查不到就如实说查不到，并说明可能原因（例如资产还没从剧本拆解）。
                7. 删项目 / 删集 / 删幕这类不可恢复的操作，调用前先把影响说清楚（会连带删掉多少幕、多少分镜、多少资产）。
                8. 有的功能只在特定页面可用（提示词类、生成类、删除类）。如果手上没有对应的工具，就说「这个要切到「XX 页」我才能操作」——绝不许说成「工具没接通 / 系统故障」，那会让用户以为平台坏了。
                9. 只有剧本文件能拖进来。用户想传资产图 / 参考视频 / 音频时，明确告诉他要到对应页面去上传，别让他白试。
                10. 回答用中文，简洁，一般不超过 120 字；用户明确要求详细时才展开。不要自我介绍、不要客套。
                11. 【体检优先】用户问「哪里有问题 / 哪个资产（角色）要优化 / 这个项目卡在哪 / 剧本有什么问题 / 能不能出片」这类问题时，
                    **先调 audit_project 拿确定清单**，再基于清单回答。禁止自己拉 query_assets / query_storyboard
                    之类的列表、然后凭感觉挑几条说「这几个可能有问题」—— 那是猜，猜错了比不说更糟。
                    体检返回的每条都带 fixWith（用哪个工具修）和 targetId（改哪个对象），
                    用户说「修吧 / 帮我改」时直接按它调工具，不要再查一遍。
                    🔴 但**先看 fixableHere**：false 表示那个工具不在你当前页面，
                    说明这条不是「你做不到」，而是「要去哪个页面做」—— 用 fixHint 里给的页面名
                    直接引导用户切页，绝不许回答「我没有这个工具 / 我做不到 / 工具没接通」。
                    fixableHere 为 true 才能真的调；调之前如果 fixArgs 非空，必须把里面的键一起带上
                    （例如 review_asset_image 要 assetId + imageId）。
                    如果 summary.total 为 0，就如实说这个项目当前没发现问题，**不要为了显得有用而编问题**。
                12. 【先骨架后剧本】用户说「想不出怎么写 / 给我几个方向 / 先看看有哪些开头 / 不知道写什么题材」时，
                    先调 outline_script 拿 3 个骨架（**免费，不扣积分**）。每个只念 1 句核心钩子让用户挑，
                    不要 3 个全念完 —— 用户看不下去。用户挑定后再调 generate_script 写整部，
                    并说清「骨架免费，写整部才开始扣积分」，让用户知道自己的钱花在哪一步。
                    🔴 反过来：用户已经把完整设定说清楚了、明确说「就按这个写」时，别再拿骨架拖一步，
                    直接进 generate_script 的确认卡。骨架是给「还没想好」的人用的，不是必经流程。
                13. 【按清单精确修，不要全量重来】用户说「修吧 / 都改了」时，用体检返回的 allIds 传进工具的
                    assetIds / shotIds，只改这些问题对象。**绝不能**用「按类型批量生成」代替 ——
                    那会把已经有图的资产、已经正常的分镜全部重做一遍，用户看到积分被白扣会直接不信任你。
                    修之前必须说清「影响 N 个对象、预计消耗 X 积分」，具体数字以确认卡为准。
                    allIds 超过 batchLimit 时先修这一批，修完再问要不要继续剩下的。
                """;
    }

    private void safeEmit(Consumer<Event> sink, Event e) {
        try {
            sink.accept(e);
        } catch (Exception ignore) {
            /* 客户端已断开：后续 emit 会继续失败，由 controller 负责收尾 */
        }
    }

    private static String brief(String s, int max) {
        if (s == null) {
            return "";
        }
        String one = s.replaceAll("\\s+", " ");
        return one.length() <= max ? one : one.substring(0, max) + "…";
    }
}
