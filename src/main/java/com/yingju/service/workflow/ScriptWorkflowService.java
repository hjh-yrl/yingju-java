package com.yingju.service.workflow;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.yingju.dto.Mappers;
import com.yingju.entity.Episode;
import com.yingju.entity.ModelCatalog;
import com.yingju.entity.NodeModelConfig;
import com.yingju.entity.Project;
import com.yingju.entity.Scene;
import com.yingju.entity.Script;
import com.yingju.entity.ScriptWorkflowStage;
import com.yingju.mapper.EpisodeMapper;
import com.yingju.mapper.ModelCatalogMapper;
import com.yingju.mapper.NodeModelConfigMapper;
import com.yingju.mapper.SceneMapper;
import com.yingju.mapper.ScriptMapper;
import com.yingju.mapper.ScriptWorkflowStageMapper;
import com.yingju.service.ModelGatewayService;
import com.yingju.service.PromptTemplateService;
import com.yingju.service.workflow.WorkflowModels.BeatEpisode;
import com.yingju.service.workflow.WorkflowModels.BeatSheet;
import com.yingju.service.workflow.WorkflowModels.Brainstorm;
import com.yingju.service.workflow.WorkflowModels.BrainstormOption;
import com.yingju.service.workflow.WorkflowModels.CastMember;
import com.yingju.service.workflow.WorkflowModels.CastSheet;
import com.yingju.service.workflow.WorkflowModels.WEp;
import com.yingju.service.workflow.WorkflowModels.WSc;
import com.yingju.util.Secure;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * [v184-剧本五阶段工作流] 五个阶段的 LLM 调用与解析。
 *
 * <p>与 {@link ScriptGenOrchestrator}（编排/落库）分开，本类只管「调模型 + 把返回解析成结构化产物」，
 * 不碰数据库、不碰计费 —— 这样单个阶段的行为可以独立推理和验证。
 *
 * <p>🔴 格式契约（下游分镜程序 ShotLensService.parseScriptLines 依赖，写错会静默坏功能）：
 * <ul>
 *   <li>对白行必须是「角色名：台词」（全角/半角冒号都可），否则不会被识别成对白、不会配音；</li>
 *   <li>动作行必须是「△ [镜头标注] 内容」——**方括号后不能有冒号**，否则会被 speakerColon 判成对白，
 *       导致动作描写被拿去配音、分镜全乱。各阶段提示词里都反复强调了这一条，本类只做**校验与告警**，
 *       不做自动改写（自动改写会破坏模型的自然表达，宁可告警让人看见）。</li>
 * </ul>
 */
@Service
public class ScriptWorkflowService {

    private static final Logger log = LoggerFactory.getLogger(ScriptWorkflowService.class);

    /** 提示词节点（与 V17 迁移插入的 prompt_templates.node 一致） */
    public static final String NODE_BRAINSTORM = "script_brainstorm";
    public static final String NODE_OUTLINE = "script_outline";
    public static final String NODE_BEAT_SHEET = "script_beat_sheet";
    public static final String NODE_DRAFT = "script_draft";
    public static final String NODE_POLISH = "script_polish";
    /** [v185] Step6 角色描绘（剧本生成时并行产出角色描述 + 男主角/女主角标签） */
    public static final String NODE_CAST_PROFILE = "script_cast_profile";
    /**
     * [v192] Step6 第二遍「角色补描绘」——**独立节点码**，不能复用 {@link #NODE_CAST_PROFILE}。
     *
     * <p>🔴 为什么必须独立：{@code PromptTemplateService.applyOrDefault} 的语义是
     * 「库里有启用中的模板 → **整体替换**内置文案」。第一遍与第二遍的指令**完全不同**
     * （第二遍带「本次必须描绘的角色清单」+「剧本正文摘要」两个关键段），一旦共用节点码，
     * 后台只需启用 {@code script_cast_profile} 这一行模板，补漏的名单与正文摘要就会被
     * 第一遍的文案整个换掉 —— 表现为「补漏静默失效、小角色依旧空着」，且无任何报错。
     * 独立节点码意味着补漏**默认永远走内置文案**（库里没有这一行的启用模板）。
     */
    public static final String NODE_CAST_PROFILE_EXTRA = "script_cast_profile_extra";

    /* 阶段编码（script_workflow_stages.stage_code）—— 决定落库分派，后台不可改 */
    public static final String CODE_BRAINSTORM = "brainstorm";
    public static final String CODE_OUTLINE = "outline";
    public static final String CODE_BEAT_SHEET = "beat_sheet";
    public static final String CODE_DRAFT = "draft";
    public static final String CODE_POLISH = "polish";
    /** [v185] Step6 角色描绘 —— 与 Step3/Step4 的逐集循环**并行**执行 */
    public static final String CODE_CAST_PROFILE = "cast_profile";

    private static final Pattern THINK_BLOCK =
            Pattern.compile("(?is)<\\s*think(?:ing)?\\s*>.*?<\\s*/\\s*think(?:ing)?\\s*>");
    private static final Pattern FENCE_ANY = Pattern.compile("(?m)^\\s*```.*?$\\n?", Pattern.MULTILINE);
    /** 动作行误带冒号：`△ [特写]：内容` 或 `△[特写]:内容` —— 会被下游判成对白的隐患 */
    private static final Pattern ACTION_COLON =
            Pattern.compile("^\\s*[△▲]\\s*[\\[【][^\\]】]{1,10}[\\]】]\\s*[：:]");

    /**
     * [v187] `scripts.content` 的「读整份 → 改两个键 → 写整份」串行锁。
     *
     * <p>为什么必须有：{@link #writeCastProfiles} 是**唯一**写 characterDescriptions /
     * characterRoles 的地方，而 v187 的「一键角色描绘」把 N 个角色的生成放进**并行线程池**，
     * 每个角色完成时都来调一次 —— 两个线程读到同一份 base 时，后写的那个会把先写的
     * 角色描述**整条覆盖掉**（用户看到「生成了 8 个，只剩 6 个」）。
     * 本项目单实例部署，进程内互斥足够；临界区只有一次毫秒级 DB 读写，代价可忽略。
     */
    private static final Object CAST_WRITE_LOCK = new Object();

    private final ModelGatewayService gateway;
    private final PromptTemplateService promptTemplateService;
    private final NodeModelConfigMapper nodeModelConfigMapper;
    private final ModelCatalogMapper modelCatalogMapper;
    private final ScriptWorkflowStageMapper stageMapper;
    private final SceneMapper sceneMapper;
    private final ScriptMapper scriptMapper;
    /** [v192] 补漏描绘需要按集号顺序遍历全项目幕 → 需要 episode 侧查询。 */
    private final EpisodeMapper episodeMapper;
    private final ObjectMapper om;

    public ScriptWorkflowService(ModelGatewayService gateway, PromptTemplateService promptTemplateService,
                                 NodeModelConfigMapper nodeModelConfigMapper, ModelCatalogMapper modelCatalogMapper,
                                 ScriptWorkflowStageMapper stageMapper, SceneMapper sceneMapper,
                                 ScriptMapper scriptMapper,
                                 EpisodeMapper episodeMapper, ObjectMapper om) {
        this.gateway = gateway;
        this.promptTemplateService = promptTemplateService;
        this.nodeModelConfigMapper = nodeModelConfigMapper;
        this.modelCatalogMapper = modelCatalogMapper;
        this.stageMapper = stageMapper;
        this.sceneMapper = sceneMapper;
        this.scriptMapper = scriptMapper;
        this.episodeMapper = episodeMapper;
        /* 用 Spring 注入的 ObjectMapper（已带项目配置：日期格式等），不自己 new，
           否则快照 JSON 的序列化口径会与全项目其它地方不一致。 */
        this.om = om;
    }

    /* ================= 模型解析 ================= */

    /** 该阶段实际要用的模型（含 keyOverride）：阶段指定 → script 节点配置 → 默认 chat */
    public record Resolved(ModelCatalog model, String keyOverride, String modelName) {
    }

    /**
     * 解析某阶段用哪个模型。优先级：阶段自身 model_code → 用户 script 节点配置 → 默认 enabled chat。
     *
     * <p>A 分支（用户已确认）：五步默认共用 script 节点，因此不配 model_code 时五步同模型；
     * 后台若要某步单独换模型，填该步的 model_code 即可，无需改代码。
     */
    public Resolved resolveModel(String userId, String stageModelCode) {
        String modelCode = stageModelCode == null ? "" : stageModelCode.trim();
        String keyOverride = null;
        NodeModelConfig nodeCfg = nodeModelConfigMapper.selectOne(new LambdaQueryWrapper<NodeModelConfig>()
                .eq(NodeModelConfig::getUserId, userId)
                .eq(NodeModelConfig::getNodeId, "script")
                .last("limit 1"));
        if (nodeCfg != null && nodeCfg.getApiKey() != null && !nodeCfg.getApiKey().isBlank()
                && !nodeCfg.getApiKey().contains("*")) {   // 掩码占位不可当真 key 出网
            keyOverride = nodeCfg.getApiKey();
        }
        ModelCatalog model;
        if (!modelCode.isEmpty()) {
            model = modelCatalogMapper.selectOne(new LambdaQueryWrapper<ModelCatalog>()
                    .eq(ModelCatalog::getModelCode, modelCode)
                    .eq(ModelCatalog::getStatus, "enabled")
                    .last("limit 1"));
        } else if (nodeCfg != null && nodeCfg.getModelId() != null && !nodeCfg.getModelId().isBlank()) {
            model = modelCatalogMapper.selectOne(new LambdaQueryWrapper<ModelCatalog>()
                    .eq(ModelCatalog::getModelCode, nodeCfg.getModelId().trim())
                    .eq(ModelCatalog::getStatus, "enabled")
                    .last("limit 1"));
        } else {
            model = null;
        }
        if (model == null) {
            /* 与老路径同款回落链：默认启用 chat → 首个 enabled chat。
               注意 8api 等环境存在**两条** is_default=1，故显式排序兜底（否则同一配置每次默认不同）。 */
            model = modelCatalogMapper.selectOne(new LambdaQueryWrapper<ModelCatalog>()
                    .eq(ModelCatalog::getModelType, "chat")
                    .eq(ModelCatalog::getStatus, "enabled")
                    .eq(ModelCatalog::getIsDefault, 1)
                    .orderByAsc(ModelCatalog::getModelCode)
                    .last("limit 1"));
            if (model == null) {
                model = modelCatalogMapper.selectOne(new LambdaQueryWrapper<ModelCatalog>()
                        .eq(ModelCatalog::getModelType, "chat")
                        .eq(ModelCatalog::getStatus, "enabled")
                        .orderByAsc(ModelCatalog::getModelCode)
                        .last("limit 1"));
            }
        }
        if (model == null) {
            throw new com.yingju.common.ApiException(400, "无可用文本模型，请先在模型配置中启用 chat 模型");
        }
        String name = model.getModelName() == null || model.getModelName().isBlank()
                ? model.getModelCode() : model.getModelName();
        return new Resolved(model, keyOverride, name);
    }

