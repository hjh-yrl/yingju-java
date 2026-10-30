package com.yingju.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.yingju.common.ApiException;
import com.yingju.dto.Dtos;
import com.yingju.dto.Mappers;
import com.yingju.entity.ApiCallLog;
import com.yingju.entity.BillingConfig;
import com.yingju.entity.Episode;
import com.yingju.entity.ModelCatalog;
import com.yingju.entity.NodeModelConfig;
import com.yingju.entity.PointsTransaction;
import com.yingju.entity.Project;
import com.yingju.entity.Scene;
import com.yingju.entity.Script;
import com.yingju.entity.ScriptTask;
import com.yingju.entity.Shot;
import com.yingju.entity.Tenant;
import com.yingju.entity.User;
import com.yingju.mapper.ApiCallLogMapper;
import com.yingju.mapper.BillingConfigMapper;
import com.yingju.mapper.EpisodeMapper;
import com.yingju.mapper.ModelCatalogMapper;
import com.yingju.mapper.NodeModelConfigMapper;
import com.yingju.mapper.PointsTransactionMapper;
import com.yingju.mapper.SceneMapper;
import com.yingju.mapper.ScriptMapper;
import com.yingju.mapper.ScriptTaskMapper;
import com.yingju.mapper.ShotMapper;
import com.yingju.mapper.TenantMapper;
import com.yingju.mapper.UserMapper;
import com.yingju.security.LoginUser;
import com.yingju.util.Secure;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;   // [v174-需求9] 提示词模板占位符
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 剧本生成（Java 版 POST /script/generate，语义对齐线上 index.ts 1631-1807）：
 *  - 同步端点；total 取请求参数/项目配置，clamp 1..99；
 *  - 计费按 billing_configs node_id='script'：tokenMultiplier x tokenToCredit x tokens，
 *    先按 8 万 tokens 估算预扣（乐观锁），失败退款，真实结算多退少补；
 *  - 重写先删旧集（级联幕/分镜）；续写基于最近 3 集上下文、集号接续 max episode_no；
 *  - model 为空 -> 本地模板生成器（不冒充真实）；演示渠道(无 key) -> 模拟成功 + warning；
 *  - LLM 失败绝不回退假数据：退款 + 502（带上游 code/retryAfter）；
 *  - 落库：episodes+scenes 逐行、scripts 快照(整存整取 content)、points_transactions、api_call_logs。
 *  - [v51-自动资产生成] 剧本成功落库后自动触发资产批次（AssetService.scheduleBatch，异步任务），
 *    失败不阻断主流程（仅记日志 + warning 回传前端）；模拟/演示渠道不自动触发。
 */
@Service
public class ScriptGenService {

    private static final Logger log = LoggerFactory.getLogger(ScriptGenService.class);
    private static final Pattern FENCE_OPEN = Pattern.compile("^```(?:json)?", Pattern.CASE_INSENSITIVE);
    private static final Pattern THINK_BLOCK = Pattern.compile("(?is)<\\s*think(?:ing)?\\s*>.*?<\\s*/\\s*think(?:ing)?\\s*>");
    private static final Pattern FENCE_ANY = Pattern.compile("(?m)^\\s*```.*?$\\n?", Pattern.MULTILINE);
    private static final String DEFAULT_MODEL_NAME = "ERNIE-4.5-Turbo";
    private static final String DEFAULT_PROVIDER = "文心大模型";
    private static final String[] EP_HOOKS =
            {"命运反转", "身份揭穿", "绝地反击", "真相浮出", "旧怨重燃", "危机四伏", "暗流涌动", "峰回路转", "终局之战", "尘埃落定"};

    /** 本地模板幕（模拟 LLM 结构化输出，与线上 SCENE_TPL 一致） */
    private static final List<Sc> SCENE_TPL = List.of(
            new Sc(1, "开场·冲突爆发", "day", "outdoor", List.of("主角", "对手"), List.of("手机", "文件"),
                    "【动作】主角与对手在街头对峙，人群围观。\n对手：「你以为这样就能翻身？」\n主角攥紧拳头：「走着瞧。」"),
            new Sc(2, "转折·意外线索", "night", "indoor", List.of("主角", "盟友"), List.of("笔记本电脑"),
                    "【动作】主角深夜整理线索，发现关键证据。\n盟友：「这条线索足以翻盘。」\n主角：「明天，就是决战。」"),
            new Sc(3, "高潮·正面交锋", "day", "indoor", List.of("主角", "对手", "盟友"), List.of("合同"),
                    "【动作】谈判桌上，主角摊出证据，对手脸色骤变。\n主角：「现在，轮到你出局了。」"));

    private final ProjectService projectService;
    private final ModelGatewayService gateway;
    private final EpisodeMapper episodeMapper;
    private final SceneMapper sceneMapper;
    private final ShotMapper shotMapper;
    private final ScriptMapper scriptMapper;
    private final UserMapper userMapper;
    private final TenantMapper tenantMapper;
    private final PointsTransactionMapper pointsTransactionMapper;
    private final ApiCallLogMapper apiCallLogMapper;
    private final BillingConfigMapper billingConfigMapper;
    private final ModelCatalogMapper modelCatalogMapper;
    private final NodeModelConfigMapper nodeModelConfigMapper;
    private final ObjectMapper om;
    private final ScriptTaskMapper scriptTaskMapper;
    private final AssetService assetService;
    /** [v174-需求9] 任务级提示词模板（剧本生成 / 角色小传 / 单集重写 三个 node 可后台配置） */
    private final PromptTemplateService promptTemplateService;
    /** [v184] 五阶段工作流编排器（启用了 script_workflow_stages 时由它接管 generate） */
    private final com.yingju.service.workflow.ScriptGenOrchestrator scriptGenOrchestrator;
    /** [v187] 角色描述落库（复用 v185 的五阶段落库口径：按键合并 + 进程内串行锁） */
    private final com.yingju.service.workflow.ScriptWorkflowService scriptWorkflowService;

    public ScriptGenService(ProjectService projectService, ModelGatewayService gateway,
                            EpisodeMapper episodeMapper, SceneMapper sceneMapper, ShotMapper shotMapper,
                            ScriptMapper scriptMapper, ScriptTaskMapper scriptTaskMapper,
                            UserMapper userMapper, TenantMapper tenantMapper,
                            PointsTransactionMapper pointsTransactionMapper, ApiCallLogMapper apiCallLogMapper,
                            BillingConfigMapper billingConfigMapper, ModelCatalogMapper modelCatalogMapper,
                            NodeModelConfigMapper nodeModelConfigMapper, ObjectMapper om,
                            AssetService assetService,
                            PromptTemplateService promptTemplateService,
                            com.yingju.service.workflow.ScriptGenOrchestrator scriptGenOrchestrator,
                            com.yingju.service.workflow.ScriptWorkflowService scriptWorkflowService) {
        this.projectService = projectService;
        this.gateway = gateway;
        this.episodeMapper = episodeMapper;
        this.sceneMapper = sceneMapper;
        this.shotMapper = shotMapper;
        this.scriptMapper = scriptMapper;
        this.scriptTaskMapper = scriptTaskMapper;
        this.userMapper = userMapper;
        this.tenantMapper = tenantMapper;
        this.pointsTransactionMapper = pointsTransactionMapper;
        this.apiCallLogMapper = apiCallLogMapper;
        this.billingConfigMapper = billingConfigMapper;
        this.modelCatalogMapper = modelCatalogMapper;
        this.nodeModelConfigMapper = nodeModelConfigMapper;
        this.om = om;
        this.assetService = assetService;
        this.promptTemplateService = promptTemplateService;   // [v174-需求9]
        this.scriptGenOrchestrator = scriptGenOrchestrator;   // [v184] 五阶段
        this.scriptWorkflowService = scriptWorkflowService;   // [v187] 角色描述落库
    }

    /** [v187] 角色描述并行执行的并发度。
     *  取 4 的三条约束与 v184 的「按集并发」完全一致：① HikariCP 默认 10 连接；
     *  ② 上游 429 限流（本项目真实踩过 P0 429）；③ 单实例部署。 */
    private static final int CAST_CONCURRENCY = 4;

    /* ---------------- 剧本 JSON 结构 ---------------- */

    /** 幕（parseScriptJson / 本地模板共用） */
    public record Sc(Integer sceneNo, String title, String dn, String io,
                     List<String> chars, List<String> props, String content) {
    }

    /** 集 */
    public record Ep(Integer episodeNo, String title, String logline,
                     String coreConflict, String positioning, List<Sc> scenes) {
    }

    /** [v173-需求5] scripts 快照用的轻量集视图（只要集号/标题/简介/幕数，不需要幕正文） */
    private record SnapshotEp(Integer episodeNo, String title, String logline, int sceneCount) {
    }

    /* ---------------- 主流程 ---------------- */

    public Dtos.ScriptGenResp generate(LoginUser user, Dtos.ScriptGenReq req) {
        if (req.projectId() == null || req.projectId().isBlank()) {
            throw ApiException.badRequest("缺少 projectId");
        }
        /* ===== [v184] 五阶段工作流分流 =====
           🔴 分流判据只有一个：script_workflow_stages 里有没有**启用中**的阶段。
              - 有 → 走五阶段（异步：提交即返回 taskId，后台 daemon 线程跑，前端轮询任务中心）；
              - 无 → 全部停用/表为空 → 走下面原有的「单次调用生成剧本」，
                     行为与改造前 100% 一致。这就是本次大改动的回退入口。
           为什么五阶段必须异步：五阶段串行是 23+ 次 LLM 调用（Step3/Step4 按集循环），
           实测模型约 137 tokens/秒 → 10 集就要 ≈6 分钟，同步等 HTTP 必然被截断
           （v182 已踩过：205s 响应截断 → 任务永久 running）。 */
        Project project = projectService.requireOwned(req.projectId(), user);
        if (scriptGenOrchestrator.enabled() && !Boolean.TRUE.equals(req.continuation())) {
            int total = clampTotal(req.totalEpisodes() == null ? project.getTotalEpisodes() : req.totalEpisodes());
            /* 任务中心联动：复用前端已创建的 script_tasks 行（有则接管，无则新建） */
            String taskId = req.taskId() == null ? "" : req.taskId().trim();
            String resumeId = null;
            if (!taskId.isEmpty()) {
                ScriptTask st = scriptTaskMapper.selectById(taskId);
                if (st != null && user.id().equals(st.getUserId())) {
                    resumeId = taskId;
                }
            }
            boolean autoAsset = !Boolean.FALSE.equals(req.autoAsset());
            return scriptGenOrchestrator.submitAsync(user, req, project, total, resumeId,
                    req.model() == null ? "" : req.model().trim(),
                    req.assetModel() == null ? null : req.assetModel().trim(), autoAsset);
        }
        // 任务中心联动：入口先确认任务存在并归我所有；后续 done/failed 时回写状态
        String taskId = req.taskId() == null ? "" : req.taskId().trim();
        String taskOwnedUserId = null;
        int taskTotal = 0;
        if (!taskId.isEmpty()) {
            ScriptTask st = scriptTaskMapper.selectById(taskId);
            if (st != null && user.id().equals(st.getUserId())) {
                taskOwnedUserId = st.getUserId();
                taskTotal = st.getTotal() == null ? 0 : st.getTotal();
                patchTask(st, "running", "LLM 生成中", 0, taskTotal, null);
            }
        }
        try {
            return generateInternal(user, req, project, taskId, taskTotal);
        } catch (ApiException e) {
            // 失败时回写任务状态（让前端 15s 轮询能立刻看到）
            if (taskId != null && !taskId.isEmpty() && user.id().equals(taskOwnedUserId)) {
                ScriptTask t = scriptTaskMapper.selectById(taskId);
                if (t != null) {
                    patchTask(t, "failed", "生成失败", taskTotal, null, cut(e.getMessage(), 200));
                }
            }
            throw e;
        } catch (Exception e) {
            if (taskId != null && !taskId.isEmpty() && user.id().equals(taskOwnedUserId)) {
                ScriptTask t = scriptTaskMapper.selectById(taskId);
                if (t != null) {
                    patchTask(t, "failed", "生成失败", taskTotal, null, cut("服务异常: " + e.getClass().getSimpleName(), 200));
                }
            }
            throw e;
        }
    }

