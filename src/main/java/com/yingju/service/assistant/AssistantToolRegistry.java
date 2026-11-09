package com.yingju.service.assistant;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * [v247→v250] AI 助手工具定义（OpenAI tools 格式）+ 字段白名单。
 *
 * <p>🔴 这里决定了「模型能把系统操作到什么程度」，是整个模块的安全边界：
 * <ul>
 *   <li>只读工具：查项目 / 详情 / 流水线 / 积分 / 剧本 / 分镜 / 资产。</li>
 *   <li>写工具的<b>参数 schema 只暴露白名单字段</b> —— 实测（S0 探测）证明：只要 schema 里没有
 *       status / videoUrl / refImages，模型会主动拒绝越界指令，比在 prompt 里求它「别改」可靠得多。</li>
 *   <li><b>烧积分的工具单列</b>（{@link #BURNS_CREDITS}）：这类调用的成本由<b>后端计价函数</b>算出
 *       写进确认卡，绝不信模型传的数字；用户不点确认就一分不扣。</li>
 * </ul>
 *
 * <p>🔴 永久禁止（三页均适用）：状态机字段（status / videoStatus / voiceStatus / currentNode）、
 * 产物 URL（imageUrl / videoUrl / voiceUrl）、参考素材（refImages / refVideoUrls / firstFrameUrl /
 * lastFrameUrl）、生成参数（generationParams）、归属字段（projectId / sceneId / userId / roleId）、
 * 资产审核位（reviewStatus，只能走 review_asset_image 专用工具）。
 */
public final class AssistantToolRegistry {

    private AssistantToolRegistry() {
    }

    /* ==================== 工具名 ==================== */

    /* 项目（v247） */
    public static final String T_QUERY_PROJECTS = "query_projects";
    public static final String T_QUERY_PROJECT_DETAIL = "query_project_detail";
    public static final String T_QUERY_PIPELINE = "query_pipeline_status";
    public static final String T_QUERY_POINTS = "query_points";
    public static final String T_UPDATE_PROJECT = "update_project_fields";
    /* [v252] 新建（用户实测发现「做不到」，补上） */
    public static final String T_CREATE_PROJECT = "create_project";
    /* [v305] 项目体检：让助手「算」而不是「猜」。
       用户问「哪个资产要优化 / 卡在哪一步」时先调它拿确定事实，不要自己扫 query_assets 猜。 */
    public static final String T_AUDIT_PROJECT = "audit_project";
    /* [v306] 先看骨架再写全剧本：3 个候选，不扣积分 */
    public static final String T_OUTLINE_SCRIPT = "outline_script";

    /* 剧本（v250） */
    public static final String T_QUERY_SCRIPT = "query_script";
    public static final String T_UPDATE_EPISODE = "update_episode_fields";
    public static final String T_REWRITE_EPISODE = "rewrite_episode";

    /* 分镜（v250） */
    public static final String T_QUERY_STORYBOARD = "query_storyboard";
    public static final String T_UPDATE_SHOT = "update_shot";
    public static final String T_BATCH_UPDATE_SHOTS = "batch_update_shots";
    public static final String T_REGENERATE_SHOT = "regenerate_shot";
    public static final String T_GENERATE_SHOT_VIDEO = "generate_shot_video";

    /* 资产（v250） */
    public static final String T_QUERY_ASSETS = "query_assets";
    public static final String T_UPDATE_ASSET = "update_asset_fields";
    public static final String T_REVIEW_ASSET_IMAGE = "review_asset_image";
    public static final String T_REGENERATE_ASSET = "regenerate_asset";
    /* [v252] 新建资产（零成本建空壳；withImage=true 时才烧积分出图） */
    public static final String T_CREATE_ASSET = "create_asset";

    /* ==================== [v253] 缺口补齐：项目 / 流水线 / 导出 ==================== */
    public static final String T_DELETE_PROJECT = "delete_project";
    public static final String T_QUERY_VISUAL_STYLES = "query_visual_styles";
    public static final String T_SET_PROJECT_STYLE = "set_project_style";
    public static final String T_PAUSE_PIPELINE = "pause_pipeline";
    public static final String T_RESUME_PIPELINE = "resume_pipeline";
    public static final String T_CANCEL_PIPELINE = "cancel_pipeline";
    public static final String T_QUERY_RENDER_OUTPUTS = "query_render_outputs";
    public static final String T_COMPOSE_EPISODE = "compose_episode";
    public static final String T_DELETE_RENDER_OUTPUT = "delete_render_output";

    /* 剧本 / 幕 */
    public static final String T_GENERATE_SCRIPT = "generate_script";
    public static final String T_EXPAND_CHARACTERS = "expand_characters";
    public static final String T_CREATE_EPISODE = "create_episode";
    public static final String T_DELETE_EPISODE = "delete_episode";
    public static final String T_CREATE_SCENE = "create_scene";
    public static final String T_UPDATE_SCENE = "update_scene";
    public static final String T_DELETE_SCENE = "delete_scene";

    /* 分镜 / 镜头 / 提示词 / 视频历史 */
    public static final String T_CREATE_SHOT = "create_shot";
    public static final String T_DELETE_SHOT = "delete_shot";
    public static final String T_MOVE_SHOT = "move_shot";
    public static final String T_QUERY_LENSES = "query_shot_lenses";
    public static final String T_CREATE_LENS = "create_shot_lens";
    public static final String T_UPDATE_LENS = "update_shot_lens";
    public static final String T_DELETE_LENS = "delete_shot_lens";
    public static final String T_GENERATE_LENSES = "generate_shot_lenses";
    public static final String T_OPTIMIZE_SHOT_PROMPT = "optimize_shot_prompt";
    public static final String T_EXPAND_SHOT_PROMPT = "expand_shot_prompt";
    public static final String T_GENERATE_STORYBOARD = "generate_storyboard";
    public static final String T_QUERY_VIDEO_HISTORY = "query_shot_video_history";
    public static final String T_REVIEW_VIDEO_HISTORY = "review_video_history";
    public static final String T_CANCEL_SHOT_VIDEO = "cancel_shot_video";

    /* 资产（补） */
    public static final String T_SET_ASSET_COVER = "set_asset_cover";
    public static final String T_DELETE_ASSET_IMAGE = "delete_asset_image";
    public static final String T_ADD_ASSET_REFERENCE = "add_asset_reference";
    public static final String T_QUERY_ASSET_REFERENCES = "query_asset_references";
    public static final String T_EXPAND_ASSET_DESC = "expand_asset_description";
    public static final String T_QUERY_VOICE_PRESETS = "query_voice_presets";
    public static final String T_APPLY_ASSET_VOICE = "apply_asset_voice";
    public static final String T_CLEAR_ASSET_VOICE = "clear_asset_voice";
    public static final String T_GENERATE_ASSETS_BATCH = "generate_assets_batch";
    public static final String T_REVERSE_LOOK = "reverse_look";

    /* 配音任务 */
    public static final String T_QUERY_NARRATION = "query_narration_tasks";
    public static final String T_RETRY_NARRATION = "retry_narration";
    public static final String T_CANCEL_NARRATION = "cancel_narration";

    /* ==================== 白名单 ==================== */

    /** 项目可写字段（唯一可写工具，改不了的一个字都进不来） */
    public static final Set<String> EDITABLE_FIELDS = Set.of(
            "name", "logline", "background", "type",
            "aspectRatio", "videoResolution", "totalEpisodes");

    /** 剧集可写字段：只放创作内容，episode_no / project_id 等结构性字段禁止 */
    public static final Set<String> EDITABLE_EPISODE_FIELDS = Set.of(
            "title", "logline", "coreConflict", "positioning");

    /** 分镜可写字段：只放「创作内容」。status、videoUrl、imageUrl、ref 系列、tts、assetMap 全部禁止
     *  （🔴 注释里不要出现 `ref*` + `/` 相邻，`*` 加 `/` 会提前闭合块注释） */
    public static final Set<String> EDITABLE_SHOT_FIELDS = new LinkedHashSet<>(List.of(
            "title",
            "visualDescription",
            "motionDescription",
            "cameraMovementDescription",
            "dialogue",
            "narration",
            "subtitleText",
            "characterAction",
            "shotSize",
            "cameraMovement"));

    /** 数值型分镜字段（要单独校验范围） */
    public static final Set<String> SHOT_NUMERIC_FIELDS = Set.of("durationSec");

    /** 资产可写字段：名称/英文名/描述。imageUrl / refImages / voice* / reviewStatus 全部禁止 */
    public static final Set<String> EDITABLE_ASSET_FIELDS = Set.of("name", "nameEn", "description");

    /** 枚举型字段（白名单过滤后再做一次值校验，防止模型编造） */
    public static final Map<String, Set<String>> ENUMS = Map.of(
            "type", Set.of("短剧", "漫剧"),
            "aspectRatio", Set.of("9:16", "16:9", "4:3", "3:4", "1:1"),
            "videoResolution", Set.of("720P", "480P", "1080P"));

    /** 长度上限（与各 Service 的截断口径一致，超长这里先截，避免静默丢字） */
    public static final Map<String, Integer> MAX_LEN = Map.of(
            "name", 120, "logline", 500, "background", 2000,
            "title", 120, "description", 2000);

    /** 分镜时长合法区间（秒）—— 与分镜页的输入约束保持一致 */
    public static final double SHOT_MIN_SEC = 1.0;
    public static final double SHOT_MAX_SEC = 30.0;

    /** 单次批量改分镜的条数上限：防模型一次改一整集（几十条）把用户吓到 */
    public static final int BATCH_SHOT_LIMIT = 30;
    /* [v306] 按 ID 补图的上限。和分镜批量保持一致：确认卡上的条目数超过 30 条，
       用户根本没法逐条核对，批量确认就退化成「闭眼点确认」。超了就让用户分批/去资产页操作。 */
    public static final int BATCH_ASSET_LIMIT = 30;

    /* ==================== 分类判定 ==================== */

    /** 写工具：全部要用户点确认才落地 */
    private static final Set<String> WRITE_TOOLS = Set.of(
            T_UPDATE_PROJECT, T_CREATE_PROJECT,
            T_UPDATE_EPISODE, T_UPDATE_SHOT, T_BATCH_UPDATE_SHOTS, T_UPDATE_ASSET,
            T_REVIEW_ASSET_IMAGE, T_CREATE_ASSET,
            T_REWRITE_EPISODE, T_REGENERATE_SHOT,
            T_GENERATE_SHOT_VIDEO, T_REGENERATE_ASSET);

    /** 会消耗积分的工具：确认卡必须标价，且成本由后端计价函数算，不信模型 */
    public static final Set<String> BURNS_CREDITS = Set.of(
            T_REWRITE_EPISODE, T_REGENERATE_SHOT,
            T_GENERATE_SHOT_VIDEO, T_REGENERATE_ASSET);

    /** [v251] 资产真实分类值（与 assets.kind 列存的值一致，中文，不是 character/location/prop） */
    public static final Set<String> ASSET_KINDS = Set.of("人物", "场地", "道具");

    /**
     * [v251] 把模型可能传来的各种写法归一到真实枚举。
     * 模型即使照着新 schema 传中文，历史会话里也留着英文写法，两种都得认。
     *
     * @return null 表示「没指定分类」；空串表示「给了但不认识」（调用方不要静默返回空）
     */
    public static String normalizeAssetKind(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String k = raw.trim();
        if (ASSET_KINDS.contains(k)) {
            return k;
        }
        String lower = k.toLowerCase();
        if (lower.contains("人物") || lower.contains("角色") || lower.contains("character")
                || lower.contains("person") || lower.contains("role") || lower.contains("figure")) {
            return "人物";
        }
        if (lower.contains("场地") || lower.contains("场景") || lower.contains("location")
                || lower.contains("place") || lower.contains("scene") || lower.contains("background")) {
            return "场地";
        }
        if (lower.contains("道具") || lower.contains("item") || lower.contains("prop")) {
            return "道具";
        }
        return "";
    }

    public static boolean isWrite(String toolName) {
        return WRITE_TOOLS.contains(toolName) || EXTRA_WRITE.contains(toolName);
    }

    /**
     * [v253] 缺口补齐里属于「要确认卡」的工具。
     *
     * <p>🔴 判据只有两条：<b>不可逆</b>（删除 / 取消流水线）或 <b>花积分</b>。
     * 用户明确说过「烧积分那一步让用户确认就行了」，所以纯新增（建集/建幕/建分镜/加镜头）、
     * 可逆调整（顺序 / 封面 / 音色 / 风格 / 参考图 / 审核视频历史）**不进这里**，
     * 直接在 {@code AssistantExtraTools} 里执行，不再让用户多点一次。
     */
    public static final Set<String> EXTRA_WRITE = Set.of(
            T_DELETE_PROJECT, T_CANCEL_PIPELINE,
            T_COMPOSE_EPISODE, T_DELETE_RENDER_OUTPUT,
            T_GENERATE_SCRIPT, T_EXPAND_CHARACTERS, T_DELETE_EPISODE,
            T_UPDATE_SCENE, T_DELETE_SCENE,
            T_DELETE_SHOT, T_UPDATE_LENS, T_DELETE_LENS,
            T_OPTIMIZE_SHOT_PROMPT, T_EXPAND_SHOT_PROMPT, T_GENERATE_STORYBOARD,
            T_DELETE_ASSET_IMAGE, T_EXPAND_ASSET_DESC,
            T_GENERATE_ASSETS_BATCH, T_REVERSE_LOOK,
            T_RETRY_NARRATION);

    /**
     * [v253] 缺口补齐里会花积分的工具（确认卡要标价）。
     *
     * <p>⚠️ 这里**不含** {@code generate_shot_lenses} 与 {@code compose_episode}：
     * 逐个查过实现——{@code ShotLensService.generate} 全链路没有 billingConfigMapper / 扣费语句，
     * {@code RenderService.render} 也没有。把它们标成「烧积分」会让用户在卡上看到一个假价格。
     * 反过来 {@code retry_narration} 要重跑合成，属于花钱动作，得算进来。
     */
    public static final Set<String> EXTRA_BURNS = Set.of(
            T_GENERATE_SCRIPT, T_EXPAND_CHARACTERS,
            T_OPTIMIZE_SHOT_PROMPT, T_EXPAND_SHOT_PROMPT, T_GENERATE_STORYBOARD,
            T_EXPAND_ASSET_DESC, T_GENERATE_ASSETS_BATCH, T_REVERSE_LOOK);

    /**
     * [v253] 按页面注入新增工具。
     *
     * <p>🔴 为什么必须分组：工具已经 62 个，全量注入每次请求要多烧 ~15K tokens 输入，
     * 而且模型选错工具的概率明显上升。**注意 v253 的 19 个基础工具永远注入**（不看页面），
     * 这样「原来能做的事」一件都不会少 —— 只是新增的那批按页出现。
     */
    private static final Map<String, Set<String>> PAGE_EXTRAS = Map.of(
            "项目列表", Set.of(T_DELETE_PROJECT, T_QUERY_VISUAL_STYLES, T_SET_PROJECT_STYLE,
                    T_PAUSE_PIPELINE, T_RESUME_PIPELINE, T_CANCEL_PIPELINE,
                    T_QUERY_RENDER_OUTPUTS, T_COMPOSE_EPISODE),
            "创作工作台", Set.of(T_DELETE_PROJECT, T_QUERY_VISUAL_STYLES, T_SET_PROJECT_STYLE,
                    T_PAUSE_PIPELINE, T_RESUME_PIPELINE, T_CANCEL_PIPELINE,
                    T_QUERY_RENDER_OUTPUTS, T_COMPOSE_EPISODE, T_CREATE_EPISODE,
                    T_QUERY_NARRATION),
            "剧本管理", Set.of(T_GENERATE_SCRIPT, T_EXPAND_CHARACTERS,
                    T_CREATE_EPISODE, T_DELETE_EPISODE,
                    T_CREATE_SCENE, T_UPDATE_SCENE, T_DELETE_SCENE,
                    T_PAUSE_PIPELINE, T_RESUME_PIPELINE, T_CANCEL_PIPELINE),
            "分镜管理", Set.of(T_CREATE_SHOT, T_DELETE_SHOT, T_MOVE_SHOT,
                    T_QUERY_LENSES, T_CREATE_LENS, T_UPDATE_LENS, T_DELETE_LENS, T_GENERATE_LENSES,
                    T_OPTIMIZE_SHOT_PROMPT, T_EXPAND_SHOT_PROMPT, T_GENERATE_STORYBOARD,
                    T_QUERY_VIDEO_HISTORY, T_REVIEW_VIDEO_HISTORY, T_CANCEL_SHOT_VIDEO,
                    T_PAUSE_PIPELINE, T_RESUME_PIPELINE, T_CANCEL_PIPELINE),
            "资产管理", Set.of(T_SET_ASSET_COVER, T_DELETE_ASSET_IMAGE,
                    T_ADD_ASSET_REFERENCE, T_QUERY_ASSET_REFERENCES,
                    T_EXPAND_ASSET_DESC, T_QUERY_VOICE_PRESETS, T_APPLY_ASSET_VOICE, T_CLEAR_ASSET_VOICE,
                    T_GENERATE_ASSETS_BATCH, T_REVERSE_LOOK, T_QUERY_NARRATION),
            "资产生成任务", Set.of(T_GENERATE_ASSETS_BATCH, T_REVERSE_LOOK,
                    T_QUERY_ASSET_REFERENCES, T_QUERY_VOICE_PRESETS),
            "合成导出", Set.of(T_QUERY_RENDER_OUTPUTS, T_COMPOSE_EPISODE, T_DELETE_RENDER_OUTPUT,
                    T_QUERY_VISUAL_STYLES, T_SET_PROJECT_STYLE,
                    T_PAUSE_PIPELINE, T_RESUME_PIPELINE, T_CANCEL_PIPELINE,
                    T_QUERY_VIDEO_HISTORY, T_REVIEW_VIDEO_HISTORY));

    /**
     * [v253] 只读工具**全页可用**。
     *
     * <p>🔴 为什么要单独开这个口子：E2E 实测过——用户在「项目列表」页问「这个项目能用哪些音色」，
     * 而音色工具只挂在资产页 → 模型只能回「查询工具这次没接通」，用户看到的就是「功能又没了」。
     * 查询类工具不写库、不花钱，多注入 7 个的 token 成本远小于「问了却答不上来」的代价；
     * 真正按页收起来的是**动作类**（生成/删除/预算），那才是 token 与误操作的大头。
     */
    private static final Set<String> COMMON_EXTRAS = Set.of(
            T_QUERY_VISUAL_STYLES, T_QUERY_RENDER_OUTPUTS, T_QUERY_LENSES,
            T_QUERY_VIDEO_HISTORY, T_QUERY_ASSET_REFERENCES, T_QUERY_VOICE_PRESETS,
            T_QUERY_NARRATION);

    /** 页面不认识（首页/积分/设置/模型页）→ 返回 null 表示「新增工具全给」 */
    public static Set<String> extrasForPage(String pageContext) {
        if (pageContext == null || pageContext.isBlank()) {
            return null;
        }
        Set<String> page = PAGE_EXTRAS.get(pageContext.trim());
        if (page == null) {
            return null;
        }
        Set<String> all = new LinkedHashSet<>(COMMON_EXTRAS);
        all.addAll(page);
        return all;
    }

    /**
     * [v307 自检] 判定「工具 X 在页面 P 上到底能不能调」——**唯一真相**。
     *
     * <p>🔴 为什么必须单独抽成一个方法：体检清单在**任何项目页**都能看到（面板是全局挂载的），
     * 但页面专属工具是按 {@link #PAGE_EXTRAS} 注入的。原先前端只判 {@code fixWith} 非空就
     * 渲染成可点按钮 → 用户在「创作工作台」点「给角色建资产」，而 {@code create_asset} 不在
     * 该页 extras 里 → 模型手上没这个工具 → 只能回「这件事我做不到」。用户当场就炸了。
     *
     * <p>所以这个判断**不能**在前端凭字段猜，也**不能**在体检规则里写死「某页可修」——
     * 一旦两处各写一份，加个工具就会漂移。唯一做法是复用 {@link #definitions} 的真实过滤结果。
     *
     * @param pageContext 用户当前所在页面（前端 PAGE_LABELS 的中文名）
     * @param toolName    体检规则声明的修法工具
     * @return true = 当前页面确实注入了该工具，点了模型能真的调起来
     */
    public static boolean availableOnPage(String pageContext, String toolName) {
        if (toolName == null || toolName.isBlank()) {
            return false;
        }
        if (pageContext == null || pageContext.isBlank()) {
            return true;
        }
        for (Map<String, Object> d : definitions(null, pageContext)) {
            if (d.get("function") instanceof Map<?, ?> f && toolName.equals(String.valueOf(f.get("name")))) {
                return true;
            }
        }
        return false;
    }

    /**
     * [v307 自检] 反查「这个工具在哪些页面可用」—— 用于给模型/用户一句人话指引
     * （「这个要切到「分镜管理」我才能操作」）。
     *
     * <p>🔴 由 {@link #PAGE_EXTRAS} 反推，不另写一份映射：写两份就一定会漂移，
     * 而这类漂移的后果是模型让用户跳到错误的页面，比不说更糟。
     *
     * @return 可用的页面名列表；空 = 基础工具（全页可用）或未注册
     */
    public static List<String> pagesForTool(String toolName) {
        if (toolName == null || toolName.isBlank()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (var e : PAGE_EXTRAS.entrySet()) {
            if (e.getValue().contains(toolName)) {
                out.add(e.getKey());
            }
        }
        return out;
    }

    public static boolean burnsCredits(String toolName) {
        return BURNS_CREDITS.contains(toolName);
    }

    /* ==================== schema 构造 ==================== */

    private static Map<String, Object> fn(String name, String desc, Map<String, Object> params) {
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("name", name);
        f.put("description", desc);
        f.put("parameters", params);
        Map<String, Object> t = new LinkedHashMap<>();
        t.put("type", "function");
        t.put("function", f);
        return t;
    }

    private static Map<String, Object> obj(Map<String, Object> props, List<String> required) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", "object");
        m.put("properties", props);
        m.put("required", required);
        return m;
    }

    /** 请求体里的 tools 数组。projectId 非空时在描述里点明「当前所在项目」，减少模型乱猜 */
    public static List<Map<String, Object>> definitions(String currentProjectId) {
        return definitions(currentProjectId, null);
    }

    /**
     * [v253] 基础 19 个工具永远注入；新增的 43 个按 pageContext 过滤（不认识/为空 → 全给）。
     */
    public static List<Map<String, Object>> definitions(String currentProjectId, String pageContext) {
        List<Map<String, Object>> list = new ArrayList<>();
        String ctx = currentProjectId == null || currentProjectId.isBlank()
                ? "" : "用户当前正打开项目 " + currentProjectId + "，未指明项目时优先用它。";

        /* ---------- 项目 ---------- */
        list.add(fn(T_QUERY_PROJECTS,
                "列出当前用户的短剧项目。用户用项目名指代某个项目时，先用它拿到 projectId。",
                obj(Map.of("keyword", Map.of("type", "string", "description", "项目名关键词，可省略")),
                        List.of())));

        list.add(fn(T_QUERY_PROJECT_DETAIL,
                "查项目详情：基础信息、集数、每集幕数与分镜数、最近一次流水线状态。" + ctx,
                obj(Map.of("projectId", Map.of("type", "string", "description", "项目 ID")),
                        List.of("projectId"))));

        list.add(fn(T_QUERY_PIPELINE,
                "查项目的视频生成流水线状态（是否在跑、卡在哪一阶段、失败原因）。",
                obj(Map.of("projectId", Map.of("type", "string", "description", "项目 ID")),
                        List.of("projectId"))));

        list.add(fn(T_QUERY_POINTS,
                "查当前用户的积分余额和最近的积分消耗记录。报价前先用它确认余额够不够。",
                obj(Map.of(), List.of())));

        /* [v305] 体检：不花积分、纯规则计算。
           🔴 描述里必须写清「先用它」——否则模型会继续用 query_assets 捞数据自己猜（v252 的教训：
           能力边界写不清，模型就按老习惯走）。 */
        list.add(fn(T_AUDIT_PROJECT,
                "【体检】一次性查出这个项目当前所有会影响出片的问题，返回按 P0/P1/P2 排好序的确定清单"
                        + "（每条含：什么对象、什么事实、怎么修、用哪个工具修）。"
                        + "不花积分、不调模型，几百毫秒返回。"
                        + "用户问「哪里有问题 / 哪个资产要优化 / 这个项目卡在哪 / 剧本有什么问题」时，"
                        + "**先用它拿事实**，不要自己拉 query_assets 之类的列表去猜。"
                        + "剧本侧的 S1/S2/S3 已经覆盖「角色没建资产 / 说话人不在本幕 / 台词太长」，"
                        + "问剧本问题也先用它，不要自己读两幕就下结论。"
                        + "拿到清单后你只负责：翻译成人话、说明影响、按优先级给建议，必要时直接调 toolName 去修。",
                obj(new LinkedHashMap<>(Map.of(
                        "projectId", Map.of("type", "string", "description", "项目 ID"),
                        "domain", Map.of("type", "string",
                                "description", "只看某一域：script（剧本）/ asset（资产）/ shot（分镜）。省略=全部"),
                        "severity", Map.of("type", "string",
                                "description", "只看某一级：P0（立刻影响出片）/ P1 / P2。省略=全部"))),
                        List.of("projectId"))));

        /* [v306] 骨架先行。
           🔴 存在的理由：直接 generate_script 预扣 80000 token，用户不满意只能整部重生成，
           试 3 次就是 3 倍成本，所以用户根本不敢试。骨架是几百字的短文本，一次调用同时给 3 个方向，
           用户在骨架上挑（看得动、改得起），选定后才花那 80000。
           🔴 不扣积分：这条走 gateway 直调，不经过 BillingService 的扣费链路（用户已确认免费）。
           所以它**不在** EXTRA_WRITE / EXTRA_BURNS 里，也不出确认卡。 */
        list.add(fn(T_OUTLINE_SCRIPT,
                "【先看骨架】给 3 个不同的故事骨架方案（各自：一句话钩子 / 主角处境 / 3 个关键转折 / "
                        + "集末悬念），让用户挑一个方向再写全剧本。**不消耗积分**。"
                        + "用户说「想不出怎么写 / 给我几个开头 / 先看看有哪些方向」时用它。"
                        + "🔴 拿到方案后不要把 3 个都念一遍：每个只说 1 句核心钩子，让用户挑，"
                        + "用户选定后再调 generate_script（那一步才花积分，且必须出确认卡）。",
                obj(props("projectId", sprop("项目 ID" + ctx),
                        "theme", sprop("题材/一句话设定（用户原话，不要自己编）"),
                        "genre", sprop("类型，如 都市/悬疑/甜宠，可选"),
                        "totalEpisodes", iprop("计划几集（影响骨架的节奏密度，默认 3）")),
                        List.of("projectId", "theme"))));

        Map<String, Object> patchProps = new LinkedHashMap<>();
        patchProps.put("name", Map.of("type", "string", "description", "项目名（≤120 字）"));
        patchProps.put("logline", Map.of("type", "string", "description", "一句话简介（≤500 字）"));
        patchProps.put("background", Map.of("type", "string", "description", "项目背景 / 世界观（≤2000 字）"));
        patchProps.put("type", Map.of("type", "string", "description", "短剧 或 漫剧"));
        patchProps.put("aspectRatio", Map.of("type", "string", "description", "9:16 / 16:9 / 4:3 / 3:4 / 1:1"));
        patchProps.put("videoResolution", Map.of("type", "string", "description", "720P / 480P"));
        patchProps.put("totalEpisodes", Map.of("type", "integer", "description", "计划总集数（1-99）"));

        list.add(fn(T_UPDATE_PROJECT,
                "修改项目的字段。只支持这 7 个：name、logline、background、type、aspectRatio、"
                        + "videoResolution、totalEpisodes。"
                        + "项目状态(status)、当前节点(currentNode)、资产(assets)、剧本(script)、"
                        + "分镜(storyboards)、导出信息 —— 全部不可修改，传入会被丢弃。"
                        + "调用后需要用户二次确认才会真正写入。",
                obj(new LinkedHashMap<>(Map.of(
                        "projectId", Map.of("type", "string", "description", "项目 ID"),
                        "patch", Map.of("type", "object",
                                "description", "要修改的字段，只允许上面列的 7 个",
                                "properties", patchProps))),
                        List.of("projectId", "patch"))));

        /* ---------- 剧本 ---------- */
        list.add(fn(T_QUERY_SCRIPT,
                "查项目的剧本：剧集列表（集号、标题、梗概、核心冲突、定位）+ 每集下的幕（sceneId、幕号、标题、地点）。"
                        + "改剧集/改幕/删幕/在幕下建分镜之前，都要先用它拿到 episodeId 或 sceneId。" + ctx,
                obj(Map.of(
                        "projectId", Map.of("type", "string", "description", "项目 ID"),
                        "episodeNo", Map.of("type", "integer", "description", "只看某一集时传集号，可省略")),
                        List.of("projectId"))));

        Map<String, Object> epProps = new LinkedHashMap<>();
        epProps.put("title", Map.of("type", "string", "description", "本集标题（≤120 字）"));
        epProps.put("logline", Map.of("type", "string", "description", "本集梗概"));
        epProps.put("coreConflict", Map.of("type", "string", "description", "核心冲突"));
        epProps.put("positioning", Map.of("type", "string", "description", "本集定位 / 作用"));

        list.add(fn(T_UPDATE_EPISODE,
                "修改某一集的文字字段（标题、梗概、核心冲突、定位）。"
                        + "不消耗积分。改剧情正文请用 rewrite_episode（那个会消耗积分）。"
                        + "调用后需要用户二次确认才会真正写入。",
                obj(Map.of(
                        "episodeId", Map.of("type", "string", "description", "剧集 ID（先用 query_script 拿）"),
                        "patch", Map.of("type", "object",
                                "description", "只允许 title / logline / coreConflict / positioning",
                                "properties", epProps)),
                        List.of("episodeId", "patch"))));

        list.add(fn(T_REWRITE_EPISODE,
                "让模型重写某一集的剧本正文（消耗积分）。会覆盖本集原有的幕与分镜内容。"
                        + "成本由系统计算并写进确认卡，用户确认后才会执行。"
                        + "如果用户只是想改标题或梗概，用 update_episode_fields（不花钱）。",
                obj(Map.of(
                        "episodeId", Map.of("type", "string", "description", "剧集 ID"),
                        "projectId", Map.of("type", "string", "description", "项目 ID（rewrite 必须显式给）")),
                        List.of("episodeId", "projectId"))));

        /* ---------- 分镜 ---------- */
        list.add(fn(T_QUERY_STORYBOARD,
                "查分镜：按集列出分镜（镜号、景别、运镜、时长、画面描述、台词、是否有视频）。"
                        + "可以只看某一集或某一幕。改分镜前先用它拿到 shotId。" + ctx,
                obj(Map.of(
                        "projectId", Map.of("type", "string", "description", "项目 ID"),
                        "episodeNo", Map.of("type", "integer", "description", "只看某一集时传集号，可省略"),
                        "sceneNo", Map.of("type", "string", "description", "只看某一幕时传幕号，可省略"),
                        "limit", Map.of("type", "integer", "description", "最多返回多少条，默认 20，上限 40")),
                        List.of("projectId"))));

        Map<String, Object> shotProps = new LinkedHashMap<>();
        shotProps.put("title", Map.of("type", "string", "description", "分镜标题（≤120 字）"));
        shotProps.put("visualDescription", Map.of("type", "string", "description", "画面描述"));
        shotProps.put("motionDescription", Map.of("type", "string", "description", "动作 / 运动描述"));
        shotProps.put("cameraMovementDescription", Map.of("type", "string", "description", "运镜描述"));
        shotProps.put("dialogue", Map.of("type", "string", "description", "台词 / 对白"));
        shotProps.put("narration", Map.of("type", "string", "description", "旁白"));
        shotProps.put("subtitleText", Map.of("type", "string", "description", "字幕文本"));
        shotProps.put("characterAction", Map.of("type", "string", "description", "角色动作"));
        shotProps.put("shotSize", Map.of("type", "string",
                "description", "景别：远景/全景/中景/近景/特写 等"));
        shotProps.put("cameraMovement", Map.of("type", "string",
                "description", "运镜：固定/推/拉/摇/移/跟 等"));
        shotProps.put("durationSec", Map.of("type", "number",
                "description", "时长（秒），1-30"));

        list.add(fn(T_UPDATE_SHOT,
                "修改单个分镜的创作字段（画面描述、台词、时长、景别、运镜等 11 个白名单字段）。"
                        + "不消耗积分，但改完需要重新生成视频才会生效。"
                        + "调用后需要用户二次确认才会真正写入。",
                obj(Map.of(
                        "shotId", Map.of("type", "string", "description", "分镜 ID（先用 query_storyboard 拿）"),
                        "patch", Map.of("type", "object",
                                "description", "只允许画面/台词/时长/景别/运镜等创作字段",
                                "properties", shotProps)),
                        List.of("shotId", "patch"))));

        list.add(fn(T_BATCH_UPDATE_SHOTS,
                "批量修改多个分镜的同一个字段（例：把这幕所有分镜时长都改成 5 秒）。"
                        + "单次最多 " + BATCH_SHOT_LIMIT + " 条，不消耗积分。"
                        + "调用后需要用户二次确认，确认卡会列出每一条的前后值。",
                obj(Map.of(
                        "shotIds", Map.of("type", "array", "items", Map.of("type", "string"),
                                "description", "要改的分镜 ID 列表（先用 query_storyboard 拿）"),
                        "patch", Map.of("type", "object",
                                "description", "要统一改成什么，只允许创作字段",
                                "properties", shotProps)),
                        List.of("shotIds", "patch"))));

        list.add(fn(T_REGENERATE_SHOT,
                "重新生成单个分镜（消耗积分）。会覆盖该分镜现有的画面与台词。"
                        + "成本由系统计算并写进确认卡。",
                obj(Map.of("shotId", Map.of("type", "string", "description", "分镜 ID")),
                        List.of("shotId"))));

        list.add(fn(T_GENERATE_SHOT_VIDEO,
                "为单个分镜生成视频（消耗积分，按条计费且单价较高）。"
                        + "使用项目当前的比例与分辨率。执行后是后台异步任务，去分镜页看进度。"
                        + "成本由系统计算并写进确认卡，用户确认后才会执行。",
                obj(Map.of("shotId", Map.of("type", "string", "description", "分镜 ID")),
                        List.of("shotId"))));

        /* ---------- 资产 ---------- */
        list.add(fn(T_QUERY_ASSETS,
                "查项目的资产：人物树（根角色→年龄段→造型）、场地、道具，以及每张图的审核状态。"
                        + "要批准/拒绝图、或重新出图前，先用它拿到 assetId 和 imageId。" + ctx,
                obj(Map.of(
                        "projectId", Map.of("type", "string", "description", "项目 ID"),
                        /* 🔴 [v251] 必须把真实枚举值写进 schema：库里的 assets.kind 存的就是中文
                           「人物/场地/道具」。原来这里写 character/location/prop，模型照着传，
                           执行端 equalsIgnoreCase 匹配不上 → 明明有资产却回答「没有任何资产」。
                           实测用户就被这个坑了（问「场地资产」，模型传 kind=location → 0 条）。 */
                        "kind", Map.of("type", "string",
                                "description", "只看某一类，取值必须是这三个中文词之一：人物 / 场地 / 道具。省略=全部",
                                "enum", List.of("人物", "场地", "道具"))),
                        List.of("projectId"))));

        Map<String, Object> assetProps = new LinkedHashMap<>();
        assetProps.put("name", Map.of("type", "string", "description", "资产名（≤120 字）"));
        assetProps.put("nameEn", Map.of("type", "string", "description", "英文名（出图提示词用）"));
        assetProps.put("description", Map.of("type", "string", "description", "外观 / 设定描述（≤2000 字）"));

        list.add(fn(T_UPDATE_ASSET,
                "修改资产的名字或描述。不消耗积分。图片相关（封面、参考图、审核）不在这里改。"
                        + "调用后需要用户二次确认才会真正写入。",
                obj(Map.of(
                        "assetId", Map.of("type", "string", "description", "资产 ID"),
                        "patch", Map.of("type", "object",
                                "description", "只允许 name / nameEn / description",
                                "properties", assetProps)),
                        List.of("assetId", "patch"))));

        list.add(fn(T_REVIEW_ASSET_IMAGE,
                "批准或拒绝某张资产图。批准后它成为该资产的封面（其余图自动变候选）；"
                        + "拒绝只是标记，不删除。不消耗积分，但会改变资产可用状态。"
                        + "调用后需要用户二次确认才会生效。",
                obj(Map.of(
                        "assetId", Map.of("type", "string", "description", "资产 ID"),
                        "imageId", Map.of("type", "string", "description", "图片 ID（先用 query_assets 拿）"),
                        "status", Map.of("type", "string",
                                "description", "approved（批准）或 rejected（拒绝）",
                                /* [v251] 顺手也写死枚举，和 assets.kind 那次是同一类坑：
                                   凡是「库里有确定取值」的参数都不该让模型自由发挥 */
                                "enum", List.of("approved", "rejected"))),
                        List.of("assetId", "imageId", "status"))));

        list.add(fn(T_REGENERATE_ASSET,
                "按新的描述重新生成某张资产图（消耗积分，按张计费）。"
                        + "成本由系统计算并写进确认卡。批量出图不在此工具内，请让用户去资产页操作。",
                obj(Map.of(
                        "assetId", Map.of("type", "string", "description", "资产 ID"),
                        "modelCode", Map.of("type", "string", "description", "可选：指定图片模型，省略用默认")),
                        List.of("assetId"))));

        /* ---- [v252] 新建项目 / 新建资产 ---- */

        Map<String, Object> cpProps = new LinkedHashMap<>();
        cpProps.put("name", Map.of("type", "string", "description", "项目名称（必填，≤120 字）"));
        cpProps.put("type", Map.of("type", "string", "description", "剧集类型，如 短剧 / 漫剧 / 口播，默认 短剧"));
        cpProps.put("totalEpisodes", Map.of("type", "integer",
                "description", "计划总集数（1~10，本项目 CRUD 上限就是 10），默认 1"));
        cpProps.put("aspectRatio", Map.of("type", "string",
                "description", "画面比例", "enum", List.of("9:16", "16:9", "4:3", "3:4", "1:1")));
        cpProps.put("videoResolution", Map.of("type", "string",
                "description", "视频分辨率", "enum", List.of("720P", "480P")));
        cpProps.put("logline", Map.of("type", "string", "description", "一句话简介（≤500 字，用户原话，不要编）"));
        cpProps.put("background", Map.of("type", "string", "description", "项目背景（≤2000 字，用户原话，不要编）"));
        cpProps.put("needScript", Map.of("type", "boolean",
                "description", "是否需要剧本，默认 true；false 表示用户想手动在分镜里搭拍摄脚本"));
        list.add(fn(T_CREATE_PROJECT,
                "新建一个项目（不消耗积分）。调用后生成确认卡，用户点确认才真的建。"
                        + "🔴 名称/简介/背景只能用用户明确给出的内容，用户没说就留空并问他，绝不允许自己编一个。"
                        + "建好后把新项目 ID 告诉用户，并提示下一步可以写剧本或加资产。",
                obj(cpProps, List.of("name"))));

        Map<String, Object> caProps = new LinkedHashMap<>();
        caProps.put("name", Map.of("type", "string", "description", "资产名称（必填，≤120 字）"));
        caProps.put("kind", Map.of("type", "string",
                "description", "资产分类，必须是这三个中文词之一：人物 / 场地 / 道具", "enum", List.of("人物", "场地", "道具")));
        caProps.put("description", Map.of("type", "string",
                "description", "外观 / 设定描述（≤2000 字）。会作为出图提示词，写得越具体出图越准"));
        caProps.put("nameEn", Map.of("type", "string", "description", "英文名（可选，出图模板用）"));
        caProps.put("projectId", Map.of("type", "string",
                "description", "归属项目 ID（省略 = 归到当前打开的项目；显式传空串 = 不归属任何项目）"));
        caProps.put("withImage", Map.of("type", "boolean",
                "description", "是否顺便生成一张图（默认 false = 只建空资产、零积分；"
                        + "true 会按张扣积分，成本写进确认卡）"));
        list.add(fn(T_CREATE_ASSET,
                "新建一个资产（人物 / 场地 / 道具）。默认只建空壳、不消耗积分；"
                        + "withImage=true 时会顺便出图并消耗积分。调用后生成确认卡，用户点确认才真的建。"
                        + "🔴 用户只说了「建一个角色」但没给外观时，先问他长相/风格，不要自己编描述。",
                obj(caProps, List.of("name", "kind"))));

        /* [v253] 缺口补齐：基础工具之后追加按页过滤的新增工具 */
        list.addAll(extraDefinitions(currentProjectId, pageContext));
        return list;
    }

    /* ==================== [v253] 新增工具定义 ==================== */

    private static Map<String, Object> sprop(String desc) {
        return Map.of("type", "string", "description", desc);
    }

    private static Map<String, Object> iprop(String desc) {
        return Map.of("type", "integer", "description", desc);
    }

    private static Map<String, Object> bprop(String desc) {
        return Map.of("type", "boolean", "description", desc);
    }

    private static Map<String, Object> dprop(String desc) {
        return Map.of("type", "number", "description", desc);
    }

    private static Map<String, Object> eprop(String desc, String... values) {
        return Map.of("type", "string", "description", desc, "enum", List.of(values));
    }

    private static Map<String, Object> props(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            m.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        return m;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> extraDefinitions(String projectId, String pageContext) {
        String ctx = projectId == null || projectId.isBlank()
                ? "" : "（未指明项目时默认用当前项目 " + projectId + "）";
        List<Map<String, Object>> all = new ArrayList<>();

        /* ---- 项目 / 流水线 / 导出 ---- */
        all.add(fn(T_DELETE_PROJECT,
                "删除整个项目（含其下所有集/幕/分镜/资产绑定）。🔴 不可恢复，必须先把影响说清楚再调。",
                obj(props("projectId", sprop("要删除的项目 ID")), List.of("projectId"))));

        all.add(fn(T_QUERY_VISUAL_STYLES,
                "查可用的画面风格（系统风格 + 我自己的），以及当前项目选中的风格。",
                obj(props("projectId", sprop("项目 ID（可选，用于返回当前选中项）")), List.of())));

        all.add(fn(T_SET_PROJECT_STYLE,
                "给项目选定画面风格。styleId 传空串表示取消选择。不消耗积分。",
                obj(props("projectId", sprop("项目 ID" + ctx),
                                "styleId", sprop("风格 ID（先用 query_visual_styles 拿；空串=取消选择）")),
                        List.of("projectId", "styleId"))));

        all.add(fn(T_PAUSE_PIPELINE,
                "暂停正在跑的自动流水线（在阶段边界生效）。",
                obj(props("pipelineId", sprop("流水线 ID（先用 query_pipeline_status 拿）")),
                        List.of("pipelineId"))));
        all.add(fn(T_RESUME_PIPELINE, "恢复已暂停的流水线（幂等，不会重复生成）。",
                obj(props("pipelineId", sprop("流水线 ID")), List.of("pipelineId"))));
        all.add(fn(T_CANCEL_PIPELINE, "取消流水线（不可恢复，已生成的内容保留）。",
                obj(props("pipelineId", sprop("流水线 ID")), List.of("pipelineId"))));

        all.add(fn(T_QUERY_RENDER_OUTPUTS,
                "查某集已合成的成片列表（含时长、是否带配音、生成时间）。",
                obj(props("projectId", sprop("项目 ID" + ctx),
                        "episodeNo", iprop("集号，省略=第 1 集")), List.of("projectId"))));

        all.add(fn(T_COMPOSE_EPISODE,
                "把某集的所有分镜视频合成为一集成片（本地 ffmpeg，不消耗积分）。"
                        + "要求该集分镜都已有视频。返回后需要轮询状态。",
                obj(props("projectId", sprop("项目 ID" + ctx),
                        "episodeNo", iprop("集号，省略=第 1 集"),
                        "withVoice", bprop("是否混入配音，默认 true"),
                        "burnSubtitle", bprop("是否烧录字幕，默认 false")),
                        List.of("projectId"))));

        all.add(fn(T_DELETE_RENDER_OUTPUT, "删除某集成片文件（不可恢复）。",
                obj(props("projectId", sprop("项目 ID"),
                        "outputId", sprop("成片 ID（先用 query_render_outputs 拿）")),
                        List.of("projectId", "outputId"))));

        /* ---- 剧本 / 幕 ---- */
        all.add(fn(T_GENERATE_SCRIPT,
                "按主题生成整部剧本（含集/幕/分镜）。🔴 会消耗积分且**价格按实际 token 结算**，"
                        + "事前只能给预估：调用后把确认卡上的预估和「实际以结算为准」一起告诉用户。",
                obj(props("projectId", sprop("项目 ID" + ctx),
                        "theme", sprop("主题/一句话设定（用户原话，不要编）"),
                        "genre", sprop("类型，如 都市/悬疑/甜宠，可选"),
                        "totalEpisodes", iprop("要生成几集（1~99）"),
                        "continuation", bprop("是否接着已有内容续写，默认 false")),
                        List.of("projectId", "theme"))));

        all.add(fn(T_EXPAND_CHARACTERS,
                "让 AI 通读剧本，为角色补全外观描述（写进幕的角色表，用于后续出图）。会消耗积分。",
                obj(props("projectId", sprop("项目 ID" + ctx),
                        "character", sprop("只补某个角色：传角色名。省略=补全所有缺描述的角色"),
                        "model", sprop("可选：指定文本模型")), List.of("projectId"))));

        all.add(fn(T_CREATE_EPISODE, "给项目新建一集（默认追加到最后一集之后）。不消耗积分。",
                obj(props("projectId", sprop("项目 ID" + ctx),
                        "title", sprop("本集标题（可选）"),
                        "logline", sprop("本集梗概（可选，用户没给就别写）")), List.of("projectId"))));

        all.add(fn(T_DELETE_EPISODE, "删除一集及其下所有幕与分镜。🔴 不可恢复。",
                obj(props("episodeId", sprop("剧集 ID（先用 query_script 拿）")), List.of("episodeId"))));

        all.add(fn(T_CREATE_SCENE, "在某集下新建一幕。不消耗积分。",
                obj(props("episodeId", sprop("剧集 ID"),
                        "title", sprop("幕标题（可选）")), List.of("episodeId"))));

        all.add(fn(T_UPDATE_SCENE,
                "改某一幕的内容（标题/地点/日夜/内外景/概要/角色表/正文/结尾状态/拍摄备注）。不消耗积分。"
                        + "幕角色表（characters）是字符串数组，例：[\"苏薇\",\"老周\"]。",
                obj(props("sceneId", sprop("幕 ID"),
                        "patch", Map.of("type", "object", "description",
                                "要改的字段，只允许：title / place / dayNight / indoorOutdoor / summary / "
                                        + "content / endState / shootNotes / characters（字符串数组，幕角色表）",
                                "properties", Map.of(
                                        "characters", Map.of("type", "array",
                                                "items", Map.of("type", "string"),
                                                "description", "幕角色表，传完整名单（不是增量）。"
                                                        + "用于「某角色在这一幕有台词却没被列进本幕角色」的修复")))),
                        List.of("sceneId", "patch"))));

        all.add(fn(T_DELETE_SCENE, "删除一幕及其下所有分镜。🔴 不可恢复；幕下还有分镜时要先跟用户确认。",
                obj(props("sceneId", sprop("幕 ID")), List.of("sceneId"))));

        /* ---- 分镜 / 镜头 / 提示词 / 视频历史 ---- */
        all.add(fn(T_CREATE_SHOT, "在某幕下新建一个分镜。不消耗积分。",
                obj(props("sceneId", sprop("幕 ID"),
                        "title", sprop("分镜标题（可选）"),
                        "prompt", sprop("画面提示词（可选）"),
                        "shotSize", sprop("景别，可选：特写/近景/中景/全景/远景"),
                        "durationSec", dprop("时长（秒），默认 5"),
                        "shotNo", iprop("插入位置，省略=追加到最后")), List.of("sceneId"))));

        all.add(fn(T_DELETE_SHOT, "删除一个分镜（不可恢复）。",
                obj(props("shotId", sprop("分镜 ID")), List.of("shotId"))));

        all.add(fn(T_MOVE_SHOT, "调整分镜在幕内的顺序（改 shotNo）。不消耗积分。",
                obj(props("shotId", sprop("分镜 ID"),
                        "shotNo", iprop("目标序号，从 1 开始")), List.of("shotId", "shotNo"))));

        all.add(fn(T_QUERY_LENSES, "查某个分镜下面的镜头明细（镜头号、景别、机位、运镜、情绪、时长等）。",
                obj(props("shotId", sprop("分镜 ID")), List.of("shotId"))));

        all.add(fn(T_CREATE_LENS, "给分镜手工加一个空镜头。不消耗积分。",
                obj(props("shotId", sprop("分镜 ID")), List.of("shotId"))));
        all.add(fn(T_UPDATE_LENS,
                "改某个镜头的内容（标题/景别/机位/运镜/情绪/画面描述/人物动作/台词/时长/轴线/节拍/音效）。不消耗积分。",
                obj(props("lensId", sprop("镜头 ID"),
                        "patch", Map.of("type", "object", "description",
                                "只允许：title / shotSize / cameraPosition / cameraMovement / mood / "
                                        + "cameraDescription / characterAction / originalDialogue / "
                                        + "durationSec / axis / beat / soundDesign")),
                        List.of("lensId", "patch"))));
        all.add(fn(T_DELETE_LENS, "删除一个镜头（不可恢复）。",
                obj(props("lensId", sprop("镜头 ID")), List.of("lensId"))));
        all.add(fn(T_GENERATE_LENSES,
                "让 AI 把某个分镜拆成多个镜头（自动写景别/运镜/台词）。会消耗积分。",
                obj(props("shotId", sprop("分镜 ID"),
                        "count", iprop("拆几个镜头，省略=按分镜时长自动决定"),
                        "prompt", sprop("额外要求（可选）")), List.of("shotId"))));

        all.add(fn(T_OPTIMIZE_SHOT_PROMPT,
                "按指定方向优化某个分镜的画面提示词（如「更电影感」「换夜景」）。会消耗少量积分。",
                obj(props("shotId", sprop("分镜 ID"),
                        "direction", sprop("优化方向（必填）")), List.of("shotId", "direction"))));

        all.add(fn(T_EXPAND_SHOT_PROMPT,
                "把某个分镜的提示词扩写得更详细。会消耗少量积分。",
                obj(props("shotId", sprop("分镜 ID")), List.of("shotId"))));

        all.add(fn(T_GENERATE_STORYBOARD,
                "按剧本为某集自动生成全套分镜（会覆盖该集已有分镜）。🔴 消耗积分且按 token 结算，事前只能预估。",
                obj(props("projectId", sprop("项目 ID" + ctx),
                        "episodeId", sprop("剧集 ID（先用 query_script 拿）"),
                        "prompt", sprop("额外要求（可选）"),
                        "shotCountLimit", iprop("分镜数上限（可选）")),
                        List.of("projectId", "episodeId"))));

        all.add(fn(T_QUERY_VIDEO_HISTORY,
                "查某个分镜（或整个项目）生成过的视频历史，含审核状态，用来挑最终选用哪条。",
                obj(props("shotId", sprop("分镜 ID（与 projectId 二选一）"),
                        "projectId", sprop("项目 ID（不传 shotId 时按项目查）")), List.of())));

        all.add(fn(T_REVIEW_VIDEO_HISTORY,
                "给某条历史视频打审核标记（采用 / 弃用）。不消耗积分。",
                obj(props("historyId", sprop("历史视频 ID"),
                        "status", eprop("approved=采用，rejected=弃用", "approved", "rejected")),
                        List.of("historyId", "status"))));

        all.add(fn(T_CANCEL_SHOT_VIDEO, "取消某个分镜正在跑的视频生成任务。",
                obj(props("shotId", sprop("分镜 ID")), List.of("shotId"))));

        /* ---- 资产（补） ---- */
        all.add(fn(T_SET_ASSET_COVER,
                "把某个资产的某张图设为封面。不消耗积分。",
                obj(props("assetId", sprop("资产 ID"),
                        "imageId", sprop("图片 ID（先用 query_assets 拿）")), List.of("assetId", "imageId"))));

        all.add(fn(T_DELETE_ASSET_IMAGE, "删除资产的某张候选图（不可恢复，不会删资产本身）。",
                obj(props("assetId", sprop("资产 ID"), "imageId", sprop("图片 ID")),
                        List.of("assetId", "imageId"))));

        all.add(fn(T_ADD_ASSET_REFERENCE,
                "把某张已有图片挂成资产的参考图（出图时会参考它）。不消耗积分。",
                obj(props("assetId", sprop("资产 ID"),
                        "imageUrl", sprop("参考图 URL（必须是以 http/https 开头的已有图片地址）"),
                        "category", eprop("挂到哪一类（省略则人物资产挂「人物」，其余挂 prop）",
                                "人物", "服饰", "发型", "鞋子", "prop")),
                        List.of("assetId", "imageUrl"))));

        all.add(fn(T_QUERY_ASSET_REFERENCES, "查某个资产挂了哪些参考图。",
                obj(props("assetId", sprop("资产 ID")), List.of("assetId"))));

        all.add(fn(T_EXPAND_ASSET_DESC,
                "让 AI 扩写资产的外观描述（会写回资产，出图更准）。会消耗少量积分。",
                obj(props("assetId", sprop("资产 ID"),
                        "model", sprop("可选：指定文本模型")), List.of("assetId"))));

        all.add(fn(T_QUERY_VOICE_PRESETS, "查系统提供的音色预设（名字 + 说明）。做音色前先查。",
                obj(props(), List.of())));

        all.add(fn(T_APPLY_ASSET_VOICE,
                "给资产套用某个系统音色（音频地址由后端从库里取）。不消耗积分。",
                obj(props("assetId", sprop("资产 ID"),
                        "presetId", sprop("音色 ID（先用 query_voice_presets 拿）")),
                        List.of("assetId", "presetId"))));

        all.add(fn(T_CLEAR_ASSET_VOICE, "清掉资产当前的音色。",
                obj(props("assetId", sprop("资产 ID")), List.of("assetId"))));

        all.add(fn(T_GENERATE_ASSETS_BATCH,
                "批量生成资产图（人物/场地/道具）。🔴 按张计费（每张价格由后端算），"
                        + "调用前必须让用户知道会生成多少张、总共多少积分。"
                        + "两种用法：① 不传 assetIds —— 从剧本里抽「还没有的新资产」并出图；"
                        + "② 传 assetIds —— **只给这几个已有资产补图**，这是体检清单里「缺主图」的标准修法，"
                        + "不会重复生成已有图、不浪费积分。",
                obj(props("projectId", sprop("项目 ID" + ctx),
                        "assetIds", Map.of("type", "array", "items", Map.of("type", "string"),
                                "description", "要补图的具体资产 ID 列表（来自 audit_project 的 samples/allIds）。"
                                        + "传了就只处理这些，不再抽新候选。最多 " + BATCH_ASSET_LIMIT + " 个"),
                        "assetTypes", sprop("要生成哪几类，逗号分隔：character,location,prop（默认全选）"),
                        "modelCode", sprop("可选：指定图像模型")), List.of("projectId"))));

        all.add(fn(T_REVERSE_LOOK,
                "从某个造型反推服饰/发型/鞋子（会生成新图，按张计费）。",
                obj(props("assetId", sprop("目标资产 ID（人物根角色或造型）"),
                        "sourceLookId", sprop("源造型资产 ID"),
                        "categories", sprop("要反推哪几类，逗号分隔：服饰,发型,鞋子（默认全部）")),
                        List.of("assetId"))));

        /* ---- 配音任务 ---- */
        all.add(fn(T_QUERY_NARRATION, "查我的配音/旁白任务列表（状态、进度、片段数）。",
                obj(props(), List.of())));

        all.add(fn(T_RETRY_NARRATION, "重试失败的配音任务（会重新消耗积分）。",
                obj(props("taskId", sprop("任务 ID")), List.of("taskId"))));

        all.add(fn(T_CANCEL_NARRATION, "取消正在跑的配音任务。",
                obj(props("taskId", sprop("任务 ID")), List.of("taskId"))));

        Set<String> allow = extrasForPage(pageContext);
        if (allow == null) {
            return all;
        }
        List<Map<String, Object>> filtered = new ArrayList<>();
        for (Map<String, Object> d : all) {
            Map<String, Object> f = (Map<String, Object>) d.get("function");
            if (allow.contains(String.valueOf(f.get("name")))) {
                filtered.add(d);
            }
        }
        return filtered;
    }
}