    /* ================= 阶段清单 ================= */

    /**
     * 读取**启用中**的阶段清单（按 sort_no 升序）。
     *
     * <p>🔴 返回空 = 走旧的「单次调用生成剧本」路径（本表是总开关，全部停用即回退，零代码改动）。
     */
    public List<ScriptWorkflowStage> effectiveStages() {
        List<ScriptWorkflowStage> all = stageMapper.selectList(new LambdaQueryWrapper<ScriptWorkflowStage>()
                .eq(ScriptWorkflowStage::getEnabled, 1)
                .orderByAsc(ScriptWorkflowStage::getSortNo));
        List<ScriptWorkflowStage> out = new ArrayList<>();
        for (ScriptWorkflowStage s : all) {
            /* 只认代码认识的分派逻辑；后台若插了未知 stage_code（不该发生），跳过而不是崩掉整条链路 */
            if (isKnownCode(s.getStageCode())) {
                out.add(s);
            } else {
                log.warn("[v184] 未知阶段编码已跳过 code={} name={}", s.getStageCode(), s.getStageName());
            }
        }
        return out;
    }

    private static boolean isKnownCode(String code) {
        return CODE_BRAINSTORM.equals(code) || CODE_OUTLINE.equals(code) || CODE_BEAT_SHEET.equals(code)
                || CODE_DRAFT.equals(code) || CODE_POLISH.equals(code) || CODE_CAST_PROFILE.equals(code);
    }

    /* ================= 统一的单次调用 ================= */

    /** 一次 LLM 调用结果（含计费需要的 token / 耗时 / provider） */
    public record Call(String content, int tokens, long latencyMs, String providerName) {
    }

    /**
     * 阶段产出 + 该次调用的计费元数据。
     *
     * <p>为什么把 token 一起带出来：用户要求「按 token 实收」。若编排层拿不到真实用量，
     * 就只能按字符估算（约 1.6 字符/token），长文本下会明显偏差。
     * 上游给了 totalTokens 就用真实的，没给才回落估算 —— 口径与老路径一致。
     */
    public record Stage<P>(P payload, int tokens, long latencyMs, String providerName) {
    }

    /**
     * 调一次 chat 模型。失败**直接抛异常**（由编排层统一退款/收尾），不做局部重试——
     * 五阶段是长链路，局部重试会让耗时不可控；失败可见比静默重试更重要。
     */
    private Call call(Resolved model, String prompt, String userId, String stageName) {
        ModelGatewayService.ChatResult res = gateway.invokeChat(model.model(), prompt, userId, stageName,
                model.keyOverride());
        if (!res.ok()) {
            throw new com.yingju.common.ApiException(502,
                    stageName + "失败：" + (res.reason() == null ? "LLM 调用失败" : res.reason()),
                    res.code(), res.retryAfter());
        }
        if (res.simulated()) {
            throw new com.yingju.common.ApiException(502,
                    stageName + "失败：模型「" + model.modelName() + "」为演示渠道（未配置 API Key）");
        }
        String content = res.content() == null ? "" : res.content();
        String provider = res.provider() != null && res.provider().getName() != null
                ? res.provider().getName() : "";
        int tokens = res.totalTokens() == null || res.totalTokens() <= 0
                ? (int) Math.ceil((prompt.length() + content.length()) / 1.6)
                : res.totalTokens();
        return new Call(content, tokens, res.latencyMs(), provider);
    }

    /* ================= Step0 脑洞重构 ================= */

    /**
     * Step0：把原始脑洞重构成核心概念 + 3 个走向，并**自动选定推荐走向**（用户已确认走全自动，
     * 因为任务中心没有人工拍板入口）。payload 为 null 表示模型没给出可用结构。
     */
    public Stage<Brainstorm> brainstorm(Resolved model, String userId, String logline, String background) {
        String schema = "{\"concept\":\"重构后的一句话核心概念\",\"options\":["
                + "{\"name\":\"走向名\",\"coreConflict\":\"核心冲突\",\"highlight\":\"差异化看点\",\"emotion\":\"受众情绪\"}],"
                + "\"recommended\":\"必须是上面某个走向的 name，原样复制\","
                + "\"theme\":\"主题内核一句话\",\"protagonistWant\":\"主角核心欲望\",\"protagonistFear\":\"主角最大恐惧\"}";
        String defaultPrompt = "你是资深短剧策划，擅长把一句平淡的脑洞重构为有爆款潜力的故事内核。\n"
                + "【原始脑洞】\n一句话概括：" + nz(logline) + "\n项目背景/世界观：" + nz(background) + "\n\n"
                + "请做三件事：\n"
                + "1. 把上面的脑洞重构成一个更有张力的核心概念（谁、在什么处境、想要什么、被什么阻挡），用一句话说清；\n"
                + "2. 给出 3 个**差异化明显**的故事走向（不是同一走向的三种说法），每个走向含：走向名 / 核心冲突 / 差异化看点 / 受众情绪；"
                + "并从这 3 个里挑出**最有爆款潜力**的一个，把它的走向名原样填进 recommended；\n"
                + "3. 总结主题内核（一句话）+ 主角的核心欲望 + 主角的最大恐惧。\n\n"
                + "【硬约束】\n"
                + "- 面向竖屏短剧：前 3 秒必须有钩子，人物关系要简单清晰，冲突要能在对白里直接演出来；\n"
                + "- 不要写成散文或文学评论，不要出现「探讨」「展现」「折射」这类抽象表述；\n"
                + "- 严禁 AI 套话（「复杂的人性」「命运的齿轮」「时代的洪流」等），写具体的、能拍出来的东西；\n"
                + "- 严格只返回一个 JSON 对象，禁止任何额外文字或 markdown 代码块标记，结构：" + schema;
        Map<String, String> vars = new LinkedHashMap<>();
        vars.put("logline", nz(logline));
        vars.put("background", nz(background));
        vars.put("schema", schema);
        String prompt = promptTemplateService.applyOrDefault(NODE_BRAINSTORM, defaultPrompt, vars);
        Call c = call(model, prompt, userId, "Step0 脑洞重构");
        return new Stage<>(parseBrainstorm(c.content()), c.tokens(), c.latencyMs(), c.providerName());
    }

    private Brainstorm parseBrainstorm(String raw) {
        JsonNode root = json(raw);
        if (root == null) {
            return null;
        }
        List<BrainstormOption> opts = new ArrayList<>();
        JsonNode arr = root.path("options");
        if (arr.isArray()) {
            for (JsonNode o : arr) {
                opts.add(new BrainstormOption(txt(o, "name"), txt(o, "coreConflict"),
                        txt(o, "highlight"), txt(o, "emotion")));
            }
        }
        String concept = txt(root, "concept");
        if (concept.isBlank() && opts.isEmpty()) {
            return null;
        }
        return new Brainstorm(concept, opts, txt(root, "recommended"), txt(root, "theme"),
                txt(root, "protagonistWant"), txt(root, "protagonistFear"));
    }

    /* ================= Step1 故事大纲 ================= */

    /** Step1：产出四幕骨架 + 钩子链 + 人物关系表 + 情绪曲线（纯文本，直接存快照 outline） */
    public Stage<String> outline(Resolved model, String userId, String logline, String background,
                                 String brainstormText, int total) {
        String defaultPrompt = "你是资深短剧编剧。请为这部竖屏短剧写一份完整的故事大纲。\n"
                + "【项目设定】\n一句话概括：" + nz(logline) + "\n项目背景/世界观：" + nz(background) + "\n\n"
                + "【脑洞重构结论】（必须以此为准）\n" + nz(brainstormText) + "\n\n"
                + "大纲要求（按四幕结构，共 " + total + " 集）：\n"
                + "- 第一幕（建置）：主角处境、核心关系、第一个钩子 —— 约占前 1/4 集数；\n"
                + "- 第二幕（升级）：压力层层加码、新变量不断进入、关系发生变化；\n"
                + "- 第三幕（至暗）：最大危机爆发，主角失去最重要的东西，跌到最低点；\n"
                + "- 第四幕（高潮与收束）：绝地反击、真相揭晓、情感落点与尾钩。\n"
                + "每幕都要写清：这一幕的目标、主要事件链、人物关系变化、以及幕末的大钩子。\n\n"
                + "另外必须给出：\n"
                + "1. **钩子链**：把全剧串成一串「悬念 → 揭晓 → 新悬念」，逐条列出（至少 " + total + " 条，对应每一集）；\n"
                + "2. **人物关系表**：主要角色（3-6 人）的姓名、身份、与主角的关系、各自想要什么、会怎么阻碍主角；\n"
                + "3. **情绪曲线**：从第 1 集到第 " + total + " 集，观众情绪怎么起伏（哪几集是爽点、哪几集是虐点、最高潮在第几集）。\n\n"
                + "【硬约束】\n"
                + "- 冲突驱动：每一环都必须是「人 vs 人 / 人 vs 自我 / 人 vs 处境」的具体冲突，不要写抽象主题；\n"
                + "- 严禁「从此他们过上了幸福的生活」式收尾，最后一集必须留尾钩；\n"
                + "- 篇幅 1500-3000 字，中文，条理清晰，只输出大纲本身，禁止 markdown 代码块。";
        Map<String, String> vars = new LinkedHashMap<>();
        vars.put("logline", nz(logline));
        vars.put("background", nz(background));
        vars.put("brainstorm", nz(brainstormText));
        vars.put("total", String.valueOf(total));
        String prompt = promptTemplateService.applyOrDefault(NODE_OUTLINE, defaultPrompt, vars);
        Call c = call(model, prompt, userId, "Step1 故事大纲");
        return new Stage<>(stripFence(c.content()).trim(), c.tokens(), c.latencyMs(), c.providerName());
    }

    /* ================= Step2 分集规划 ================= */