    /** 实际生成流程：成功时 PATCH done，失败时由外层 catch 统一 PATCH failed */
    private Dtos.ScriptGenResp generateInternal(LoginUser user, Dtos.ScriptGenReq req,
                                                Project project, String taskId, int taskTotal) {
        String projectId = req.projectId();
        // 总集数：请求参数优先，其次项目配置，clamp 1..99
        int total = clampTotal(req.totalEpisodes() == null ? project.getTotalEpisodes() : req.totalEpisodes());
        boolean continuation = Boolean.TRUE.equals(req.continuation());

        // 模型解析：请求 model 优先；未指定时读每用户每节点配置（剧本节点）
        String modelCode = req.model() == null ? "" : req.model().trim();
        String keyOverride = null;
        NodeModelConfig nodeCfg = nodeModelConfigMapper.selectOne(new LambdaQueryWrapper<NodeModelConfig>()
                .eq(NodeModelConfig::getUserId, user.id())
                .eq(NodeModelConfig::getNodeId, "script")
                .last("limit 1"));
        if (modelCode.isEmpty() && nodeCfg != null && nodeCfg.getModelId() != null && !nodeCfg.getModelId().isBlank()) {
            modelCode = nodeCfg.getModelId().trim();
        }
        if (nodeCfg != null && nodeCfg.getApiKey() != null && !nodeCfg.getApiKey().isBlank()) {
            // [修正] 种子/演示 key 为掩码占位（含 '*'），不可当真 key 出网（否则覆盖演示渠道空 key 导致强行走 HTTP）
            String rawKey = nodeCfg.getApiKey();
            if (!rawKey.contains("*")) {
                keyOverride = rawKey;
            }
        }
        ModelCatalog modelRow = null;
        if (!modelCode.isEmpty()) {
            modelRow = modelCatalogMapper.selectOne(new LambdaQueryWrapper<ModelCatalog>()
                    .eq(ModelCatalog::getModelCode, modelCode)
                    .eq(ModelCatalog::getStatus, "enabled")
                    .last("limit 1"));
            if (modelRow == null) {
                throw ApiException.badRequest("所选模型不可用，请选择其他模型");
            }
            if (!"chat".equals(modelRow.getModelType())) {
                throw ApiException.badRequest("请选择文本对话类型模型生成剧本");
            }
        } else {
            /* [v162] 点10 关键修复：原实现只有上面的 if 分支、**没有 else** —— 当用户没显式选模型
               （前端 GenerateScriptDialog 选「default」时不传 model）且没配 script 节点模型时，
               modelRow 一直是 null，导致下方 `if (modelCode != null && modelRow != null)` 整段
               LLM 调用被跳过，直接走 localEpisodes(themeName, total) 纯主题模板 ——
               模板只吃主题名、**完全不读 logline/background**，用户看到的就是「填了项目背景却没生效」。
               这里补齐与 expandCharacterDescription 同款的回落链：默认启用的 chat → 首个 enabled chat。
               （两者在同一文件内本应一致，此前属于遗漏。） */
            modelRow = modelCatalogMapper.selectOne(new LambdaQueryWrapper<ModelCatalog>()
                    .eq(ModelCatalog::getModelType, "chat")
                    .eq(ModelCatalog::getStatus, "enabled")
                    .eq(ModelCatalog::getIsDefault, 1)
                    .last("limit 1"));
            if (modelRow == null) {
                modelRow = modelCatalogMapper.selectOne(new LambdaQueryWrapper<ModelCatalog>()
                        .eq(ModelCatalog::getModelType, "chat")
                        .eq(ModelCatalog::getStatus, "enabled")
                        .last("limit 1"));
            }
            if (modelRow == null) {
                throw ApiException.badRequest("无可用文本模型，请先在模型配置中启用 chat 模型");
            }
            modelCode = modelRow.getModelCode() == null ? "" : modelRow.getModelCode();
        }

        /* ---------- 计费：估算预扣（乐观锁） ---------- */
        BillingConfig rule = billingConfigMapper.selectById("script");
        BigDecimal mul = rule == null || rule.getTokenMultiplier() == null ? new BigDecimal("1.2") : rule.getTokenMultiplier();
        BigDecimal t2c = rule == null || rule.getTokenToCredit() == null ? new BigDecimal("0.001") : rule.getTokenToCredit();
        int estTokens = 80000;
        int estCost = roundCost(estTokens, mul, t2c);
        User fresh = userMapper.selectById(user.id());
        if (fresh == null || fresh.getCredits() == null || fresh.getCredits() < estCost) {
            throw ApiException.badRequest("积分不足（需 " + estCost + "），请先充值");
        }
        /* [v187][bugfix-扣费乐观锁] 🔴 原子扣费（`credits = credits - estCost` + `ge`）：
           原「读旧值 + eq(credits,旧值)」并发下第二个请求 0 行 → 抛 409「积分扣费冲突，请重试」，
           用户看到的是莫名其妙的冲突（不是余额问题），只能手点重试。
           现在 **0 行 = 余额不足**，据实报「积分不足」。扣费后的真值必须回读（写流水 balance_after 用）。 */
        int updated = userMapper.update(null, new LambdaUpdateWrapper<User>()
                .setSql("credits = credits - " + estCost)
                .eq(User::getId, user.id())
                .ge(User::getCredits, estCost));
        if (updated == 0) {
            throw ApiException.badRequest("积分不足（需 " + estCost + "），请先充值");
        }
        User paid = userMapper.selectById(user.id());
        int newBalance = paid == null || paid.getCredits() == null ? 0 : paid.getCredits();

        /* ---------- 续写/重写 ---------- */
        int startEpisodeNo = 1;
        String continuationCtx = "";
        if (continuation) {
            List<Episode> existEps = episodeMapper.selectList(new LambdaQueryWrapper<Episode>()
                    .eq(Episode::getProjectId, projectId)
                    .orderByDesc(Episode::getEpisodeNo)
                    .last("limit 3"));
            if (existEps.isEmpty()) {
                throw ApiException.badRequest("当前项目还没有剧本，无法续写，请先全新生成");
            }
            startEpisodeNo = existEps.get(0).getEpisodeNo() + 1;
            List<String> epIds = new ArrayList<>();
            for (Episode e : existEps) {
                epIds.add(e.getId());
            }
            List<Scene> scenes = sceneMapper.selectList(new LambdaQueryWrapper<Scene>()
                    .in(Scene::getEpisodeId, epIds)
                    .orderByAsc(Scene::getSceneNo));
            // 由旧到新拼接上下文（existEps 当前为降序）
            List<String> ctxParts = new ArrayList<>();
            for (int i = existEps.size() - 1; i >= 0; i--) {
                Episode e = existEps.get(i);
                List<Scene> scs = new ArrayList<>();
                for (Scene s : scenes) {
                    if (e.getId().equals(s.getEpisodeId())) {
                        scs.add(s);
                    }
                }
                Set<String> chars = new LinkedHashSet<>();
                for (Scene s : scs) {
                    chars.addAll(parseChars(s.getCharacters()));
                }
                List<String> charList = new ArrayList<>(chars);
                if (charList.size() > 8) {
                    charList = charList.subList(0, 8);
                }
                String lastContent = scs.isEmpty() ? "" : scs.get(scs.size() - 1).getContent();
                ctxParts.add("第" + e.getEpisodeNo() + "集《" + nz(e.getTitle()) + "》：" + nz(e.getLogline())
                        + "；角色：" + String.join("、", charList) + "；结尾剧情：" + nz(lastContent));
            }
            continuationCtx = String.join("\n", ctxParts);
        } else {
            deleteEpisodesCascade(projectId);
        }

        /* [v173-需求5] 🔴 主题名不再回落项目名称。
           用户要求：「生成剧本和剧集重写的时候你的信息依托只有项目的一句话概括和项目背景，不要加上项目名称」。
           原因：前端 GenerateScriptDialog 从不传 theme/genre（只传 projectId/model/continuation/count/autoAsset），
           于是 themeOr 必然回落到 project.getName() → 「围绕主题「测试项目123」创作」这类噪声直接进 prompt，
           既污染创作方向，又让素材名里出现项目名（实测道具被写成「测试项目123协议」）。
           现在只认显式传入的 theme/genre；都没有时**不带主题名**，创作依据完全来自下方的【项目设定】
           （一句话概括 + 项目背景/世界观）。 */
        String themeName = cut(themeOr(req.theme(), req.genre()), 12);
        /* [v162] 生成剧本的输入补上「一句话概括 + 项目背景」（projects 表 v14 新增列）。
           传入 buildPrompt 作为创作依据；生成器不再用自己的占位文案覆盖用户输入。
           老数据兜底：projects 两列为空时，回落读 scripts.content.logline（迁移前的存放位置）。 */
        String projLogline = nz(project.getLogline()).trim();
        String projBackground = nz(project.getBackground()).trim();
        if (projLogline.isEmpty()) {
            projLogline = legacyScriptLogline(projectId);
        }
        String usedModelName = DEFAULT_MODEL_NAME;
        String providerName = DEFAULT_PROVIDER;
        String usedModelCode = "";
        List<Ep> gen = localEpisodes(themeName, total);
        int tokens = estTokens;
        long durationMs = 0;
        boolean simulated = false;
        String simWarning = "";
        /* [v280] 本轮 AI 产出的剧本标签（空列表 = 模型没给 / 走本地模板，此时不动库里的标签） */
        List<String> aiTags = new ArrayList<>();

        if (modelCode != null && !modelCode.isEmpty() && modelRow != null) {
            usedModelCode = modelCode;
            usedModelName = modelRow.getModelName() == null || modelRow.getModelName().isBlank() ? modelCode : modelRow.getModelName();
            String prompt = buildPrompt(continuation, continuationCtx, total, startEpisodeNo, themeName,
                    projLogline, projBackground);
            ModelGatewayService.ChatResult res = gateway.invokeChat(modelRow, prompt, user.id(), "剧本", keyOverride);
            if (res.provider() != null && res.provider().getName() != null && !res.provider().getName().isBlank()) {
                providerName = res.provider().getName();
            }
            durationMs = res.latencyMs();
            if (!res.ok()) {
                String reason = refund(user.id(), projectId, estCost, newBalance,
                        modelCode.isEmpty() ? DEFAULT_MODEL_NAME : modelCode,
                        "剧本生成失败：" + nz(res.reason()));
                throw new ApiException(502, reason, res.code(), res.retryAfter());
            }
            if (res.simulated()) {
                // 演示渠道（无 key）：明确提示并走本地生成器，不冒充真实生成
                simulated = true;
                simWarning = "当前模型「" + usedModelName + "」为演示渠道（未配置 API Key），已生成本地示例剧本。"
                        + "如需真实剧本，请在模型目录配置可用渠道或选择其他模型";
            } else {
                String content = res.content() == null ? "" : res.content();
                /* [v280] 先取标签再解析集：两者用同一份内容，标签解析失败不影响剧本落库
                   （标签是锦上添花，绝不能因为它把整次生成判失败 → 那是白烧一次 token） */
                aiTags = parseTags(content);
                List<Ep> parsed = parseScriptJson(content, total);
                if (parsed.isEmpty()) {
                    String reason = refund(user.id(), projectId, estCost, newBalance,
                            usedModelName, "剧本生成失败：模型返回内容无法解析为剧本结构，请重试或更换模型");
                    throw new ApiException(502, reason);
                }
                gen = parsed;
                Integer tt = res.totalTokens();
                tokens = (tt == null || tt <= 0)
                        ? (int) Math.ceil((prompt.length() + content.length()) / 1.6)
                        : tt;
            }
        }
        /* 防御性校验：缺失补足 / 超出截断，保证 actual === total；续写统一偏移 */
        List<Ep> finalEps = new ArrayList<>();
        for (int i = 0; i < total; i++) {
            Ep e = i < gen.size() ? gen.get(i) : null;
            int no = (continuation ? startEpisodeNo : 1) + i;
            if (e == null) {
                finalEps.add(new Ep(no, "第" + no + "集", "", "", "", List.of()));
            } else {
                finalEps.add(continuation ? reindex(e, no) : e);
            }
        }

        /* ---------- 落库 episodes + scenes ---------- */
        Date now = new Date();
        for (Ep ep : finalEps) {
            Episode row = new Episode();
            row.setId(Secure.uuid());
            row.setProjectId(projectId);
            row.setEpisodeNo(ep.episodeNo());
            row.setTitle(nz(ep.title()));
            row.setLogline(nz(ep.logline()));
            row.setCoreConflict(nz(ep.coreConflict()));
            row.setPositioning(nz(ep.positioning()));
            row.setCreatedAt(now);
            row.setUpdatedAt(now);
            episodeMapper.insert(row);
            List<Sc> scenes = ep.scenes() == null ? List.of() : ep.scenes();
            for (Sc sc : scenes) {
                Scene srow = new Scene();
                srow.setId(Secure.uuid());
                srow.setEpisodeId(row.getId());
                srow.setSceneNo(sc.sceneNo() == null ? 0 : sc.sceneNo());
                srow.setTitle(nz(sc.title()));
                // [v133g] 归一化枚举口径：LLM 按提示词返回「日/夜/内/外」，统一收敛为 day/night + indoor/outdoor
                srow.setDayNight(nz(Mappers.normDayNight(sc.dn()), "day"));
                srow.setIndoorOutdoor(nz(Mappers.normIndoorOutdoor(sc.io()), "outdoor"));
                srow.setSummary("");
                srow.setCharacters(stringifyList(sc.chars()));
                srow.setProps(stringifyList(sc.props()));
                srow.setContent(nz(sc.content()));
                srow.setEndState("");
                srow.setShootNotes("");
                srow.setCreatedAt(now);
                srow.setUpdatedAt(now);
                sceneMapper.insert(srow);
            }
        }

        /* ---------- 真实费用结算（多退少补） ----------
           [v187][bugfix-同族加固] 🔴 结算退/补必须**原子运算**，不能「读旧值 → 加减 → 整值写回」：
           并发下会把期间发生的其它扣费/退款一起抹掉（余额被重置成快照）。
           口径与 `ScriptGenBilling.refundDelta` 完全一致：
             · delta > 0（退）→ `credits = credits + delta`；
             · delta < 0（补扣）→ `credits = credits - need` + `ge(credits, need)`，
               不足则扣到 0（**不赊账** —— 算力已真实消耗，不可能回滚产物）。 */
        int realCost = simulated ? 0 : roundCost(tokens, mul, t2c);
        int balance = newBalance;
        if (realCost != estCost) {
            int delta = estCost - realCost;
            if (delta > 0) {
                userMapper.update(null, new LambdaUpdateWrapper<User>()
                        .setSql("credits = credits + " + delta)
                        .eq(User::getId, user.id()));
            } else {
                int need = -delta;
                int paidSettle = userMapper.update(null, new LambdaUpdateWrapper<User>()
                        .setSql("credits = credits - " + need)
                        .eq(User::getId, user.id())
                        .ge(User::getCredits, need));
                if (paidSettle == 0) {
                    userMapper.update(null, new LambdaUpdateWrapper<User>()
                            .setSql("credits = 0")
                            .eq(User::getId, user.id()));
                    log.warn("[v187] 剧本结算补扣余额不足，已扣至 0（不赊账）user={} need={}",
                            user.id(), need);
                }
            }
            User afterSettle = userMapper.selectById(user.id());
            if (afterSettle != null && afterSettle.getCredits() != null) {
                balance = afterSettle.getCredits();
            }
        }

        /* ---------- scripts 快照 + 积分流水 + 调用日志 ---------- */
        upsertScript(projectId, themeName, total, finalEps, now);
        /* [v280] 剧本标签落库：
           · 全新生成 → **覆盖**（换了整部剧，旧标签会误导后续 AI 判方向）；
           · 续写 → **合并**（仍是同一部剧，旧标签继续有效，AI 新给的可能只是本段情绪词）。
           标签为空时一律不动库：本地模板生成/模型没给标签都不该把用户手填的标签清掉。 */
        if (!aiTags.isEmpty()) {
            List<String> finalTags = continuation
                    ? com.yingju.util.ScriptTags.merge(aiTags,
                            com.yingju.util.ScriptTags.fromJson(om, project.getTags()))
                    : aiTags;
            try {
                projectService.replaceTags(projectId, finalTags);
            } catch (Exception e) {
                /* 标签写失败不影响剧本主流程（剧本已经落库、钱已经结算） */
                log.warn("[v280] 剧本标签落库失败 project={} err={}", projectId, e.toString());
            }
        }
        PointsTransaction tx = new PointsTransaction();
        tx.setId(Secure.uuid());
        tx.setUserId(user.id());
        tx.setType("consume");
        tx.setCredits(BigDecimal.valueOf(realCost));
        tx.setBalanceAfter(BigDecimal.valueOf(balance));
        tx.setProjectId(projectId);
        tx.setNodeName("剧本");
        tx.setModelName(usedModelName + " " + total + "集" + (simulated ? "（演示）" : ""));
        tx.setTokens(tokens);
        tx.setStatus("success");
        tx.setCreatedAt(now);
        pointsTransactionMapper.insert(tx);

        ApiCallLog l = new ApiCallLog();
        l.setId(Secure.uuid());
        l.setUserId(user.id());
        l.setNodeId("script");
        l.setNodeName("剧本");
        l.setProviderName(providerName);
        l.setModelName(usedModelName);
        l.setStatus("success");
        l.setDuration((int) (durationMs == 0 ? 1800 : durationMs));
        l.setTokens(tokens);
        l.setCredits(BigDecimal.valueOf(realCost));
        l.setRetryCount(0);
        l.setError(null);
        l.setCreatedAt(now);
        apiCallLogMapper.insert(l);

        if (user.tenantId() != null) {
            Tenant t = tenantMapper.selectById(user.tenantId());
            if (t != null && t.getUsedQuota() != null) {
                tenantMapper.update(null, new LambdaUpdateWrapper<Tenant>()
                        .set(Tenant::getUsedQuota, t.getUsedQuota() + realCost)
                        .eq(Tenant::getId, t.getId()));
            }
        }

        // 回传前端的分集列表（供工作台渲染）
        List<Dtos.EpisodeDto> episodeDtos = projectService.listEpisodes(projectId, user).episodes();

        // [v51/v52-自动资产生成] 剧本成功落库后自动触发资产批次（异步任务，失败不阻断主流程）。
        // 触发条件：真实模型（!simulated）且 autoAsset 未显式关闭（autoAsset=true 强制开 / null 默认开）。
        // [v52] assetModel 非空时作为自动资产生成的图像模型 code（空=系统默认 image 模型）。
        boolean autoAssetStarted = false;
        String autoAssetMsg = "";
        boolean wantAuto = !Boolean.FALSE.equals(req.autoAsset()); // null 或 true 都想自动；false 显式关闭
        if (!simulated && modelRow != null && wantAuto) {
            try {
                String assetModel = req.assetModel() == null ? null : req.assetModel().trim();
                String assetModelCode = (assetModel == null || assetModel.isEmpty()) ? null : assetModel;
                Dtos.BatchGenReq assetReq = new Dtos.BatchGenReq(projectId, null, assetModelCode, null);
                Dtos.BatchGenResp assetResp = assetService.scheduleBatch(user, assetReq);
                if (assetResp != null && Boolean.TRUE.equals(assetResp.success())) {
                    autoAssetStarted = true;
                    autoAssetMsg = "已自动开始生成角色/场景/道具资产（任务 " + assetResp.taskId() + "）";
                } else {
                    autoAssetMsg = "自动资产生成未启动：" + (assetResp == null ? "无响应" : nz(assetResp.warning()));
                }
            } catch (Exception ae) {
                log.warn("[auto-asset] 剧本生成后自动资产生成失败 project={}: {}", projectId, ae.getMessage());
                autoAssetMsg = "自动资产生成暂不可用（可在资产库手动触发）：" + ae.getMessage();
            }
        } else if (simulated) {
            autoAssetMsg = (simWarning.isEmpty() ? "" : simWarning + "；") + "演示模式未自动生成资产，可在资产库手动触发";
        } else if (!wantAuto) {
            autoAssetMsg = "已按设置跳过自动资产生成（可在资产库手动触发）";
        }

        // 成功时回写任务状态
        if (taskId != null && !taskId.isEmpty()) {
            ScriptTask t = scriptTaskMapper.selectById(taskId);
            if (t != null && user.id().equals(t.getUserId())) {
                int doneCount = finalEps.size();
                int totalEp = Math.max(t.getTotal() == null ? 0 : t.getTotal(), total);
                patchTask(t, "done", "完成", doneCount, totalEp, null);
            }
        }
        return new Dtos.ScriptGenResp(true, realCost, tokens, balance, total,
                finalEps.size(), simulated, autoAssetStarted, autoAssetMsg, episodeDtos,
                /* [v184] 同步路径恒为「已跑完」，故 running=false / taskId=null */
                false, null);
    }

