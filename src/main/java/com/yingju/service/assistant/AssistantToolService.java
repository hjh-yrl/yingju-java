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
    /** [v305] 体检引擎：纯规则、不调模型、不花积分 */
    private final com.yingju.service.audit.ProjectAuditService auditService;
    /* [v306] 骨架免费，不走 BillingService —— 见 ScriptOutlineService 头部说明 */
    private final ScriptOutlineService outlineService;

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
        /* 兼容旧调用：不知道页面 ⇒ 体检会按「全部可修」标注（与 v307 之前一致） */
        return run(toolName, argsJson, user, conversationId, ctxProjectId, null);
    }

    /**
     * [v307 自检] 多了个 {@code pageContext}：只服务 {@code audit_project}。
     *
     * <p>🔴 为什么必须传进来：工具是**按页面注入**给模型的。体检清单如果对所有任务都说
     * 「用 generate_storyboard 修」，而用户此刻在「创作工作台」—— 模型手上根本没有那个工具，
     * 它要么硬调（报未知工具），要么回「工具没接通 / 我做不到」。两种结果都在坑用户。
     * 所以清单必须**当场按页面标注**，让模型知道「这条要告诉用户切页」而不是「我去调它」。
     */
    public Outcome run(String toolName, String argsJson, LoginUser user,
                       String conversationId, String ctxProjectId, String pageContext) {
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
                case AssistantToolRegistry.T_AUDIT_PROJECT ->
                        auditProject(args, user, ctxProjectId, pageContext);
                case AssistantToolRegistry.T_OUTLINE_SCRIPT -> outlineScript(args, user, ctxProjectId);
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

    /**
     * [v305] 给前端面板用的体检结果（不经过模型）。
     *
     * <p>和 {@link #auditProject} 的区别：那个是「给模型看的」，带 hint 提示词；
     * 这个是「给 UI 渲染的」，要扁平的、能直接画成清单的结构。
     * 两者共用同一个 {@code ProjectAuditService}，判据只有一份真相。
     */
    public Map<String, Object> auditForUi(String projectId, LoginUser user,
                                          String domainRaw, String severityRaw) {
        /* 兼容旧调用（不带页面）：视为「不认识当前页」→ 所有工具都算可用 */
        return auditForUi(projectId, user, domainRaw, severityRaw, null);
    }

    /**
     * [v307 自检] 多了一个 {@code pageContext}：清单在任何项目页都会显示，但工具是按页注入的。
     *
     * <p>🔴 不传这个参数的后果，实测过一次：用户在「创作工作台」点了清单上的
     * 「给这个角色建资产」，而 {@code create_asset} 只在资产页注入 → 模型手上没工具，
     * 只能回「这件事我做不到」。用户原话：「既然做不到的功能就不要在里面啊」。
     *
     * <p>所以每条任务现在除了 {@code fixWith}，还带一个 {@code fixableHere}：
     * 表示「在用户此刻这个页面上，点了能不能真的修」。前端只认这个字段，不再自己猜。
     */
    public Map<String, Object> auditForUi(String projectId, LoginUser user,
                                          String domainRaw, String severityRaw, String pageContext) {
        Project p = projectService.requireOwned(projectId, user);

        com.yingju.service.audit.ProjectAuditService.Domain domain = null;
        if (domainRaw != null && !domainRaw.isBlank()) {
            try {
                domain = com.yingju.service.audit.ProjectAuditService.Domain.valueOf(domainRaw.trim());
            } catch (IllegalArgumentException ignore) {
                /* 不认识的域 → 当全部，不要让前端因为参数问题拿不到数据 */
            }
        }
        com.yingju.service.audit.ProjectAuditService.Severity sev = null;
        if (severityRaw != null && !severityRaw.isBlank()) {
            try {
                sev = com.yingju.service.audit.ProjectAuditService.Severity.valueOf(severityRaw.trim().toUpperCase());
            } catch (IllegalArgumentException ignore) {
                /* 同上 */
            }
        }

        var report = auditService.audit(projectId, p.getName(), domain, sev);

        /* 🔴 [v306] 这里**复用 aggregate**，不再自己拼一遍。
           上一版 UI 侧另写了一套构造逻辑，结果我给 aggregate 补了 allIds/batchLimit，
           UI 侧还是 null —— 同一个判定写两份必然漂移（这次漂移的后果很重：
           模型拿不到 allIds 就只能按类型全量重生成，白烧积分）。
           UI 只需要样本和计数，多余的 allIds 字段前端不读，留着无副作用。
           🔴 [v307 自检] pageContext 必须传进来：不传的话 aggregate 里 fixableHere 恒为 true，
           前端的「可修/需手动」判定直接失效 —— 实测就是这里漏传，16 条不可修项全被标成可修。 */
        Map<String, Object> agg = aggregate(report, pageContext);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("projectId", projectId);
        out.put("projectName", report.projectName());
        out.put("totalTasks", agg.get("summary") instanceof Map<?, ?> s ? s.get("totalTasks") : 0);
        out.put("totalRows", report.issues().size());
        out.put("p0", report.summary().get("P0"));
        out.put("p1", report.summary().get("P1"));
        out.put("p2", report.summary().get("P2"));
        /* fixableHere / fixHint 已在 aggregate 内统一算好，这里不要再算第二遍 */
        out.put("tasks", agg.get("tasks"));
        /* 把当前页面回给前端，便于排查「为什么这条不可点」时一眼对上 */
        out.put("pageContext", pageContext == null ? "" : pageContext);
        return out;
    }

    /**
     * [v305] 项目体检。
     *
     * <p>🔴 两个关键取舍：
     * <ol>
     *   <li><b>归属校验先做</b>：走 {@code projectService.requireOwned}，助手不能越过租户隔离去看别人的项目。</li>
     *   <li><b>只回摘要 + 前 20 条</b>：全量清单可能上百条，原样回灌会撑爆上下文并直接烧钱。
     *       超过就告诉模型「还有 N 条没列出来」，让它按 domain/severity 收窄再看。</li>
     * </ol>
     */
    private Outcome auditProject(JsonNode args, LoginUser user, String ctxProjectId) {
        /* 兼容旧调用 */
        return auditProject(args, user, ctxProjectId, null);
    }

    private Outcome auditProject(JsonNode args, LoginUser user, String ctxProjectId, String pageContext) {
        String pid = pickProjectId(args, ctxProjectId);
        Project p = projectService.requireOwned(pid, user);

        String domainRaw = args.path("domain").asText("").trim();
        String sevRaw = args.path("severity").asText("").trim();
        com.yingju.service.audit.ProjectAuditService.Domain domain = null;
        if (!domainRaw.isEmpty()) {
            try {
                domain = com.yingju.service.audit.ProjectAuditService.Domain.valueOf(domainRaw);
            } catch (IllegalArgumentException ignore) {
                /* 模型传了不认识的值：当作「全部」，不要因此报错让它卡住 */
            }
        }
        com.yingju.service.audit.ProjectAuditService.Severity sev = null;
        if (!sevRaw.isEmpty()) {
            try {
                sev = com.yingju.service.audit.ProjectAuditService.Severity.valueOf(sevRaw.toUpperCase());
            } catch (IllegalArgumentException ignore) {
                /* 同上 */
            }
        }

        var report = auditService.audit(pid, p.getName(), domain, sev);

        /* 🔴 [v305b] 必须按 code 聚合，不能把每条数据行都甩给模型。
           实测踩坑：「彩运照人心」跑出 308 条，其中 A6（场地/道具缺主图）就占 274 条 ——
           一个项目有 226 个道具没图，这是「还没批量生成」的正常状态，不是 274 个独立问题。
           原样回灌的后果：模型被淹没、用户看到「308 个问题」直接不看了、上下文还白白烧钱。
           所以：同类问题聚合成一条「任务」，带总数 + 前 3 个示例，让模型按任务说话。 */
        return new Outcome(true, json(aggregate(report, pageContext)), null, null);
    }

    /**
     * 把体检明细聚合成「可执行任务」视图。
     *
     * <p>保留单条明细在 {@link com.yingju.service.audit.ProjectAuditService.Report} 里（批量修复要用），
     * 但给模型看的是聚合结果 —— 模型的职责是解释和决策，不是逐行复述。
     */
    /**
     * [v307 自检] 工具 → 「去哪个页面能操作」的人话。
     *
     * <p>🔴 基础工具全页可用，走到这里说明它确实被页面收起来了；万一反查不到（新加工具忘了配
     * PAGE_EXTRAS），宁可说「对应页面」也不要说出一个错的页面名 —— 让用户白跑一趟比含糊更糟。
     */
    private String pageForTool(String toolName) {
        List<String> pages = AssistantToolRegistry.pagesForTool(toolName);
        return pages.isEmpty() ? "对应页面" : pages.get(0);
    }

    private Map<String, Object> aggregate(com.yingju.service.audit.ProjectAuditService.Report report) {
        /* 兼容旧调用：不传页面 → fixableHere 一律 true（等价于 v307 之前的语义） */
        return aggregate(report, null);
    }

    /**
     * @param pageContext [v307 自检] 用户当前页面。非空时额外给出每条任务的 {@code fixableHere}
     *                    与 {@code fixHint}：告诉模型「这条在你手上能修」还是「这条要引导用户切页」。
     *                    🔴 不给这个信息，模型看到 fixWith 就会直接去调 —— 而工具是按页注入的，
     *                    调不到它只能回「工具没接通 / 我做不到」。用户的投诉正是这么来的。
     */
    private Map<String, Object> aggregate(com.yingju.service.audit.ProjectAuditService.Report report,
                                          String pageContext) {
        /* 按 code 分组，顺序沿用已排好的严重度（issues 已按 severity 排过） */
        Map<String, List<com.yingju.service.audit.ProjectAuditService.Issue>> byCode = new LinkedHashMap<>();
        for (var i : report.issues()) {
            byCode.computeIfAbsent(i.code(), k -> new ArrayList<>()).add(i);
        }

        List<Map<String, Object>> tasks = new ArrayList<>();
        int sampleLimit = 3;
        for (var e : byCode.entrySet()) {
            List<com.yingju.service.audit.ProjectAuditService.Issue> group = e.getValue();
            var first = group.get(0);

            Map<String, Object> t = new LinkedHashMap<>();
            t.put("severity", first.severity().name());
            t.put("domain", first.domain().name());
            t.put("code", e.getKey());
            t.put("count", group.size());
            /* 同一类问题的说法是统一的（只是对象不同），取第一条的措辞即可 */
            /* [v305b] fact 不带主语，数量由前端/模型拼。带 unit 才能拼成「19 集」而不是「19 个」 */
            t.put("fact", first.fact());
            t.put("unit", first.unit());
            t.put("suggest", first.suggest());
            t.put("fixWith", first.toolName());
            /* [v307 自检] 🔴 关键：告诉模型「这条工具此刻在你手上吗」。
               工具按页面注入，fixWith 只是「理论上该用哪个」，不代表现在能用。
               不给这个标志，模型看到名字就去调，调不到只能回「工具没接通」→ 用户以为平台坏了。 */
            boolean fixableHere = AssistantToolRegistry.availableOnPage(pageContext, first.toolName());
            t.put("fixableHere", fixableHere);
            if (!first.toolName().isBlank() && !fixableHere) {
                /* 给出人话指引：模型可以据此说「这个要切到 X 页我才能做」，而不是「我做不到」 */
                t.put("fixHint", "这条要在「" + pageForTool(first.toolName()) + "」才能操作，"
                        + "当前页面拿不到这个工具；如实告诉用户去哪，不要说自己做不到。");
            }

            List<Map<String, Object>> samples = new ArrayList<>();
            for (var i : group) {
                if (samples.size() >= sampleLimit) {
                    break;
                }
                Map<String, Object> s = new LinkedHashMap<>();
                /* [v306] 同时给两套键名：模型侧历史上用 object/targetId，
                   UI 侧（AssistantSample）用 name/id。两边共用本方法后，
                   少给一套就会静默变成 undefined —— 面板上「样本名」整列空白。 */
                s.put("object", i.objectName());
                s.put("targetId", i.objectId());
                s.put("name", i.objectName());
                s.put("id", i.objectId());
                /* [v307] 🔴 工具除主键外还要的额外必填参数（A4 → review_asset_image 要 imageId）。
                   只给 targetId 时模型拼不出合法调用，只能回「这件事我做不到」—— 用户原话就是这么被气到的。
                   没有额外参数时给空 map，别给 null：前端 Object.keys(null) 会抛。 */
                s.put("fixArgs", i.fixArgs() == null ? Map.of() : i.fixArgs());
                samples.add(s);
            }
            t.put("samples", samples);
            t.put("moreThanSamples", group.size() > sampleLimit);
            /* [v307] 有额外参数的任务单独标出来，让模型知道「不能只传主键」。
               实测 A4 的 review_asset_image 同时要 assetId 和 imageId，只给主键必然组装失败。 */
            boolean hasExtra = group.stream().anyMatch(i -> i.fixArgs() != null && !i.fixArgs().isEmpty());
            t.put("needsExtraArgs", hasExtra);
            /* [v306] 🔴 原先是「≤10 条才给 allIds」，但 A6 有 226 条 → 模型一个 ID 都拿不到，
               于是只能退化成「按类型全量重生成」，白烧积分还修不掉问题。
               改成：能一次干完的上限内全给（BATCH_ASSET_LIMIT=30，与工具上限对齐），
               超出的给前 30 个 + 明确告诉模型「一次最多 30 个，剩下的分批」。
               不给足 ID，模型就没有「精确修」的可能，只能猜 —— 那等于没修。 */
            int cap = AssistantToolRegistry.BATCH_ASSET_LIMIT;
            List<String> allIds = group.size() <= cap
                    ? group.stream().map(com.yingju.service.audit.ProjectAuditService.Issue::objectId).toList()
                    : group.stream().limit(cap)
                    .map(com.yingju.service.audit.ProjectAuditService.Issue::objectId).toList();
            t.put("allIds", allIds);
            t.put("idsTruncated", group.size() > cap);
            t.put("batchLimit", cap);
            tasks.add(t);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("projectId", report.projectId());
        out.put("project", report.projectName());
        /* summary 报的是「任务数」不是「数据行数」—— 这才是用户能感知的工作量 */
        Map<String, Integer> sum = new LinkedHashMap<>();
        for (String sev : List.of("P0", "P1", "P2")) {
            int c = 0;
            for (var e : byCode.entrySet()) {
                if (e.getValue().get(0).severity().name().equals(sev)) {
                    c += 1;
                }
            }
            sum.put(sev + "_tasks", c);
        }
        sum.put("totalTasks", tasks.size());
        sum.put("totalRows", report.issues().size());
        out.put("summary", sum);
        out.put("tasks", tasks);
        if (tasks.isEmpty()) {
            out.put("hint", "这个项目当前没有发现会影响出片的问题。如实告诉用户，不要编问题出来。");
        } else {
            out.put("hint", "summary.totalTasks 是问题「类」数，totalRows 是涉及的对象「个」数。"
                    + "跟用户说的时候按类说（例如「274 个资产还没出图」是一条，不是 274 条），"
                    + "再举 1~2 个例子。用户说修，就按 fixWith 调工具；"
                    + "🔴 批量类的**必须把 allIds 原样传给工具的 assetIds/shotIds**，"
                    + "让工具只处理这些对象。绝不要「按类型全量生成」——那会把已经有图的也重做一遍，白烧积分。"
                    + "idsTruncated=true 说明还有更多，一次最多 batchLimit 个，修完再问用户要不要继续下一批。"
                    /* [v307] 这一段是给 A4 这类「工具要的键不止主键」的规则兜底 */
                    + "🔴 samples[].fixArgs 里是这条规则除主键外还需要的参数，调工具时**必须一起带上**"
                    + "（例如 review_asset_image 要 assetId + imageId，fixArgs 里就有 imageId）。"
                    + "needsExtraArgs=true 却只传了主键，调用一定会失败。");
        }
        return out;
    }

    /**
     * [v306] 骨架候选：一次调用给 3 个方向，不扣积分。
     *
     * <p>🔴 归属校验照做 —— 虽然不花钱，但骨架是基于「这个项目」的设定生成的，
     * 越权让助手读别人项目的信息同样不行。
     *
     * <p>🔴 失败要如实回空，不能编：模型挂了或 JSON 解析不出来时回 {@code outlines: []}
     * 并附 hint 让模型说「这次没生成出来，要不要重试」。编 3 个假骨架比报错更糟 ——
     * 用户会拿着假骨架去写整部剧本（那一步是要花 80000 token 的）。
     */
    private Outcome outlineScript(JsonNode args, LoginUser user, String ctxProjectId) {
        String pid = pickProjectId(args, ctxProjectId);
        Project p = projectService.requireOwned(pid, user);

        String theme = args.path("theme").asText("").trim();
        if (theme.isEmpty()) {
            /* 退回项目自身的一句话简介：用户只说「给我几个方向」时不必逼他重复一遍设定 */
            theme = p.getLogline() == null ? "" : p.getLogline().trim();
        }
        if (theme.isEmpty()) {
            return new Outcome(false,
                    "{\"error\":\"缺少 theme，且这个项目也没有一句话简介。先问用户想写什么，不要自己编设定。\"}",
                    null, null);
        }
        String genre = args.path("genre").asText("").trim();
        int eps = args.path("totalEpisodes").asInt(3);
        eps = Math.min(Math.max(eps, 1), 99);

        List<Map<String, Object>> outlines = outlineService.outline(theme, genre, eps, user.id());

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("projectId", pid);
        out.put("project", p.getName());
        out.put("theme", theme);
        out.put("totalEpisodes", eps);
        out.put("outlines", outlines);
        out.put("billing", "免费（不扣积分）");
        if (outlines.isEmpty()) {
            out.put("hint", "这次没生成出来（模型或解析失败）。如实告诉用户「没生成成功，要不要再试一次」，"
                    + "**绝对不要自己编 3 个骨架**充数。");
        } else {
            out.put("hint", "3 个方案是**不同方向**，不是同一个故事的不同说法。"
                    + "每条只说 1 句核心钩子让用户挑，不要逐条念完（用户看不下去）。"
                    + "用户选定后再调 generate_script 写整部 —— 那一步要花积分，必须走确认卡。");
        }
        return new Outcome(true, json(out), null, null);
    }

    private Outcome queryProjectDetail(JsonNode args, LoginUser user, String ctxProjectId) {        String pid = pickProjectId(args, ctxProjectId);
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