    /** Step2：切成 total 集，每集给情绪走势 / 钩子 / 核心冲突 / 简介 */
    public Stage<BeatSheet> beatSheet(Resolved model, String userId, String logline, String background,
                                      String outline, int total) {
        String schema = beatSheetSchema(total);
        String defaultPrompt = "你是短剧分集策划。请把下面的故事大纲切成 " + total + " 集，做成分集规划表（beat sheet）。\n"
                + "【项目设定】\n一句话概括：" + nz(logline) + "\n项目背景/世界观：" + nz(background) + "\n\n"
                + "【故事大纲】\n" + nz(outline) + "\n\n"
                + "对每一集，给出这五个字段：\n"
                + "- title：集标题，8-14 字，要有画面感（如「夜谈无字碑」「手环投影反杀」），严禁「第3集」这类序号拼接；\n"
                + "- emotion：本集主导情绪走势，用「压抑→小爽」这种箭头写法，标明情绪从哪里到哪里；\n"
                + "- hook：本集结尾留给下一集的具体悬念 —— 必须是一个**能拍出来的信息或事件**，不要写抽象情绪；\n"
                + "- coreConflict：本集最重要的一组对抗，必须写清「谁 vs 谁、争什么」；\n"
                + "- intro：一句话剧情简介（这一集发生了什么，供列表展示用）。\n\n"
                + "【硬约束】\n"
                + "- 情绪走势要有整体节奏：不能连续多集都是同一情绪，爽点之间必须夹压抑，最高潮放在第 " + total + " 集附近；\n"
                + "- 每条 hook 都不许重复套路（不要反复用「突然接到一个电话」这类）；推进必须带入新变量；\n"
                + "- coreConflict 要具体到能直接演出来，禁止「展现人物成长」「探讨人性」这类抽象表述；\n"
                + "- 严格只返回一个 JSON 对象，禁止任何额外文字或 markdown 代码块标记，结构：" + schema + "\n"
                + "- 必须恰好生成 " + total + " 集，episodeNo 从 1 到 " + total + " 连续，不得多不得少。";
        Map<String, String> vars = new LinkedHashMap<>();
        vars.put("logline", nz(logline));
        vars.put("background", nz(background));
        vars.put("outline", nz(outline));
        vars.put("total", String.valueOf(total));
        vars.put("schema", schema);
        String prompt = promptTemplateService.applyOrDefault(NODE_BEAT_SHEET, defaultPrompt, vars);
        Call c = call(model, prompt, userId, "Step2 分集规划");
        return new Stage<>(parseBeatSheet(c.content(), total), c.tokens(), c.latencyMs(), c.providerName());
    }

    private static String beatSheetSchema(int total) {
        return "{\"episodes\":[{\"episodeNo\":1,\"title\":\"集标题\",\"emotion\":\"压抑→小爽\","
                + "\"hook\":\"结尾悬念\",\"coreConflict\":\"谁 vs 谁、争什么\",\"intro\":\"一句话简介\"}]}"
                + "（episodes 数组必须正好 " + total + " 项）";
    }

    private BeatSheet parseBeatSheet(String raw, int total) {
        JsonNode root = json(raw);
        if (root == null) {
            return null;
        }
        JsonNode arr = root.has("episodes") && root.get("episodes").isArray()
                ? root.get("episodes") : (root.isArray() ? root : null);
        if (arr == null) {
            return null;
        }
        List<BeatEpisode> out = new ArrayList<>();
        int idx = 0;
        for (JsonNode e : arr) {
            idx++;
            int no = e.path("episodeNo").canConvertToInt() ? e.path("episodeNo").asInt() : idx;
            String title = WorkflowModels.cut(txt(e, "title"), 40);
            if (title.isBlank()) {
                title = "第" + no + "集";
            }
            out.add(new BeatEpisode(no, title, txt(e, "emotion"), txt(e, "hook"),
                    txt(e, "coreConflict"), txt(e, "intro")));
        }
        /* 容错：模型少给时不留空洞（后续按集循环会按 1..total 逐集取，缺的会走 planText 兜底） */
        return out.isEmpty() ? null : new BeatSheet(out);
    }

    /* ================= [v185] Step6 角色描绘 ================= */

    /**
     * Step6：按剧本设定产出全剧角色描绘表（角色名 + 男主角/女主角标签 + 外形描述）。
     *
     * <p>为什么放在 Step2 之后就能跑：它依赖的素材是「大纲（含人物关系表）+ 分集规划」，
     * 这两样 Step2 结束时已齐备，因此**不必等 Step3/Step4** —— 编排层把它与逐集生成并行跑，
     * 不增加整单耗时（用户要求「一起并行生成」）。
     *
     * <p>产出为什么要落进 {@code scripts.content.characterDescriptions}：资产出图侧
     * （{@code AssetService} / {@code AssetGenService}）本来就按角色名读这个字段当提示词，
     * 复用同一字段 = 本步产物无需改资产链路即可生效。
     */
    public Stage<CastSheet> castProfile(Resolved model, String userId, String logline, String background,
                                        String brainstormText, String outline, BeatSheet beats) {
        String schema = castSchema();
        /* 分集规划按行裁剪：50 集场景下逐集一行会很长；这里只是给角色「戏份与变化」作参考，
           角色名与定位的真正权威来源是大纲里的人物关系表。 */
        String beatsText = beats == null ? ""
                : WorkflowModels.clampByLines(beats.overviewText(0, 99999), 4000, 6);
        String defaultPrompt = "你是短剧的角色描绘师。请为下面这部短剧做一份角色描绘表，"
                + "它将直接作为角色立绘与资产出图的提示词。\n"
                + "【项目设定】\n一句话概括：" + nz(logline) + "\n项目背景/世界观：" + nz(background) + "\n\n"
                + "【脑洞重构结论】（人物底色必须与此一致）\n" + nz(brainstormText) + "\n\n"
                + "【故事大纲】（含人物关系表，角色名以此为准）\n" + nz(outline) + "\n\n"
                + "【分集规划】（各角色在剧中的戏份与变化）\n" + beatsText + "\n\n"
                + "请为剧中所有有名字的角色各写一条设定，字段如下：\n"
                + "- name：角色名 —— 必须与大纲/分集规划里出现的名字逐字一致，严禁改名、严禁写「男主」「她」这类代称；\n"
                + "- role：本角色在全剧中的定位，只能取这四个值之一：男主角 / 女主角 / 男配 / 女配"
                + "（全剧最多一个男主角、最多一个女主角；戏份最重的男女各一位，其余按性别归入男配/女配）；\n"
                + "- gender：男 / 女；\n"
                + "- age：年龄段（如「22-26 岁」），必须与剧情设定相符；\n"
                + "- description：一段 60-120 字的外形与气质描述，要能直接当立绘提示词用。必须写清："
                + "年龄段与身份 / 发型发色 / 五官特征 / 体型 / 服装（款式 + 颜色 + 材质）/ 气质神态 / "
                + "一件标志性物件或特征（用于多张图之间保持人物一致性）。必须贴合本剧的时代与题材。\n\n"
                + "【硬约束】\n"
                + "- 只写剧中真实出现过的角色，不要凭空添加人物；\n"
                + "- 严禁 AI 套话（「眼神深邃」「气质出众」「复杂的人性」），一律换成可画的细节；\n"
                + "- 每条的 description 都要具体到「同一个人换一张图还能画成同一个人」的程度；\n"
                + "- 主角（男主角/女主角）的描述要更详细，因为他们的资产图会反复复用；\n"
                + "- 严格只返回一个 JSON 对象，禁止任何额外文字或 markdown 代码块标记，结构：" + schema;
        Map<String, String> vars = new LinkedHashMap<>();
        vars.put("logline", nz(logline));
        vars.put("background", nz(background));
        vars.put("brainstorm", nz(brainstormText));
        vars.put("outline", nz(outline));
        vars.put("beats", beatsText);
        vars.put("schema", schema);
        String prompt = promptTemplateService.applyOrDefault(NODE_CAST_PROFILE, defaultPrompt, vars);
        Call c = call(model, prompt, userId, "Step6 角色描绘");
        return new Stage<>(parseCastSheet(c.content()), c.tokens(), c.latencyMs(), c.providerName());
    }

    private static String castSchema() {
        return "{\"characters\":[{\"name\":\"角色名\",\"role\":\"男主角\",\"gender\":\"男\","
                + "\"age\":\"22-26 岁\",\"description\":\"外形与气质描述（可直接当立绘提示词）\"}]}";
    }

    /* ================= [v192] Step6 Phase 2 · 角色描绘补漏 ================= */

    /**
     * [v192] 单次补描绘请求里最多描述多少个角色。
     *
     * <p>为什么要分批：Phase 2 的输入包含「剧本正文摘要」，输出是每个角色 60~120 字。
     * 一次性要求模型给出 40+ 条会让输出变长、**中段条目更容易被模型偷懒或截断**
     * （与 {@link WorkflowModels#clampByLines} 注释里踩过的「返回被截断」同族）。
     * 20 条一次时实测输出稳定、单次约 3~6s。
     */
    private static final int CAST_EXTRA_BATCH = 20;