    /* ---------------- [v69] 角色描述 AI 生成（通读剧本） ---------------- */

    /**
     * [v69] 通读剧本（episodes+scenes 全文）为指定角色生成一段合适的角色描述（AI 提示词/人物小传）。
     *  - 模型：请求 model 优先，其次每用户 script 节点配置，最后默认启用的 chat 模型；
     *  - 计费：billing node='storyboard'（1.2x 倍率，与提示词扩写一致），乐观锁预扣，失败自动退款；
     *  - 结果不落库：由前端确认后随 updateProject 一并提交到 script.content.characterDescriptions。
     */
    public Dtos.CharacterDescExpandResp expandCharacterDescription(LoginUser user, String projectId,
                                                                  Dtos.CharacterDescExpandReq req) {
        if (projectId == null || projectId.isBlank()) {
            throw ApiException.badRequest("缺少 projectId");
        }
        if (req == null || req.character() == null || req.character().isBlank()) {
            throw ApiException.badRequest("缺少角色名 character");
        }
        String character = req.character().trim();
        Project project = projectService.requireOwned(projectId, user);

        /* 模型解析：请求 model 优先 → script 节点配置 → 默认启用 chat */
        String modelCode = req.model() == null ? "" : req.model().trim();
        String keyOverride = null;
        NodeModelConfig nodeCfg = nodeModelConfigMapper.selectOne(new LambdaQueryWrapper<NodeModelConfig>()
                .eq(NodeModelConfig::getUserId, user.id())
                .eq(NodeModelConfig::getNodeId, "script")
                .last("limit 1"));
        if (modelCode.isEmpty() && nodeCfg != null && nodeCfg.getModelId() != null && !nodeCfg.getModelId().isBlank()) {
            modelCode = nodeCfg.getModelId().trim();
        }
        if (nodeCfg != null && nodeCfg.getApiKey() != null && !nodeCfg.getApiKey().isBlank()
                && !nodeCfg.getApiKey().contains("*")) {
            keyOverride = nodeCfg.getApiKey();
        }
        ModelCatalog modelRow = null;
        if (!modelCode.isEmpty()) {
            modelRow = modelCatalogMapper.selectOne(new LambdaQueryWrapper<ModelCatalog>()
                    .eq(ModelCatalog::getModelCode, modelCode)
                    .eq(ModelCatalog::getStatus, "enabled")
                    .last("limit 1"));
            if (modelRow == null) {
                throw ApiException.badRequest("所选模型不可用，请选择其他模型");
            }
            if (!"chat".equals(modelRow.getModelType())) {
                throw ApiException.badRequest("请选择文本对话类型模型生成角色描述");
            }
        } else {
            modelRow = modelCatalogMapper.selectOne(new LambdaQueryWrapper<ModelCatalog>()
                    .eq(ModelCatalog::getModelType, "chat")
                    .eq(ModelCatalog::getStatus, "enabled")
                    .eq(ModelCatalog::getIsDefault, 1)
                    .last("limit 1"));
            if (modelRow == null) {
                modelRow = modelCatalogMapper.selectOne(new LambdaQueryWrapper<ModelCatalog>()
                        .eq(ModelCatalog::getModelType, "chat")
                        .eq(ModelCatalog::getStatus, "enabled")
                        .last("limit 1"));
            }
        }
        if (modelRow == null) {
            throw ApiException.badRequest("无可用文本模型，请先在模型配置中启用 chat 模型");
        }

        /* 计费：storyboard 节点（token 倍率 1.2x），估算预扣。
           🔴 [v187] 必须用**单条原子 SQL** 把余额运算下沉到数据库：
             原写法是「先读余额 V → set(V-cost) where credits=V」的乐观锁，**串行下正确、
             并发下必错** —— v187 的「一键角色描绘」把本方法放进 4 路并行线程池后，
             同一轮的多个协程会读到**同一个**旧值 V，只有一个 update 命中，
             其余返回 0 行 → 直接抛 409「积分扣费冲突」，用户看到的是「4 个里 3 个失败」。
             改成 `set credits = credits - {cost} where credits >= {cost}`，由 InnoDB 行锁排队，
             谁都不会因为「读到旧值」而丢单（与本项目出图链路的扣费写法一致）。 */
        BillingConfig rule = billingConfigMapper.selectById("storyboard");
        BigDecimal mul = rule == null || rule.getTokenMultiplier() == null ? new BigDecimal("1.2") : rule.getTokenMultiplier();
        BigDecimal t2c = rule == null || rule.getTokenToCredit() == null ? new BigDecimal("0.001") : rule.getTokenToCredit();
        int estTokens = 2000;
        int cost = roundCost(estTokens, mul, t2c);
        User fresh = userMapper.selectById(user.id());
        if (fresh == null || fresh.getCredits() == null || fresh.getCredits() < cost) {
            throw ApiException.badRequest("积分不足（需 " + cost + "），请先充值");
        }
        int deducted = userMapper.update(null, new LambdaUpdateWrapper<User>()
                .setSql("credits = credits - " + cost)
                .eq(User::getId, user.id())
                .ge(User::getCredits, cost));
        if (deducted == 0) {
            /* 0 行 = 余额不足（不再代表并发冲突） */
            throw ApiException.badRequest("积分不足（需 " + cost + "），请先充值");
        }
        User afterPay = userMapper.selectById(user.id());
        int newBalance = afterPay == null || afterPay.getCredits() == null ? 0 : afterPay.getCredits();

        /* 组装"通读剧本"prompt：全部集标题/logline + 幕内容，聚焦目标角色 */
        String scriptText = buildFullScriptText(projectId, character);
        String usedModelName = modelRow.getModelName() == null || modelRow.getModelName().isBlank()
                ? modelRow.getModelCode() : modelRow.getModelName();
        /* [v174-需求9] 内置文案 + 后台模板覆盖（node=script_character，占位符 {character}/{script}） */
        String defaultPrompt = "你是专业短剧编剧。请通读下面的剧本全文，为角色「" + character
                + "」撰写一段合适的角色描述（人物小传）。\n要求：\n"
                + "- 结合该角色在剧情中的实际表现（出场场景、台词、行为、冲突），提炼其性格、背景、动机、关系与命运走向；\n"
                + "- 同时给出适合 AI 图像模型的立绘提示词（外形特征、年龄、发型、服装、气质、风格基调）；\n"
                + "- 150 字以内，中文，条理清晰，先人物小传后图像提示词；\n"
                + "- 只输出角色描述本身，禁止解释、禁止 markdown 代码块、禁止引号包裹。\n\n剧本全文：\n" + scriptText;
        String prompt = promptTemplateService.applyOrDefault(PromptTemplateService.NODE_SCRIPT_CHARACTER,
                defaultPrompt,
                Map.of("character", character == null ? "" : character,
                        "script", scriptText == null ? "" : scriptText));

        String providerName = DEFAULT_PROVIDER;
        ModelGatewayService.ChatResult res = gateway.invokeChat(modelRow, prompt, user.id(), "角色描述", keyOverride);
        if (res.provider() != null && res.provider().getName() != null && !res.provider().getName().isBlank()) {
            providerName = res.provider().getName();
        }
        int tokens = res.totalTokens() == null || res.totalTokens() <= 0 ? estTokens : res.totalTokens();

        if (!res.ok()) {
            /* 失败：恢复预扣积分 + failed 日志。
               🔴 [v187] 退款同样必须原子自增，不能写 `set(credits, fresh.getCredits())`：
               并行跑 N 个角色时，那个「旧快照」会把别人已经扣掉的部分**一起还原回去**
               （实测口径：余额被还原成并发前的值 → 净效果是其余角色的钱白扣/或凭空多钱）。
               也不用记账流水：本路径 throw 之前没有任何 consume 流水，退款只需回补余额（净 0）。 */
            refundCastCredits(user.id(), cost);
            String reason = "角色描述生成失败：" + cut(res.reason() == null ? "LLM 调用失败" : res.reason(), 200);
            insertApiLog(user.id(), "storyboard", "角色描述", providerName, modelRow.getModelCode(),
                    "failed", res.latencyMs(), 0, BigDecimal.ZERO, 0, reason);
            throw new ApiException(502, reason, res.code(), res.retryAfter());
        }
        if (res.simulated()) {
            /* 演示渠道：不真实调用，退还积分 */
            refundCastCredits(user.id(), cost);
            User simBal = userMapper.selectById(user.id());
            insertApiLog(user.id(), "storyboard", "角色描述", providerName, modelRow.getModelCode(),
                    "success", res.latencyMs(), 0, BigDecimal.ZERO, 0, "simulated");
            return new Dtos.CharacterDescExpandResp(true, character,
                    "「" + character + "」：短剧主要角色，竖屏短剧风格立绘，全身像，高清细节。",
                    0, 0, simBal == null || simBal.getCredits() == null ? 0 : simBal.getCredits(),
                    providerName, true,
                    "当前模型为演示渠道，未真实通读剧本，已返回占位描述");
        }

        String description = res.content() == null ? "" : res.content().trim();
        description = description.replaceAll("^[\\s\\n]*```[a-zA-Z]*\\n?", "").replaceAll("\\n?```[\\s\\n]*$", "");
        description = description.replaceAll("^[\"“'']+|[\"”'']+$", "");
        if (description.isEmpty()) {
            description = "「" + character + "」：短剧主要角色，竖屏短剧风格立绘，全身像，高清细节。";
        }

        /* 落流水 + 调用日志 + 租户配额 */
        PointsTransaction tx = new PointsTransaction();
        tx.setId(Secure.uuid());
        tx.setUserId(user.id());
        tx.setType("consume");
        tx.setCredits(BigDecimal.valueOf(cost));
        tx.setBalanceAfter(BigDecimal.valueOf(newBalance));
        tx.setProjectId(projectId);
        tx.setNodeName("角色描述");
        tx.setModelName(usedModelName + " " + character);
        tx.setTokens(tokens);
        tx.setStatus("success");
        tx.setCreatedAt(new Date());
        pointsTransactionMapper.insert(tx);

        insertApiLog(user.id(), "storyboard", "角色描述", providerName, modelRow.getModelCode(),
                "success", res.latencyMs(), tokens, BigDecimal.valueOf(cost), 0, null);

        if (user.tenantId() != null) {
            Tenant t = tenantMapper.selectById(user.tenantId());
            if (t != null && t.getUsedQuota() != null) {
                tenantMapper.update(null, new LambdaUpdateWrapper<Tenant>()
                        .set(Tenant::getUsedQuota, t.getUsedQuota() + cost)
                        .eq(Tenant::getId, t.getId()));
            }
        }
        /* [v187][bugfix-问题4] 🔴 生成成功**立即落库**（scripts.content.characterDescriptions）。
           为什么必须在这里落：原先只有「一键生成」在**整批跑完后**才由前端调一次 PUT 提交，
           中途刷新/关页/断网（实测 30 个角色要跑 8.5 分钟，用户很容易在这期间动页面）
           → 已扣费的全部描述一起消失（真机：60 积分打水漂、scripts.content 里一个字都没有）。
           落到服务端后「刷新页面」不可能再丢；单个生成与一键批量走同一入口，口径唯一。 */
        persistCharacterDescription(projectId, character, description);

        return new Dtos.CharacterDescExpandResp(true, character, description, cost, tokens,
                newBalance, providerName, false, null);
    }

