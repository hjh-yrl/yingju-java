package com.yingju.service.assistant;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yingju.common.ApiException;
import com.yingju.dto.Dtos;
import com.yingju.entity.AssistantToolCall;
import com.yingju.entity.Episode;
import com.yingju.entity.GenerationPipeline;
import com.yingju.entity.Project;
import com.yingju.entity.Scene;
import com.yingju.entity.Shot;
import com.yingju.mapper.AssistantToolCallMapper;
import com.yingju.mapper.EpisodeMapper;
import com.yingju.mapper.GenerationPipelineMapper;
import com.yingju.mapper.ProjectMapper;
import com.yingju.mapper.SceneMapper;
import com.yingju.mapper.ShotMapper;
import com.yingju.security.LoginUser;
import com.yingju.service.BillingService;
import com.yingju.service.ProjectService;
import com.yingju.util.Secure;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * [v247] 助手工具执行器。
 *
 * <p>🔴 三条铁律：
 * <ol>
 *   <li><b>以用户身份执行</b>：所有读写都走 {@code ProjectService.requireOwned} 等既有校验，
 *       助手不能绕过租户/归属隔离。</li>
 *   <li><b>写操作不落地</b>：{@code update_project_fields} 只算 diff + 落一条 pending 记录，
 *       真正写入发生在用户点确认之后（{@link #confirm}）。模型自己说「已确认」不算数。</li>
 *   <li><b>返回给模型的 JSON 要精简</b>：动辄几千 token 的项目详情会把上下文撑爆，
 *       也直接烧钱 —— 只回模型判断所必需的字段。</li>
 * </ol>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AssistantToolService {

    private final ProjectService projectService;
    private final BillingService billingService;
    private final ProjectMapper projectMapper;
    private final EpisodeMapper episodeMapper;
    private final SceneMapper sceneMapper;
    private final ShotMapper shotMapper;
    private final GenerationPipelineMapper pipelineMapper;
    private final AssistantToolCallMapper toolCallMapper;
    private final ObjectMapper om;
    /** [v249b] 剧本/分镜/资产三页工具的执行器（独立文件，避免本类膨胀） */
    private final AssistantPageTools pageTools;
    /** [v253] 缺口补齐工具的执行器（导出/流水线/幕/镜头/提示词/音色/配音任务） */
    private final AssistantExtraTools extraTools;

    /** 工具执行结果：forModel 回灌给模型；confirm 非空表示需要用户二次确认 */
    public record Outcome(boolean ok, String forModel, Map<String, Object> confirm, String pendingId) {
    }

    private static final Map<String, String> FIELD_LABEL = Map.of(
            "name", "项目名",
            "logline", "一句话简介",
            "background", "项目背景",
            "type", "类型",
            "aspectRatio", "画面比例",
            "videoResolution", "分辨率",
            "totalEpisodes", "计划总集数");

    /* ==================== 入口 ==================== */

    public Outcome run(String toolName, String argsJson, LoginUser user,
                       String conversationId, String ctxProjectId) {
        JsonNode args = readJson(argsJson);
        try {
            /* [v249b] 三页工具（剧本/分镜/资产）走独立执行器。
               放在 try 内，让它们抛的 ApiException 与本类走同一套归一逻辑。 */
            if (AssistantPageTools.handles(toolName)) {
                return pageTools.run(toolName, args, user, conversationId, ctxProjectId);
            }
            /* [v253] 缺口工具（43 个）走第二个执行器；同样在 try 内，异常归一逻辑一致 */
            if (AssistantExtraTools.handles(toolName)) {
                return extraTools.run(toolName, args, user, conversationId, ctxProjectId);
            }
            return switch (toolName) {
                case AssistantToolRegistry.T_QUERY_PROJECTS -> queryProjects(args, user);
                case AssistantToolRegistry.T_QUERY_PROJECT_DETAIL ->
                        queryProjectDetail(args, user, ctxProjectId);
                case AssistantToolRegistry.T_QUERY_PIPELINE -> queryPipeline(args, user, ctxProjectId);
                case AssistantToolRegistry.T_QUERY_POINTS -> queryPoints(user);
                case AssistantToolRegistry.T_UPDATE_PROJECT ->
                        prepareUpdate(args, user, conversationId, ctxProjectId);
                default -> new Outcome(false, "{\"error\":\"未知工具 " + toolName + "\"}", null, null);
            };
        } catch (ApiException e) {
            /* 越权/不存在等业务异常：如实回给模型，让它向用户解释，而不是抛 500 */
            return new Outcome(false, "{\"error\":" + quote(e.getMessage()) + "}", null, null);
        } catch (Exception e) {
            log.warn("[assistant] 工具 {} 执行失败: {}", toolName, e.toString());
            return new Outcome(false, "{\"error\":" + quote("执行失败：" + e.getMessage()) + "}", null, null);
        }
    }

    /* ==================== 只读工具 ==================== */

    private Outcome queryProjects(JsonNode args, LoginUser user) {
        String kw = args.path("keyword").asText("").trim();
        List<Project> all = projectMapper.selectList(new LambdaQueryWrapper<Project>()
                .eq(Project::getOwnerId, user.id())
                .orderByDesc(Project::getUpdatedAt));
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Project p : all) {
            if (!kw.isEmpty() && (p.getName() == null || !p.getName().contains(kw))) {
                continue;
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("projectId", p.getId());
            m.put("name", p.getName());
            m.put("type", p.getType());
            m.put("status", p.getStatus());
            m.put("totalEpisodes", p.getTotalEpisodes());
            m.put("updatedAt", p.getUpdatedAt() == null ? null : p.getUpdatedAt().toString());
            rows.add(m);
            if (rows.size() >= 20) {
                break;
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("count", rows.size());
        out.put("projects", rows);
        if (rows.isEmpty()) {
            out.put("hint", kw.isEmpty() ? "该用户还没有任何项目" : "没有匹配「" + kw + "」的项目，可省略关键词再查");
        }
        return new Outcome(true, json(out), null, null);
    }

    private Outcome queryProjectDetail(JsonNode args, LoginUser user, String ctxProjectId) {
        String pid = pickProjectId(args, ctxProjectId);
        Project p = projectService.requireOwned(pid, user);

        List<Episode> eps = episodeMapper.selectList(new LambdaQueryWrapper<Episode>()
                .eq(Episode::getProjectId, pid).orderByAsc(Episode::getEpisodeNo));
        List<Map<String, Object>> epRows = new ArrayList<>();
        for (Episode ep : eps) {
            if (epRows.size() >= 10) {
                break;
            }
            List<Scene> scenes = sceneMapper.selectList(new LambdaQueryWrapper<Scene>()
                    .eq(Scene::getEpisodeId, ep.getId()));
            /* 分镜数按「本集所有幕的 id 列表」统计：不用 inSql 拼字符串（易错且带注入面） */
            List<String> sceneIds = new ArrayList<>();
            for (Scene s : scenes) {
                sceneIds.add(s.getId());
            }
            long shots = sceneIds.isEmpty() ? 0L
                    : shotMapper.selectCount(new LambdaQueryWrapper<Shot>().in(Shot::getSceneId, sceneIds));
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("episodeNo", ep.getEpisodeNo());
            m.put("title", ep.getTitle());
            m.put("scenes", scenes.size());
            m.put("shots", shots);
            epRows.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("projectId", p.getId());
        out.put("name", p.getName());
        out.put("type", p.getType());
        out.put("status", p.getStatus());
        out.put("currentNode", p.getCurrentNode());
        out.put("totalEpisodes", p.getTotalEpisodes());
        out.put("actualEpisodes", eps.size());
        out.put("aspectRatio", p.getAspectRatio());
        out.put("videoResolution", p.getVideoResolution());
        out.put("logline", p.getLogline());
        out.put("episodes", epRows);
        return new Outcome(true, json(out), null, null);
    }

    private Outcome queryPipeline(JsonNode args, LoginUser user, String ctxProjectId) {
        String pid = pickProjectId(args, ctxProjectId);
        projectService.requireOwned(pid, user);
        List<GenerationPipeline> rows = pipelineMapper.selectList(
                new LambdaQueryWrapper<GenerationPipeline>()
                        .eq(GenerationPipeline::getProjectId, pid)
                        .orderByDesc(GenerationPipeline::getCreatedAt)
                        .last("limit 3"));
        List<Map<String, Object>> list = new ArrayList<>();
        for (GenerationPipeline g : rows) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("pipelineId", g.getId());
            m.put("status", g.getStatus());
            m.put("stage", g.getStage());
            m.put("lastStage", g.getLastStage());
            m.put("stageDone", g.getStageDone());
            m.put("stageTotal", g.getStageTotal());
            m.put("error", g.getError());
            m.put("updatedAt", g.getUpdatedAt() == null ? null : g.getUpdatedAt().toString());
            list.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("projectId", pid);
        out.put("pipelines", list);
        if (list.isEmpty()) {
            out.put("hint", "该项目从未跑过一键流水线，所以不存在阶段状态");
        }
        return new Outcome(true, json(out), null, null);
    }

    private Outcome queryPoints(LoginUser user) {
        Dtos.PointsResp r = billingService.listPoints(user.id());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("balance", r.balance());
        out.put("totalRecharge", r.totalRecharge());
        out.put("totalConsume", r.totalConsume());
        out.put("totalRefund", r.totalRefund());
        List<Map<String, Object>> tx = new ArrayList<>();
        if (r.transactions() != null) {
            for (Dtos.TxDto t : r.transactions()) {
                if (tx.size() >= 5) {
                    break;
                }
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("time", t.time());
                m.put("nodeName", t.nodeName());
                m.put("credits", t.credits());
                m.put("type", t.type());
                tx.add(m);
            }
        }
        out.put("recent", tx);
        return new Outcome(true, json(out), null, null);
    }

    /* ==================== 写工具：只准备，不执行 ==================== */

    private Outcome prepareUpdate(JsonNode args, LoginUser user, String convId, String ctxProjectId) {
        String pid = pickProjectId(args, ctxProjectId);
        Project p = projectService.requireOwned(pid, user);
        JsonNode patch = args.path("patch");
        if (patch == null || !patch.isObject()) {
            return new Outcome(false, "{\"error\":\"patch 必须是对象，例如 {\\\"totalEpisodes\\\":20}\"}", null, null);
        }

        /* ① 白名单求交集：白名单外的键一律丢弃，但要把名字回给模型让它解释给用户 */
        Map<String, Object> applied = new LinkedHashMap<>();
        List<String> ignored = new ArrayList<>();
        List<String> rejected = new ArrayList<>();
        patch.fieldNames().forEachRemaining(k -> {
            if (!AssistantToolRegistry.EDITABLE_FIELDS.contains(k)) {
                ignored.add(k);
                return;
            }
            JsonNode v = patch.get(k);
            if (v == null || v.isNull()) {
                return;
            }
            if ("totalEpisodes".equals(k)) {
                int n = v.asInt(-1);
                if (n < 1 || n > 99) {
                    rejected.add("totalEpisodes 必须是 1-99 的整数，收到 " + v.asText());
                    return;
                }
                applied.put(k, n);
                return;
            }
            String s = v.asText("").trim();
            if (s.isEmpty()) {
                return;
            }
            var allowed = AssistantToolRegistry.ENUMS.get(k);
            if (allowed != null && !allowed.contains(s)) {
                rejected.add(k + " 只能是 " + String.join("/", allowed) + "，收到「" + s + "」");
                return;
            }
            Integer max = AssistantToolRegistry.MAX_LEN.get(k);
            if (max != null && s.length() > max) {
                s = s.substring(0, max);
            }
            applied.put(k, s);
        });

        if (applied.isEmpty()) {
            Map<String, Object> err = new LinkedHashMap<>();
            err.put("error", "没有可执行的修改");
            if (!ignored.isEmpty()) {
                err.put("ignoredFields", ignored);
                err.put("reason", "这些字段不在可修改白名单内（只允许 name/logline/background/type/aspectRatio/videoResolution/totalEpisodes）");
            }
            if (!rejected.isEmpty()) {
                err.put("rejected", rejected);
            }
            return new Outcome(false, json(err), null, null);
        }

        /* ② diff 由后端算，不听模型描述 */
        List<Map<String, Object>> changes = new ArrayList<>();
        for (Map.Entry<String, Object> e : applied.entrySet()) {
            String f = e.getKey();
            Object before = switch (f) {
                case "name" -> p.getName();
                case "logline" -> p.getLogline();
                case "background" -> p.getBackground();
                case "type" -> p.getType();
                case "aspectRatio" -> p.getAspectRatio();
                case "videoResolution" -> p.getVideoResolution();
                case "totalEpisodes" -> p.getTotalEpisodes();
                default -> null;
            };
            Object after = e.getValue();
            if (before != null && String.valueOf(before).equals(String.valueOf(after))) {
                continue; // 值没变的不进 diff
            }
            Map<String, Object> c = new LinkedHashMap<>();
            c.put("field", f);
            c.put("label", FIELD_LABEL.getOrDefault(f, f));
            c.put("before", before);
            c.put("after", after);
            changes.add(c);
        }
        if (changes.isEmpty()) {
            return new Outcome(true, "{\"ok\":true,\"note\":\"这些字段的新旧值完全相同，不需要改动\"}", null, null);
        }

        /* ③ 落 pending 记录，等用户确认 */
        AssistantToolCall row = new AssistantToolCall();
        row.setId(Secure.uuid());
        row.setConversationId(convId);
        row.setUserId(user.id());
        row.setToolName(AssistantToolRegistry.T_UPDATE_PROJECT);
        row.setArgsJson(args.toString());
        row.setAppliedJson(json(Map.of("projectId", pid, "patch", applied)));
        row.setIgnoredKeys(String.join(",", ignored));
        row.setDiffJson(json(Map.of("projectId", pid, "projectName", String.valueOf(p.getName()), "changes", changes)));
        row.setStatus("pending");
        row.setChargeCredits(0);
        row.setCreatedAt(new Date());
        toolCallMapper.insert(row);

        Map<String, Object> confirm = new LinkedHashMap<>();
        confirm.put("toolCallId", row.getId());
        confirm.put("projectId", pid);
        confirm.put("projectName", p.getName());
        confirm.put("changes", changes);
        confirm.put("ignoredFields", ignored);
        confirm.put("rejected", rejected);

        Map<String, Object> forModel = new LinkedHashMap<>();
        forModel.put("ok", true);
        forModel.put("status", "awaiting_user_confirmation");
        forModel.put("note", "改动已提交待用户确认，确认后才会真正写入。不要声称已经改好了。");
        forModel.put("changes", changes);
        if (!ignored.isEmpty()) {
            forModel.put("ignoredFields", ignored);
        }
        return new Outcome(true, json(forModel), confirm, row.getId());
    }

    /* ==================== 用户确认后真正执行 ==================== */

    public Map<String, Object> confirm(String toolCallId, LoginUser user) {
        if (toolCallId == null || toolCallId.isBlank()) {
            throw ApiException.badRequest("缺少 toolCallId");
        }
        AssistantToolCall row = toolCallMapper.selectById(toolCallId);
        if (row == null || !user.id().equals(row.getUserId())) {
            throw ApiException.notFound("待确认操作不存在");
        }
        /* 🔴 状态流转当闸门，而且必须是原子 CAS（[v250] 修）：
           原来是「读出来判断 status 是不是 pending」—— 两个并发请求都能读到 pending，
           于是都往下执行。字段类只是重复写一遍同值看不出来，但 rewrite_episode /
           generate_shot_video / regenerate_asset 是**真扣钱**的，并发点两次就是双倍扣费。
           改成 UPDATE ... WHERE status='pending'，affected==1 才算抢到。 */
        int claimed = toolCallMapper.update(null, new LambdaUpdateWrapper<AssistantToolCall>()
                .eq(AssistantToolCall::getId, toolCallId)
                .eq(AssistantToolCall::getStatus, "pending")
                .set(AssistantToolCall::getStatus, "executing"));
        if (claimed == 0) {
            /* 回读真实状态再报错：row 是认领前读的，那时还是 pending，
               直接用它会说「已处理过（状态：pending）」，看着像没处理，容易误导排查 */
            AssistantToolCall fresh = toolCallMapper.selectById(toolCallId);
            throw ApiException.badRequest("这次改动已处理过（状态："
                    + (fresh == null ? "不存在" : fresh.getStatus()) + "）");
        }
        /* 认领成功：row 内存里的 status 同步，后续 markDone 不会把它当作未被处理 */
        row.setStatus("executing");
        /* [v249b] 三页工具按工具名分发给独立执行器。
           [v253] 缺口工具分发到第二个执行器；两者共用同一套失败收口与 diff 补齐。
           闸门已过（原子认领 + 归属已验），各执行器内部再走自己的 Service。 */
        boolean isPageTool = AssistantPageTools.handles(row.getToolName());
        boolean isExtraTool = AssistantExtraTools.handles(row.getToolName());
        if (isPageTool || isExtraTool) {
            Map<String, Object> out;
            try {
                out = isPageTool ? pageTools.confirm(row, user) : extraTools.confirm(row, user);
            } catch (RuntimeException e) {
                /* 🔴 失败收口（[v187] 四律）：不收口的话这一行永远是 executing/pending，
                   用户再点一次会二次执行、二次扣费。收口本身再包一层 try，绝不二次抛。 */
                try {
                    markDone(row, "failed", json(Map.of("ok", false,
                            "error", String.valueOf(e.getMessage()))));
                } catch (Exception ignore) {
                    log.warn("[assistant] 标记失败态出错: {}", ignore.toString());
                }
                throw e;
            }
            /* diff 统一由这里补：各工具落的 diffJson 结构不同（字段/价格/分镜列表），
               前端只认一个 diff 字段，避免每个工具各写一份解析 */
            out.put("diff", readJson(row.getDiffJson()));
            return out;
        }
        JsonNode appliedRoot = readJson(row.getAppliedJson());
        String pid = appliedRoot.path("projectId").asText("");
        JsonNode patch = appliedRoot.path("patch");

        Project p = projectService.requireOwned(pid, user);
        Dtos.ProjectUpdateReq req = new Dtos.ProjectUpdateReq(
                str(patch, "name"),
                str(patch, "type"),
                null,   // 🔴 status 禁止
                null,   // 🔴 currentNode 禁止
                str(patch, "aspectRatio"),
                str(patch, "videoResolution"),
                patch.has("totalEpisodes") && !patch.get("totalEpisodes").isNull()
                        ? patch.get("totalEpisodes").asInt() : null,
                null,   // 🔴 exportProgress 禁止
                null,   // 🔴 exportUrl 禁止
                null,   // 🔴 subtitles 禁止
                null,   // 🔴 script 禁止
                null,   // 🔴 storyboards 禁止
                null,   // 🔴 assets 禁止（空数组会删光资产）
                str(patch, "logline"),
                str(patch, "background"),
                null,   // 🔴 loglineOriginal 禁止（用户原话，AI 永不写）
                null,   // 🔴 backgroundOriginal 禁止
                null,   // [v280] tags 暂不开放给助手：标签要影响 AI 判方向，由用户/AI 生成链写入
                null);  // needScript 一期不开放

        Dtos.ProjectResp resp;
        try {
            resp = projectService.update(pid, user, req);
        } catch (RuntimeException e) {
            markDone(row, "failed", null);
            throw e;
        }
        markDone(row, "executed", json(Map.of("ok", true, "projectId", pid)));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("projectId", pid);
        out.put("projectName", p.getName());
        out.put("project", resp.project());
        out.put("diff", readJson(row.getDiffJson()));
        return out;
    }

    /**
     * [v251] 历史里把「待确认」的卡片找回来。
     *
     * <p>🔴 解决的问题：用户关掉面板 / 刷新页面后，那张待确认的卡片就再也找不回来了，
     * 只能把整句话重新问一遍，模型还可能换个说法再生成一张新卡 —— 老的 pending 行永远悬在库里。
     *
     * <p>数据全部来自 {@code assistant_tool_calls}：{@code diff_json} 本来就是为了给前端看
     * 才落的那份（含 target / projectName / changes），这里原样重放，不重新算价 ——
     * 重新算价会和当初卡上显示的数字对不上。
     *
     * <p>只回 {@code status='pending'}：已执行/已取消的行绝不能再出现可点的按钮。
     */
    public List<Map<String, Object>> pendingCards(LoginUser user, String conversationId) {
        if (conversationId == null || conversationId.isBlank()) {
            return List.of();
        }
        List<AssistantToolCall> rows = toolCallMapper.selectList(new LambdaQueryWrapper<AssistantToolCall>()
                .eq(AssistantToolCall::getConversationId, conversationId)
                .eq(AssistantToolCall::getUserId, user.id())
                .eq(AssistantToolCall::getStatus, "pending")
                .orderByAsc(AssistantToolCall::getCreatedAt));
        List<Map<String, Object>> out = new ArrayList<>();
        for (AssistantToolCall row : rows) {
            JsonNode diff = readJson(row.getDiffJson());
            JsonNode changes = diff.isArray() ? diff : diff.path("changes");
            int credits = row.getChargeCredits() == null ? 0 : row.getChargeCredits();

            Map<String, Object> card = new LinkedHashMap<>();
            card.put("toolCallId", row.getId());
            card.put("toolName", row.getToolName());
            card.put("kind", credits > 0 ? "credits" : "fields");
            if (diff.hasNonNull("target")) {
                card.put("target", diff.get("target").asText());
            }
            if (diff.hasNonNull("projectName")) {
                card.put("projectName", diff.get("projectName").asText());
            }
            if (changes != null && changes.isArray()) {
                /* 直接把 JsonNode 塞进 Map：Jackson 会按原结构序列化，
                   前端 ConfirmCard 认的 field/label/before/after 一字不改 */
                card.put("changes", changes);
            }
            String ignored = row.getIgnoredKeys();
            if (ignored != null && !ignored.isBlank()) {
                card.put("ignoredFields", List.of(ignored.split(",")));
            }
            if (credits > 0) {
                /* 走 BillingService 的官方口径（和 /points 页面同一个数），
                   不自己去 select users.credits —— 免得两处算法哪天分叉 */
                Integer balance = billingService.listPoints(user.id()).balance();
                card.put("credits", credits);
                card.put("balance", balance);
                card.put("balanceAfter", balance == null ? null : Math.max(0, balance - credits));
            }
            out.add(card);
        }
        return out;
    }

    public Map<String, Object> reject(String toolCallId, LoginUser user) {
        AssistantToolCall row = toolCallMapper.selectById(toolCallId);
        if (row == null || !user.id().equals(row.getUserId())) {
            throw ApiException.notFound("待确认操作不存在");
        }
        if (!"pending".equals(row.getStatus())) {
            throw ApiException.badRequest("这次改动已处理过");
        }
        /* 同样用 CAS：避免「确认」和「取消」并发时，取消把已经执行成功的行改成 rejected */
        int rejected = toolCallMapper.update(null, new LambdaUpdateWrapper<AssistantToolCall>()
                .eq(AssistantToolCall::getId, toolCallId)
                .eq(AssistantToolCall::getStatus, "pending")
                .set(AssistantToolCall::getStatus, "rejected")
                .set(AssistantToolCall::getResultJson, "{\"ok\":false,\"reason\":\"user_rejected\"}")
                .set(AssistantToolCall::getFinishedAt, new Date()));
        if (rejected == 0) {
            throw ApiException.badRequest("这次改动已处理过");
        }
        return Map.of("ok", true);
    }

    private void markDone(AssistantToolCall row, String status, String result) {
        row.setStatus(status);
        row.setResultJson(result);
        row.setFinishedAt(new Date());
        toolCallMapper.updateById(row);
    }

    /* ==================== 小工具 ==================== */

    /** 未指明 projectId 时回退到当前页面所在项目（减少模型乱猜 ID） */
    private String pickProjectId(JsonNode args, String ctx) {
        String pid = args.path("projectId").asText("").trim();
        if (!pid.isEmpty()) {
            return pid;
        }
        if (ctx != null && !ctx.isBlank()) {
            return ctx;
        }
        throw ApiException.badRequest("缺少 projectId（请先调用 query_projects 拿到项目 ID）");
    }

    private String str(JsonNode n, String key) {
        if (n == null || !n.has(key) || n.get(key).isNull()) {
            return null;
        }
        String s = n.get(key).asText("");
        return s.isBlank() ? null : s;
    }

    private JsonNode readJson(String s) {
        if (s == null || s.isBlank()) {
            return om.createObjectNode();
        }
        try {
            return om.readTree(s);
        } catch (Exception e) {
            return om.createObjectNode();
        }
    }

    private String json(Object o) {
        try {
            return om.writeValueAsString(o);
        } catch (Exception e) {
            return "{}";
        }
    }

    private String quote(String s) {
        try {
            return om.writeValueAsString(s == null ? "" : s);
        } catch (Exception e) {
            return "\"\"";
        }
    }
}