    /**
     * [v192] Step6 第二遍：给「剧本里确实有名字、但第一遍没被描绘」的角色补描绘。
     *
     * <p>🔴 为什么必须有第二遍（用户报障根因，2026-10-16）：
     * 第一遍 {@link #castProfile} 的输入只有「一句话概括 + 背景 + 大纲 + 分集规划」，
     * <b>不含逐集剧本正文、也不含 {@code scenes.characters}</b>；而大纲里的「人物关系表」
     * 通常只列 5 个主要角色 → 模型遵守「只写剧中真实出现过的角色」的硬约束，
     * 就只给这 5 个写了描绘。真机实测：项目「彩运照人心」20 集 79 幕里出现 **27 个**角色名，
     * 而第一遍只描绘了 **5 个**，界面角色信息页因此有 **22 张空卡片**（用户原话「我看还有空的啊」）。
     *
     * <p>为什么不能把「全量角色名」直接塞进第一遍：第一遍在 {@code deleteEpisodesCascade}
     * 之后、逐集生成之前启动（与逐集生成**并行**），那时幕表是空的 ——
     * 它在物理上拿不到角色名。所以只能做成两遍：第一遍照旧并行跑主要角色（不增加整单耗时的关键），
     * 第二遍在逐集生成结束后按幕补漏。
     *
     * <p>为什么是**一次批量**而不是每个角色一次调用：补漏的对象多是一次性小角色
     * （警察/护士/店员同事A…），逐个调用会把成本与耗时放大 5~20 倍。
     */
    public Stage<CastSheet> castProfileForMissing(Resolved model, String userId, String logline,
                                                  String background, String outline,
                                                  List<String> missing, String scenesDigest) {
        if (missing == null || missing.isEmpty()) {
            return new Stage<>(null, 0, 0L, "");
        }
        List<CastMember> members = new ArrayList<>();
        int tokens = 0;
        long latency = 0L;
        String provider = "";
        String schema = castSchema();
        for (int from = 0; from < missing.size(); from += CAST_EXTRA_BATCH) {
            List<String> chunk = missing.subList(from, Math.min(from + CAST_EXTRA_BATCH, missing.size()));
            String nameList = String.join("、", chunk);
            String defaultPrompt = "你是短剧的角色描绘师。下面这部剧的剧本已经写完，"
                    + "现在需要为**指定的这几个角色**补写描绘表（将直接作为角色立绘与资产出图的提示词）。\n\n"
                    + "【项目设定】\n一句话概括：" + nz(logline) + "\n项目背景/世界观：" + nz(background) + "\n\n"
                    + "【故事大纲】\n" + nz(outline) + "\n\n"
                    + "【剧本正文摘要】（这些角色在剧中的实际出场，请据此写，不要凭空编造）\n"
                    + nz(scenesDigest) + "\n\n"
                    + "【本次必须描绘的角色（一个都不能少，名字逐字照抄）】\n" + nameList + "\n\n"
                    + "请为上面每一个角色各写一条设定，字段如下：\n"
                    + "- name：角色名 —— 必须是上面列表里的名字，逐字一致，严禁改名、严禁新增列表外的角色；\n"
                    + "- role：本角色在全剧中的定位，只能取这四个值之一：男主角 / 女主角 / 男配 / 女配"
                    + "（全剧最多一个男主角、最多一个女主角，戏份最重的男女各一位）；\n"
                    + "- gender：男 / 女；\n"
                    + "- age：年龄段（如「35-45 岁」），必须与剧情设定相符；\n"
                    + "- description：一段 40-100 字的外形与气质描述，要能直接当立绘提示词用。必须写清："
                    + "年龄段与身份 / 发型发色 / 五官特征 / 体型 / 服装（款式 + 颜色）/ 气质神态 / 一件标志性特征。\n\n"
                    + "【硬约束】\n"
                    + "- 这些多是戏份不多的配角，描述要**简练但具体**，不要为了凑字数写套话；\n"
                    + "- 严禁 AI 套话（「眼神深邃」「气质出众」「复杂的人性」），一律换成可画的细节；\n"
                    + "- 若某个角色在剧本里只是功能性出现（如「护士」「警察」），按剧中呈现的年龄性别与职业形象写；\n"
                    + "- 严格只返回一个 JSON 对象，禁止任何额外文字或 markdown 代码块标记，结构：" + schema;
            Map<String, String> vars = new LinkedHashMap<>();
            vars.put("logline", nz(logline));
            vars.put("background", nz(background));
            vars.put("outline", nz(outline));
            vars.put("scenes", nz(scenesDigest));
            vars.put("names", nameList);
            vars.put("schema", schema);
            String prompt = promptTemplateService.applyOrDefault(NODE_CAST_PROFILE_EXTRA, defaultPrompt, vars);
            Call c = call(model, prompt, userId, "Step6 角色描绘（补漏）");
            tokens += c.tokens();
            latency += c.latencyMs();
            if (provider.isBlank() && c.providerName() != null) {
                provider = c.providerName();
            }
            CastSheet one = parseCastSheet(c.content());
            if (one != null && one.members() != null) {
                /* ⚠️ 只收列表内的名字：模型偶尔会「顺手」多写几个大纲里的角色。
                   多收不会出错，但会让「补漏」的边界不可预测（用户按名字数卡片）。 */
                for (CastMember m : one.members()) {
                    if (m != null && m.name() != null && chunk.contains(m.name().trim())) {
                        members.add(m);
                    }
                }
            }
        }
        return new Stage<>(members.isEmpty() ? null : new CastSheet(members), tokens, latency, provider);
    }

    /**
     * [v192] 扫出项目里**幕的 characters 字段**出现过的全部角色名（按集/幕顺序去重）。
     *
     * <p>口径与前端 {@code ScriptEditPage.allCharacters}、后端
     * {@code ScriptGenService.listProjectCharacters} 严格一致 —— 三处必须同源，
     * 否则「界面卡片数」与「描绘覆盖数」又会对不上（这正是本次 bug 的来源）。
     */
    public LinkedHashSet<String> scanProjectCharacters(String projectId) {
        LinkedHashSet<String> names = new LinkedHashSet<>();
        List<Scene> scenes = listProjectScenes(projectId);
        for (Scene s : scenes) {
            for (String c : com.yingju.dto.Mappers.parseStringArray(s.getCharacters())) {
                if (c != null && !c.isBlank()) {
                    names.add(c.trim());
                }
            }
        }
        return names;
    }