    /** [v187] 把单个角色描述并入 scripts.content.characterDescriptions（按键合并，不碰其它键）。 */
    private void persistCharacterDescription(String projectId, String character, String description) {
        try {
            scriptWorkflowService.writeCharacterDescriptions(projectId, Map.of(character, description), new Date());
        } catch (Exception e) {
            /* 落库失败不回滚计费、也不抛给用户：描述已经生成好了，前端还能拿到草稿手工保存。
               但必须留痕，否则「生成了却没落库」会再次变成一个查不出来的谜。 */
            log.warn("[v187] 角色描述落库失败 project={} character={} err={}", projectId, character, e.toString());
        }
    }

    /** [v187] 原子退回角色描述预扣的积分（并行下**不能**写「恢复成旧快照值」，见调用处注释）。 */
    private void refundCastCredits(String userId, int cost) {
        userMapper.update(null, new LambdaUpdateWrapper<User>()
                .setSql("credits = credits + " + cost)
                .eq(User::getId, userId));
    }

    /** [v187] 汇总项目里出现过的全部角色（口径与前端 `ScriptEditPage.allCharacters` 一致：
     *  按集/幕顺序去重，保留首次出现顺序 —— 顺序稳定，任务列表里的子任务才不会乱跳）。 */
    private List<String> listProjectCharacters(String projectId) {
        List<Episode> eps = episodeMapper.selectList(new LambdaQueryWrapper<Episode>()
                .eq(Episode::getProjectId, projectId)
                .orderByAsc(Episode::getEpisodeNo));
        LinkedHashSet<String> names = new LinkedHashSet<>();
        if (eps.isEmpty()) {
            return new ArrayList<>(names);
        }
        List<String> epIds = new ArrayList<>();
        for (Episode e : eps) {
            epIds.add(e.getId());
        }
        List<Scene> scenes = sceneMapper.selectList(new LambdaQueryWrapper<Scene>()
                .in(Scene::getEpisodeId, epIds)
                .orderByAsc(Scene::getSceneNo));
        for (Scene s : scenes) {
            for (String c : parseChars(s.getCharacters())) {
                if (c != null && !c.isBlank()) {
                    names.add(c.trim());
                }
            }
        }
        return new ArrayList<>(names);
    }

    /**
     * [v187] 父任务进度「只前进不后退」更新。
     *
     * <p>为什么不用 {@link #patchTask}：那是「改内存对象 → updateById 整行覆盖」，
     * 而本方法的父任务对象被 N 个线程共享 —— 并发写会把大 done 覆盖成小 done（进度回跳）。
     * 这里用 `set done = {d} where done < {d}` 的条件更新：数据库行锁串行化，
     * 且**只有更大的值才允许落库**，天然单调。
     *
     * <p>`.ne(status,'suspended')`：用户已取消的任务不许再被工作线程推进
     * （与 {@link #patchTask} 的冻结口径一致）。
     */
    private void bumpParentProgress(String parentId, int done, int total) {
        scriptTaskMapper.update(null, new LambdaUpdateWrapper<ScriptTask>()
                .set(ScriptTask::getDone, done)
                .set(ScriptTask::getCurrentStep, "已描绘 " + done + "/" + total + " 个角色")
                .set(ScriptTask::getUpdatedAt, new Date())
                .eq(ScriptTask::getId, parentId)
                .lt(ScriptTask::getDone, done)
                .ne(ScriptTask::getStatus, "suspended"));
    }

    /**
     * [v187] 一键生成全部角色描述 —— **异步任务 + 并行 + 逐条落库**。
     *
     * <p>🔴 三个用户明确提出的问题都在这里一起解决：
     * <ol>
     *   <li><b>不进任务列表</b>：原先纯前端 `for` 串行调同步接口，后端一无所知。
     *       现在建 1 个父任务（{@code taskLabel=角色描绘}）+ N 个角色子任务
     *       （{@code parent_id=父任务}），任务中心按 parentId **自动折叠成树**
     *       —— 复用「分镜生成 → 镜头生成」既有的树形机制，前端零改动即可看到。</li>
     *   <li><b>一个个来太慢</b>：30 个角色串行实测 8.5 分钟（每个 9~43s）。
     *       现在按 {@link #CAST_CONCURRENCY} 并行，同一批聚在一起出结果。</li>
     *   <li><b>生成完刷新又没了</b>：每个角色一跑完就由
     *       {@link #persistCharacterDescription} 立即落库（见该方法注释）。</li>
     * </ol>
     *
     * <p>为什么是**异步受理**（立刻返回 taskId）：30 个角色即使 4 路并发也要 1~2 分钟，
     * 同步等必然被 HTTP 超时/浏览器刷新截断 —— 那正是老实现丢数据的根源。
     *
     * <p>取消语义（沿用既有约定）：用户点任务卡的取消 → 任务被置 {@code suspended}，
     * 本方法的 {@link #patchTask} 会冻结（不再被工作线程改状态），未跑完的角色会被跳过；
     * <b>已扣费但未生成成功</b>的角色会各自退款，不会出现「取消了还在扣钱」。
     */
    public Dtos.CharacterExpandAllResp expandAllCharacterDescriptions(LoginUser user, String projectId,
                                                                     Dtos.CharacterExpandAllReq req) {
        if (projectId == null || projectId.isBlank()) {
            throw ApiException.badRequest("缺少 projectId");
        }
        projectService.requireOwned(projectId, user);
        List<String> characters = listProjectCharacters(projectId);
        if (characters.isEmpty()) {
            throw ApiException.badRequest("暂无角色，请先在各幕编辑区的「角色」字段中添加角色");
        }
        String modelCode = req == null || req.model() == null ? "" : req.model().trim();
        if ("default".equals(modelCode)) {
            modelCode = "";
        }

        /* 父任务：total=角色数，done 按「已收口（成功+失败）」累加，前端进度条即 x/N */
        ScriptTask parent = new ScriptTask();
        parent.setId(Secure.uuid());
        parent.setUserId(user.id());
        parent.setProjectId(projectId);
        parent.setParentId(null);
        parent.setPipelineId(null);
        parent.setModelName(modelCode.isBlank() ? "默认模型" : modelCode);
        parent.setTaskLabel("角色描绘");
        parent.setTotal(characters.size());
        parent.setDone(0);
        parent.setCurrentStep("已提交，生成中");
        parent.setStatus("running");
        parent.setError(null);
        parent.setCreatedAt(new Date());
        parent.setUpdatedAt(new Date());
        scriptTaskMapper.insert(parent);

        final String parentId = parent.getId();
        final String fModel = modelCode;
        java.util.concurrent.atomic.AtomicInteger doneC = new java.util.concurrent.atomic.AtomicInteger(0);
        java.util.concurrent.atomic.AtomicInteger okC = new java.util.concurrent.atomic.AtomicInteger(0);
        java.util.concurrent.atomic.AtomicInteger failC = new java.util.concurrent.atomic.AtomicInteger(0);
        final java.util.concurrent.atomic.AtomicReference<String> firstErr =
                new java.util.concurrent.atomic.AtomicReference<>("");

        /* 子任务：一个角色一条，先全部落库（任务中心立刻能看到树），再并行执行 */
        List<ScriptTask> children = new ArrayList<>();
        Date now = new Date();
        for (String c : characters) {
            ScriptTask child = new ScriptTask();
            child.setId(Secure.uuid());
            child.setUserId(user.id());
            child.setProjectId(projectId);
            child.setParentId(parentId);
            child.setPipelineId(null);
            child.setModelName(modelCode.isBlank() ? "默认模型" : modelCode);
            child.setTaskLabel("角色描述 · " + cut(c, 24));
            child.setTotal(1);
            child.setDone(0);
            child.setCurrentStep("排队中");
            child.setStatus("running");
            child.setError(null);
            child.setCreatedAt(now);
            child.setUpdatedAt(now);
            scriptTaskMapper.insert(child);
            children.add(child);
        }

        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(
                Math.max(1, Math.min(CAST_CONCURRENCY, characters.size())), r -> {
                    Thread th = new Thread(r, "cast-desc");
                    th.setDaemon(true);   /* 进程退出不被拖住 */
                    return th;
                });
        for (int i = 0; i < characters.size(); i++) {
            final String character = characters.get(i);
            final ScriptTask childRow = children.get(i);
            pool.submit(() -> {
                String reason = null;
                try {
                    expandCharacterDescription(user, projectId,
                            new Dtos.CharacterDescExpandReq(character, fModel.isBlank() ? null : fModel));
                    okC.incrementAndGet();
                } catch (Exception e) {
                    reason = cut(e.getMessage() == null ? e.toString() : e.getMessage(), 200);
                    failC.incrementAndGet();
                    firstErr.compareAndSet("", character + "：" + reason);
                } finally {
                    patchTask(childRow, reason == null ? "done" : "failed",
                            reason == null ? "已完成" : reason, 1, 1, reason);
                    int d = doneC.incrementAndGet();
                    /* ⚠️ 父任务进度**不能**用 patchTask(parent) —— 那是「改内存对象再 updateById」，
                       N 个线程共享同一个对象、并发写会把进度写成回跳的小值。
                       改用「只前进不后退」的条件更新（行锁保证互斥，见方法注释）。 */
                    bumpParentProgress(parentId, d, characters.size());
                }
            });
        }
        pool.shutdown();

        /* 收尾线程：等全部角色跑完再写父任务终态。
           为什么不 join 在本请求里 —— 那又变成同步等待了（用户要求立刻返回、进度看任务列表）。 */
        Thread closer = new Thread(() -> {
            try {
                pool.awaitTermination(90, java.util.concurrent.TimeUnit.MINUTES);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            /* ⚠️ 「全部失败」才算 failed：部分成功时任务列表要显示 done + 失败原因，
               否则用户以为整单白跑（而实际已经有一部分描述可用）。 */
            int ok = okC.get();
            int fail = failC.get();
            String status = fail == 0 ? "done" : (ok == 0 ? "failed" : "done");
            String step = fail == 0 ? "已完成 " + ok + " 个角色"
                    : "完成 " + ok + " 个，失败 " + fail + " 个";
            String err = fail == 0 ? null : "失败 " + fail + " 个：" + firstErr.get();
            patchTask(parent, status, step, characters.size(), characters.size(), err);
            log.info("[v187] 一键角色描绘收尾 project={} 成功={} 失败={}", projectId, ok, fail);
        }, "cast-desc-closer");
        closer.setDaemon(true);
        closer.start();

        return new Dtos.CharacterExpandAllResp(true, parentId, characters.size(),
                modelCode.isBlank() ? "默认模型" : modelCode, null);
    }

    /* ---------------- [v173-需求5] 剧集重写 ---------------- */

    /**
     * 重写指定集（真实 LLM 重写并落库）。
     *
     * <p>🔴 背景（本次修复的 P0 缺陷）：此前前端「剧集重写」按钮只调用了通用扣费端点
     * {@code /consume}（= 扣一次积分 + 一次空 prompt 的 LLM 调用），**后端完全没有重写逻辑** ——
     * 用户点完只扣钱、提示「已重写完成」，而剧集内容一个字都没变。
     * 本次新增本方法 + {@code POST /script/episodes/rewrite} 端点补齐实现。
     *
     * <p>创作依据口径与「生成剧本」严格一致（用户要求）：
     * **只有项目「一句话概括」+「项目背景」**，**不含项目名称**（项目名不是创作依据，
     * 见 {@link #themeOr} 的注释）。额外只带上相邻集的 logline 作为**衔接约束**（属剧情上下文，
     * 不是项目名），保证重写后与前后集连贯。
     *
     * <p>计费：billing_configs node_id='script'（与生成剧本同节点同倍率），估算预扣 → 失败退款 →
     * 成功按真实 tokens 多退少补；流水 type=consume / 日志 node_id='script'。
     */
    public Dtos.ScriptRewriteResp rewriteEpisode(LoginUser user, Dtos.ScriptRewriteReq req) {
        if (req == null || req.projectId() == null || req.projectId().isBlank()) {
            throw ApiException.badRequest("缺少 projectId");
        }
        String projectId = req.projectId();
        Project project = projectService.requireOwned(projectId, user);

        /* 定位目标集：episodeId 优先；缺省取第 1 集（前端总会传，这里只是防御） */
        List<Episode> allEps = episodeMapper.selectList(new LambdaQueryWrapper<Episode>()
                .eq(Episode::getProjectId, projectId)
                .orderByAsc(Episode::getEpisodeNo));
        if (allEps.isEmpty()) {
            throw ApiException.badRequest("当前项目还没有剧本，无法重写，请先生成剧本");
        }
        Episode target = null;
        if (req.episodeId() != null && !req.episodeId().isBlank()) {
            for (Episode e : allEps) {
                if (req.episodeId().equals(e.getId())) {
                    target = e;
                    break;
                }
            }
            if (target == null) {
                throw ApiException.badRequest("指定剧集不存在或不属于该项目");
            }
        } else {
            target = allEps.get(0);
        }
        int targetNo = target.getEpisodeNo() == null ? 1 : target.getEpisodeNo();

        /* ---------- 模型解析（与 generateInternal / expandCharacterDescription 同口径） ---------- */
        String modelCode = req.model() == null ? "" : req.model().trim();
        String keyOverride = null;
        NodeModelConfig nodeCfg = nodeModelConfigMapper.selectOne(new LambdaQueryWrapper<NodeModelConfig>()
                .eq(NodeModelConfig::getUserId, user.id())
                .eq(NodeModelConfig::getNodeId, "script")
                .last("limit 1"));
        if (modelCode.isEmpty() && nodeCfg != null && nodeCfg.getModelId() != null && !nodeCfg.getModelId().isBlank()) {
            modelCode = nodeCfg.getModelId().trim();
        }
        if (nodeCfg != null && nodeCfg.getApiKey() != null && !nodeCfg.getApiKey().isBlank()
                && !nodeCfg.getApiKey().contains("*")) {
            keyOverride = nodeCfg.getApiKey();
        }
        ModelCatalog modelRow = null;
        if (!modelCode.isEmpty()) {
            modelRow = modelCatalogMapper.selectOne(new LambdaQueryWrapper<ModelCatalog>()
                    .eq(ModelCatalog::getModelCode, modelCode)
                    .eq(ModelCatalog::getStatus, "enabled")
                    .last("limit 1"));
            if (modelRow == null) {
                throw ApiException.badRequest("所选模型不可用，请选择其他模型");
            }
            if (!"chat".equals(modelRow.getModelType())) {
                throw ApiException.badRequest("请选择文本对话类型模型重写剧集");
            }
        } else {
            modelRow = modelCatalogMapper.selectOne(new LambdaQueryWrapper<ModelCatalog>()
                    .eq(ModelCatalog::getModelType, "chat")
                    .eq(ModelCatalog::getStatus, "enabled")
                    .eq(ModelCatalog::getIsDefault, 1)
                    .last("limit 1"));
            if (modelRow == null) {
                modelRow = modelCatalogMapper.selectOne(new LambdaQueryWrapper<ModelCatalog>()
                        .eq(ModelCatalog::getModelType, "chat")
                        .eq(ModelCatalog::getStatus, "enabled")
                        .last("limit 1"));
            }
            if (modelRow == null) {
                throw ApiException.badRequest("无可用文本模型，请先在模型配置中启用 chat 模型");
            }
            modelCode = modelRow.getModelCode() == null ? "" : modelRow.getModelCode();
        }
        String usedModelName = modelRow.getModelName() == null || modelRow.getModelName().isBlank()
                ? modelCode : modelRow.getModelName();

        /* ---------- 计费：估算预扣（乐观锁） ---------- */
        BillingConfig rule = billingConfigMapper.selectById("script");
        BigDecimal mul = rule == null || rule.getTokenMultiplier() == null ? new BigDecimal("1.2") : rule.getTokenMultiplier();
        BigDecimal t2c = rule == null || rule.getTokenToCredit() == null ? new BigDecimal("0.001") : rule.getTokenToCredit();
        int estTokens = 12000;
        int estCost = roundCost(estTokens, mul, t2c);
        User fresh = userMapper.selectById(user.id());
        if (fresh == null || fresh.getCredits() == null || fresh.getCredits() < estCost) {
            throw ApiException.badRequest("积分不足（需 " + estCost + "），请先充值");
        }
        /* [v187][bugfix-扣费乐观锁] 🔴 原子扣费（`credits = credits - estCost` + `ge`）：
           原「读旧值 + eq(credits,旧值)」并发下第二个请求 0 行 → 抛 409「积分扣费冲突，请重试」，
           用户看到的是莫名其妙的冲突（不是余额问题），只能手点重试。
           现在 **0 行 = 余额不足**，据实报「积分不足」。扣费后的真值必须回读（写流水 balance_after 用）。 */
        int updated = userMapper.update(null, new LambdaUpdateWrapper<User>()
                .setSql("credits = credits - " + estCost)
                .eq(User::getId, user.id())
                .ge(User::getCredits, estCost));
        if (updated == 0) {
            throw ApiException.badRequest("积分不足（需 " + estCost + "），请先充值");
        }
        User paid = userMapper.selectById(user.id());
        int newBalance = paid == null || paid.getCredits() == null ? 0 : paid.getCredits();

        /* ---------- 创作依据：只 logline + background（★不含项目名称） ---------- */
        String projLogline = nz(project.getLogline()).trim();
        String projBackground = nz(project.getBackground()).trim();
        if (projLogline.isEmpty()) {
            projLogline = legacyScriptLogline(projectId);
        }
        StringBuilder bg = new StringBuilder();
        if (!projLogline.isEmpty()) {
            bg.append("一句话概括：").append(projLogline).append("\n");
        }
        if (!projBackground.isEmpty()) {
            bg.append("项目背景/世界观：").append(projBackground).append("\n");
        }
        String bgBlock = bg.length() == 0 ? "" : "【项目设定】（必须严格贴合以下设定展开创作）\n" + bg;

        /* 相邻集剧情（衔接约束；属剧情上下文，不是项目名称） */
        StringBuilder ctxSb = new StringBuilder();
        for (Episode e : allEps) {
            int no = e.getEpisodeNo() == null ? 0 : e.getEpisodeNo();
            if (no != targetNo - 1 && no != targetNo + 1) {
                continue;
            }
            ctxSb.append("第").append(no).append("集《").append(nz(e.getTitle())).append("》：")
                    .append(nz(e.getLogline())).append("\n");
        }
        String ctxBlock = ctxSb.length() == 0 ? "" : "前后剧情（用于衔接，不要与之矛盾）\n" + ctxSb;

        String schema = "{\"episodes\":[{\"episodeNo\":" + targetNo
                + ",\"title\":\"集标题\",\"logline\":\"一句话简介\",\"coreConflict\":\"核心冲突\","
                + "\"positioning\":\"剧集定位\",\"scenes\":[{\"sceneNo\":1,\"title\":\"幕标题\","
                + "\"dn\":\"日或夜\",\"io\":\"内或外\",\"chars\":[\"角色\"],\"props\":[\"道具\"],"
                + "\"content\":\"幕内容\"}]}]}";
        /* [v174-需求9] 内置文案 + 后台模板覆盖（node=script_rewrite） */
        String defaultPrompt = "你是专业短剧编剧。这是一部竖屏短剧，现在需要【重写】第 " + targetNo + " 集"
                + (nz(target.getTitle()).isEmpty() ? "" : "（原标题《" + target.getTitle() + "》）") + "。\n"
                + bgBlock
                + ctxBlock
                + "要求：\n"
                + "- 保持人物关系、世界观、核心冲突与前后剧情一致，只重写第 " + targetNo + " 集；\n"
                + "- 换个角度或更强的冲突重新演绎这一集，不要与相邻集内容重复；\n"
                + "- 严格只返回一个 JSON 对象，禁止任何额外文字或 markdown 代码块标记，结构：" + schema + "；\n"
                + "- 必须恰好生成 1 集（episodeNo 为 " + targetNo + "），3-5 幕。";
        String prompt = promptTemplateService.applyOrDefault(PromptTemplateService.NODE_SCRIPT_REWRITE,
                defaultPrompt,
                Map.of("episodeNo", String.valueOf(targetNo),
                        /* 占位符名对齐后台模板：整段（含括号）由 Java 侧拼好，避免模板里做条件判断 */
                        "episodeTitlePart", nz(target.getTitle()).isEmpty()
                                ? "" : "（原标题《" + target.getTitle() + "》）",
                        "background", bgBlock == null ? "" : bgBlock,
                        "context", ctxBlock == null ? "" : ctxBlock,
                        "schema", schema == null ? "" : schema));

        ModelGatewayService.ChatResult res = gateway.invokeChat(modelRow, prompt, user.id(), "剧本", keyOverride);
        String providerName = DEFAULT_PROVIDER;
        if (res.provider() != null && res.provider().getName() != null && !res.provider().getName().isBlank()) {
            providerName = res.provider().getName();
        }
        int tokens = res.totalTokens() == null || res.totalTokens() <= 0 ? estTokens : res.totalTokens();

        if (!res.ok()) {
            String reason = refund(user.id(), projectId, estCost, newBalance, usedModelName,
                    "剧集重写失败：" + nz(res.reason()));
            throw new ApiException(502, reason, res.code(), res.retryAfter());
        }

        boolean simulated = res.simulated();
        Ep rewritten;
        if (simulated) {
            /* 演示渠道（无 key）：**绝不落库假内容** —— 只退款 + warning，让用户明确知道没重写 */
            /* [v187][bugfix-问题2-同族加固] 🔴 退回本次预扣必须用**原子自增**，
               原写法 `set(credits, fresh.getCredits())` 是把扣费前的**旧快照整值写回** ——
               并发下会把期间发生的其它扣费/退款**一起抹掉**（余额被人为重置）。
               语义上这里要的就只是「把刚扣的 estCost 还回去」，故直接 `credits + estCost`。 */
            userMapper.update(null, new LambdaUpdateWrapper<User>()
                    .setSql("credits = credits + " + estCost)
                    .eq(User::getId, user.id()));
            insertApiLog(user.id(), "script", "剧本", providerName, usedModelName,
                    "success", res.latencyMs(), 0, BigDecimal.ZERO, 0, "simulated");
            return new Dtos.ScriptRewriteResp(true, 0, fresh.getCredits(), target.getId(), targetNo, 0, true,
                    "当前模型「" + usedModelName + "」为演示渠道（未配置 API Key），未真实重写，本次不扣费");
        }

        List<Ep> parsed = parseScriptJson(res.content() == null ? "" : res.content(), 1);
        if (parsed.isEmpty()) {
            String reason = refund(user.id(), projectId, estCost, newBalance, usedModelName,
                    "剧集重写失败：模型返回内容无法解析为剧本结构，请重试或更换模型");
            throw new ApiException(502, reason);
        }
        rewritten = reindex(parsed.get(0), targetNo);

        /* ---------- 落库：删旧集（级联幕/分镜）→ 插新集 ---------- */
        Date now = new Date();
        deleteOneEpisodeCascade(target);
        Episode row = new Episode();
        row.setId(target.getId());              // 复用原 id，前端选中态/引用不失效
        row.setProjectId(projectId);
        row.setEpisodeNo(targetNo);
        row.setTitle(nz(rewritten.title()));
        row.setLogline(nz(rewritten.logline()));
        row.setCoreConflict(nz(rewritten.coreConflict()));
        row.setPositioning(nz(rewritten.positioning()));
        row.setCreatedAt(target.getCreatedAt() == null ? now : target.getCreatedAt());
        row.setUpdatedAt(now);
        episodeMapper.insert(row);
        List<Sc> scenes = rewritten.scenes() == null ? List.of() : rewritten.scenes();
        for (Sc sc : scenes) {
            Scene srow = new Scene();
            srow.setId(Secure.uuid());
            srow.setEpisodeId(row.getId());
            srow.setSceneNo(sc.sceneNo() == null ? 0 : sc.sceneNo());
            srow.setTitle(nz(sc.title()));
            srow.setDayNight(nz(Mappers.normDayNight(sc.dn()), "day"));
            srow.setIndoorOutdoor(nz(Mappers.normIndoorOutdoor(sc.io()), "outdoor"));
            srow.setSummary("");
            srow.setCharacters(stringifyList(sc.chars()));
            srow.setProps(stringifyList(sc.props()));
            srow.setContent(nz(sc.content()));
            srow.setEndState("");
            srow.setShootNotes("");
            srow.setCreatedAt(now);
            srow.setUpdatedAt(now);
            sceneMapper.insert(srow);
        }

        /* ---------- 真实费用结算（多退少补） ----------
           [v187][bugfix-同族加固] 同上：原子退/补，别用「读旧值 → 加减 → 整值写回」。 */
        int realCost = roundCost(tokens, mul, t2c);
        int balance = newBalance;
        if (realCost != estCost) {
            int delta = estCost - realCost;
            if (delta > 0) {
                userMapper.update(null, new LambdaUpdateWrapper<User>()
                        .setSql("credits = credits + " + delta)
                        .eq(User::getId, user.id()));
            } else {
                int need = -delta;
                int paidSettle = userMapper.update(null, new LambdaUpdateWrapper<User>()
                        .setSql("credits = credits - " + need)
                        .eq(User::getId, user.id())
                        .ge(User::getCredits, need));
                if (paidSettle == 0) {
                    userMapper.update(null, new LambdaUpdateWrapper<User>()
                            .setSql("credits = 0")
                            .eq(User::getId, user.id()));
                    log.warn("[v187] 剧集重写结算补扣余额不足，已扣至 0（不赊账）user={} need={}",
                            user.id(), need);
                }
            }
            User afterSettle = userMapper.selectById(user.id());
            if (afterSettle != null && afterSettle.getCredits() != null) {
                balance = afterSettle.getCredits();
            }
        }

        /* ---------- scripts 快照 + 流水 + 日志 + 租户配额 ---------- */
        refreshScriptSnapshot(projectId, now);
        PointsTransaction tx = new PointsTransaction();
        tx.setId(Secure.uuid());
        tx.setUserId(user.id());
        tx.setType("consume");
        tx.setCredits(BigDecimal.valueOf(realCost));
        tx.setBalanceAfter(BigDecimal.valueOf(balance));
        tx.setProjectId(projectId);
        tx.setNodeName("剧本-重写");
        tx.setModelName(usedModelName + " 第" + targetNo + "集");
        tx.setTokens(tokens);
        tx.setStatus("success");
        tx.setCreatedAt(now);
        pointsTransactionMapper.insert(tx);
        insertApiLog(user.id(), "script", "剧本", providerName, usedModelName,
                "success", res.latencyMs(), tokens, BigDecimal.valueOf(realCost), 0, null);
        if (user.tenantId() != null) {
            Tenant t = tenantMapper.selectById(user.tenantId());
            if (t != null && t.getUsedQuota() != null) {
                tenantMapper.update(null, new LambdaUpdateWrapper<Tenant>()
                        .set(Tenant::getUsedQuota, t.getUsedQuota() + realCost)
                        .eq(Tenant::getId, t.getId()));
            }
        }
        log.info("[v173-需求5] 剧集重写完成 project={} episode={} 第{}集 幕数={} 消耗={}",
                projectId, target.getId(), targetNo, scenes.size(), realCost);
        return new Dtos.ScriptRewriteResp(true, realCost, balance, target.getId(), targetNo,
                scenes.size(), false, null);
    }

    /** 删单集（级联该集下的幕 → 分镜）；与 {@link #deleteEpisodesCascade} 同源，只是范围收敛到一集 */
    private void deleteOneEpisodeCascade(Episode ep) {
        if (ep == null) {
            return;
        }
        List<Scene> scenes = sceneMapper.selectList(new LambdaQueryWrapper<Scene>()
                .eq(Scene::getEpisodeId, ep.getId()));
        List<String> sceneIds = new ArrayList<>();
        for (Scene s : scenes) {
            sceneIds.add(s.getId());
        }
        if (!sceneIds.isEmpty()) {
            projectService.deleteShotsStorage(new LambdaQueryWrapper<Shot>().in(Shot::getSceneId, sceneIds));
            shotMapper.delete(new LambdaQueryWrapper<Shot>().in(Shot::getSceneId, sceneIds));
        }
        sceneMapper.delete(new LambdaQueryWrapper<Scene>().eq(Scene::getEpisodeId, ep.getId()));
        episodeMapper.deleteById(ep.getId());
    }

    /**
     * 从 DB 重建 scripts 快照（content = {title,logline,episodes:[{episodeNo,title,logline,scenes}]}）。
     * 重写只动一集，但快照是整存整取结构，必须整体刷新，否则 scripts.content 与 episodes/scenes 不一致。
     * 标题/占位 logline 沿用 {@link #upsertScript} 的「不依赖项目名称」口径。
     */
    private void refreshScriptSnapshot(String projectId, Date now) {
        List<Episode> eps = episodeMapper.selectList(new LambdaQueryWrapper<Episode>()
                .eq(Episode::getProjectId, projectId)
                .orderByAsc(Episode::getEpisodeNo));
        List<SnapshotEp> snap = new ArrayList<>();
        for (Episode e : eps) {
            Long cnt = sceneMapper.selectCount(new LambdaQueryWrapper<Scene>().eq(Scene::getEpisodeId, e.getId()));
            snap.add(new SnapshotEp(e.getEpisodeNo(), nz(e.getTitle()), nz(e.getLogline()),
                    cnt == null ? 0 : cnt.intValue()));
        }
        Script exist = scriptMapper.selectById(projectId);
        int total = exist != null && exist.getTotalEpisodes() != null && exist.getTotalEpisodes() > 0
                ? exist.getTotalEpisodes() : eps.size();
        upsertScriptSnapshot(projectId, "", total, snap, now);
    }

    /** [v69] 拼接全部集/幕文本（聚焦目标角色：仅保留含该角色的幕，其余幕摘要保留标题） */
    private String buildFullScriptText(String projectId, String character) {
        StringBuilder sb = new StringBuilder();
        List<Episode> eps = episodeMapper.selectList(new LambdaQueryWrapper<Episode>()
                .eq(Episode::getProjectId, projectId)
                .orderByAsc(Episode::getEpisodeNo));
        if (eps.isEmpty()) {
            return "（当前项目暂无剧本内容）";
        }
        List<String> epIds = new ArrayList<>();
        for (Episode e : eps) {
            epIds.add(e.getId());
        }
        List<Scene> scenes = sceneMapper.selectList(new LambdaQueryWrapper<Scene>()
                .in(Scene::getEpisodeId, epIds)
                .orderByAsc(Scene::getSceneNo));
        int kept = 0;
        for (Episode e : eps) {
            sb.append("\n第").append(e.getEpisodeNo()).append("集《").append(nz(e.getTitle())).append("》：")
                    .append(nz(e.getLogline())).append("\n");
            for (Scene s : scenes) {
                if (!e.getId().equals(s.getEpisodeId())) {
                    continue;
                }
                boolean hasChar = parseChars(s.getCharacters()).stream().anyMatch(c -> c.equals(character));
                if (hasChar) {
                    sb.append("  [幕").append(s.getSceneNo()).append("] ").append(nz(s.getTitle())).append("\n")
                            .append("    ").append(nz(s.getContent())).append("\n");
                    kept++;
                } else {
                    sb.append("  [幕").append(s.getSceneNo()).append("] ").append(nz(s.getTitle())).append("（本幕无该角色，略）\n");
                }
            }
        }
        if (kept == 0) {
            sb.append("\n（注意：剧本中未找到角色「").append(character).append("」出现的幕，请根据整体剧情推断其定位）");
        }
        return sb.toString();
    }

    /** [v69] 调用日志落库（与 generate 内联逻辑同构） */
    private void insertApiLog(String userId, String nodeId, String nodeName, String providerName,
                              String modelName, String status, long duration, int tokens,
                              BigDecimal credits, int retryCount, String error) {
        ApiCallLog l = new ApiCallLog();
        l.setId(Secure.uuid());
        l.setUserId(userId);
        l.setNodeId(nodeId);
        l.setNodeName(nodeName);
        l.setProviderName(providerName);
        l.setModelName(modelName);
        l.setStatus(status);
        l.setDuration((int) duration);
        l.setTokens(tokens);
        l.setCredits(credits);
        l.setRetryCount(retryCount);
        l.setError(error);
        l.setCreatedAt(new Date());
        apiCallLogMapper.insert(l);
    }

    /* ---------------- 内部 ---------------- */

    /**
     * 组装剧本生成提示词。
     * [v162] 新增 logline / background 两个入参（来自 projects 表的「一句话概括」「项目背景」）——
     * 用户要求「生成剧本需要根据一句话概括和项目背景生成内容」。
     * 两者都可能为空（老项目），此时保持与旧版一致：只按主题名生成。
     */
    private String buildPrompt(boolean continuation, String ctx, int total, int startNo, String themeName,
                               String logline, String background) {
        /* [v280] 根对象多一个 tags：3~7 个中文短词概括题材与看点。
           放在根上而不是每集上 —— 标签是**整剧**属性，逐集标会让同一标签重复 N 次，
           前端还得去重后才知道这部剧是什么类型。 */
        String schema = "{\"tags\":[\"仙侠\",\"复仇\",\"虐恋\"],"
                + "\"episodes\":[{\"episodeNo\":%d,\"title\":\"集标题\",\"logline\":\"一句话简介\","
                + "\"coreConflict\":\"核心冲突\",\"positioning\":\"剧集定位\","
                + "\"scenes\":[{\"sceneNo\":1,\"title\":\"幕标题\",\"dn\":\"日或夜\",\"io\":\"内或外\","
                + "\"chars\":[\"角色\"],\"props\":[\"道具\"],\"content\":\"幕内容\"}]}]}";
        /* [v280] 标签口径与「导入剧本识别」完全一致（同一位用户在两条路径上看到的词性要一样）。
           明确排除人名/地名/集名/道具名 —— 那些是角色与资产信息，混进标签会让 AI 判方向时被带偏。 */
        String tagsClause = "tags 用 3~7 个中文短词概括题材与看点（如「仙侠」「复仇」「虐恋」「甜宠」「悬疑」「逆袭」），"
                + "每个 2~6 个字，不要句子、不要 # 号；只写题材类型/情绪基调/受众向，"
                + "不要写人名、地名、集名、道具名、职位名，不要「都市」「短剧」这类不限定的词。\n";
        /* [v162] 项目背景块：只拼接非空项，避免出现「一句话概括：（空）」这类噪声 */
        StringBuilder bg = new StringBuilder();
        if (logline != null && !logline.isBlank()) {
            bg.append("一句话概括：").append(logline.trim()).append("\n");
        }
        if (background != null && !background.isBlank()) {
            bg.append("项目背景/世界观：").append(background.trim()).append("\n");
        }
        String bgBlock = bg.length() == 0 ? "" : "【项目设定】（必须严格贴合以下设定展开创作）\n" + bg;
        /* [v173-需求5] 无主题名时不再拼「围绕主题「」」（空引号是噪声）。
           此时创作依据完全来自 bgBlock（一句话概括 + 项目背景/世界观）。
           两者都为空属异常输入，给一句中性兜底，避免出现「围绕主题「」」这种残缺措辞。 */
        boolean hasTheme = themeName != null && !themeName.isBlank();
        String themeClause = hasTheme
                ? "围绕主题「" + themeName + "」创作一部 "
                : (bgBlock.isEmpty() ? "创作一部 " : "根据以下项目设定创作一部 ");
        /* [v175-需求4] 剧本质量铁律：把过去生成内容空泛、套路化的根因逐条写进硬约束。
           这些规则直接放在 defaultPrompt 与后台模板变量里都能拿到，模板若自定义可保留也可覆写。 */
        String qualityBlock = "\n【创作质量硬约束】（不达标即视为失败，不要交付）\n"
                + "1. **冲突驱动**：每一集 coreConflict 必须是「人 vs 人 / 人 vs 自我 / 人 vs 处境」的具体冲突，"
                + "   不要写「展现…」「探讨…」这类抽象主题。\n"
                + "2. **钩子收尾**：每集最后一个幕必须给下一集留悬念（信息差、危机、未解之谜），"
                + "   严禁「从此他们过上了幸福的生活」式收尾。\n"
                + "3. **角色一致性**：同一角色在所有集的说话方式、性格、动机必须连贯，"
                + "   续写时不得与已有剧情矛盾。\n"
                + "4. **对白有个性**：每个主要角色必须有可辨识的说话风格（用词/句长/口头禅），"
                + "   严禁全角色一个腔调。\n"
                + "5. **禁 AI 套话**：content 字段里**严禁出现**「他微笑着说」「她眼中闪过一丝复杂」「空气中弥漫着…」"
                + "「时间仿佛静止了」等模板化描写；要写具体的动作、具体的物件、具体的对话。\n"
                + "6. **每幕内容量**：content 字段 120-260 字之间（含对白与动作描写），"
                + "   太少信息密度不够，太多后期分镜拆不动。\n"
                + "7. **避免重复**：多集之间不要反复用同一冲突/同一物件/同一句台词来推进，"
                + "   推进要有新变量（新角色、新信息、新压力）。\n"
                + "8. **道具/角色准确**：chars 与 props 必须出现在当幕 content 里，没用上的别乱塞。\n";
        if (continuation) {
            /* [v174-需求9] 内置文案 + 后台模板覆盖（node=script_generate）。
               为避免「模板措辞与内置不一致导致生成效果漂移」，把**模式相关的前后文**也做成变量：
               模板写成「你是专业短剧编剧。{taskDesc}\n{background}{qualityBlock}{taskTail}」即与内置逐字等价。 */
            String taskDesc = "这是一部竖屏短剧，请【续写】接下来的 " + total + " 集，集号从 " + startNo
                    + " 开始（episodeNo 依次为 " + startNo + "、" + (startNo + 1) + "…）。\n";
            String taskTail = "已有剧情上下文：\n"
                    + ctx + "\n\n要求：保持角色与设定一致，承接上文结局自然推进剧情，每集 3-5 幕。"
                    + tagsClause + "严格只返回一个 JSON 对象，"
                    + "禁止任何额外文字或 markdown 代码块标记，结构：" + String.format(schema, startNo)
                    + "。必须恰好生成 " + total + " 集，不得多不得少。" + qualityBlock;
            String defaultPrompt = "你是专业短剧编剧。" + taskDesc + bgBlock + qualityBlock + taskTail;
            return promptTemplateService.applyOrDefault(PromptTemplateService.NODE_SCRIPT_GENERATE,
                    defaultPrompt,
                    Map.of("mode", "continuation",
                            "total", String.valueOf(total),
                            "startNo", String.valueOf(startNo),
                            "theme", nz(themeName),
                            "background", bgBlock == null ? "" : bgBlock,
                            "context", ctx == null ? "" : ctx,
                            "taskDesc", taskDesc,
                            "taskTail", taskTail,
                            "qualityBlock", qualityBlock,
                            "schema", String.format(schema, startNo)));
        }
        /* [v174-需求9] 内置文案 + 后台模板覆盖（node=script_generate，mode=fresh） */
        String taskDesc = themeClause + total + " 集竖屏短剧大纲。\n";
        String taskTail = (bgBlock.isEmpty() ? "" : "创作时必须以上述设定为准（人物关系、世界观、核心冲突不得偏离）。\n")
                + tagsClause
                + "严格只返回一个 JSON 对象，禁止任何额外文字或 markdown 代码块标记，结构："
                + String.format(schema, 1)
                + "。必须恰好生成 " + total + " 集，每集 3-5 幕，集号从 1 到 " + total + " 连续，不得多不得少。" + qualityBlock;
        String defaultPrompt = "你是专业短剧编剧。" + taskDesc + bgBlock + qualityBlock + taskTail;
        return promptTemplateService.applyOrDefault(PromptTemplateService.NODE_SCRIPT_GENERATE,
                defaultPrompt,
                Map.of("mode", "fresh",
                        "total", String.valueOf(total),
                        "startNo", "1",
                        "theme", nz(themeName),
                        "background", bgBlock == null ? "" : bgBlock,
                        "context", "",
                        "taskDesc", taskDesc,
                        "taskTail", taskTail,
                        "qualityBlock", qualityBlock,
                        "schema", String.format(schema, 1)));
    }

    /** [v162] 老数据兜底：projects.logline 为空时，读迁移前存放位置 scripts.content.logline */
    private String legacyScriptLogline(String projectId) {
        try {
            Script s = scriptMapper.selectById(projectId);
            if (s == null || s.getContent() == null || s.getContent().isBlank()) {
                return "";
            }
            JsonNode n = om.readTree(s.getContent()).path("logline");
            return n.isMissingNode() || n.isNull() ? "" : nz(n.asText());
        } catch (Exception e) {
            return "";
        }
    }

    /** LLM 失败退款：恢复积分 + 写 refund 流水 + failed 调用日志；返回 reason（供抛错）。
     *
     * <p>[v187][bugfix-问题2-同族加固] 两处补齐（原实现与本项目既定口径不一致）：
     * <ol>
     *   <li><b>退款必须下沉到 SQL</b>（`credits = credits + estCost`）：原写法是
     *       「读旧值 → 加 → 写回」（`cur.getCredits() + estCost`），并发下多个退款会读到
     *       同一个旧值，后写覆盖前写 → **少退用户的钱**。这与
     *       {@code AssetGenService.refund} 的 v162e 修复是**同一个根因**，此处补齐。</li>
     *   <li><b>本方法永不抛异常</b>：调用点紧接着要 `throw new ApiException(502, "…已退款…")`
     *       （或据返回文案组装提示），退款若抛出会把那条 502 换成 500 ——
     *       用户看到的就不是「已退款」而是「服务器错误」，且可能重复扣费争议。</li>
     * </ol>
     */
    private String refund(String userId, String projectId, int estCost, int fallbackBalance,
                          String modelName, String reason) {
        try {
            userMapper.update(null, new LambdaUpdateWrapper<User>()
                    .setSql("credits = credits + " + estCost)
                    .eq(User::getId, userId));
        } catch (Exception ex) {
            log.error("[v187] 🔴 剧本退款**未回补积分**，需人工核对 user={} cost={} err={}",
                    userId, estCost, ex.toString());
        }
        /* balance_after 回读：不要用「旧快照 + estCost」估算（可能已被并发扣费改动） */
        User cur = userMapper.selectById(userId);
        int balanceAfter = (cur == null || cur.getCredits() == null) ? fallbackBalance + estCost : cur.getCredits();
        try {
            PointsTransaction tx = new PointsTransaction();
            tx.setId(Secure.uuid());
            tx.setUserId(userId);
            /* [v134] 与上方注释对齐：退款走独立 type=refund（原 recharge 打错，污染「累计充值」） */
            tx.setType("refund");
            tx.setCredits(BigDecimal.valueOf(estCost));
            tx.setBalanceAfter(BigDecimal.valueOf(balanceAfter));
            tx.setProjectId(projectId);
            tx.setNodeName("剧本-失败退款");
            tx.setModelName(modelName);
            tx.setTokens(0);
            tx.setStatus("success");
            tx.setCreatedAt(new Date());
            pointsTransactionMapper.insert(tx);

            ApiCallLog l = new ApiCallLog();
            l.setId(Secure.uuid());
            l.setUserId(userId);
            l.setNodeId("script");
            l.setNodeName("剧本");
            l.setProviderName("");
            l.setModelName(modelName);
            l.setStatus("failed");
            l.setDuration(0);
            l.setTokens(0);
            l.setCredits(BigDecimal.ZERO);
            l.setRetryCount(0);
            l.setError(reason);
            l.setCreatedAt(new Date());
            apiCallLogMapper.insert(l);
        } catch (Exception ex) {
            log.error("[v187] 🔴 剧本退款流水/失败日志写入失败，需人工核对 user={} cost={} err={}",
                    userId, estCost, ex.toString());
        }
        return reason;
    }

    /** 重写模式：删旧集（级联幕 -> 分镜） */
    private void deleteEpisodesCascade(String projectId) {
        List<Episode> eps = episodeMapper.selectList(new LambdaQueryWrapper<Episode>().eq(Episode::getProjectId, projectId));
        List<String> epIds = new ArrayList<>();
        for (Episode e : eps) {
            epIds.add(e.getId());
        }
        if (!epIds.isEmpty()) {
            List<Scene> scenes = sceneMapper.selectList(new LambdaQueryWrapper<Scene>().in(Scene::getEpisodeId, epIds));
            List<String> sceneIds = new ArrayList<>();
            for (Scene s : scenes) {
                sceneIds.add(s.getId());
            }
            if (!sceneIds.isEmpty()) {
                projectService.deleteShotsStorage(new LambdaQueryWrapper<Shot>().in(Shot::getSceneId, sceneIds));
                shotMapper.delete(new LambdaQueryWrapper<Shot>().in(Shot::getSceneId, sceneIds));
            }
            sceneMapper.delete(new LambdaQueryWrapper<Scene>().in(Scene::getEpisodeId, epIds));
        }
        projectService.deleteShotsStorage(new LambdaQueryWrapper<Shot>().eq(Shot::getProjectId, projectId));
        shotMapper.delete(new LambdaQueryWrapper<Shot>().eq(Shot::getProjectId, projectId));
        episodeMapper.delete(new LambdaQueryWrapper<Episode>().eq(Episode::getProjectId, projectId));
    }

    /** scripts 快照 upsert（content 存 {title,logline,episodes:[{episodeNo,title,logline,scenes}]}）
     *  [v162] logline 优先保留用户/已存在的值：原实现无条件写入「围绕「theme」展开的…」占位文案，
     *  会把用户在「项目信息」里填的一句话概括覆盖掉（用户报「生成后我的梗概没了」）。 */
    private void upsertScript(String projectId, String themeName, int total, List<Ep> eps, Date now) {
        List<SnapshotEp> snap = new ArrayList<>();
        for (Ep e : eps) {
            snap.add(new SnapshotEp(e.episodeNo(), nz(e.title()), nz(e.logline()),
                    e.scenes() == null ? 0 : e.scenes().size()));
        }
        upsertScriptSnapshot(projectId, themeName, total, snap, now);
    }

    /** [v173-需求5] scripts 快照的**唯一写入口**（按集号/标题/logline/幕数写 content）。
     *  生成剧本走 {@link #upsertScript}，剧集重写走 {@link #refreshScriptSnapshot}，口径一致。 */
    private void upsertScriptSnapshot(String projectId, String themeName, int total,
                                      List<SnapshotEp> eps, Date now) {
        ObjectNode content = om.createObjectNode();
        /* [v173-需求5] title/占位 logline 不再依赖项目名称。
           原先 title 恒为「{themeName}·{total}集短剧」、logline 回落「围绕「{themeName}」展开的…」，
           而 themeName 此前正是 project.getName() 的回落值 → 剧本快照里到处是项目名。
           themeName 为空时不带主题前缀，只保留中性描述。 */
        boolean hasTheme = themeName != null && !themeName.isBlank();
        content.put("title", hasTheme ? themeName + "·" + total + "集短剧" : total + "集短剧");
        String keepLogline = "";
        try {
            Script exist = scriptMapper.selectById(projectId);
            if (exist != null && exist.getContent() != null && !exist.getContent().isBlank()) {
                JsonNode old = om.readTree(exist.getContent()).path("logline");
                if (!old.isMissingNode() && !old.isNull()) {
                    keepLogline = nz(old.asText()).trim();
                }
            }
        } catch (Exception ignored) {
        }
        content.put("logline", keepLogline.isEmpty()
                ? (hasTheme ? ("围绕「" + themeName + "」展开的 " + total + " 集竖屏短剧，强冲突快节奏。")
                            : (total + " 集竖屏短剧，强冲突快节奏。"))
                : keepLogline);
        ArrayNode arr = content.putArray("episodes");
        for (SnapshotEp e : eps) {
            ObjectNode o = arr.addObject();
            o.put("episodeNo", e.episodeNo());
            o.put("title", nz(e.title()));
            o.put("logline", nz(e.logline()));
            o.put("scenes", e.sceneCount());
        }
        Script script = scriptMapper.selectById(projectId);
        if (script == null) {
            script = new Script();
            script.setProjectId(projectId);
            script.setContent(content.toString());
            script.setTotalEpisodes(total);
            script.setActualEpisodes(eps.size());
            script.setUpdatedAt(now);
            scriptMapper.insert(script);
        } else {
            script.setContent(content.toString());
            script.setTotalEpisodes(total);
            script.setActualEpisodes(eps.size());
            script.setUpdatedAt(now);
            scriptMapper.updateById(script);
        }
    }

    /** 本地模板生成器（与线上 buildScriptEpisodes 同构；仅在 model 为空 / 演示渠道时使用）
     *  [v173-需求5] theme 可能为空串（不再回落项目名称）→ 所有拼接处都做了空值兜底，
     *  避免产出「第1集 ·钩子」「主角与对手围绕核心利益」这类残缺文案。 */
    private List<Ep> localEpisodes(String theme, int total) {
        List<Ep> out = new ArrayList<>();
        String th = theme == null ? "" : theme.trim();
        String thDot = th.isEmpty() ? "" : th + "·";
        String thPrefix = th.isEmpty() ? "" : th;
        for (int i = 0; i < total; i++) {
            String hook = EP_HOOKS[i % EP_HOOKS.length];
            int no = i + 1;
            String position = i == 0 ? "开篇钩子与世界观铺陈"
                    : (i == total - 1 ? "终局收束与情绪释放" : "冲突升级与节奏推进");
            List<Sc> scenes = new ArrayList<>();
            int scCount = 2 + (i % 2);
            for (int j = 0; j < scCount; j++) {
                Sc tpl = SCENE_TPL.get(j);
                scenes.add(new Sc(j + 1, tpl.title(), tpl.dn(), tpl.io(), tpl.chars(), tpl.props(), tpl.content()));
            }
            out.add(new Ep(no, "第" + no + "集 " + thDot + hook,
                    thPrefix + "第" + no + "集：矛盾升级，主角步步为营，" + hook + "。",
                    "主角与对手围绕" + (th.isEmpty() ? "核心利益" : th + "核心利益") + "展开第" + no + "回合较量。",
                    "第" + no + "集承担" + position + "功能。", scenes));
        }
        return out;
    }

    /**
     * 解析 LLM 返回剧本 JSON（容错版）：
     * 1) 剥 &lt;think&gt;...&lt;/think&gt; 思维链（deepseek/glm 等推理模型常见）
     * 2) 剥所有 ```...``` 围栏（FENCE_ANY 多行匹配）
     * 3) 取首 { 至末 }（或 [ 至 ]）JSON 主体
     * 4) 若截断（end <= start）则尝试按集数关键词 "episodeNo" 倒序定位最近完整对象
     * 5) parseTree 失败时回退：尝试截断到最后一个 '},' 后再加 '}' 重新解析（应对 JSON 被截断场景）
     * 6) episodes 数组或顶层数组都接受
     */
    /**
     * [v280] 从模型返回里取根级 {@code tags} 数组。
     *
     * <p>为什么单独解析、且失败一律返回空列表：标签是附加信息，
     * 解析失败（模型把 tags 忘了、JSON 被截断、返回了散文）都不该让这次已经花了钱的生成
     * 判成失败 —— 剧本结构本身能解析就足够交付。
     */
    private List<String> parseTags(String raw) {
        if (raw == null || raw.isBlank()) {
            return new ArrayList<>();
        }
        try {
            String s = THINK_BLOCK.matcher(raw).replaceAll("");
            s = FENCE_ANY.matcher(s).replaceAll("").trim();
            int start = s.indexOf('{');
            int end = s.lastIndexOf('}');
            if (start < 0 || end <= start) {
                return new ArrayList<>();
            }
            JsonNode root = om.readTree(s.substring(start, end + 1));
            JsonNode t = root.path("tags");
            if (!t.isArray()) {
                return new ArrayList<>();
            }
            List<String> out = new ArrayList<>();
            for (JsonNode n : t) {
                out.add(n.asText(""));
            }
            return com.yingju.util.ScriptTags.normalize(out);
        } catch (Exception e) {
            return new ArrayList<>();
        }
    }

    private List<Ep> parseScriptJson(String raw, int total) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        String s = raw;
        // 1) 剥思维链
        s = THINK_BLOCK.matcher(s).replaceAll("");
        // 2) 剥全部 ```...``` 围栏（含多行）
        s = FENCE_ANY.matcher(s).replaceAll("");
        s = s.trim();
        // 3) 取首 { 至末 }（优先 Object 形式）
        int start = s.indexOf('{');
        int end = s.lastIndexOf('}');
        if (start < 0 || end < 0 || end <= start) {
            // 回退尝试顶层数组
            start = s.indexOf('[');
            end = s.lastIndexOf(']');
            if (start < 0 || end < 0 || end <= start) {
                return List.of();
            }
        }
        String body = s.substring(start, end + 1);
        JsonNode root;
        try {
            root = om.readTree(body);
        } catch (Exception e1) {
            // 5) JSON 截断回退：定位最后一个 "}," 补全
            int lastClose = body.lastIndexOf("},");
            if (lastClose > 0) {
                String truncated = body.substring(0, lastClose + 1) + "]}";
                try {
                    root = om.readTree(truncated);
                } catch (Exception e2) {
                    root = null;
                }
            } else {
                root = null;
            }
        }
        if (root == null) {
            /* [v49-剧本截断修复] 彻底恢复：逐对象(episode)截断点回溯补全——
             * 处理最后一个"}"未被逗号分隔（如 ..."}  ")或当前对象内字段被截断的场景。
             * 能恢复出 ≥1 集即可落库（剩余集由防御性补齐兜底，杜绝整单失败）。 */
            List<Ep> recovered = recoverTruncatedEpisodes(body, total);
            if (!recovered.isEmpty()) {
                return recovered;
            }
            return List.of();
        }
        JsonNode rawEps = root.has("episodes") && root.get("episodes").isArray()
                ? root.get("episodes")
                : (root.isArray() ? root : null);
        if (rawEps == null) {
            return List.of();
        }
        List<Ep> out = new ArrayList<>();
        int idx = 0;
        for (JsonNode e : rawEps) {
            int no = e.path("episodeNo").canConvertToInt() ? e.path("episodeNo").asInt() : idx + 1;
            String title = cut(nz(e.path("title").asText()), 40);
            if (title.isEmpty()) {
                title = "第" + (idx + 1) + "集";
            }
            List<Sc> scenes = new ArrayList<>();
            JsonNode rawScenes = e.path("scenes");
            if (rawScenes.isArray()) {
                int i = 0;
                for (JsonNode sc : rawScenes) {
                    int scNo = sc.path("sceneNo").canConvertToInt() ? sc.path("sceneNo").asInt() : i + 1;
                    scenes.add(new Sc(scNo,
                            cut(nz(sc.path("title").asText()), 40),
                            cut(nz(sc.path("dn").asText(), "日"), 2),
                            cut(nz(sc.path("io").asText(), "外"), 2),
                            toStrings(sc.path("chars")),
                            toStrings(sc.path("props")),
                            nz(sc.path("content").asText())));
                    i++;
                }
            }
            out.add(new Ep(no, title,
                    nz(e.path("logline").asText()),
                    nz(e.path("coreConflict").asText()),
                    nz(e.path("positioning").asText()),
                    scenes));
            idx++;
        }
        int limit = Math.min(total, out.size());
        return out.subList(0, limit);
    }