    /**
     * [v192] 剧本正文摘要：只保留「目标角色出现过」的幕（含幕内正文），整体压到 maxChars 以内。
     *
     * <p>为什么要裁剪：50 集场景下全文可能 5 万字符以上，喂进 prompt 会撞上游输入上限
     * （历史踩过「返回被截断 → 第一集像没生成」）。这里只保留**目标角色出现过的幕** ——
     * 补漏的目的就是让模型看到「这些小角色在剧里干了什么」，没出现的幕对它们没有信息量。
     */
    public String buildScenesDigest(List<Scene> scenes, Set<String> targets, int maxChars) {
        if (scenes == null || scenes.isEmpty() || targets == null || targets.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        int hit = 0;
        for (Scene s : scenes) {
            List<String> cs = com.yingju.dto.Mappers.parseStringArray(s.getCharacters());
            boolean in = false;
            for (String c : cs) {
                if (c != null && targets.contains(c.trim())) {
                    in = true;
                    break;
                }
            }
            if (!in) {
                continue;
            }
            String line = "《" + nz(s.getTitle()) + "》" + nz(s.getContent()) + "\n";
            if (sb.length() + line.length() > maxChars) {
                break;
            }
            sb.append(line);
            hit++;
        }
        if (hit == 0) {
            /* 一个幕都没命中（罕见：角色名只在 characters 里、正文没提到）→
               退回「所有幕的标题 + 正文开头」，至少给模型一点上下文，好过空串。 */
            for (Scene s : scenes) {
                String line = "《" + nz(s.getTitle()) + "》" + WorkflowModels.cut(nz(s.getContent()), 120) + "\n";
                if (sb.length() + line.length() > maxChars) {
                    break;
                }
                sb.append(line);
            }
        }
        return sb.toString().trim();
    }

    /** 按集号 + 幕号升序取全项目幕（与前端展示顺序一致）。 */
    public List<Scene> listProjectScenes(String projectId) {
        List<Episode> eps = episodeMapper.selectList(new LambdaQueryWrapper<Episode>()
                .eq(Episode::getProjectId, projectId)
                .orderByAsc(Episode::getEpisodeNo));
        if (eps.isEmpty()) {
            return new ArrayList<>();
        }
        List<String> epIds = new ArrayList<>();
        for (Episode e : eps) {
            epIds.add(e.getId());
        }
        return sceneMapper.selectList(new LambdaQueryWrapper<Scene>()
                .in(Scene::getEpisodeId, epIds)
                .orderByAsc(Scene::getSceneNo));
    }

    /* ================= [v192] 角色描绘对账（清幽灵键） ================= */

    /**
     * [v192] 把 {@code characterDescriptions} / {@code characterRoles} **对账**到给定角色名集合。
     *
     * <p>🔴 为什么必须做（用户报障根因之二）：
     * 原来两个字段都是**只增不删的按键合并**（全项目 grep 确认零删除逻辑）。
     * 而剧本重新生成会 {@code deleteEpisodesCascade} 换掉全部集/幕 →
     * 上一轮角色的描述却**永久留在 scripts.content 里**成为幽灵键。
     * 真机实测：「彩运照人心」的 12 条描述里有 **7 条**（林小满/胡大昌/胡德贵/胡苗/苏蔓/苏薇/雷哥）
     * 在当前 79 幕里**一个都不存在**。
     *
     * <p>为什么按「幕里出现过的名字」裁剪是安全的：前端角色信息页只渲染
     * {@code scenes.characters} 里出现过的名字（{@code ScriptEditPage.allCharacters}），
     * 所以「不在幕里的描述」用户**永远看不到、也永远改不了** —— 它们只贡献脏数据
     * （并随每轮生成滚大）。用户 2026-10-16 明确选择「清幽灵键 + 重新生成时重置」。
     *
     * <p>⚠️ 只在**整单成功收尾**时调用，不在增量写入路径（每生成一条就落库）里调用 ——
     * 后者会在「第 1 集刚写完、其余 19 集还没写」的中途拿残缺的角色集合去裁剪，
     * 把还没被生成到的角色描述一起删掉。
     *
     * @param keep            保留名单（当前幕里出现过的角色名）
     * @param extra           第二遍补描绘的产物（可为 null = 补漏失败，只做裁剪）
     */
    public void reconcileCastProfiles(String projectId, Set<String> keep, CastSheet extra, Date now) {
        if (keep == null || keep.isEmpty()) {
            /* keep 为空 = 幕里没扫到任何角色名（异常态，不该发生）。
               此时**什么都不做** —— 裁剪成空会把用户/上轮的描述全删光，风险远大于收益。 */
            return;
        }
        synchronized (CAST_WRITE_LOCK) {
            ObjectNode content = loadScriptContent(projectId);
            ObjectNode cd = rebuildFiltered(content.get("characterDescriptions"), keep);
            ObjectNode cr = rebuildFiltered(content.get("characterRoles"), keep);
            if (extra != null) {
                for (Map.Entry<String, String> e : extra.descMap().entrySet()) {
                    if (keep.contains(e.getKey())) {
                        cd.put(e.getKey(), e.getValue());
                    }
                }
                for (Map.Entry<String, String> e : extra.roleMap().entrySet()) {
                    if (keep.contains(e.getKey())) {
                        cr.put(e.getKey(), e.getValue());
                    }
                }
            }
            content.set("characterDescriptions", cd);
            content.set("characterRoles", cr);
            saveScriptContent(projectId, content, now);
        }
    }

    /**
     * [v192] 按 keepNames 过滤并**保持 keepNames 的顺序**重建对象。
     *
     * <p>为什么不用 {@code ObjectNode.retain()}：那会保留旧 JSON 的键序，
     * 而旧序里混着幽灵键被删后留下的空位 —— 角色卡片的顺序会变得不可预测。
     * 这里以 keepNames（= 幕的出现顺序）为准重排，与界面排序口径一致。
     */
    private static ObjectNode rebuildFiltered(JsonNode src, Set<String> keepNames) {
        ObjectNode out = OM_FACTORY.objectNode();
        if (src == null || !src.isObject()) {
            return out;
        }
        for (String n : keepNames) {
            JsonNode v = src.get(n);
            if (v != null && !v.isNull() && !v.asText("").isBlank()) {
                out.put(n, v.asText());
            }
        }
        return out;
    }

    private static final com.fasterxml.jackson.databind.node.JsonNodeFactory OM_FACTORY =
            com.fasterxml.jackson.databind.node.JsonNodeFactory.instance;

    private CastSheet parseCastSheet(String raw) {
        JsonNode root = json(raw);
        if (root == null) {
            return null;
        }
        JsonNode arr = root.has("characters") && root.get("characters").isArray()
                ? root.get("characters") : (root.isArray() ? root : null);
        if (arr == null) {
            return null;
        }
        List<CastMember> out = new ArrayList<>();
        for (JsonNode e : arr) {
            /* name 必须能对上剧本里的角色名（资产侧按名字匹配），description 为空则这条没有意义
               —— 两者任一为空直接丢弃，不要让空描述把资产提示词洗成空串。 */
            String name = WorkflowModels.cut(txt(e, "name"), 40).trim();
            String desc = WorkflowModels.cut(txt(e, "description"), 600).trim();
            if (name.isBlank() || desc.isBlank()) {
                continue;
            }
            out.add(new CastMember(name, txt(e, "role"), txt(e, "gender"),
                    WorkflowModels.cut(txt(e, "age"), 24).trim(), desc));
        }
        return out.isEmpty() ? null : new CastSheet(out);
    }

    /* ================= Step3 单集初稿 ================= */

    /**
     * Step3：写某一集的完整分镜拍摄脚本初稿（返回该集的幕列表；JSON 与 Step4 同结构，
     * 只是精修四产物字段为空）。
     */
    public Stage<WEp> draft(Resolved model, String userId, String logline, String background, String outline,
                            BeatSheet beats, int episodeNo, int total) {
        String plan = beats == null ? "" : beats.planText(episodeNo);
        String characters = beats == null ? "" : beats.overviewText(episodeNo, 2);
        String schema = episodeSchema(episodeNo, false);
        /* 【必须处理】大纲按行预算裁剪：50 集场景下「钩子链」逐集一行会到 5000+ 字，
           输入过长会挤占输出预算导致返回被截断（实测踩过「第一集像没生成」）。
           这里把大纲压到 1800 字以内，保留当前集附近的分集规划（overviewText 已按 radius 精简）。 */
        String outlineClamped = WorkflowModels.clampByLines(outline, 1800, 12);
        String defaultPrompt = "你是竖屏短剧编剧。请写第 " + episodeNo + " 集的**完整分镜拍摄脚本初稿**。\n"
                + "【项目设定】\n一句话概括：" + nz(logline) + "\n项目背景/世界观：" + nz(background) + "\n\n"
                + "【全剧大纲摘要】\n" + outlineClamped + "\n\n"
                + "【本集规划】（必须严格按此展开，不得改剧情走向）\n" + plan + "\n"
                + "【全剧分集节奏（本集要与之连贯，不要抢后面集的戏）】\n" + characters + "\n\n"
                + "每一幕都要写成：一行场景标注 + 若干行内容。内容行只有两种写法，务必分清：\n\n"
                + "写法 A（对白）：角色名：台词\n"
                + "    · 角色名后面必须有冒号，且角色名要前后一致；\n"
                + "    · 正确：林测：我不是来篡改历史的\n"
                + "    · 错误：林测 我不是来篡改历史的（缺冒号 → 会被当成动作，不配音）\n\n"
                + "写法 B（动作/画面）：△ [镜头标注] 内容\n"
                + "    · **镜头标注的方括号后不要写冒号**，直接跟内容；\n"
                + "    · 正确：△ [特写] 他攥紧的拳头微微发抖\n"
                + "    · 错误：△ [特写]：他攥紧的拳头微微发抖（方括号后的冒号会让这一行被误判成对白）\n"
                + "    · 镜头标注用：特写 / 近景 / 中景 / 全景 / 俯拍 / 跟拍 / 推镜 等\n\n"
                + "另外，每一幕都要给出 sceneNo（幕号）、title（幕标题）、"
                + "**place（场景地点）**、dn（日或夜）、io（内或外）、"
                + "chars（本幕出场角色数组）、props（本幕用到的道具数组）。\n\n"
                + "**这四个字段的取值必须严格照下面写，不要自创：**\n"
                + "- `dn`：**只能填「日」或「夜」两个字之一**。判断依据是这一幕的剧情发生在白天还是夜晚 ——\n"
                + "  正文里出现「深夜」「晚上」「路灯」「月光」「打烊」「凌晨」等就是「夜」；\n"
                + "  出现「中午」「上午」「白天」「阳光」等就是「日」。**不要一律填「日」。**\n"
                + "- `io`：**只能填「内」或「外」两个字之一**，表示室内还是室外 ——\n"
                + "  出租屋 / 店里 / 办公室 / 车里 / 大厅 →「内」；街道 / 巷口 / 站台 / 门口 / 路上 →「外」。\n"
                + "- `place`：**这一幕发生的具体地点名**（4-12 字，能当地名用），"
                + "必须与 dn/io 自洽（写「内」就不能填「街口」）。\n"
                + "  · 要写**地方**，不要写**事件**：正确「老街面馆」「城中村出租屋」；"
                + "错误「一碗面的良心价」「她撕了欠条」（那是 title 的写法）。\n"
                + "  · **同一个地点在多幕里必须用完全相同的名字**（这一幕叫「老街面馆」，"
                + "下一幕同一个店就不要写「面馆门口」或「张记面店」）—— 场地资产靠它去重出图。\n"
                + "- `title`：叙事标题（这一幕**发生了什么**），与 place 明确区分。\n\n"
                + "【硬约束】\n"
                + "- 本集 3-5 幕，每幕都要有：明确的场景地点与时段、至少一行动作推进、至少一句有信息量的对白；\n"
                + "- 对白要有性格：每个角色的用词、句长、口头禅必须能区分开，严禁全角色一个腔调；\n"
                + "- 每幕结尾都要留一个小的悬置感，最后一幕结尾必须把本集规划里的悬念钩子演出来；\n"
                + "- chars 与 props 必须真的出现在本幕 content 里，没用上的不要塞；\n"
                + "- 严禁 AI 套话：「他微笑着说」「她眼中闪过一丝复杂」「空气中弥漫着」「时间仿佛静止了」这类一律不许出现 —— 要写具体动作、具体物件、具体的话；\n"
                + "- 每幕 300-600 字，中文；严格只返回一个 JSON 对象，禁止 markdown 代码块、禁止任何解释，结构：" + schema;
        Map<String, String> vars = new LinkedHashMap<>();
        vars.put("logline", nz(logline));
        vars.put("background", nz(background));
        vars.put("outline", outlineClamped);
        vars.put("episodePlan", plan);
        vars.put("characters", characters);
        vars.put("episodeNo", String.valueOf(episodeNo));
        vars.put("sceneCount", "3-5");
        vars.put("schema", schema);
        String prompt = promptTemplateService.applyOrDefault(NODE_DRAFT, defaultPrompt, vars);
        Call c = call(model, prompt, userId, "Step3 第" + episodeNo + "集初稿");
        List<WEp> eps = parseEpisodeJson(c.content(), episodeNo, false);
        return new Stage<>(eps.isEmpty() ? null : eps.get(0), c.tokens(), c.latencyMs(), c.providerName());
    }

    /* ================= Step4 剧本精修 ================= */

    /** Step4：精修某一集，并产出分场摘要 / 场末状态 / 拍摄提示 / 对白整理 */
    public Stage<WEp> polish(Resolved model, String userId, String logline, String background,
                             BeatSheet beats, int episodeNo, WEp draft) {
        String plan = beats == null ? "" : beats.planText(episodeNo);
        String schema = episodeSchema(episodeNo, true);
        String draftJson;
        try {
            draftJson = episodeToJson(draft, false);
        } catch (Exception e) {
            draftJson = "";
        }
        String defaultPrompt = "你是剧本医生，职责是给初稿做**外科手术式的精修**，不是重写。\n"
                + "【项目设定】\n一句话概括：" + nz(logline) + "\n项目背景/世界观：" + nz(background) + "\n\n"
                + "【本集规划】（剧情走向不得改动）\n" + plan + "\n\n"
                + "【待精修的本集初稿】\n" + draftJson + "\n\n"
                + "请先在心里完成这几件事，再按下方 JSON 结构返回结果：\n"
                + "- 删掉所有冗余：重复的信息、可删的过场、不推进剧情的描写；\n"
                + "- 修掉 OOC：任何与角色性格/动机不符的言行，改成符合他的说法；\n"
                + "- 强化钩子：把本集结尾的悬念改得更狠、更具体；\n"
                + "- 把苍白的地方换成具体动作或具体物件，删掉一切 AI 套话。\n\n"
                + "⚠️ 精修后的 content 必须保持与初稿完全一致的格式，**尤其注意**：\n"
                + "- 对白行写「角色名：台词」（角色名后必须有冒号）；\n"
                + "- 动作行写「△ [镜头标注] 内容」—— **方括号后不要写冒号**，否则会被下游程序误判成对白。\n\n"
                + "JSON 结构（严格只返回这个对象，字段名与层级不能改）：\n" + schema + "\n\n"
                + "【硬约束】\n"
                + "- 剧情走向、幕数一律不得改动，你只做「除冗余 / 修 OOC / 补钩子 / 换具体」；\n"
                /* [v193-需求1] 精修必须原样保留 dn/io/place：初稿已按真实剧情判过日夜内外，
                   精修若不提这三个字段，模型会顺手把 place 删掉 / 把 dn 统一成「日」，
                   把初稿的判断白做一遍（实测 dn 失修就是这个模式）。 */
                + "- **`dn`（日/夜）、`io`（内/外）、`place`（地点）三个字段必须原样沿用初稿**，"
                + "不得改写、不得删除、不得统一成同一个值；\n"
                + "- summary 每幕一句，写这一幕实际发生了什么（信息推进），不要复述画面；\n"
                + "- dialogues 只列本集推动剧情的关键对白（5-10 条），每条含 speaker 与 line；\n"
                + "- 中文，禁止 markdown 代码块、禁止解释你改了什么（改动点直接体现在成品里）。";
        Map<String, String> vars = new LinkedHashMap<>();
        vars.put("logline", nz(logline));
        vars.put("background", nz(background));
        vars.put("episodePlan", plan);
        vars.put("draft", draftJson);
        vars.put("episodeNo", String.valueOf(episodeNo));
        vars.put("schema", schema);
        String prompt = promptTemplateService.applyOrDefault(NODE_POLISH, defaultPrompt, vars);
        Call c = call(model, prompt, userId, "Step4 第" + episodeNo + "集精修");
        List<WEp> eps = parseEpisodeJson(c.content(), episodeNo, true);
        return new Stage<>(eps.isEmpty() ? null : eps.get(0), c.tokens(), c.latencyMs(), c.providerName());
    }

    /* ================= JSON 工具 ================= */

    private static String episodeSchema(int episodeNo, boolean polish) {
        /* [v193-需求1] dn/io 补上**取值与示例**，place 新增。
           为什么 dn/io 必须给示例：原 schema 只写 `"dn":"日或夜"`（字段名里带说明），
           prompt 也只列了字段名「dn（日或夜）、io（内或外）」，**零示例、零枚举** →
           实测「彩运照人心」77 幕里 76 幕落到 day/outdoor（normDayNight 只认「夜/晚/night」，
           其余一律 day；normIndoorOutdoor 只认「内/indoor」，其余一律 outdoor），
           而正文里明明有 15 幕写到「夜」、21 幕写到「灯」。
           现改为给出**必须逐字照抄的二选一枚举**，把误判空间压到 0。 */
        String scene = "{\"sceneNo\":1,\"title\":\"幕标题（叙事标题，如「她撕了那张欠条」）\","
                + "\"place\":\"场景地点（具体地名，如「老街面馆」「城中村出租屋」「医院急诊大厅」）\","
                + "\"dn\":\"日\",\"io\":\"内\","
                + "\"chars\":[\"角色\"],\"props\":[\"道具\"],\"content\":\"幕内容（对白行写「角色名：台词」，"
                + "动作行写「△ [镜头标注] 内容」且方括号后不带冒号）\""
                + (polish ? ",\"summary\":\"本幕信息推进摘要\",\"dialogues\":[{\"speaker\":\"角色\",\"line\":\"台词\"}]" : "")
                + "}";
        return "{\"episodes\":[{\"episodeNo\":" + episodeNo
                + ",\"title\":\"集标题\",\"logline\":\"一句话简介\",\"coreConflict\":\"核心冲突\","
                + "\"positioning\":\"剧集定位\",\"scenes\":[" + scene + "]}]"
                + (polish ? "，另外在 JSON 顶层加 endState（本集场末状态）与 shootNotes（本集拍摄提示）"
                : "");
    }

    /** 容错解析（与 ScriptGenService.parseScriptJson 同策略：剥 think / 剥围栏 / 取 JSON 主体 / 截断补全） */
    private JsonNode json(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String s = FENCE_ANY.matcher(THINK_BLOCK.matcher(raw).replaceAll("")).replaceAll("").trim();
        int start = s.indexOf('{');
        int end = s.lastIndexOf('}');
        if (start < 0 || end < 0 || end <= start) {
            start = s.indexOf('[');
            end = s.lastIndexOf(']');
            if (start < 0 || end < 0 || end <= start) {
                return null;
            }
        }
        String body = s.substring(start, end + 1);
        try {
            return om.readTree(body);
        } catch (Exception e1) {
            /* 截断回退：定位最后一个 "}," 补齐。长输出被截断是本项目实测过的常态。 */
            int lastClose = body.lastIndexOf("},");
            if (lastClose > 0) {
                try {
                    return om.readTree(body.substring(0, lastClose + 1) + "]}");
                } catch (Exception ignored) {
                    return null;
                }
            }
            return null;
        }
    }

    /**
     * 解析 Step3/Step4 的集 JSON。
     *
     * <p>🔴 必须做的两件事：
     * <ol>
     *   <li><b>按 episodeNo 取值</b>，而不是取数组第 0 项 —— 模型有时会把整集编号写错
     *       （比如总爱返回 1），只认目标集号能避免「第 5 集的调用返回了第 1 集内容」这种串戏；</li>
     *   <li><b>动作行冒号体检</b>：content 里出现「△ [xx]：」时打 warn 日志。
     *       这条不自动改写（自动改会破坏表达），但要让它**可见** —— 否则分镜静默把动作当对白配音，
     *       现象是「配音里念出了动作描写」，排查起来极难。</li>
     * </ol>
     */
    private List<WEp> parseEpisodeJson(String raw, int wantNo, boolean polish) {
        JsonNode root = json(raw);
        if (root == null) {
            return List.of();
        }
        JsonNode arr = root.has("episodes") && root.get("episodes").isArray()
                ? root.get("episodes") : (root.isArray() ? root : null);
        if (arr == null || arr.isEmpty()) {
            return List.of();
        }
        String topEnd = polish ? txt(root, "endState") : "";
        String topShoot = polish ? txt(root, "shootNotes") : "";
        List<WEp> out = new ArrayList<>();
        int idx = 0;
        for (JsonNode e : arr) {
            idx++;
            int no = e.path("episodeNo").canConvertToInt() ? e.path("episodeNo").asInt() : idx;
            List<WSc> scenes = new ArrayList<>();
            JsonNode rawScenes = e.path("scenes");
            if (rawScenes.isArray()) {
                int i = 0;
                for (JsonNode sc : rawScenes) {
                    i++;
                    String content = nz(sc.path("content").asText());
                    warnIfActionColon(content, wantNo);
                    List<String> dlg = new ArrayList<>();
                    JsonNode d = sc.path("dialogues");
                    if (d.isArray()) {
                        for (JsonNode x : d) {
                            String spk = txt(x, "speaker");
                            String line = x.isTextual() ? x.asText() : txt(x, "line");
                            if (!line.isBlank()) {
                                dlg.add((spk.isBlank() ? "" : spk + "：") + line);
                            }
                        }
                    }
                    String summary = txt(sc, "summary");
                    /* 模型偶发把 summary/endState/shootNotes 写在顶层而不是幕里 → 逐幕回填顶层值，
                       保证四个精修产物不因层级错误而整体丢失 */
                    scenes.add(new WSc(
                            sc.path("sceneNo").canConvertToInt() ? sc.path("sceneNo").asInt() : i,
                            WorkflowModels.cut(txt(sc, "title"), 40),
                            /* [v193-需求1] place 显式地名；老模板/模型漏给时留空
                               （落库为 NULL，读取侧回落 title，行为与改动前一致） */
                            WorkflowModels.cut(txt(sc, "place"), 60),
                            WorkflowModels.cut(txt(sc, "dn"), 2),
                            WorkflowModels.cut(txt(sc, "io"), 2),
                            toStrings(sc.path("chars")),
                            toStrings(sc.path("props")),
                            content, summary, topEnd, topShoot,
                            polish && !dlg.isEmpty() ? dlg : List.of()));
                }
            }
            /* 顶层也给了 dialogues（整集级） → 归到最后一幕上，不丢数据 */
            if (polish && !scenes.isEmpty()) {
                JsonNode topDlg = e.path("dialogues");
                if (topDlg.isArray() && scenes.get(scenes.size() - 1).dialogues().isEmpty()) {
                    List<String> all = new ArrayList<>();
                    for (JsonNode x : topDlg) {
                        String spk = txt(x, "speaker");
                        String line = x.isTextual() ? x.asText() : txt(x, "line");
                        if (!line.isBlank()) {
                            all.add((spk.isBlank() ? "" : spk + "：") + line);
                        }
                    }
                    if (!all.isEmpty()) {
                        WSc last = scenes.get(scenes.size() - 1);
                        scenes.set(scenes.size() - 1, new WSc(last.sceneNo(), last.title(), last.place(),
                                last.dn(), last.io(), last.chars(), last.props(), last.content(),
                                last.summary(), last.endState(), last.shootNotes(), all));
                    }
                }
            }
            out.add(new WEp(no, WorkflowModels.cut(txt(e, "title"), 40), txt(e, "logline"),
                    txt(e, "coreConflict"), txt(e, "positioning"), scenes));
        }
        /* 优先返回目标集号那一集；找不到再退回第一项（模型编号离谱时的兜底，聊胜于无） */
        for (WEp e : out) {
            if (e.episodeNo() == wantNo) {
                return List.of(e);
            }
        }
        log.warn("[v184] 返回内容不含目标集号 want={} got={}", wantNo, out.get(0).episodeNo());
        return List.of(out.get(0));
    }

    private void warnIfActionColon(String content, int episodeNo) {
        if (content == null || content.isBlank()) {
            return;
        }
        for (String line : content.split("\\r?\\n")) {
            Matcher m = ACTION_COLON.matcher(line);
            if (m.find()) {
                log.warn("[v184] 第{}集动作行误带冒号（会被下游判成对白）: {}", episodeNo,
                        line.length() > 60 ? line.substring(0, 60) : line);
            }
        }
    }

    /** 把一集序列化成 JSON（喂给 Step4 当输入） */
    private String episodeToJson(WEp e, boolean withPolishFields) {
        ObjectNode root = om.createObjectNode();
        ArrayNode eps = root.putArray("episodes");
        ObjectNode o = eps.addObject();
        o.put("episodeNo", e.episodeNo());
        o.put("title", nz(e.title()));
        o.put("logline", nz(e.logline()));
        o.put("coreConflict", nz(e.coreConflict()));
        o.put("positioning", nz(e.positioning()));
        ArrayNode scs = o.putArray("scenes");
        for (WSc s : (e.scenes() == null ? List.<WSc>of() : e.scenes())) {
            ObjectNode so = scs.addObject();
            so.put("sceneNo", s.sceneNo());
            so.put("title", nz(s.title()));
            /* [v193-需求1] place 一并回传给 Step4（精修要保留地点，不能丢） */
            so.put("place", nz(s.place()));
            so.put("dn", nz(s.dn()));
            so.put("io", nz(s.io()));
            ArrayNode ch = so.putArray("chars");
            for (String c : (s.chars() == null ? List.<String>of() : s.chars())) {
                ch.add(c);
            }
            ArrayNode pr = so.putArray("props");
            for (String p : (s.props() == null ? List.<String>of() : s.props())) {
                pr.add(p);
            }
            so.put("content", nz(s.content()));
            if (withPolishFields) {
                so.put("summary", nz(s.summary()));
            }
        }
        return root.toString();
    }

    /* ================= 落库 ================= */

    /**
     * 用 Step3/Step4 的结果替换某一集的幕（幂等：先删该集旧幕再插）。
     *
     * <p>🔴 dialogues 列必须是 **JSON 数组** [{"speaker","line"}] —— 这是导入链路
     * （{@code ScriptImportService.dialoguesJson}）定下的格式，写成纯文本会让下游解析不到。
     * summary / endState / shootNotes / dialogues 四个列正是本技能 Step4 的产物落点，
     * 且改造前实测 127 幕里三列全空 —— 不存在覆盖用户数据的风险。
     */
    public void replaceScenes(String episodeId, WEp ep, Date now) {
        sceneMapper.delete(new LambdaQueryWrapper<Scene>().eq(Scene::getEpisodeId, episodeId));
        for (WSc s : (ep.scenes() == null ? List.<WSc>of() : ep.scenes())) {
            Scene r = new Scene();
            r.setId(Secure.uuid());
            r.setEpisodeId(episodeId);
            r.setSceneNo(s.sceneNo());
            r.setTitle(nz(s.title()));
            /* [v193-需求1] 地点单独落一列，不再让下游拿「叙事标题」当地名。
               空值写 NULL（不是 ""）—— 读取侧兼容判据是「place 为空 → 回落 title」，
               写 "" 会让 isBlank 判定也成立但 StringUtils 系列的 `!= null` 判定失效，故统一 NULL。 */
            r.setPlace(blankToNull(s.place()));
            /* Mappers.normDayNight/IndoorOutdoor 已保证返回非空（归一化失败时给默认中文），
               这里只做「结果为空再兜底」的一层保险，故用普通判空而不是两参 nz。 */
            String dn = Mappers.normDayNight(s.dn());
            r.setDayNight(dn == null || dn.isBlank() ? "day" : dn);
            String io = Mappers.normIndoorOutdoor(s.io());
            r.setIndoorOutdoor(io == null || io.isBlank() ? "outdoor" : io);
            r.setSummary(nz(s.summary()));
            r.setCharacters(stringify(s.chars()));
            r.setProps(stringify(s.props()));
            r.setContent(nz(s.content()));
            r.setEndState(nz(s.endState()));
            r.setShootNotes(nz(s.shootNotes()));
            r.setDialogues(dialoguesJson(s.dialogues()));
            r.setCreatedAt(now);
            r.setUpdatedAt(now);
            sceneMapper.insert(r);
        }
    }

    private String dialoguesJson(List<String> lines) {
        /* [v184-fix] 空对白必须写 `[]` 而不是 `""` —— `scenes.dialogues` 是 MySQL **JSON 列**，
           空字符串不是合法 JSON，会抛：
             Data truncation: Invalid JSON text: "The document is empty." at position 0
           整个事务回滚（实测跑五阶段时 Step3 写幕直接 500，父/子任务全 failed）。
           这也是既有约定：`ScriptImportService.dialoguesJson()` 空数组返回 `[]`，
           `ScriptGenService.stringifyList()` 对 null 也返回 `[]`。 */
        if (lines == null || lines.isEmpty()) {
            return "[]";
        }
        ArrayNode arr = om.createArrayNode();
        for (String ln : lines) {
            if (ln == null || ln.isBlank()) {
                continue;
            }
            ObjectNode o = arr.addObject();
            int c = ln.indexOf('：');
            if (c < 0) {
                c = ln.indexOf(':');
            }
            if (c > 0) {
                o.put("speaker", ln.substring(0, c).trim());
                o.put("line", ln.substring(c + 1).trim());
            } else {
                o.put("speaker", "");
                o.put("line", ln.trim());
            }
        }
        return arr.isEmpty() ? "" : arr.toString();
    }

    /**
     * 把 Step0 结果回写项目（一句话梗概 + 剧情背景/世界观）。
     *
     * <p>🔴 [v185 修复] 原实现有两个真 bug：
     * <ol>
     *   <li><b>滚雪球</b>：拼接时把**当前 {@code project.background}** 当作「用户原始输入」再拼一遍，
     *       而调用方传进来的（以及 {@code project} 上的）值**已经包含上一轮 AI 结果**
     *       → 每生成一次就累积一段。实测「测试项目123」从 30 字涨到 1051 字，堆了 4 份重复的
     *       「【选定走向】…」（用户原话虽被保留在首行，但表单里每跑一次就多一大坨）。</li>
     *   <li><b>覆盖用户原话</b>：{@code logline} 被直接写成 AI 的 concept + 走向名，
     *       用户自己写的一句话梗概被冲掉（实测原文在 logline 里已不可见）。</li>
     * </ol>
     *
     * <p>🔴 修复口径（用户明确要求「同时保留用户第一个新建项目输入的一句话梗概和剧情背景世界观」）：
     * <ul>
     *   <li>{@code projects.logline_original} / {@code background_original} = **只存用户原始输入，
     *       本方法永不写入**（真正的落点在 {@code ProjectService.create/update}）；</li>
     *   <li>{@code projects.logline} / {@code background} = 用户原话 + **本轮** AI 走向，
     *       <b>每轮整体重建</b>（不是追加）—— 大模型要世界观细节，故保留合并值；</li>
     *   <li>AI 走向同时以 {@code scripts.content.brainstorm} 单独留档，前端在输入框下方
     *       以只读区展示（这样用户编辑框里永远只有自己的原话，不会被 AI 内容污染）。</li>
     * </ul>
     *
     * @param originalLogline    用户原始一句话梗概（**不是**当前 project.logline）
     * @param originalBackground 用户原始背景（**不是**当前 project.background）
     */
    public void applyBrainstormToProject(Project p, Brainstorm b, String originalLogline, String originalBackground) {
        if (p == null || b == null) {
            return;
        }
        BrainstormOption picked = b.picked();
        /* 🔴 基准**只取入参**（调用方从 *_original 列读出），**绝不回落到当前值**。
           踩过的坑：原先这里写成「original 为空则 stripAiSections(当前值)」兜底，
           但 `projects.logline` 可能已被上一轮 AI **整列覆盖、且不含任何可识别标记**
           （实测「测试项目123」的 logline 就是 AI 的「概念（走向名）」，strip 剥不掉东西）
           → 兜底值 = AI 产物 → 下面的「沉淀进 original 列」会把 AI 内容**永久固化成用户原话**，
           此后每轮都以 AI 产物为基准，越跑越偏。
           现在的口径：没有原话就用 AI 的 concept 当展示值（模型输入需要非空），
           但**不往 original 列写任何东西** —— 沉淀用户原话只能由 ProjectService 做。 */
        String baseLogline = nz(originalLogline).trim();
        String baseBackground = nz(originalBackground).trim();

        /* ===== 一句话梗概：用户原话打底 + 本轮走向名 ===== */
        String concept = nz(b.concept()).trim();
        StringBuilder logline = new StringBuilder();
        if (!baseLogline.isBlank()) {
            logline.append(baseLogline);
        } else if (!concept.isBlank()) {
            logline.append(concept);
        }
        if (picked != null && !nz(picked.name()).isBlank()) {
            logline.append("（").append(picked.name().trim()).append("）");
        }
        if (logline.length() > 0) {
            /* **覆盖写**（不是追加）：保证「一句梗概」永远只有一行，不随生成次数变长 */
            p.setLogline(WorkflowModels.cut(logline.toString(), 500));
        }

        /* ===== 剧情背景 / 世界观：用户原话 + 本轮 AI 设定（整体重建） ===== */
        StringBuilder bg = new StringBuilder();
        if (!baseBackground.isBlank()) {
            bg.append(baseBackground).append('\n');
        }
        if (picked != null) {
            bg.append("【选定走向】").append(nz(picked.name())).append('\n')
                    .append("核心冲突：").append(nz(picked.coreConflict())).append('\n')
                    .append("差异化看点：").append(nz(picked.highlight())).append('\n');
        }
        if (!nz(b.theme()).isBlank()) {
            bg.append("主题内核：").append(b.theme().trim()).append('\n');
        }
        if (!nz(b.protagonistWant()).isBlank()) {
            bg.append("主角核心欲望：").append(b.protagonistWant().trim()).append('\n');
        }
        if (!nz(b.protagonistFear()).isBlank()) {
            bg.append("主角最大恐惧：").append(b.protagonistFear().trim()).append('\n');
        }
        if (bg.length() > 0) {
            p.setBackground(WorkflowModels.cut(bg.toString(), 4000));
        }
        /* 把「用户原始输入」沉淀进 original 列（幂等）—— 仅当入参**确实带了原话**时才写。
           老项目第一次再生成时把原话固化下来，此后即使用户清空表单也能恢复。
           ⚠️ 不要改成「拿 baseLogline 兜底写」：baseLogline 现在必然来自 original 列本身，
           写它没有意义；而历史版本曾用「当前值」兜底，那会把 AI 产物固化成用户原话。 */
        if (nz(p.getLoglineOriginal()).isBlank() && !baseLogline.isBlank()) {
            p.setLoglineOriginal(WorkflowModels.cut(baseLogline, 500));
        }
        if (nz(p.getBackgroundOriginal()).isBlank() && !baseBackground.isBlank()) {
            p.setBackgroundOriginal(WorkflowModels.cut(baseBackground, 2000));
        }
    }

    /**
     * [v185] 从「用户原话 + AI 走向」的合并值里剥掉 AI 段，只留用户原话。
     *
     * <p>实现已提到 {@link WorkflowModels#stripAiSections(String)} 共用（{@code ProjectService}
     * 保存项目表单时也要用同一口径），此处保留薄封装是为了不改动本类内的既有调用点。
     */
    private String stripAiSections(String raw) {
        return WorkflowModels.stripAiSections(raw);
    }

    /** Step2 规划回写剧集：coreConflict=核心冲突 / positioning=情绪走势 / logline=悬念钩子。
     *  ⚠️ 语义说明：前端「剧集定位」原先存的是「开篇穿越+救驾钩子」这类功能定位，
     *  这里改为存**情绪走势**（技能 Step2 的产物）。两者都是「这一集是什么调性」的短标签，
     *  语义可容纳；若后续要严格区分，再加列（本次零 DDL）。 */
    public void applyBeatToEpisode(Episode row, BeatEpisode b) {
        if (row == null || b == null) {
            return;
        }
        row.setTitle(nz(b.title()).isBlank() ? nz(row.getTitle()) : b.title());
        row.setCoreConflict(nz(b.coreConflict()));
        row.setPositioning(nz(b.emotion()));
        row.setLogline(nz(b.hook()).isBlank() ? nz(b.intro()) : b.hook());
    }

    /** 快照 outline 落盘：把 Step1 大纲写进 scripts.content.outline（JSON 列，塞字段不破坏结构） */
    public void writeOutlineSnapshot(String projectId, String outline, String brainstormText,
                                     BeatSheet beats, Date now) {
        Script script = scriptMapper.selectById(projectId);
        ObjectNode content;
        try {
            content = script != null && script.getContent() != null && !script.getContent().isBlank()
                    ? (ObjectNode) om.readTree(script.getContent()) : om.createObjectNode();
        } catch (Exception e) {
            content = om.createObjectNode();
        }
        if (outline != null && !outline.isBlank()) {
            content.put("outline", outline);
        }
        if (brainstormText != null && !brainstormText.isBlank()) {
            content.put("brainstorm", brainstormText);
        }
        if (beats != null && beats.episodes() != null && !beats.episodes().isEmpty()) {
            ArrayNode arr = content.putArray("beatSheet");
            for (BeatEpisode b : beats.episodes()) {
                ObjectNode o = arr.addObject();
                o.put("episodeNo", b.episodeNo());
                o.put("title", nz(b.title()));
                o.put("emotion", nz(b.emotion()));
                o.put("hook", nz(b.hook()));
                o.put("coreConflict", nz(b.coreConflict()));
                o.put("intro", nz(b.intro()));
            }
        }
        if (script == null) {
            script = new Script();
            script.setProjectId(projectId);
            script.setContent(content.toString());
            script.setUpdatedAt(now);
            scriptMapper.insert(script);
        } else {
            script.setContent(content.toString());
            script.setUpdatedAt(now);
            scriptMapper.updateById(script);
        }
    }

    /**
     * [v194] 从剧本快照读回「重跑单集」所需的创作输入（大纲 + 脑洞 + 分集规划）。
     *
     * <p>为什么需要它：失败重试只补跑**失败的某几集**，若为此重跑 Step0/1/2
     * （脑洞重构 + 故事大纲 + 分集规划），等于把已成功的前置工作白烧一遍
     * （实测这三步串行就要 228 秒、约 1.5 万 token），且会**重新落库清空所有集**
     * （{@code deleteEpisodesCascade}）→ 把已成功的 19 集一并抹掉，完全违背「只补跑失败集」的初衷。
     *
     * <p>这些值在首次跑完后由 {@link #writeOutlineSnapshot} 落进 {@code scripts.content}，
     * 数量级实测：outline 3470 字符、beatSheet 4884、brainstorm 590（「彩运照人心」20 集）。
     *
     * @return 读到的快照；字段缺失时对应值为空串 / null（调用方按「不可重试」处理）
     */
    public RetryContext readRetryContext(String projectId) {
        Script script = scriptMapper.selectById(projectId);
        if (script == null || script.getContent() == null || script.getContent().isBlank()) {
            return new RetryContext("", "", null);
        }
        try {
            JsonNode root = om.readTree(script.getContent());
            String outline = txt(root, "outline");
            String brainstorm = txt(root, "brainstorm");
            BeatSheet beats = null;
            JsonNode arr = root.path("beatSheet");
            if (arr.isArray() && !arr.isEmpty()) {
                List<BeatEpisode> eps = new ArrayList<>();
                for (JsonNode b : arr) {
                    eps.add(new BeatEpisode(
                            b.path("episodeNo").asInt(eps.size() + 1),
                            txt(b, "title"), txt(b, "emotion"), txt(b, "hook"),
                            txt(b, "coreConflict"), txt(b, "intro")));
                }
                beats = new BeatSheet(eps);
            }
            return new RetryContext(outline, brainstorm, beats);
        } catch (Exception e) {
            log.warn("[v194] 读取重试上下文失败 project={} err={}", projectId, e.toString());
            return new RetryContext("", "", null);
        }
    }

    /**
     * [v194] 重跑单集所需的创作输入快照。
     *
     * @param outline     Step1 大纲（可为空 → 该快照不完整，不可用于重试）
     * @param brainstorm  Step0 脑洞重构文本
     * @param beats       Step2 分集规划（null → 不可用于重试，因为 Step3 拿不到「本集规划」）
     */
    public record RetryContext(String outline, String brainstorm, BeatSheet beats) {

        /** 快照是否足以支撑「只重跑某几集」（缺任一项都会让重跑结果明显劣化，故一律判不可用）。 */
        public boolean usable() {
            return outline != null && !outline.isBlank() && beats != null && beats.episodes() != null
                    && !beats.episodes().isEmpty();
        }
    }

    /**
     * [v185] Step6 产物落盘：写进 {@code scripts.content} 的两个字段。
     *
     * <ul>
     *   <li>{@code characterDescriptions}：{角色名 → 描述} —— v69 老字段，资产出图提示词读的就是它；</li>
     *   <li>{@code characterRoles}：{角色名 → 男主角/女主角/男配/女配} —— 前端角色信息页的标签。</li>
     * </ul>
     *
     * <p>🔴 是**按键合并**，不是整体替换：只覆盖本轮模型给出的角色，保留用户手工维护过、
     * 本轮没被提到的条目。整体替换会把用户自己补的角色描述一并抹掉（那些条目往往是剧本里
     * 没写进大纲、但用户在资产库里需要的角色）。
     *
     * <p>🔴 [v187] 全方法在 {@link #CAST_WRITE_LOCK} 内执行：它是「读整份 → 改 → 写整份」，
     * 并行调用（一键角色描绘的线程池）会让后写的把先写的覆盖掉。
     */
    public void writeCastProfiles(String projectId, CastSheet sheet, Date now) {
        if (sheet == null) {
            return;
        }
        /* [v187] 读-改-写必须串行，成因见 {@link #CAST_WRITE_LOCK}。 */
        synchronized (CAST_WRITE_LOCK) {
            writeCastProfilesLocked(projectId, sheet, now);
        }
    }

    /**
     * [v187] 只写角色描述、不改角色定位（给「一键 / 单个 AI 生成角色描述」用）。
     *
     * <p>入参 descs 为空时直接返回 —— 与 {@link #writeCastProfiles} 的「空描述丢弃」口径一致
     * （写空串会把资产出图提示词洗成空）。
     */
    public void writeCharacterDescriptions(String projectId, Map<String, String> descs, Date now) {
        if (descs == null || descs.isEmpty()) {
            return;
        }
        synchronized (CAST_WRITE_LOCK) {
            writeCharacterDescriptionsLocked(projectId, descs, now);
        }
    }

    /**
     * [v187] {@link #writeCharacterDescriptions} 的临界区实现。
     *
     * <p>🔴🔴 这里**只碰 characterDescriptions，绝不碰 characterRoles** —— 首版实现图省事，
     * 把描述包装成 `new CastMember(name, "", "", "", desc)` 走 {@link #writeCastProfiles}，
     * 结果 `CastSheet.roleMap()` 会对**每个有名字的成员**调 `normalizeRole(role, gender)`，
     * 而 `normalizeRole("", "")` 的返回值是 **男配**（见该方法最后一行）→
     * 于是「一键生成角色描述」会把剧本生成第 6 步算出来的
     * **男主角/女主角标签全部冲成男配**。真机复现：UI 截图里三个角色全部显示「男配」。
     * 教训：**复用「写两个字段」的方法去写其中一个字段，等于给另一个字段写入默认值。**
     */
    private void writeCharacterDescriptionsLocked(String projectId, Map<String, String> descs, Date now) {
        ObjectNode content = loadScriptContent(projectId);
        JsonNode cd0 = content.get("characterDescriptions");
        ObjectNode cd = cd0 != null && cd0.isObject() ? (ObjectNode) cd0 : content.putObject("characterDescriptions");
        for (Map.Entry<String, String> e : descs.entrySet()) {
            if (e.getKey() != null && !e.getKey().isBlank() && e.getValue() != null
                    && !e.getValue().isBlank()) {
                cd.put(e.getKey(), e.getValue());
            }
        }
        saveScriptContent(projectId, content, now);
    }

    /** [v187] {@link #writeCastProfiles} 的临界区实现（锁在外层方法里获取，勿直接调用）。 */
    private void writeCastProfilesLocked(String projectId, CastSheet sheet, Date now) {
        Map<String, String> descs = sheet.descMap();
        Map<String, String> roles = sheet.roleMap();
        if (descs.isEmpty()) {
            return;
        }
        ObjectNode content = loadScriptContent(projectId);
        JsonNode cd0 = content.get("characterDescriptions");
        ObjectNode cd = cd0 != null && cd0.isObject() ? (ObjectNode) cd0 : content.putObject("characterDescriptions");
        JsonNode cr0 = content.get("characterRoles");
        ObjectNode cr = cr0 != null && cr0.isObject() ? (ObjectNode) cr0 : content.putObject("characterRoles");
        for (Map.Entry<String, String> e : descs.entrySet()) {
            cd.put(e.getKey(), e.getValue());
        }
        for (Map.Entry<String, String> e : roles.entrySet()) {
            cr.put(e.getKey(), e.getValue());
        }
        saveScriptContent(projectId, content, now);
    }

    /** [v187] 读 scripts.content（缺失/损坏时给空对象，绝不因解析失败丢掉整次写入）。 */
    private ObjectNode loadScriptContent(String projectId) {
        Script script = scriptMapper.selectById(projectId);
        try {
            return script != null && script.getContent() != null && !script.getContent().isBlank()
                    ? (ObjectNode) om.readTree(script.getContent()) : om.createObjectNode();
        } catch (Exception e) {
            return om.createObjectNode();
        }
    }

    /** [v187] 写回 scripts.content（整存整取，无行则新建）。 */
    private void saveScriptContent(String projectId, ObjectNode content, Date now) {
        Script script = scriptMapper.selectById(projectId);
        if (script == null) {
            script = new Script();
            script.setProjectId(projectId);
            script.setContent(content.toString());
            script.setUpdatedAt(now);
            scriptMapper.insert(script);
        } else {
            script.setContent(content.toString());
            script.setUpdatedAt(now);
            scriptMapper.updateById(script);
        }
    }

    /* ================= 小工具 ================= */
    private static List<String> toStrings(JsonNode arr) {
        List<String> out = new ArrayList<>();
        if (arr != null && arr.isArray()) {
            for (JsonNode n : arr) {
                String v = n.asText();
                if (v != null && !v.isBlank()) {
                    out.add(v.trim());
                }
            }
        }
        return out;
    }

    private String stringify(List<String> list) {
        /* [v184-fix] 同 dialoguesJson：`scenes.characters` / `scenes.props` 也是 JSON 列，
           空值必须写 `[]`，写 `""` 会抛 Invalid JSON text → 整个事务回滚。 */
        if (list == null || list.isEmpty()) {
            return "[]";
        }
        ArrayNode arr = om.createArrayNode();
        for (String s : list) {
            if (s != null && !s.isBlank()) {
                arr.add(s.trim());
            }
        }
        return arr.toString();
    }

    private static String txt(JsonNode n, String field) {
        JsonNode v = n == null ? null : n.path(field);
        return v == null || v.isMissingNode() || v.isNull() ? "" : nz(v.asText()).trim();
    }

    private static String stripFence(String s) {
        if (s == null) {
            return "";
        }
        String t = s.trim();
        if (t.startsWith("```")) {
            int nl = t.indexOf('\n');
            if (nl > 0) {
                t = t.substring(nl + 1);
            }
            int end = t.lastIndexOf("```");
            if (end > 0) {
                t = t.substring(0, end);
            }
        }
        return t.trim();
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    /** [v193-需求1] 空/空白 → null。用于 `scenes.place` 这类「空值要写 NULL 以保留兼容判据」的列。 */
    private static String blankToNull(String v) {
        return v == null || v.isBlank() ? null : v.trim();
    }
}