    private Ep reindex(Ep e, int no) {
        return new Ep(no, e.title(), e.logline(), e.coreConflict(), e.positioning(), e.scenes());
    }

    /**
     * [v49-剧本截断修复] 截断 JSON 逐集恢复：
     * 将 body 按 "{\"episodeNo\"" 切段，每段尝试补 "}"（或 "}]}") 独立解析成单集；
     * 至少成功 1 集即返回（剩余集由 generateInternal 防御性补齐）。
     */
    private List<Ep> recoverTruncatedEpisodes(String body, int total) {
        if (body == null || body.isBlank()) {
            return List.of();
        }
        String marker = "{\"episodeNo\"";
        List<Ep> out = new ArrayList<>();
        int idx = 0;
        int pos = 0;
        while (idx < total) {
            int segStart = body.indexOf(marker, pos);
            if (segStart < 0) {
                break;
            }
            int segEnd = body.indexOf(marker, segStart + marker.length());
            if (segEnd < 0) {
                segEnd = body.length();
            }
            String seg = body.substring(segStart, segEnd);
            int close = seg.lastIndexOf('}');
            if (close < 0) {
                break;
            }
            String candidate = seg.substring(0, close + 1);
            // 1) 直接补当前对象
            Ep ep = parseSingleEpisode(candidate);
            if (ep == null) {
                // 2) 剥到最后一个 "," 前（字段截断半截）再补 "}"
                int comma = candidate.lastIndexOf(',');
                if (comma > 0) {
                    ep = parseSingleEpisode(candidate.substring(0, comma) + "}");
                }
            }
            if (ep == null) {
                break; // 后续更不完整，放弃
            }
            out.add(ep);
            idx++;
            pos = segEnd;
        }
        return out;
    }

    /** 解析单集 JSON（{"episodeNo":N,...}），失败返回 null */
    private Ep parseSingleEpisode(String json) {
        try {
            JsonNode e = om.readTree(json);
            if (e == null || !e.isObject()) {
                return null;
            }
            int no = e.path("episodeNo").canConvertToInt() ? e.path("episodeNo").asInt() : 0;
            String title = cut(nz(e.path("title").asText()), 40);
            if (title.isEmpty()) {
                title = "第" + no + "集";
            }
            List<Sc> scenes = new ArrayList<>();
            JsonNode rawScenes = e.path("scenes");
            if (rawScenes.isArray()) {
                int i = 0;
                for (JsonNode sc : rawScenes) {
                    scenes.add(new Sc(
                            sc.path("sceneNo").canConvertToInt() ? sc.path("sceneNo").asInt() : i + 1,
                            cut(nz(sc.path("title").asText()), 40),
                            cut(nz(sc.path("dn").asText(), "日"), 2),
                            cut(nz(sc.path("io").asText(), "外"), 2),
                            toStrings(sc.path("chars")),
                            toStrings(sc.path("props")),
                            nz(sc.path("content").asText())));
                    i++;
                }
            }
            return new Ep(no, title,
                    nz(e.path("logline").asText()),
                    nz(e.path("coreConflict").asText()),
                    nz(e.path("positioning").asText()),
                    scenes);
        } catch (Exception e) {
            return null;
        }
    }

    /* ---------------- 任务中心联动 ---------------- */

    /** 回写 script_tasks 状态（done/currentStep/done/total/error） */
    private void patchTask(ScriptTask t, String status, String step, Integer done, Integer total, String error) {
        try {
            /* [V12] 任务已被用户取消（status=suspended）时，不再被线程的收尾覆盖。
               否则用户点了取消，几秒后线程跑完又把它写成 done —— 用户会以为取消没生效。
               口径：只有运行中的任务才允许被工作线程推进；已取消的一律冻结。 */
            ScriptTask fresh = scriptTaskMapper.selectById(t.getId());
            if (fresh != null && "suspended".equals(fresh.getStatus())) {
                return;
            }
            if (status != null) {
                t.setStatus(status);
            }
            if (step != null) {
                t.setCurrentStep(step);
            }
            if (done != null) {
                t.setDone(done);
            }
            if (total != null && total > 0) {
                t.setTotal(total);
            }
            if (error != null) {
                t.setError(error);
            }
            t.setUpdatedAt(new Date());
            scriptTaskMapper.updateById(t);
        } catch (Exception e) {
            log.warn("patch script_task {} failed: {}", t.getId(), e.getMessage());
        }
    }

    /** 从请求或项目配置推算总集数（仅用于任务中心 total 初始化） */
    private int totalFromReq(Dtos.ScriptGenReq req) {
        if (req.totalEpisodes() != null && req.totalEpisodes() > 0) {
            return clampTotal(req.totalEpisodes());
        }
        return 0;
    }

    /* ---------------- 工具 ---------------- */

    /** [v250] 助手确认卡报价用：单集改写（rewriteEpisode）的预估成本。
     *  🔴 与 rewriteEpisode 内部预扣**完全同一口径**（estTokens=12000 × script 节点系数），
     *  这样确认卡上显示的钱和真实扣的钱一定一致。只读，不产生任何副作用。 */
    public int rewriteEstimateCredits() {
        BillingConfig rule = billingConfigMapper.selectById("script");
        BigDecimal mul = rule == null || rule.getTokenMultiplier() == null
                ? new BigDecimal("1.2") : rule.getTokenMultiplier();
        BigDecimal t2c = rule == null || rule.getTokenToCredit() == null
                ? new BigDecimal("0.001") : rule.getTokenToCredit();
        return roundCost(12000, mul, t2c);
    }

    private static int roundCost(int tokens, BigDecimal mul, BigDecimal t2c) {
        BigDecimal cost = BigDecimal.valueOf(tokens).multiply(mul).multiply(t2c).setScale(0, RoundingMode.HALF_UP);
        int n = cost.intValue();
        return Math.max(1, n);
    }

    /** [v181] 总集数由用户自己定，不再限死 99，仅保底 ≥1 */
    private static int clampTotal(Integer v) {
        int n = v == null ? 3 : v;
        return Math.max(1, n);
    }

    /** [v173-需求5] 主题名回落链：显式 theme → genre → **空串**（不再回落项目名称）。
     *
     *  <p>项目名称不是创作依据 —— 它是用户给项目文件起的名字（「测试项目123」「测试项目2222」），
     *  把它当「主题」喂给 LLM 会(a)误导创作方向、(b)把项目名写进素材名/提示词里。 */
    private static String themeOr(String theme, String genre) {
        if (theme != null && !theme.isBlank()) {
            return theme;
        }
        if (genre != null && !genre.isBlank()) {
            return genre;
        }
        return "";
    }

    private static List<String> toStrings(JsonNode node) {
        List<String> out = new ArrayList<>();
        if (node == null || !node.isArray()) {
            return out;
        }
        for (JsonNode n : node) {
            String v = n.isTextual() ? n.asText() : n.toString();
            if (!v.isBlank()) {
                out.add(v);
            }
        }
        return out;
    }

    private static List<String> parseChars(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            JsonNode node = new ObjectMapper().readTree(json);
            if (node.isArray()) {
                List<String> out = new ArrayList<>();
                node.forEach(n -> out.add(n.asText()));
                return out;
            }
        } catch (JsonProcessingException ignored) {
            // fallthrough
        }
        return List.of();
    }

    /** 按 Unicode 码点截断（中文安全） */
    private static String cut(String s, int max) {
        if (s == null) {
            return "";
        }
        int[] cps = s.codePoints().limit(max).toArray();
        return new String(cps, 0, cps.length);
    }

    private static String stringifyList(List<String> list) {
        if (list == null) {
            return "[]";
        }
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append('"').append(list.get(i).replace("\\", "\\\\").replace("\"", "\\\"")).append('"');
        }
        return sb.append(']').toString();
    }

    private static String nz(String v) {
        return v == null ? "" : v;
    }

    private static String nz(String v, String def) {
        return v == null || v.isBlank() ? def : v;
    }
}
