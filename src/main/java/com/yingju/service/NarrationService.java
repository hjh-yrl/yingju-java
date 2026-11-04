package com.yingju.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.yingju.common.ApiException;
import com.yingju.dto.Dtos;
import com.yingju.entity.ApiCallLog;
import com.yingju.entity.Asset;
import com.yingju.entity.AssetImage;
import com.yingju.entity.Episode;
import com.yingju.entity.ModelCatalog;
import com.yingju.entity.NarrationClassify;
import com.yingju.entity.NarrationTask;
import com.yingju.entity.Project;
import com.yingju.entity.Scene;
import com.yingju.entity.Shot;
import com.yingju.mapper.ApiCallLogMapper;
import com.yingju.mapper.AssetImageMapper;
import com.yingju.mapper.AssetMapper;
import com.yingju.mapper.EpisodeMapper;
import com.yingju.mapper.ModelCatalogMapper;
import com.yingju.mapper.NarrationClassifyMapper;
import com.yingju.mapper.NarrationTaskMapper;
import com.yingju.mapper.ProjectMapper;
import com.yingju.mapper.SceneMapper;
import com.yingju.mapper.ShotMapper;
import com.yingju.security.LoginUser;
import com.yingju.service.director.DirectorDict;
import com.yingju.util.Secure;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * [v237] 口播视频生成：提示词异步生成 + 一键落成项目分镜。
 *
 * <p>两步语义（用户流程原话：「点生成提示词 → 关弹窗后台跑 → 跑完自动弹窗看结果 → 下一步填项目信息」）：
 * <ol>
 *   <li>{@link #submit} 只落一条 {@code narration_tasks} 行并**立刻返回 taskId**，
 *       真正的模型调用在 {@link #executor} 里跑 —— 前端关掉弹窗也不影响，靠 {@link #poll} 轮询；</li>
 *   <li>{@link #commit} 把生成结果按「片段N：」拆成 N 个分镜，同时建项目 / 1 集 / 1 幕。</li>
 * </ol>
 *
 * <p><b>为什么不做视频理解</b>：用户明确否决过（「不需要你操心这些」）——
 * 输入侧只要「源视频地址 + 参考图清单」，正文全部来自后台配置的两张模板
 * （{@code narration_prompt_15} / {@code narration_prompt_30}），
 * 这样运营在后台改模板就等于改效果，不用发版。
 *
 * <p><b>不计费</b>：本功能未接入积分扣减（需求没提），只写 {@code api_call_logs}
 * 留调用痕迹，避免以后对不上账时无从查起。
 */
@Slf4j
@Service
public class NarrationService {

    private static final ObjectMapper OM = new ObjectMapper();

    /** 后台模型 code 的兜底值；实际库里存的是带日期的 code（如 -260915），故解析时带前缀回退 */
    @Value("${yingju.narration.model-code:doubao-seed-2-1-pro}")
    private String modelCode;

    /** 参考图上限 9 张（前端编号「图片1-9」，与模板里的 {refList} 一一对应） */
    private static final int MAX_REF_IMAGES = 9;
    /** 分镜数上限：模型偶尔会把「片段」写成一两百条，落库前必须收口 */
    private static final int MAX_FRAGMENTS = 30;
    /** 分段档位只认这两档（各自对应一张后台模板），其它值一律按 30 归一 */
    private static final Set<Integer> SEGMENT_CHOICES = Set.of(15, 30);
    private static final List<String> RATIOS = List.of("9:16", "16:9", "4:3", "3:4", "1:1");
    private static final List<String> RESOLUTIONS = List.of("480P", "720P", "1080P");
    /** running 超过该时长视为「已中断」（进程重启 / 上游挂住）—— 只在 poll 时纠正，不改状态机 */
    private static final long STALE_RUNNING_MS = 10 * 60 * 1000L;
    /** 任务栏列表上限：与 script_tasks 的口径一致（60），够覆盖多次连续生成，不把侧栏撑爆 */
    private static final int LIST_LIMIT = 30;

    /**
     * 片段标识行，三种写法都要认：
     * · `【片段1】`（后台模板里「输出模板」段用的就是这种）
     * · `片段1：` / `片段 1:`（早期模板口径）
     * · markdown 装饰（`**片段2：**`、`## 片段3:`）
     * 行首锚定（(?m)^）是刻意的 —— 正文里偶尔出现「片段」二字不会被误切。
     */
    private static final Pattern FRAGMENT_LINE = Pattern.compile(
            "(?m)^[\\s\\u3000>#*_\\-]*(?:【\\s*片段\\s*[0-9]{1,4}\\s*】|片段\\s*[0-9]{1,4}\\s*[*_\\s]*[：:])");

    /**
     * [v239] 片段正文里的时间码，三种写法都要认（用户模板实测出现过前两种）：
     * · `0-5.0秒` / `0～5.5s` / `0 — 4.2 秒`（秒数区间，模板「镜号1｜框架式全景｜0-5.0秒」就是这种）
     * · `0:00-0:05.5`（时钟区间，别的模板口径）
     * · `时长：5.5秒`（只有一个值）
     * 必须带秒/时钟单位才认 —— 否则 `镜号1`、`@图片1` 里的数字会被当成时长。
     */
    private static final Pattern TIME_RANGE = Pattern.compile(
            "(\\d{1,3}(?:\\.\\d{1,2})?)\\s*[-–—~～至到]\\s*(\\d{1,3}(?:\\.\\d{1,2})?)\\s*(?i:秒|secs?|s)");
    private static final Pattern CLOCK_RANGE = Pattern.compile(
            "(\\d{1,2}):(\\d{2})(?:\\.(\\d{1,2}))?\\s*[-–—~～至到]\\s*(\\d{1,2}):(\\d{2})(?:\\.(\\d{1,2}))?");
    private static final Pattern SINGLE_DURATION = Pattern.compile(
            "(?i:时长|duration)\\s*[:：]?\\s*(\\d{1,3}(?:\\.\\d{1,2})?)\\s*(?i:秒|secs?|s)");

    private final NarrationTaskMapper taskMapper;
    private final NarrationClassifyMapper classifyMapper;
    private final ProjectMapper projectMapper;
    private final EpisodeMapper episodeMapper;
    private final SceneMapper sceneMapper;
    private final ShotMapper shotMapper;
    private final ModelCatalogMapper catalogMapper;
    private final ApiCallLogMapper apiCallLogMapper;
    /* [v241] 口播落库时把上传的参考图**真正落成资产**（原来只写了裸 URL 进 shots.ref_images，
       制作界面靠 ref-index 反查不到 kind → 分组轮转瞎猜 → @ImageN 整体错位） */
    private final AssetMapper assetMapper;
    private final AssetImageMapper assetImageMapper;
    private final PromptTemplateService templates;
    private final ModelGatewayService gateway;
    private final VisualStyleService styleService;
    /** [v243] 人物资产落库后要自动镜像到火山虚拟人像库（用户要求） */
    private final VolcAssetService volcAssetService;

    /**
     * 2 线程足够：一次生成只是一次 chat 调用（秒级~十几秒），
     * 线程数再大只会把上游 429 概率抬高，对吞吐没有帮助。
     * daemon 化：进程退出不被这些任务拖住（跑一半的会留在 running，由 poll 的 stale 判定收口）。
     */
    private final ExecutorService executor = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "narration-prompt");
        t.setDaemon(true);
        return t;
    });

    public NarrationService(NarrationTaskMapper taskMapper, NarrationClassifyMapper classifyMapper,
                            ProjectMapper projectMapper,
                            EpisodeMapper episodeMapper, SceneMapper sceneMapper, ShotMapper shotMapper,
                            ModelCatalogMapper catalogMapper, ApiCallLogMapper apiCallLogMapper,
                            AssetMapper assetMapper, AssetImageMapper assetImageMapper,
                            PromptTemplateService templates, ModelGatewayService gateway,
                            VisualStyleService styleService, VolcAssetService volcAssetService) {
        this.taskMapper = taskMapper;
        this.classifyMapper = classifyMapper;
        this.projectMapper = projectMapper;
        this.episodeMapper = episodeMapper;
        this.sceneMapper = sceneMapper;
        this.shotMapper = shotMapper;
        this.catalogMapper = catalogMapper;
        this.apiCallLogMapper = apiCallLogMapper;
        this.assetMapper = assetMapper;
        this.assetImageMapper = assetImageMapper;
        this.templates = templates;
        this.gateway = gateway;
        this.styleService = styleService;
        this.volcAssetService = volcAssetService;
    }

    /* ==================== ① 提交（异步） ==================== */

    /**
     * 提交提示词生成任务，立即返回 taskId。
     *
     * <p>⚠️ 参数校验必须**排在写库之前**：这是「入口守卫 + 长耗时调用」的反面教材位，
     * 先落库再校验会留下一条永远 running 的脏任务。
     */
    public String submit(LoginUser user, Dtos.NarrationSubmitReq req) {
        if (req == null) {
            throw ApiException.badRequest("请求体不能为空");
        }
        int seg = normalizeSegment(req.segmentSeconds());
        String sourceUrl = nz(req.sourceUrl()).trim();
        if (!sourceUrl.isEmpty() && !isHttpUrl(sourceUrl)) {
            throw ApiException.badRequest("视频地址不合法（只支持 http/https）");
        }
        List<String> refs = normalizeRefImages(req.refImages());
        String kind = "link".equalsIgnoreCase(nz(req.sourceKind())) ? "link" : "upload";
        if ("link".equals(kind) && sourceUrl.isEmpty()) {
            throw ApiException.badRequest("请填写视频链接");
        }

        NarrationTask t = new NarrationTask();
        t.setId(Secure.uuid());
        t.setUserId(user.id());
        t.setStatus("running");
        /* [v239] 步骤文案一律**短**：它主要消费方是右侧任务栏（卡片宽 ~264px，
           日期占了 ~110px、状态 ~35px，只剩 ~9 个汉字的位置），
           旧文案「正在生成提示词（doubao-… · 参考视频 1 段 · 参考图 2 张）…」会被截成空。
           详细信息（模型名/素材数）走日志，不进这列。 */
        t.setCurrentStep("准备中…");
        t.setSegmentSeconds(seg);
        t.setSourceKind(kind);
        t.setSourceUrl(sourceUrl);
        t.setRefImages(writeJson(refs));
        /* [v240] 用户确认过的分类结果（可能为空 = 前端没走分类阶段，保持旧行为） */
        t.setRefKinds(writeRefKinds(req.refKinds()));
        t.setFragmentCount(0);
        Date now = new Date();
        t.setCreatedAt(now);
        t.setUpdatedAt(now);
        taskMapper.insert(t);

        log.info("[v237] 口播提示词任务已提交 task={} user={} 分段={}s 参考图={} 张 源={}",
                t.getId(), user.id(), seg, refs.size(), sourceUrl.isEmpty() ? "-" : sourceUrl);
        executor.submit(() -> runAsync(t.getId()));
        return t.getId();
    }

    /** 后台线程体：任何异常都必须自己吞掉并落到任务行（否则线程池只会打一行 stderr，用户端永远转圈） */
    private void runAsync(String taskId) {
        NarrationTask t = taskMapper.selectById(taskId);
        if (t == null) {
            return;
        }
        String modelCodeUsed = "";
        int tokens = 0;
        int latency = 0;
        String providerName = "-";
        long started = System.currentTimeMillis();
        try {
            int seg = normalizeSegment(t.getSegmentSeconds());
            List<String> refs = readJson(t.getRefImages());
            step(taskId, "读模板…");
            String prompt = renderPrompt(seg, t.getSourceUrl(), refs);
            if (prompt == null || prompt.isBlank()) {
                throw new IllegalStateException("后台未配置「口播提示词·" + seg + " 秒分段」模板（提示词模板页可新增）");
            }
            /* [v240] 用户在分类页确认过的每张图类目 → 注入正文末尾一行。
               为什么要注入：后台模板要求「自动识别参考图分类」，而分类这件更确定的事
               已经在**上游一步**让用户确认过了，模型再猜一遍只会更差（也更容易把 @图片2 写成人物）。
               unknown 不注入（待分类等于没信息，别占上下文）。 */
            String kindsText = refKindsText(readRefKinds(t.getRefKinds()));
            if (!kindsText.isEmpty()) {
                prompt = prompt + "\n\n" + kindsText;
                log.info("[v240] 已注入确认过的参考图分类：{}", kindsText);
            }

            ModelCatalog model = pickModel();
            modelCodeUsed = model.getModelCode();
            /* [v238] 关键修复：把参考图/参考视频**真的发给模型**。
               原来只发文字，而用户后台模板要求「根据上传参考图和参考视频复刻」，
               模型收到纯文本只能回「没检测到可用的图片或视频素材」。
               素材用公网 URL（MinIO public_base 匿名可读）→ 上游可直接拉取。 */
            List<Map<String, Object>> parts = buildContentParts(prompt, t.getSourceUrl(), refs);
            /* [v239] 报文形状留痕（只打 type 列表，不打正文）：
               用户明确否掉了 `【图片N】`/`【参考视频…】` 这些 text 标注，
               以后核对「到底发了几个 media part」看这一行即可，不必再花额度跑一次真调用。 */
            log.info("[v239] 多模态报文 parts={}", parts.stream().map(p -> String.valueOf(p.get("type"))).toList());
            boolean withVideo = !nz(t.getSourceUrl()).isBlank();
            step(taskId, "生成中…");
            /* 素材与模型的细节只进日志（任务卡那一列放不下，见 submit 里的注释） */
            log.info("[v239] 口播提示词调用 model={} 参考视频={} 参考图={} 段",
                    nz(model.getModelName()), withVideo ? 1 : 0, refs.size());
            ModelGatewayService.ChatResult res = gateway.invokeChat(model, prompt, parts, t.getUserId(), "口播提示词", null);
            latency = res.latencyMs();
            tokens = res.totalTokens() == null ? 0 : res.totalTokens();
            providerName = res.provider() == null ? "-" : nz(res.provider().getName());
            if (!res.ok()) {
                throw new IllegalStateException("提示词生成失败：" + nz(res.reason()));
            }
            String content = nz(res.content()).trim();
            if (content.isEmpty()) {
                throw new IllegalStateException("模型返回内容为空，请重试");
            }
            List<String> fragments = splitFragments(content);
            finish(taskId, content, fragments.size());
            log.info("[v237] 口播提示词生成完成 task={} 片段={} 模型={} 耗时={}ms 总用时={}ms",
                    taskId, fragments.size(), modelCodeUsed, latency, System.currentTimeMillis() - started);
            writeApiLog(t.getUserId(), "success", providerName, modelCodeUsed, latency, tokens, "");
        } catch (Exception e) {
            /* v187 失败四律：收口代码自己也要兜住异常；异常文案要能被人看懂（直接展示在前端） */
            String msg = e.getMessage() == null || e.getMessage().isBlank() ? e.toString() : e.getMessage();
            /* 上游按「拉取时拿到的 Content-Type」判视频类型：旧对象若被存成 application/octet-stream，
               报错原文是 `The request failed because the video mimetype application/octet-stream is not supported`
               —— 直白翻译成「重新上传一次」（重新上传会按扩展名写正确 mime） */
            if (msg.contains("mimetype")) {
                msg = "参考视频格式未被上游接受（存储里的 Content-Type 不是视频类型），请重新上传这段视频再试";
            }
            fail(taskId, slice(msg, 300));
            log.warn("[v237] 口播提示词生成失败 task={} err={}", taskId, e.toString());
            writeApiLog(t.getUserId(), "failed", providerName, modelCodeUsed,
                    latency > 0 ? latency : (int) (System.currentTimeMillis() - started), tokens, slice(msg, 200));
        }
    }

    /**
     * 构造多模态 content 数组：**提示词正文 + 参考视频 + 参考图（按上传顺序）**，不再插文字标注。
     *
     * <p>[v239] 用户明确否掉了上一版的 `【参考视频（原始口播视频…）】` / `【图片1】` 这些 text part
     * （原话「需要这些标注吗，神经病啊」）—— 那些标注是模型自己该从素材里看出来的信息，
     * 塞进报文只是噪音，还会挤占上下文。现在只发：一段正文 + 若干 media part。
     *
     * <p>⚠️ 编号仍然**靠数组顺序**表达（第 1 张图 = 模板里的 @图片1）：
     * `image_url` 按 refs 原顺序追加，不要去重、不要排序，否则 @图片X 会整体错位。
     *
     * <p>只有素材是**公网 URL** 时才放 URL（MinIO 的 public_base 匿名可读，实测 GET 200）；
     * 上游拉不到就是拉不到，不做本地兜底 —— 少了视频它只会编时长和镜号。
     */
    private List<Map<String, Object>> buildContentParts(String prompt, String videoUrl, List<String> refs) {
        List<Map<String, Object>> parts = new ArrayList<>();
        parts.add(Map.of("type", "text", "text", nz(prompt)));
        String v = nz(videoUrl).trim();
        if (isHttpUrl(v)) {
            parts.add(Map.of("type", "video_url", "video_url", Map.of("url", v)));
        }
        for (String u : refs == null ? List.<String>of() : refs) {
            if (!isHttpUrl(u)) {
                continue;
            }
            parts.add(Map.of("type", "image_url", "image_url", Map.of("url", u)));
        }
        return parts;
    }

    /** 渲染模板：占位符口径与迁移脚本注释一致（单花括号，renderCustom 负责替换） */
    private String renderPrompt(int seg, String videoUrl, List<String> refs) {
        Map<String, String> vars = new LinkedHashMap<>();
        vars.put("segmentSeconds", String.valueOf(seg));
        vars.put("refCount", String.valueOf(refs.size()));
        vars.put("refList", refs.isEmpty() ? "无" : refListText(refs.size()));
        vars.put("videoUrl", nz(videoUrl));
        return templates.renderCustom("narration_prompt_" + seg, vars);
    }

    private static String refListText(int count) {
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i <= count; i++) {
            if (i > 1) {
                sb.append("、");
            }
            sb.append("图片").append(i);
        }
        return sb.toString();
    }

    /**
     * 取目标模型：先精确匹配（后台可能直接存 doubao-seed-2-1-pro），
     * 再按前缀回退（库里实际是 doubao-seed-2-1-pro-260915 这种带版本号的 code）。
     * 只认 enabled，且优先 is_default —— 不符合条件时**报错而不是悄悄换模型**（换模型等于换效果）。
     */
    private ModelCatalog pickModel() {
        String code = nz(modelCode).trim();
        ModelCatalog row = null;
        if (!code.isEmpty()) {
            row = catalogMapper.selectOne(new LambdaQueryWrapper<ModelCatalog>()
                    .eq(ModelCatalog::getModelCode, code)
                    .eq(ModelCatalog::getStatus, "enabled")
                    .last("limit 1"));
            if (row == null) {
                List<ModelCatalog> rows = catalogMapper.selectList(new LambdaQueryWrapper<ModelCatalog>()
                        .likeRight(ModelCatalog::getModelCode, code)
                        .eq(ModelCatalog::getStatus, "enabled")
                        .orderByDesc(ModelCatalog::getIsDefault)
                        .orderByDesc(ModelCatalog::getCreatedAt)
                        .last("limit 1"));
                if (!rows.isEmpty()) {
                    row = rows.get(0);
                }
            }
        }
        if (row == null) {
            throw new IllegalStateException("模型 " + code + " 未在后台启用（模型管理里开启后再试）");
        }
        return row;
    }

    /* ==================== ①' 参考图分类（v240 前置阶段） ==================== */

    /**
     * 类目白名单 —— 提示词契约、后端校验、前端下拉三处必须**逐字一致**。
     * 改这里要同步改前端 `KIND_LABEL`（`NarrationDialog.tsx`）与后台模板说明。
     */
    private static final List<String> KINDS = List.of(
            "character", "scene", "prop", "costume", "hairstyle", "shoes", "unknown");

    /** 类目中文名（注入正文用；unknown 不注入，避免给模型添噪音） */
    private static final Map<String, String> KIND_CN = Map.of(
            "character", "人物", "scene", "场景", "prop", "道具",
            "costume", "服饰", "hairstyle", "发型", "shoes", "鞋", "unknown", "待分类");

    /**
     * [v242] 年龄段中文名 → 资产库的 age_code。
     *
     * <p>必须与前端 `AGE_PRESETS`（AssetStudioPanel.tsx）**逐字一致** —— 那里是人工建角色时
     * 的同一份枚举，两边对不上会出现「落库建的年龄段在资产工作台里显示成另一个」。
     *
     * <p>为什么落人物资产需要它：人物资产是**三级树**（根角色 → 年龄段 → 造型），
     * 图片挂在造型上；只建一行扁平资产的话，资产工作台打开就是「该角色还没建年龄段」的引导页，
     * 用户没法给它加造型、也没法挂音色（音色挂年龄段）。
     */
    private static final Map<String, String> AGE_CODES = Map.of(
            "婴儿", "01", "幼儿", "02", "儿童", "04",
            "少年", "10", "青年", "15", "成年", "25",
            "中年", "45", "老年", "65", "高龄", "80");

    /** 模型没给/给错年龄时的兜底（「青年」是短剧素材里最常见的，且可读性最好） */
    private static final String DEFAULT_AGE_NAME = "青年";

    /**
     * 内置分类提示词 —— 后台没配 `narration_classify` 模板时用它兜底。
     *
     * <p>为什么必须有代码兜底：识别结果是**下游按字段建资产**的依据，契约不能被一次
     * 模板误编辑搞崩（后台模板页允许自由编辑）。所以「有模板用模板、没有用内置」。
     *
     * <p>契约要点（改之前先看）：只输出 JSON 数组、长度 = 图片数、index 从 1 起、kind 取枚举。
     */
    private static String defaultClassifyPrompt(int count) {
        return """
                你是短视频素材分类器。下面是按上传顺序排列的 %d 张图片，请逐张判断它属于哪一类资产。

                类目只能取这 7 个英文值：
                character（人物）/ scene（场景、场地、背景）/ prop（道具、商品）/
                costume（服装、鞋服类商品图）/ hairstyle（发型、假发）/ shoes（鞋子）/ unknown（判断不了）

                判定口径：
                1. 画面主体是完整的人（能看清身份/穿着）→ character；只露手、腿、局部 → 不算人物；
                2. 服装/发型/鞋子被**单独拍成商品图** → costume / hairstyle / shoes；
                   穿在人身上、作为人物整体一部分出现 → 仍算 character；
                3. 只看到环境、空间、室内外场景 → scene；
                4. 其余可拿在手里、摆在那里的物体 → prop；
                5. 判断不了就写 unknown，**不许猜**。

                只输出一个 JSON 数组，不要任何解释文字、不要 markdown 代码块，长度必须正好 %d 项，
                index 从 1 开始，与图片顺序一一对应。字段：
                {"index":1,"kind":"prop","name":"护手霜","confidence":0.86,"age":"","evidence":"手持白色软管特写，正面有品牌字样"}
                {"index":2,"kind":"character","name":"长发女子","confidence":0.9,"age":"青年","evidence":"正面全身人像，二十多岁女性"}

                · name：2~10 个汉字的具体名称，不要写句子；
                · confidence：0~1 的小数，拿不准就写 0.5 以下；
                · age：**只有 kind=character 时才给**，取值只能是
                  婴儿 / 幼儿 / 儿童 / 少年 / 青年 / 成年 / 中年 / 老年 / 高龄 之一；
                  看不出年龄就写 青年；其它类目一律写空字符串 "";
                · evidence：一句话说依据（看到了什么），不超过 30 字。
                """.formatted(count, count);
    }

    /**
     * 提交分类任务，立即返回 id（弹窗内轮询，**不关窗**）。
     *
     * <p>用户流程原话：「点击之后不要关闭弹窗，而是下一步按钮置为灰色并转圈，
     * 把图片传给大模型先进行分类，模型分类完成之后给用户确认」。
     *
     * <p>⚠️ 与 {@link #submit} 一样：所有参数校验排在写库之前，避免留下永远 running 的脏行。
     */
    public String submitClassify(LoginUser user, Dtos.NarrationClassifyReq req) {
        if (req == null) {
            throw ApiException.badRequest("请求体不能为空");
        }
        List<String> refs = normalizeRefImages(req.refImages());
        if (refs.isEmpty()) {
            throw ApiException.badRequest("请先上传参考图片");
        }
        /* 缩略图只保留合法项；数量与 refs 对不上就整组丢弃（宁可多花 token 也不许错位） */
        List<String> thumbs = new ArrayList<>();
        for (String s : req.thumbImages() == null ? List.<String>of() : req.thumbImages()) {
            String u = nz(s).trim();
            thumbs.add(isHttpUrl(u) ? u : "");
        }
        if (thumbs.size() != refs.size()) {
            thumbs.clear();
        }

        NarrationClassify c = new NarrationClassify();
        c.setId(Secure.uuid());
        c.setUserId(user.id());
        c.setStatus("running");
        c.setCurrentStep("识别中…");
        c.setRefImages(writeJson(refs));
        c.setThumbImages(writeJson(thumbs));
        Date now = new Date();
        c.setCreatedAt(now);
        c.setUpdatedAt(now);
        classifyMapper.insert(c);

        log.info("[v240] 参考图分类已提交 id={} user={} 图片={} 张（缩略图 {} 张）",
                c.getId(), user.id(), refs.size(), thumbs.isEmpty() ? 0 : thumbs.size());
        executor.submit(() -> runClassifyAsync(c.getId()));
        return c.getId();
    }

    /** 分类线程体：异常必须自己吞掉落到行上（与 runAsync 同一套「失败四律」） */
    private void runClassifyAsync(String id) {
        NarrationClassify c = classifyMapper.selectById(id);
        if (c == null) {
            return;
        }
        long started = System.currentTimeMillis();
        String modelCodeUsed = "-";
        try {
            List<String> refs = readJson(c.getRefImages());
            List<String> thumbs = readJson(c.getThumbImages());
            List<String> urls = new ArrayList<>();
            for (int i = 0; i < refs.size(); i++) {
                String t = i < thumbs.size() ? thumbs.get(i) : "";
                urls.add(isHttpUrl(t) ? t : refs.get(i));
            }
            ModelCatalog model = pickModel();
            modelCodeUsed = model.getModelCode();

            /* 后台可覆盖提示词（运营能调判定口径）；没配就用内置契约兜底 */
            String prompt = templates.renderCustom("narration_classify",
                    Map.of("refCount", String.valueOf(urls.size())));
            if (prompt == null || prompt.isBlank()) {
                prompt = defaultClassifyPrompt(urls.size());
            }

            List<Map<String, Object>> parts = new ArrayList<>();
            parts.add(Map.of("type", "text", "text", prompt));
            for (String u : urls) {
                parts.add(Map.of("type", "image_url", "image_url", Map.of("url", u)));
            }
            log.info("[v240] 分类报文 model={} 图片={} 张", nz(model.getModelName()), urls.size());

            ModelGatewayService.ChatResult res =
                    gateway.invokeChat(model, prompt, parts, c.getUserId(), "口播图片分类", null);
            if (!res.ok()) {
                throw new IllegalStateException("图片分类失败：" + nz(res.reason()));
            }
            List<Dtos.NarrationClassifyItem> items = normalizeClassify(res.content(), urls.size());
            String json = OM.writeValueAsString(items);
            classifyMapper.update(null, new LambdaUpdateWrapper<NarrationClassify>()
                    .set(NarrationClassify::getStatus, "done")
                    .set(NarrationClassify::getCurrentStep, "识别完成")
                    .set(NarrationClassify::getResultJson, json)
                    .set(NarrationClassify::getError, null)
                    .set(NarrationClassify::getUpdatedAt, new Date())
                    .eq(NarrationClassify::getId, id));
            log.info("[v240] 参考图分类完成 id={} 张数={} 模型={} 耗时={}ms",
                    id, items.size(), modelCodeUsed, System.currentTimeMillis() - started);
            writeApiLog(c.getUserId(), "success", res.provider() == null ? "-" : nz(res.provider().getName()),
                    modelCodeUsed, res.latencyMs(), res.totalTokens() == null ? 0 : res.totalTokens(), "");
        } catch (Exception e) {
            String msg = e.getMessage() == null || e.getMessage().isBlank() ? e.toString() : e.getMessage();
            if (msg.contains("mimetype")) {
                msg = "参考图格式未被上游接受，请重新上传图片再试";
            }
            failClassify(id, slice(msg, 300));
            log.warn("[v240] 参考图分类失败 id={} err={}", id, e.toString());
            writeApiLog(c.getUserId(), "failed", "-", modelCodeUsed,
                    (int) (System.currentTimeMillis() - started), 0, slice(msg, 200));
        }
    }

    /** 分类任务状态（弹窗内轮询；孤儿 running 就地纠正，与 {@link #poll} 同一口径） */
    public Dtos.NarrationClassifyDto pollClassify(LoginUser user, String id) {
        NarrationClassify c = classifyMapper.selectById(id);
        if (c == null) {
            throw ApiException.notFound("任务不存在");
        }
        if (!user.id().equals(c.getUserId())) {
            throw ApiException.forbidden("无权操作该任务");
        }
        if ("running".equals(c.getStatus()) && c.getUpdatedAt() != null
                && System.currentTimeMillis() - c.getUpdatedAt().getTime() > STALE_RUNNING_MS) {
            failClassify(id, "识别已中断（服务重启或超时），请重新识别");
            c = classifyMapper.selectById(id);
        }
        return new Dtos.NarrationClassifyDto(c.getId(), c.getStatus(), nz(c.getCurrentStep()),
                readClassifyItems(c.getResultJson()), nz(c.getError()));
    }

    private void failClassify(String id, String error) {
        classifyMapper.update(null, new LambdaUpdateWrapper<NarrationClassify>()
                .set(NarrationClassify::getStatus, "failed")
                .set(NarrationClassify::getCurrentStep, "识别失败")
                .set(NarrationClassify::getError, error)
                .set(NarrationClassify::getUpdatedAt, new Date())
                .eq(NarrationClassify::getId, id)
                /* 与 finish/fail 同口径：只收 running，别把已 done 的行改坏 */
                .eq(NarrationClassify::getStatus, "running"));
    }

    private List<Dtos.NarrationClassifyItem> readClassifyItems(String json) {
        if (json == null || json.isBlank()) {
            return new ArrayList<>();
        }
        try {
            List<Dtos.NarrationClassifyItem> list =
                    OM.readValue(json, new TypeReference<List<Dtos.NarrationClassifyItem>>() {
                    });
            return list == null ? new ArrayList<>() : list;
        } catch (Exception e) {
            return new ArrayList<>();
        }
    }

    /**
     * 把模型输出**归一化**成「长度恒等于图片数」的数组 —— 这段是识别功能稳定性的关键。
     *
     * <p>模型一定会偶发跑偏（包 markdown 围栏、少给一项、kind 写中文、confidence 给字符串），
     * 这里逐条兜住，**不把脏数据丢给用户**，也不因为一条不合规就整批失败：
     * <ul>
     *   <li>锚点只用 index（数组顺序不可信：模型会乱序/重复）；</li>
     *   <li>缺项补 unknown（前端会显示「待确认」）；</li>
     *   <li>kind 不在白名单 → unknown；name 空 → 未命名N；confidence → 钳制 0~1，缺失给 0.5。</li>
     * </ul>
     * 但「整体不是 JSON」属于硬失败 → 抛异常让任务 failed（可重试），不能返回一堆 unknown 蒙混。
     */
    static List<Dtos.NarrationClassifyItem> normalizeClassify(String raw, int count) {
        List<Map<String, Object>> rows = parseJsonArray(raw);
        Map<Integer, Map<String, Object>> byIndex = new LinkedHashMap<>();
        int seq = 0;
        for (Map<String, Object> r : rows) {
            seq++;
            int idx = intOf(r.get("index"), seq);
            if (idx < 1 || idx > count || byIndex.containsKey(idx)) {
                continue;
            }
            byIndex.put(idx, r);
        }
        List<Dtos.NarrationClassifyItem> out = new ArrayList<>();
        for (int i = 1; i <= count; i++) {
            Map<String, Object> r = byIndex.get(i);
            if (r == null) {
                out.add(new Dtos.NarrationClassifyItem(i, "unknown", "未命名" + i, 0.0,
                        "模型没给出这一张的判定", ""));
                continue;
            }
            String kind = normKind(str(r.get("kind")));
            String name = slice(nz(str(r.get("name"))).trim(), 20);
            if (name.isEmpty()) {
                name = "未命名" + i;
            }
            out.add(new Dtos.NarrationClassifyItem(i, kind, name,
                    clamp01(dbl(r.get("confidence"), 0.5)),
                    slice(nz(str(r.get("evidence"))).trim(), 60),
                    /* [v242] 年龄只对人物有意义：非人物一律清空，避免用户把「道具」改成「人物」后
                       残留一个不存在的年龄段（前端下拉会显示成空） */
                    normAge(str(r.get("age")), kind)));
        }
        return out;
    }

    /**
     * [v242] 年龄段归一：只认 9 个中文枚举（也接受模型直接给 code），非人物一律空。
     * 拿不准就返回空 → 落库时按 {@link #DEFAULT_AGE_NAME} 兜底，不在这里替模型编。
     */
    static String normAge(String raw, String kind) {
        if (!"character".equals(kind)) {
            return "";
        }
        String v = nz(raw).trim();
        if (v.isEmpty()) {
            return "";
        }
        if (AGE_CODES.containsKey(v)) {
            return v;
        }
        for (Map.Entry<String, String> e : AGE_CODES.entrySet()) {
            if (e.getValue().equals(v)) {
                return e.getKey();
            }
        }
        /* 模型可能写「青年女性」「20岁」这种 → 包含匹配一次就收；仍匹配不上就交给兜底 */
        for (String name : AGE_CODES.keySet()) {
            if (v.contains(name)) {
                return name;
            }
        }
        return "";
    }

    /** 剥 ```json 围栏 → 取第一个 [ 到最后一个 ] → 解析；整体不是 JSON 就抛（= 硬失败，可重试） */
    private static List<Map<String, Object>> parseJsonArray(String raw) {
        String s = nz(raw).trim();
        s = s.replaceAll("(?s)^```[a-zA-Z]*\\s*", "").replaceAll("(?s)```\\s*$", "").trim();
        int from = s.indexOf('[');
        int to = s.lastIndexOf(']');
        if (from < 0 || to <= from) {
            throw new IllegalStateException("模型未按 JSON 数组输出，无法识别，请重试");
        }
        try {
            List<Map<String, Object>> list = OM.readValue(s.substring(from, to + 1),
                    new TypeReference<List<Map<String, Object>>>() {
                    });
            return list == null ? new ArrayList<>() : list;
        } catch (Exception e) {
            throw new IllegalStateException("模型输出的 JSON 解析失败，请重试");
        }
    }

    private static String normKind(String k) {
        String v = nz(k).trim().toLowerCase(Locale.ROOT);
        if (KINDS.contains(v)) {
            return v;
        }
        /* 模型偶尔把中文类目名直接写回来 → 反查一次（人手写的模板容易这样） */
        for (Map.Entry<String, String> e : KIND_CN.entrySet()) {
            if (e.getValue().equals(nz(k).trim())) {
                return e.getKey();
            }
        }
        return "unknown";
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    private static double dbl(Object o, double dft) {
        if (o instanceof Number n) {
            return n.doubleValue();
        }
        try {
            return o == null ? dft : Double.parseDouble(String.valueOf(o).trim());
        } catch (NumberFormatException e) {
            return dft;
        }
    }

    private static int intOf(Object o, int dft) {
        double v = dbl(o, dft);
        return (int) Math.round(v);
    }

    private static double clamp01(double v) {
        return Math.max(0, Math.min(1, v));
    }

    /* ==================== ② 轮询 / 取消 / 重试 ==================== */

    /**
     * [v239] 取消（任务卡第 1 行「取消」，就地二次确认，不弹窗）。
     *
     * <p>语义与资产/分镜口径一致：**真取消**（落 DB，不是前端隐藏），但**不退款**
     * —— 本功能全程不计费，没有可退的东西。
     *
     * <p>⚠️ 只能取消 {@code running}：状态流转本身当闸门（`.eq(status,'running')`），
     * 已 done / 已 failed / 已被取消的行 affected=0 → 明确报错，不做「假成功」。
     * 线程里那次 HTTP 调用撤不回来，靠 {@link #finish}/{@link #fail} 的 running 条件兜住，
     * 所以取消后卡片不会自己翻回「已完成」。
     */
    public boolean cancel(LoginUser user, String taskId) {
        NarrationTask t = requireOwned(user, taskId);
        int n = taskMapper.update(null, new LambdaUpdateWrapper<NarrationTask>()
                .set(NarrationTask::getStatus, "canceled")
                .set(NarrationTask::getCurrentStep, "用户取消")
                .set(NarrationTask::getError, "用户取消")
                .set(NarrationTask::getUpdatedAt, new Date())
                .eq(NarrationTask::getId, t.getId())
                .eq(NarrationTask::getStatus, "running"));
        if (n == 0) {
            throw ApiException.badRequest("任务已结束，无法取消");
        }
        log.info("[v239] 口播任务已取消 task={} user={}", t.getId(), user.id());
        return true;
    }

    /**
     * [v239] 重试（任务卡第 1 行「重试」，失败态才出现；就地直连，不弹窗、不用重新上传素材）。
     *
     * <p>复用**同一行**（source_url / ref_images / segment_seconds 都还在）→ 重新跑一次，
     * 因此「换浏览器 / 关过页面」也不影响，不需要前端回传任何来源参数（这点比拆解重试简单）。
     *
     * <p>两条 CAS 分别覆盖两种情况：
     * <ol>
     *   <li>真失败（status=failed）；</li>
     *   <li>孤儿 running（进程重启留下的：列表把它**展示**成 failed 才给了用户重试入口，
     *       DB 里仍是 running）→ 用与 {@link #poll} 同一个时间口径判定后再放行，
     *       ⚠️ 口径必须严格一致，否则用户会点到一个恒失败的按钮。</li>
     * </ol>
     * 都不满足 → 报错（说明它还在正常跑，不该重试）。
     */
    public String retry(LoginUser user, String taskId) {
        NarrationTask t = requireOwned(user, taskId);
        int n = taskMapper.update(null, retryReset(t.getId()).eq(NarrationTask::getStatus, "failed"));
        if (n == 0) {
            Date staleBefore = new Date(System.currentTimeMillis() - STALE_RUNNING_MS);
            n = taskMapper.update(null, retryReset(t.getId())
                    .eq(NarrationTask::getStatus, "running")
                    .lt(NarrationTask::getUpdatedAt, staleBefore));
        }
        if (n == 0) {
            throw ApiException.badRequest("只有失败的任务可以重试");
        }
        log.info("[v239] 口播任务重试 task={} user={}", t.getId(), user.id());
        executor.submit(() -> runAsync(taskId));
        return taskId;
    }

    /** 重试的「重置列」部分（不含状态闸门）—— 每次 new 一份，避免共享 wrapper 被上一次的条件污染 */
    private static LambdaUpdateWrapper<NarrationTask> retryReset(String taskId) {
        return new LambdaUpdateWrapper<NarrationTask>()
                .set(NarrationTask::getStatus, "running")
                .set(NarrationTask::getCurrentStep, "准备中…")
                .set(NarrationTask::getError, null)
                .set(NarrationTask::getResultPrompt, null)
                .set(NarrationTask::getFragmentCount, 0)
                .set(NarrationTask::getUpdatedAt, new Date())
                .eq(NarrationTask::getId, taskId);
    }

    public Dtos.NarrationTaskDto poll(LoginUser user, String taskId) {
        NarrationTask t = requireOwned(user, taskId);
        /* 任务卡在 running 且早就没更新 → 进程重启/上游挂住留下的孤儿行。
           就地纠正为 failed（前端可以重新生成），不改状态机本身：只用时间口径判定，不去猜 */
        if ("running".equals(t.getStatus()) && t.getUpdatedAt() != null
                && System.currentTimeMillis() - t.getUpdatedAt().getTime() > STALE_RUNNING_MS) {
            fail(taskId, "任务已中断（服务重启或超时），请重新生成");
            t = taskMapper.selectById(taskId);
        }
        return toDto(t);
    }

    private Dtos.NarrationTaskDto toDto(NarrationTask t) {
        return new Dtos.NarrationTaskDto(t.getId(), t.getStatus(), nz(t.getCurrentStep()),
                t.getSegmentSeconds(), readJson(t.getRefImages()), t.getSourceKind(), nz(t.getSourceUrl()),
                nz(t.getResultPrompt()), t.getFragmentCount() == null ? 0 : t.getFragmentCount(),
                nz(t.getError()));
    }

    /**
     * [v239] 右侧任务栏列表：最近 {@value #LIST_LIMIT} 条（用户要求「点击生成提示词之后任务栏立马出现任务」）。
     *
     * <p>为什么必须由后端出列表、不能只靠前端乐观插入：任务中心每轮轮询都会**重建**整份列表
     * （{@code buildItems} 从各列表接口拼），只插本地条目的话下一轮就被冲掉、卡片一闪而过。
     * 所以这条任务必须像 asset/script/video 一样有真实列表来源。
     *
     * <p>孤儿 running（进程重启/上游挂住）在这里**只做展示层纠正**、不写库：
     * 真正的状态收口在 {@link #poll}（任务使用者）里做 —— 列表是只读频次最高的路径，
     * 不该每次轮询都产生 UPDATE。
     */
    public Dtos.NarrationTaskListResp list(LoginUser user) {
        List<NarrationTask> rows = taskMapper.selectList(new LambdaQueryWrapper<NarrationTask>()
                .eq(NarrationTask::getUserId, user.id())
                .orderByDesc(NarrationTask::getCreatedAt)
                .last("limit " + LIST_LIMIT));
        List<Dtos.NarrationTaskBriefDto> out = new ArrayList<>();
        long now = System.currentTimeMillis();
        for (NarrationTask t : rows) {
            String status = nz(t.getStatus());
            String err = nz(t.getError());
            if ("running".equals(status) && t.getUpdatedAt() != null
                    && now - t.getUpdatedAt().getTime() > STALE_RUNNING_MS) {
                status = "failed";
                err = "任务已中断（服务重启或超时），请重新生成";
            }
            out.add(new Dtos.NarrationTaskBriefDto(t.getId(), status, nz(t.getCurrentStep()),
                    t.getSegmentSeconds(), t.getFragmentCount() == null ? 0 : t.getFragmentCount(),
                    nz(t.getProjectId()), err,
                    Secure.fmtCn(t.getCreatedAt()), Secure.fmtCn(t.getUpdatedAt())));
        }
        return new Dtos.NarrationTaskListResp(out);
    }

    /* ==================== ③ 落库（下一步） ==================== */

    /** 落库结果 */
    public record CommitResult(String projectId, int shotCount, int fragmentCount) {
    }

    /**
     * 按生成结果建项目 + 1 集 + 1 幕 + N 个分镜。
     *
     * <p><b>幂等闸门</b>：{@code UPDATE narration_tasks SET project_id=? WHERE id=? AND project_id IS NULL}
     * 抢锁，抢到（affected==1）的线程才建项目。用户连点两次「下一步」时，
     * 第二次拿 affected==0 直接返回首次结果，不会再冒出一个空项目。
     * 整个方法在事务里 —— 建项目途中抛异常会连 CAS 一起回滚，允许用户原地重试。
     */
    @Transactional
    public CommitResult commit(LoginUser user, Dtos.NarrationCommitReq req) {
        if (req == null || nz(req.taskId()).isBlank()) {
            throw ApiException.badRequest("缺少任务 id");
        }
        String name = nz(req.projectName()).trim();
        if (name.isEmpty()) {
            throw ApiException.badRequest("项目名称不能为空");
        }
        NarrationTask t = requireOwned(user, req.taskId());
        if (!"done".equals(t.getStatus())) {
            throw ApiException.badRequest("提示词尚未生成完成，请稍候");
        }
        List<String> fragments = splitFragments(nz(t.getResultPrompt()));
        if (fragments.isEmpty()) {
            throw ApiException.badRequest("提示词里没有解析到任何片段（需含「片段1：」这样的标识）");
        }

        /* 已落库过 → 幂等返回（shotCount 现查，避免内存态） */
        if (t.getProjectId() != null && !t.getProjectId().isBlank()) {
            log.info("[v237] 任务 {} 已落库过，幂等返回 project={}", t.getId(), t.getProjectId());
            return new CommitResult(t.getProjectId(), countShots(t.getProjectId()), fragments.size());
        }

        String pid = Secure.uuid();
        int gate = taskMapper.update(null, new LambdaUpdateWrapper<NarrationTask>()
                .set(NarrationTask::getProjectId, pid)
                .eq(NarrationTask::getId, t.getId())
                .isNull(NarrationTask::getProjectId));
        if (gate == 0) {
            NarrationTask again = taskMapper.selectById(t.getId());
            String existing = again == null ? "" : nz(again.getProjectId());
            if (existing.isBlank()) {
                throw ApiException.badRequest("落库冲突，请重试");
            }
            return new CommitResult(existing, countShots(existing), fragments.size());
        }

        int episodes = req.totalEpisodes() == null || req.totalEpisodes() < 1 ? 1
                : Math.min(99, req.totalEpisodes());
        String ratio = RATIOS.contains(nz(req.aspectRatio()).trim()) ? req.aspectRatio().trim() : "9:16";
        String resolution = RESOLUTIONS.contains(nz(req.videoResolution()).trim().toUpperCase())
                ? req.videoResolution().trim().toUpperCase() : "720P";
        /* 用户明确「默认选中不需要剧本」→ null 也按 false（与 ProjectService.create 的 null=需要相反） */
        boolean needScript = req.needScript() != null && req.needScript();

        Date now = new Date();
        Project p = new Project();
        p.setId(pid);
        p.setName(slice(name, 60));
        p.setLogline("");
        p.setLoglineOriginal("");
        p.setBackground("");
        p.setBackgroundOriginal("");
        p.setType("短剧");
        p.setStatus("draft");
        /* 不需要剧本 → 导航第一站就是「分镜」；需要剧本才停在剧本页 */
        p.setCurrentNode(needScript ? "script" : "storyboard");
        p.setTotalEpisodes(episodes);
        p.setAspectRatio(ratio);
        p.setVideoResolution(resolution);
        p.setNeedScript(needScript);
        p.setTenantId(user.tenantId());
        p.setOwnerId(user.id());
        p.setExportProgress(0);
        p.setCreatedAt(now);
        p.setUpdatedAt(now);
        projectMapper.insert(p);

        /* 分镜必须挂在幕下（ShotService.create 强制 sceneId），而口播视频没有剧本结构：
           固定建「1 集 + 1 幕」当容器，用户在分镜页看到的是一列并排的片段分镜 */
        Episode ep = new Episode();
        ep.setId(Secure.uuid());
        ep.setProjectId(pid);
        ep.setEpisodeNo(1);
        ep.setTitle("第1集");
        ep.setLogline("");
        ep.setCoreConflict("");
        ep.setPositioning("");
        ep.setCreatedAt(now);
        ep.setUpdatedAt(now);
        episodeMapper.insert(ep);

        Scene scene = new Scene();
        scene.setId(Secure.uuid());
        scene.setEpisodeId(ep.getId());
        scene.setSceneNo(1);
        scene.setTitle("口播场景");
        scene.setPlace("");
        scene.setDayNight("day");
        scene.setIndoorOutdoor("indoor");
        scene.setSummary("");
        /* 🔴 这三列是 JSON 类型，空串会被 MySQL 判为非法 JSON（Invalid JSON text: "The document is empty."）
           → 必须写 "[]"（v237 实测：写 "" 会让整个 commit 事务回滚，报 500「服务暂不可用」） */
        scene.setCharacters("[]");
        scene.setProps("[]");
        scene.setDialogues("[]");
        scene.setContent("");
        scene.setEndState("");
        scene.setShootNotes("");
        scene.setCreatedAt(now);
        scene.setUpdatedAt(now);
        sceneMapper.insert(scene);

        /* 参考图「全部带入每个分镜，并按顺序一一对应」—— 用户原话。
           所以每个分镜的 ref_images 都是**同一份有序数组**，不按片段拆分配。
           [v241] ⚠️ 顺序必须是「场地→人物→道具」，不再是上传顺序：
           制作界面按同一口径编号 @ImageN（ShotMakePanel.sortedRefImageUrls），
           后端下发上游也拿 ref_images 当 images[] 下标 —— 三处口径必须是同一份顺序。 */
        List<String> refs = readJson(t.getRefImages());
        LandResult land = landAssets(user, pid, t, refs);
        String refJson = writeJson(land.orderedRefs());
        int seg = normalizeSegment(t.getSegmentSeconds());
        int shotNo = 0;
        for (String frag : fragments) {
            shotNo++;
            Shot s = new Shot();
            s.setId(Secure.uuid());
            s.setProjectId(pid);
            s.setSceneId(scene.getId());
            s.setUserId(user.id());
            s.setSceneNo("1");
            s.setShotNo(shotNo);
            s.setTitle(slice("片段" + shotNo, 60));
            s.setShotSize("全景");
            s.setCameraMovement(DirectorDict.normMovement(""));
            /* [v241] 提示词最后一道加工：`@图片N`（上传顺序）→ `@ImageM`（最终顺序）。
               不做这一步，制作界面里 `@图片2` 会指到另一张图 —— 用户报的「顺序乱了」就是它。 */
            String shotText = rewritePicTags(frag, land.uploadToImage());
            s.setVisualDescription(slice(shotText, 500));
            s.setMotionDescription("");
            s.setCameraMovementDescription("");
            s.setCharacterAction("");
            s.setOriginalDialogue("");
            s.setDialogue("");
            s.setNarration("");
            s.setSubtitleText("");
            s.setPromptImage("");
            /* 「每个片段的提示词写到视频制作的提示词框中」—— 用户原话，落 prompt_video */
            s.setPromptVideo(shotText);
            s.setTtsVoice("青年男声");
            s.setTtsSpeed(BigDecimal.valueOf(1.0));
            /* [v239] 时长按片段正文里的**真实时间码**落库，不再一律写档位：
               档位（15/30）只是「这次生成多长的片子」，用户模板每个镜号都自带
               `0-5.0秒` 这种时间码 —— 写档位会把 5 秒素材变成 15 秒分镜，
               下游视频制作按 15 秒下单，跟实际素材对不上。 */
            s.setDurationSec(resolveDurationSec(frag, seg));
            s.setStartCharacterState("");
            s.setEndCharacterState("");
            s.setStatus("pending");
            s.setVideoStatus("pending");
            s.setVoiceStatus("pending");
            s.setVideoProgress(0);
            s.setImageUrl("");
            s.setVideoUrl("");
            s.setRefVideoUrl("");
            s.setFirstFrameUrl("");
            s.setLastFrameUrl("");
            s.setRefImages(refJson);
            s.setLinkedAssets("[]");
            s.setAssetMap("{}");
            s.setGenerationParams("{}");
            s.setCreatedAt(now);
            s.setUpdatedAt(now);
            shotMapper.insert(s);
        }

        /* 项目风格：选填，空 = 不设置（后续在项目设置里也能改） */
        String styleId = nz(req.styleId()).trim();
        if (!styleId.isEmpty()) {
            try {
                styleService.setSelection(user, new Dtos.VisualStyleSelectionReq(pid, styleId));
            } catch (Exception e) {
                /* 风格失败不该让整次落库回滚（分镜已经建好了），只记日志 */
                log.warn("[v237] 口播落库设置风格失败 project={} style={} err={}", pid, styleId, e.toString());
            }
        }

        log.info("[v237] 口播落库完成 task={} project={} 分镜={} 参考图={} 张 时长={}s [v241] 落资产={} 编号映射={}",
                t.getId(), pid, shotNo, refs.size(), seg, land.assetCount(), land.uploadToImage());
        /* [v243] 人物造型 → 火山虚拟人像库（afterCommit 才真正提交，理由见方法注释） */
        mirrorLooksAfterCommit(land.lookIds());
        return new CommitResult(pid, shotNo, fragments.size());
    }

    /* ==================== [v266] 跳舞复刻落库 ==================== */

    /** 参考视频单段上限：与 {@code ReplicaMediaService.MAX_REF_SEC} 同一个口径（官方 [2,15]s） */
    private static final int DANCE_MAX_SEC = 15;

    /** 跳舞复刻分镜的**内置**提示词（标准档）：不写死动作，交给参考视频锁动作、参考图锁长相。
     *  [v268] 两条硬改：
     *   ① 用 {@code @Image{refIndex}} 引用参考图 —— 用户原话「没有使用 @ 符号引用参考图片」。
     *      原来只写「参考图中人物」，模型不知道是哪张图（这套 @ImageN 口径与制作页、
     *      参考图下发下标三者同源，见 {@link #rewritePicTags} 的注释）；
     *   ② 抽出可被后台模板替换的默认值（模板节点 {@code replica_prompt_standard}）。
     *  [v288] ③ 背景必须**显式点名从人物图取**（用户原话「只上传了原视频生成了深度动捕视频，
     *      和一张人物图，没有背景，所以要在提示词那一步加上一句描述，视频背景以@图片人物背景为参考」）。
     *      为什么不能只留原来那句「不要改变背景与画幅」：下发上游的参考视频已经是**深度动捕产物**，
     *      深度图里根本没有背景（只有灰度轮廓）→「不改变」等于没约束，模型只能自己编一个背景出来。
     *      必须指明唯一可用的背景来源 = {@code @Image{refIndex}} 那张人物图。 */
    private static final String DANCE_PROMPT_STANDARD =
            "严格保持 @Image{refIndex} 中人物的长相、发型与服装，完整复刻参考视频里的舞蹈动作、镜头运动与节奏；"
                    + "视频背景以 @Image{refIndex} 中人物所处的背景为参考（沿用该图的场景、陈设、色调与光影），"
                    + "不要使用参考视频的背景，画幅保持不变。";

    /** 跳舞复刻分镜的内置提示词（增强档）：在标准档的约束上把「怎么保持、怎么复刻」写死，压缩自由发挥空间。 */
    private static final String DANCE_PROMPT_ENHANCE =
            "严格保持 @Image{refIndex} 中人物的长相、发型与服装（五官、发型、服装款式与配饰逐帧一致，不得替换或简化），"
                    + "完整复刻参考视频里的舞蹈动作、镜头运动与节奏（动作幅度、发力顺序、卡点与运镜速度逐拍对齐，"
                    + "不得自由发挥、不得增删动作）；视频背景以 @Image{refIndex} 中人物所处的背景为参考"
                    + "（沿用该图的场景、陈设、色调与光影，不得替换为其他场景），不要使用参考视频的背景，画幅保持不变。";

    /** 复刻档位：标准 / 增强（与前端 `dance-mode-standard|enhance` 一一对应） */
    static final String REPLICA_MODE_STANDARD = "standard";
    static final String REPLICA_MODE_ENHANCE = "enhance";

    /**
     * [v268] 按档位取复刻提示词：**后台模板优先，取不到回退内置文案**。
     *
     * <p>为什么两档走两个独立节点码而不是一个节点加占位符分支：{@code applyOrDefault} 的语义是
     * 「库里有启用模板就整体替换内置文案」，共用一个节点的话后台改「标准」会把「增强」一起改掉，
     * 两档就没区别了。
     *
     * @param replicaMode standard / enhance（其它值一律按增强处理）
     * @param refIndex    人物图在最终参考图顺序里的位置（1-based）= 提示词里的 {@code @ImageN}
     */
    private String replicaPrompt(String replicaMode, int refIndex) {
        boolean enhance = !REPLICA_MODE_STANDARD.equalsIgnoreCase(nz(replicaMode));
        Map<String, String> vars = new LinkedHashMap<>();
        vars.put("refIndex", String.valueOf(refIndex));
        return templates.applyOrDefault(
                enhance ? PromptTemplateService.NODE_REPLICA_PROMPT_ENHANCE
                        : PromptTemplateService.NODE_REPLICA_PROMPT_STANDARD,
                enhance ? DANCE_PROMPT_ENHANCE : DANCE_PROMPT_STANDARD,
                vars);
    }

    /**
     * [v266] 跳舞复刻落库：素材经「识别资产」确认后，一次性建出
     * 「项目 + 1 集 + 1 幕 + 1 分镜」，并把人物图落成资产。
     *
     * <p><b>为什么放在 NarrationService 而不是新建 DanceService</b>：
     * 落资产要用的「人物三级树」逻辑（{@link #landAssets} / {@link #insertAsset}）和项目骨架
     * 全在这里，且依赖 6 个 mapper + 风格服务 + 火山镜像。新起一个 service 只能二选一：
     * 把这堆私有逻辑复制一份（最危险，连线规则一改就偏），或者把半个 service 改成 public（更乱）。
     * 所以复用一个入口，把差异（没有提示词阶段、要挂参考视频）在方法内部消化。
     *
     * <p><b>幂等</b>：没有任务表可当闸门，改用「同一段参考视频刚建过就返回那条」——
     * 以 {@code shots.ref_video_urls} 里的 URL 为准，2 分钟窗口内命中即视为重复提交。
     * 为什么不用「入口加锁」：那是进程级闸门，多实例/重启即失效（见项目内的并发教训）。
     */
    @Transactional
    public Dtos.DanceCommitResp commitDance(LoginUser user, Dtos.DanceCommitReq req) {
        if (req == null) {
            throw ApiException.badRequest("缺少请求参数");
        }
        String videoUrl = nz(req.referenceVideoUrl()).trim();
        String charUrl = nz(req.characterImageUrl()).trim();
        if (!isHttpUrl(videoUrl)) {
            throw ApiException.badRequest("参考视频地址无效，请重新上传");
        }
        if (!isHttpUrl(charUrl)) {
            throw ApiException.badRequest("人物图地址无效，请重新上传");
        }
        String name = nz(req.projectName()).trim();
        if (name.isEmpty()) {
            throw ApiException.badRequest("项目名称不能为空");
        }

        /* [v269] 三份视频身份必须分开，别让任何一份顶替另一份：
             · videoUrl   = 用户上传的原始舞蹈视频（有声）→ ref_video_url(s)：UI 回放、2 分钟幂等键、音轨来源；
             · depthUrl   = 浏览器内生成的深度图视频（webm、天生无声）→ 实际下发给模型的那一份；
             · audioSourceUrl（落 gp）= videoUrl，生成完成回合成音轨时从这里取。
           深度动捕是可选增强：没跑 / 跑失败 / 地址非法一律回落原始视频，绝不因此拦住建项目。 */
        String depthUrl = nz(req.depthVideoUrl()).trim();
        boolean depthUsed = isHttpUrl(depthUrl);
        if (!depthUsed) {
            depthUrl = videoUrl;
        }

        /* ---- 幂等闸门：同一段参考视频 2 分钟内已建过项目 → 直接返回 ---- */
        Date cutoff = new Date(System.currentTimeMillis() - 2 * 60 * 1000L);
        Shot existing = shotMapper.selectOne(new LambdaQueryWrapper<Shot>()
                .eq(Shot::getUserId, user.id())
                .like(Shot::getRefVideoUrls, videoUrl)
                .ge(Shot::getCreatedAt, cutoff)
                .orderByDesc(Shot::getCreatedAt)
                .last("limit 1"));
        if (existing != null) {
            log.info("[v266] 跳舞复刻命中幂等：参考视频刚建过项目 shot={} project={}", existing.getId(), existing.getProjectId());
            return new Dtos.DanceCommitResp(existing.getProjectId(), existing.getId(), true);
        }

        int episodes = 1;
        String ratio = RATIOS.contains(nz(req.aspectRatio()).trim()) ? req.aspectRatio().trim() : "9:16";
        String resolution = RESOLUTIONS.contains(nz(req.videoResolution()).trim().toUpperCase())
                ? req.videoResolution().trim().toUpperCase() : "720P";

        Date now = new Date();
        String pid = Secure.uuid();

        Project p = new Project();
        p.setId(pid);
        p.setName(slice(name, 60));
        p.setLogline("");
        p.setLoglineOriginal("");
        p.setBackground("");
        p.setBackgroundOriginal("");
        p.setType("短剧");
        p.setStatus("draft");
        /* 跳舞复刻没有剧本 → 导航第一站直接落在分镜 */
        p.setCurrentNode("storyboard");
        p.setTotalEpisodes(episodes);
        p.setAspectRatio(ratio);
        p.setVideoResolution(resolution);
        p.setNeedScript(false);
        p.setTenantId(user.tenantId());
        p.setOwnerId(user.id());
        p.setExportProgress(0);
        p.setCreatedAt(now);
        p.setUpdatedAt(now);
        projectMapper.insert(p);

        Episode ep = new Episode();
        ep.setId(Secure.uuid());
        ep.setProjectId(pid);
        ep.setEpisodeNo(1);
        ep.setTitle("第1集");
        ep.setLogline("");
        ep.setCoreConflict("");
        ep.setPositioning("");
        ep.setCreatedAt(now);
        ep.setUpdatedAt(now);
        episodeMapper.insert(ep);

        Scene scene = new Scene();
        scene.setId(Secure.uuid());
        scene.setEpisodeId(ep.getId());
        scene.setSceneNo(1);
        scene.setTitle("跳舞场景");
        scene.setPlace("");
        scene.setDayNight("day");
        scene.setIndoorOutdoor("indoor");
        scene.setSummary("");
        /* 🔴 characters/props/dialogues 是 JSON 列，写空串会被 MySQL 判非法 JSON 整事务回滚（v237 实测） */
        scene.setCharacters("[]");
        scene.setProps("[]");
        scene.setDialogues("[]");
        scene.setContent("");
        scene.setEndState("");
        scene.setShootNotes("");
        scene.setCreatedAt(now);
        scene.setUpdatedAt(now);
        sceneMapper.insert(scene);

        /* 人物图落资产（三级树 + 自动批准）——用户要求「先识别资产」，识别结果必须进资产库，
           否则制作界面靠 assets 反查类目会分错组（见 landAssets 注释） */
        String charName = nz(req.characterName()).trim();
        if (charName.isEmpty()) {
            charName = "主角";
        }
        String charAge = normAge(nz(req.characterAge()), "character");
        if (charAge.isEmpty()) {
            charAge = DEFAULT_AGE_NAME;
        }
        LandResult land = landAssets(user, pid,
                List.of(new Dtos.NarrationRefKind(1, "character", charName, charAge)),
                List.of(charUrl), "dance=" + pid);
        String refJson = land.orderedRefs().isEmpty() ? writeJson(List.of(charUrl)) : writeJson(land.orderedRefs());

        /* [v268] 提示词档位 + 保留音乐 —— 两者都在**建项目时**定死并落到分镜上，
           生成阶段只认分镜自己的值（前端那一步不再二次决定，避免两处口径漂移）。
           · 档位 → 取后台模板（replica_prompt_standard / _enhance），回退内置文案；
           · refIndex → 人物图在**最终参考图顺序**里的位置，即提示词里的 @ImageN。
             必须用 land.orderedRefs()（场地→人物→道具 排序后的结果）而不是上传序号，
             否则 @ImageN 会和实际下发的 images[] 下标错位（v241 铁律）。 */
        String replicaMode = REPLICA_MODE_STANDARD.equalsIgnoreCase(nz(req.replicaMode()))
                ? REPLICA_MODE_STANDARD : REPLICA_MODE_ENHANCE;
        boolean keepAudio = req.keepAudio() == null || req.keepAudio();
        int refIndex = 1;
        List<String> orderedRefs = land.orderedRefs();
        for (int i = 0; i < orderedRefs.size(); i++) {
            if (charUrl.equals(orderedRefs.get(i))) {
                refIndex = i + 1;
                break;
            }
        }
        String replicaPromptText = replicaPrompt(replicaMode, refIndex);
        log.info("[v268] 跳舞复刻提示词档位={} refIndex={} keepAudio={} 提示词={}", replicaMode, refIndex, keepAudio, replicaPromptText);

        /* 时长：参考视频真实时长（前端量过），收敛到官方 [3,15]；
           上游只接受 2~15，太短没意义、太长会被 ReplicaMediaService 裁 */
        double srcSec = req.durationSec() == null ? 0 : req.durationSec();
        int durSec = srcSec > 0 ? (int) Math.round(srcSec) : DANCE_MAX_SEC;
        durSec = Math.min(DANCE_MAX_SEC, Math.max(3, durSec));

        Shot s = new Shot();
        s.setId(Secure.uuid());
        s.setProjectId(pid);
        s.setSceneId(scene.getId());
        s.setUserId(user.id());
        s.setSceneNo("1");
        s.setShotNo(1);
        s.setTitle("跳舞复刻");
        s.setShotSize("全景");
        s.setCameraMovement(DirectorDict.normMovement(""));
        s.setVisualDescription(replicaPromptText);
        s.setMotionDescription("");
        s.setCameraMovementDescription("");
        s.setCharacterAction("");
        s.setOriginalDialogue("");
        s.setDialogue("");
        s.setNarration("");
        s.setSubtitleText("");
        s.setPromptImage("");
        s.setPromptVideo(replicaPromptText);
        s.setTtsVoice("青年女声");
        s.setTtsSpeed(BigDecimal.valueOf(1.0));
        s.setDurationSec(BigDecimal.valueOf(durSec));
        s.setStartCharacterState("");
        s.setEndCharacterState("");
        s.setStatus("pending");
        s.setVideoStatus("pending");
        s.setVoiceStatus("pending");
        s.setVideoProgress(0);
        s.setImageUrl("");
        s.setVideoUrl("");
        /* 参考视频两列都写：ref_video_url 是旧单值列（保留兼容），
           ref_video_urls 是 v221 起的 JSON 数组列（refVideoUrlsOf 优先读它） */
        s.setRefVideoUrl(videoUrl);
        s.setRefVideoUrls(writeJson(List.of(videoUrl)));
        s.setFirstFrameUrl("");
        s.setLastFrameUrl("");
        s.setRefImages(refJson);
        s.setLinkedAssets("[]");
        s.setAssetMap("{}");
        /* 🔴 直接写 mode=video_replica：制作页据此按复刻下单（isReplicaMode 读 parameters.mode）。
           不写的话用户在制作页点生成就是普通参考生视频，参考视频不会去原声也不会走复刻口径。
           [v268] 再补三项（都只在这里定，生成阶段不重新决定）：
             · replicaMode    —— 提示词档位，供后台/回溯看清这条片子走的是哪一档；
             · keepAudio      —— 生成完成后要不要把音轨合成回去（用户「保留音乐」开关）；
             · audioSourceUrl —— **音轨的来源视频 = 原始舞蹈视频**（唯一有声的那份）。
           [v269] 再加第 4 项：
             · depthVideoUrl  —— **实际下发给模型**的参考视频（深度动捕产物）。
           为什么下发源与音轨源必须拆成两个字段：深度图视频是在浏览器里把原片算成深度图生成的
           （WebCodecs → webm，天生没有音轨）。若沿用「下发谁就抽谁的音轨」，抽音轨会恒返回空、
           「保留音乐」静默失效 —— 用户听到的就是一条没声音的片子，还查不出原因。
           所以：下发用 depthVideoUrl，音轨只认同一个 audioSourceUrl。 */
        ObjectNode danceGp = OM.createObjectNode();
        danceGp.put("mode", "video_replica");
        danceGp.put("replicaMode", replicaMode);
        danceGp.put("keepAudio", keepAudio);
        danceGp.put("audioSourceUrl", keepAudio ? videoUrl : "");
        danceGp.put("depthVideoUrl", depthUrl);
        s.setGenerationParams(danceGp.toString());
        s.setCreatedAt(now);
        s.setUpdatedAt(now);
        shotMapper.insert(s);

        log.info("[v266] 跳舞复刻落库完成 project={} shot={} 人物={}/{}({}) 参考视频={}s 资产行={} "
                        + "下发源={} 音轨源={} 档位={} 保留音乐={}",
                pid, s.getId(), charName, charAge, charUrl, durSec, land.assetCount(),
                depthUsed ? "深度动捕" : "原始视频(未动捕/回落)", keepAudio ? "原始视频" : "无",
                replicaMode, keepAudio);
        mirrorLooksAfterCommit(land.lookIds());
        return new Dtos.DanceCommitResp(pid, s.getId(), false);
    }

    /* ==================== [v241] 参考图 → 资产库 ==================== */

    /** 资产库只有三类 kind（前端 AssetKind = 场地/人物/道具，全站分组都按这个顺序） */
    private static final List<String> ASSET_KIND_ORDER = List.of("场地", "人物", "道具");

    /**
     * 落资产的结果。
     *
     * @param orderedRefs   按「场地→人物→道具」排好的图 URL（= 最终 images[] 顺序 = @ImageN 编号顺序）
     * @param uploadToImage 上传序号（1-based，= 提示词里 @图片N 的 N）→ 最终编号（= @ImageM 的 M）
     * @param assetCount    本次实际插入的资产行数（日志用；人物一张图算 3 行）
     * @param lookIds       [v243] 本次建出来的「主造型」id —— 火山人像库只镜像造型（图挂在造型上）
     */
    private record LandResult(List<String> orderedRefs, Map<Integer, Integer> uploadToImage,
                              int assetCount, List<String> lookIds) {
    }

    /** 单张图落资产时的中间态（顺序在最后一步才重排，先把元数据备齐） */
    private record LandItem(int uploadNo, String kind, String name, String url, String age) {
    }

    /**
     * [v241] 把口播上传的参考图**落成本项目的资产**，并全部自动批准。
     *
     * <p>用户口径（原话）：「生成完提示词之后，上传的参考图没有自动进入资产库，并全部自动批准」。
     *
     * <p><b>为什么必须真落成资产</b>（不是只写个 URL 进 shots.ref_images）：
     * <ol>
     *   <li>制作界面的参考图分组靠 {@code GET /assets/ref-index} 的 url→kind 反查，
     *       查不到就按 {@code idx % 3} 轮转瞎猜 → 图分到错组；</li>
     *   <li>后端「提示词提取」（templatedCore）也是靠 {@code assets.image_url} 反查资产名，
     *       查不到只能输出「场地 参考 @Image3」这种没有名字的空壳；</li>
     *   <li>资产库页看不到这些图，用户想复用就得重新上传一遍。</li>
     * </ol>
     *
     * <p><b>kind 映射</b>：资产库只有 场地/人物/道具 三类（见 {@code assets.kind} 实际值）。
     * 分类页的 6 个细类里 character→人物、scene→场地，其余（prop/costume/hairstyle/shoes/unknown）
     * 一律→道具。服饰/发型/鞋**暂按道具收**（挂角色造型是 P1，用户还没拍板，先别在此处硬塞，
     * 否则会凭空造出角色树节点）。
     *
     * <p><b>[v243] 人物落库后自动镜像到火山虚拟人像库</b>（用户要求：「角色资产落库之后，
     * 还要自动落库火山虚拟人像库」）。走 {@link VolcAssetService#mirrorPortrait}，
     * 但**必须等事务提交之后**再提交任务 —— 见 {@link #mirrorLooksAfterCommit}。
     */
    private LandResult landAssets(LoginUser user, String projectId, NarrationTask t, List<String> refs) {
        return landAssets(user, projectId, readRefKinds(t.getRefKinds()), refs, "task=" + t.getId());
    }

    /**
     * [v266] 落资产的可复用版本：不再依赖 {@code NarrationTask}，只要「分类结果 + 图 URL」。
     *
     * <p>为什么抽这一层：跳舞复刻（{@link #commitDance}）也要把人物图落成资产，
     * 但它没有 narration 任务、也没有提示词。把这棵「人物三级树」的逻辑复制一份
     * 是最容易出偏差的做法（见 {@link #insertAsset} 注释里那一堆连线规则），所以改为参数化复用。
     *
     * @param tag 日志用的来源标识（如 {@code task=xxx} / {@code dance=projectId}）
     */
    private LandResult landAssets(LoginUser user, String projectId, List<Dtos.NarrationRefKind> kindsRaw,
                                  List<String> refs, String tag) {
        if (refs == null || refs.isEmpty()) {
            return new LandResult(List.of(), Map.of(), 0, List.of());
        }
        /* 用户确认过的分类（index 是上传序号，1-based）。没走分类/旧任务 → 全 unknown → 全落道具，
           宁可名字丑一点也不能让图掉在资产库外面（掉出去 = 制作界面编号必错） */
        Map<Integer, Dtos.NarrationRefKind> byIndex = new HashMap<>();
        for (Dtos.NarrationRefKind k : kindsRaw) {
            if (k != null && k.index() != null) {
                byIndex.put(k.index(), k);
            }
        }
        Date now = new Date();
        List<LandItem> items = new ArrayList<>();
        List<String> lookIds = new ArrayList<>();
        int inserted = 0;
        for (int i = 0; i < refs.size(); i++) {
            String url = refs.get(i);
            if (!isHttpUrl(url)) {
                continue;                     /* 非公网 URL 直接跳过：建出来的资产也用不了 */
            }
            int uploadNo = i + 1;
            Dtos.NarrationRefKind k = byIndex.get(uploadNo);
            String kind = assetKindOf(k == null ? "unknown" : k.kind());
            String name = k == null ? "" : nz(k.name()).trim();
            if (name.isEmpty()) {
                name = "参考图" + uploadNo;
            }
            String age = "";
            if ("人物".equals(kind)) {
                /* [v242] 人物必须有年龄段：用户没给就按「青年」兜底，不能留空 ——
                   空 age_code 建出来的年龄段在资产工作台里删不掉也切不了 */
                age = normAge(k == null ? "" : k.age(), "character");
                if (age.isEmpty()) {
                    age = DEFAULT_AGE_NAME;
                }
            }
            LandItem it = new LandItem(uploadNo, kind, slice(name, 60), url, age);
            items.add(it);
            try {
                inserted += insertAsset(user, projectId, it, now, lookIds);
            } catch (Exception e) {
                /* 单张失败不拖垮整个 commit（图还在 refs 里，分镜照样能建）——但要留痕，
                   否则「资产库少一张」会变成查不出来的悬案 */
                log.warn("[v241] 参考图落资产失败 project={} 第{}张 kind={} err={}",
                        projectId, uploadNo, kind, e.toString());
            }
        }
        /* 最终顺序：场地 → 人物 → 道具（组内保持上传顺序）。
           这个顺序就是 @ImageN 的编号依据，三处（DB / 前端 sortedRefImageUrls / 后端 images[]）共用 */
        List<LandItem> ordered = new ArrayList<>(items.size());
        for (String kind : ASSET_KIND_ORDER) {
            for (LandItem it : items) {
                if (it.kind().equals(kind)) {
                    ordered.add(it);
                }
            }
        }
        Map<Integer, Integer> map = new LinkedHashMap<>();
        for (int i = 0; i < ordered.size(); i++) {
            map.put(ordered.get(i).uploadNo(), i + 1);
        }
        List<String> urls = ordered.stream().map(LandItem::url).toList();
        log.info("[v241] 参考图落资产 {} project={} 张数={} 行数={} 顺序={} 映射(图片N→ImageM)={} [v243] 待镜像造型={}",
                tag, projectId, items.size(), inserted,
                ordered.stream().map(it -> it.uploadNo() + "=" + it.kind()).toList(), map, lookIds);
        return new LandResult(urls, map, inserted, lookIds);
    }

    /**
     * [v243] 把本次建的「主造型」提交给火山虚拟人像库镜像 —— **必须等事务提交之后**。
     *
     * <p>为什么不直接调 {@code mirrorPortrait}：它是「提交到线程池、池内重新 selectById 再判」的异步设计
     * （见 v234 注释）。而本方法跑在 {@code commit} 的 {@code @Transactional} 里，
     * 事务还没提交时池里的线程**读不到这条刚插的资产**（REPEATABLE READ）→ 直接判定「不是人物」跳过，
     * 表现为「日志说镜像了、火山库里啥也没有」。更糟的是事务回滚时：本地没资产、火山多出一条孤儿素材。
     *
     * <p>所以用 {@code afterCommit} 回调：提交成功才提交镜像任务，回滚则整批不镜像。
     * 上传到火山要轮询约 60s，这里**不等待**，用户感知到的还是秒级落库。
     */
    private void mirrorLooksAfterCommit(List<String> lookIds) {
        if (lookIds == null || lookIds.isEmpty()) {
            return;
        }
        Runnable fire = () -> {
            for (String id : lookIds) {
                try {
                    volcAssetService.mirrorPortrait(id);
                } catch (Exception e) {
                    /* 镜像失败只留痕：资产已经在本地库且已批准，用户后续在资产库再点一次批准会重试 */
                    log.warn("[v243] 提交火山人像库镜像失败 asset={} err={}", id, e.toString());
                }
            }
            log.info("[v243] 已提交 {} 个人物造型到火山人像库镜像队列", lookIds.size());
        };
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    fire.run();
                }
            });
        } else {
            fire.run();     /* 没有事务上下文（理论上进不来）→ 直接提交，至少别丢 */
        }
    }

    /** 分类细类 → 资产库三类。未知/服饰/发型/鞋统一归「道具」（口径见 landAssets 注释）。 */
    static String assetKindOf(String rawKind) {
        String k = nz(rawKind).trim().toLowerCase(Locale.ROOT);
        return switch (k) {
            case "character", "person", "人物" -> "人物";
            case "scene", "place", "location", "场地" -> "场地";
            default -> "道具";
        };
    }

    /**
     * 插资产，**审核状态直接 approved**（用户要求「全部自动批准」）。返回实际插入的资产行数。
     *
     * <p>[v242] 人物必须走**三级树**（根角色 → 年龄段 → 主造型），不能再只建一行扁平的：
     * 用户原话「角色资产落库的时候没有新建年龄和主造型」——
     * 扁平行在资产工作台里打开就是「该角色还没建年龄段」的引导页，
     * 加不了造型、也挂不了音色（音色挂年龄段，见 v218）。
     *
     * <p>三级树的连线规则（照 {@code AssetService.personTree} 的遍历口径，改之前先读那段）：
     * <ul>
     *   <li>根角色：{@code role_id = NULL}（personTree 只从 role_id 为空的行起树）；</li>
     *   <li>年龄段：{@code role_id = 根角色 id}，{@code age_code/age_name} 非空；</li>
     *   <li>主造型：{@code role_id = 年龄段 id}（personTree 用 {@code children[age.id]} 找造型）。</li>
     * </ul>
     * 图片**只挂主造型**（写 {@code asset_images}）；根角色与年龄段只留 {@code image_url} 当封面投影
     * —— 与 v229「出图落根角色时把图片行迁移到主造型、祖先只留投影」同一口径。
     */
    private int insertAsset(LoginUser user, String projectId, LandItem it, Date now, List<String> lookIdsOut) {
        if ("人物".equals(it.kind())) {
            String ageName = nz(it.age()).isBlank() ? DEFAULT_AGE_NAME : it.age();
            String ageCode = AGE_CODES.getOrDefault(ageName, AGE_CODES.get(DEFAULT_AGE_NAME));
            String rootId = insertAssetRow(user, projectId, "人物", it.name(), null, null, null, it.url(), now);
            String ageId = insertAssetRow(user, projectId, "人物", it.name(), rootId, ageCode, ageName, it.url(), now);
            String lookId = insertAssetRow(user, projectId, "人物", "主造型", ageId, ageCode, ageName, it.url(), now);
            insertAssetImage(user, lookId, it.url(), now);
            lookIdsOut.add(lookId);
            log.info("[v242] 人物资产建三级树 角色={} 年龄段={}({}) 根={} 年龄={} 造型={}",
                    it.name(), ageName, ageCode, rootId, ageId, lookId);
            return 3;
        }
        String assetId = insertAssetRow(user, projectId, it.kind(), it.name(), null, null, null, it.url(), now);
        insertAssetImage(user, assetId, it.url(), now);
        return 1;
    }
    /** 插一行 assets（不做审核流，直接 approved），返回资产 id */
    private String insertAssetRow(LoginUser user, String projectId, String kind, String name,
                                 String roleId, String ageCode, String ageName,
                                 String imageUrl, Date now) {
        String assetId = Secure.uuid();
        Asset a = new Asset();
        a.setId(assetId);
        a.setUserId(user.id());
        a.setProjectId(projectId);
        a.setKind(kind);
        a.setName(name);
        a.setDescription("");
        a.setImageUrl(imageUrl);
        a.setStatus("done");
        /* 用户原话「全部自动批准」：不走审批流、不弹审核。asset_images 同步写 approved，
           否则资产库的多图查看器里这张图会显示成「草稿」（与卡片封面状态自相矛盾）。 */
        a.setReviewStatus("approved");
        a.setVisibility("private");
        a.setPublicStatus("private");
        a.setRejectReason("");
        a.setTags("[]");
        a.setVoiceEnabled(Boolean.TRUE);
        /* 三级树连线：null = 该列为 NULL（MyBatis-Plus 默认跳过 null 字段），正是我们要的 */
        a.setRoleId(roleId);
        a.setAgeCode(ageCode);
        a.setAgeName(ageName);
        a.setCreatedAt(now);
        assetMapper.insert(a);
        return assetId;
    }

    /** 写一条资产图片历史（approved） */
    private void insertAssetImage(LoginUser user, String assetId, String imageUrl, Date now) {
        AssetImage img = new AssetImage();
        img.setId(Secure.uuid());
        img.setAssetId(assetId);
        img.setUserId(user.id());
        img.setImageUrl(imageUrl);
        img.setReviewStatus("approved");
        img.setModelCode("");
        img.setPrompt("");
        img.setSource("narration");
        img.setCreatedAt(now);
        assetImageMapper.insert(img);
    }

    /** 提示词里的 `@图片N`（N = 上传序号，模板要求模型这么写） */
    private static final Pattern PIC_TAG = Pattern.compile("@图片\\s*(\\d{1,2})");

    /**
     * [v241] 把 `@图片N` 重写成 `@ImageM`（M = 最终顺序里的位置）。
     *
     * <p>为什么必须改（用户原话）：「引入了资产库，最后到我们的视频制作界面，顺序就乱了，
     * 你得重新修改 @图片1 等等，改成我们自己的 @Image1、@Image2，并按照顺序来」——
     * 模型写的是**上传顺序**，制作界面按 **场地→人物→道具** 重新分组编号，
     * 两套编号只要不一致，用户 `@图片2` 指的图就不是视频里的第 2 张。
     *
     * <p>映射不到的（N 超出张数，模型胡写）**原样保留**：改成 @Image9 这种假编号更糟 ——
     * 至少原样留着，用户能看出是模型写错了。
     */
    static String rewritePicTags(String text, Map<Integer, Integer> uploadToImage) {
        if (text == null || text.isEmpty() || uploadToImage == null || uploadToImage.isEmpty()) {
            return text;
        }
        Matcher m = PIC_TAG.matcher(text);
        StringBuilder sb = new StringBuilder(text.length() + 16);
        while (m.find()) {
            Integer no;
            try {
                no = uploadToImage.get(Integer.parseInt(m.group(1)));
            } catch (NumberFormatException e) {
                no = null;
            }
            m.appendReplacement(sb, Matcher.quoteReplacement(no == null ? m.group(0) : "@Image" + no));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private int countShots(String projectId) {
        Long n = shotMapper.selectCount(new LambdaQueryWrapper<Shot>().eq(Shot::getProjectId, projectId));
        return n == null ? 0 : n.intValue();
    }

    /* ==================== 片段切分 ==================== */

    /**
     * 按「片段N：」切分。规则（与模板里的输出要求一一对应）：
     * · 没有标识 → 整段当 1 个片段（用户自己写模板时可能不分段，不能因此报错）；
     * · 空片段（只有标识没正文）→ 丢弃，避免建出空分镜；
     * · 超过 {@link #MAX_FRAGMENTS} 条 → 截断（模型跑偏时保护落库量）。
     */
    public static List<String> splitFragments(String text) {
        List<String> out = new ArrayList<>();
        String body = nz(text).trim();
        if (body.isEmpty()) {
            return out;
        }
        Matcher m = FRAGMENT_LINE.matcher(body);
        List<int[]> marks = new ArrayList<>();
        while (m.find()) {
            marks.add(new int[]{m.start(), m.end()});
        }
        if (marks.isEmpty()) {
            out.add(cleanFragment(body));
            return out;
        }
        for (int i = 0; i < marks.size(); i++) {
            int from = marks.get(i)[1];
            int to = i + 1 < marks.size() ? marks.get(i + 1)[0] : body.length();
            String frag = cleanFragment(body.substring(from, Math.min(to, body.length())));
            if (!frag.isEmpty()) {
                out.add(frag);
            }
            if (out.size() >= MAX_FRAGMENTS) {
                break;
            }
        }
        return out;
    }

    /** 去掉正文首尾的 markdown 装饰（**、---、空行），保留中间原样 */
    private static String cleanFragment(String s) {
        String t = nz(s).trim();
        t = t.replaceAll("^[-*#_\\s\\u3000]+", "");
        t = t.replaceAll("[-*#_\\s\\u3000]+$", "");
        return t.trim();
    }

    /**
     * [v239] 从片段正文里解析**真实时长**（秒）；一个时间码都没有时回退到档位。
     *
     * <p>为什么需要：档位（15/30）只是「这次要生成的片子多长」，而用户的后台模板
     * 每个镜号自带时间码（`镜号1｜框架式全景｜0-5.0秒`）。一律按档位落库会把
     * 5 秒的素材写成 15 秒分镜，下游视频制作按 15 秒下单 → 与实际素材对不上。
     *
     * <p>规则：
     * <ol>
     *   <li>一个片段里可能列了多个镜号 → 取**最大的结束值**（顺序时间码时它就是该片段总长）；</li>
     *   <li>钳制到 {@code [1, 档位]}：模板说「单个片段最长不超过 30 秒」，档位就是这次的上限；</li>
     *   <li>解析不到 → 回退档位（用户自己写模板时可能不写秒数，不能因此报错或写 0）。</li>
     * </ol>
     */
    static BigDecimal resolveDurationSec(String fragment, int fallback) {
        String body = nz(fragment);
        int cap = Math.max(1, fallback);
        double end = -1;
        /* ① 时钟区间（0:00-0:05.5）—— 与 ② 的秒数区间不会同时命中，先试它更精确 */
        Matcher clock = CLOCK_RANGE.matcher(body);
        while (clock.find()) {
            double v = clockSec(clock.group(4), clock.group(5), clock.group(6));
            if (v > end) {
                end = v;
            }
        }
        /* ② 秒数区间（0-5.5秒）。`0-5.5` 这种没有单位的写法**不认**：
              正文里的镜号、@图片N、编号都含数字，只有带秒单位才敢当时长 */
        if (end <= 0) {
            Matcher range = TIME_RANGE.matcher(body);
            while (range.find()) {
                double v = num(range.group(2));
                if (v > end) {
                    end = v;
                }
            }
        }
        /* ③ 单值（时长：5.5秒） */
        if (end <= 0) {
            Matcher single = SINGLE_DURATION.matcher(body);
            while (single.find()) {
                double v = num(single.group(1));
                if (v > end) {
                    end = v;
                }
            }
        }
        double sec = end <= 0 ? cap : Math.min(end, cap);
        return BigDecimal.valueOf(sec).setScale(1, RoundingMode.HALF_UP);
    }

    /** 时钟三元组 → 秒（`0:05.5` → 5.5）；分/秒缺失按 0 */
    private static double clockSec(String m, String s, String frac) {
        return num(m) * 60 + num(s) + (frac == null || frac.isEmpty() ? 0 : Double.parseDouble("0." + frac));
    }

    private static double num(String s) {
        try {
            return s == null || s.isEmpty() ? 0 : Double.parseDouble(s);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /* ==================== 工具 ==================== */

    private NarrationTask requireOwned(LoginUser user, String taskId) {
        NarrationTask t = taskId == null || taskId.isBlank() ? null : taskMapper.selectById(taskId);
        if (t == null) {
            throw ApiException.notFound("任务不存在");
        }
        if (!user.id().equals(t.getUserId())) {
            throw ApiException.forbidden("无权操作该任务");
        }
        return t;
    }

    private void step(String taskId, String text) {
        taskMapper.update(null, new LambdaUpdateWrapper<NarrationTask>()
                .set(NarrationTask::getCurrentStep, slice(text, 60))
                .set(NarrationTask::getUpdatedAt, new Date())
                .eq(NarrationTask::getId, taskId));
    }

    /**
     * [v239] 收口写「成功」——**只在 running 时生效**（`.eq(status,'running')`）。
     *
     * <p>🔴 这道闸门是「取消」能站得住的前提：用户在卡片上取消后 status 已是 {@code canceled}，
     * 而后台线程里那次 LLM 调用**还在跑**（HTTP 不可中断），跑完照样会调到这里。
     * 若这里无条件覆盖，卡片会从「已取消」自己翻回「已完成」—— 正是「清理闸门与故障态互斥」那类坑。
     */
    private void finish(String taskId, String content, int fragmentCount) {
        taskMapper.update(null, new LambdaUpdateWrapper<NarrationTask>()
                .set(NarrationTask::getStatus, "done")
                .set(NarrationTask::getCurrentStep, "完成 · " + fragmentCount + " 段")
                .set(NarrationTask::getResultPrompt, content)
                .set(NarrationTask::getFragmentCount, fragmentCount)
                .set(NarrationTask::getError, null)
                .set(NarrationTask::getUpdatedAt, new Date())
                .eq(NarrationTask::getId, taskId)
                /* [v239] 同上：已取消的行不许被后台线程改成「成功」 */
                .eq(NarrationTask::getStatus, "running"));
    }

    private void fail(String taskId, String error) {
        taskMapper.update(null, new LambdaUpdateWrapper<NarrationTask>()
                .set(NarrationTask::getStatus, "failed")
                .set(NarrationTask::getCurrentStep, "生成失败")
                .set(NarrationTask::getError, error)
                .set(NarrationTask::getUpdatedAt, new Date())
                .eq(NarrationTask::getId, taskId)
                /* [v239] 取消后线程抛出的异常不能把「已取消」改写成「失败」 */
                .eq(NarrationTask::getStatus, "running"));
    }

    /** 调用留痕（本功能不计费，credits 固定 0） */
    private void writeApiLog(String userId, String status, String providerName, String model,
                             int latency, int tokens, String error) {
        try {
            ApiCallLog l = new ApiCallLog();
            l.setId(Secure.uuid());
            l.setUserId(userId);
            l.setNodeId("narration");
            l.setNodeName("口播提示词");
            l.setProviderName(providerName == null || providerName.isBlank() ? "-" : providerName);
            l.setModelName(model == null || model.isBlank() ? "-" : model);
            l.setStatus(status);
            l.setDuration(latency);
            l.setTokens(tokens);
            l.setCredits(BigDecimal.ZERO);
            l.setRetryCount(0);
            l.setError(error);
            l.setCreatedAt(new Date());
            apiCallLogMapper.insert(l);
        } catch (Exception e) {
            /* 日志失败不影响业务（v187：收口代码自己也要兜住异常） */
            log.warn("[v237] 写 api_call_logs 失败 err={}", e.toString());
        }
    }

    private List<String> normalizeRefImages(List<String> in) {
        List<String> out = new ArrayList<>();
        if (in == null) {
            return out;
        }
        for (String s : in) {
            String u = nz(s).trim();
            if (u.isEmpty()) {
                continue;
            }
            if (!isHttpUrl(u)) {
                throw ApiException.badRequest("参考图地址不合法（只支持 http/https）");
            }
            if (out.size() >= MAX_REF_IMAGES) {
                throw ApiException.badRequest("参考图最多 " + MAX_REF_IMAGES + " 张");
            }
            out.add(u);
        }
        return out;
    }

    private static int normalizeSegment(Integer seg) {
        return seg != null && SEGMENT_CHOICES.contains(seg) ? seg : 30;
    }

    private static boolean isHttpUrl(String u) {
        return u != null && u.matches("(?i)^https?://.+");
    }

    private static String writeJson(List<String> list) {
        try {
            return OM.writeValueAsString(list == null ? List.of() : list);
        } catch (Exception e) {
            return "[]";
        }
    }

    /* ===== [v240] 分类结果的 JSON 读写（narration_tasks.ref_kinds） ===== */

    /** 落库前过滤：index 越界/重复、kind 非法的一律丢弃（前端传什么都不能信） */
    private String writeRefKinds(List<Dtos.NarrationRefKind> in) {
        if (in == null || in.isEmpty()) {
            return null;
        }
        List<Dtos.NarrationRefKind> out = new ArrayList<>();
        Set<Integer> seen = new java.util.HashSet<>();
        for (Dtos.NarrationRefKind k : in) {
            if (k == null || k.index() == null || k.index() < 1 || k.index() > MAX_REF_IMAGES) {
                continue;
            }
            if (!seen.add(k.index())) {
                continue;
            }
            out.add(new Dtos.NarrationRefKind(k.index(), normKind(k.kind()),
                    slice(nz(k.name()).trim(), 20),
                    /* [v242] 年龄段：用户可能没填/改成非人物 → 统一过一遍归一，空就是空 */
                    normAge(k.age(), normKind(k.kind()))));
        }
        if (out.isEmpty()) {
            return null;
        }
        try {
            return OM.writeValueAsString(out);
        } catch (Exception e) {
            return null;
        }
    }

    private List<Dtos.NarrationRefKind> readRefKinds(String json) {
        if (json == null || json.isBlank()) {
            return new ArrayList<>();
        }
        try {
            List<Dtos.NarrationRefKind> list =
                    OM.readValue(json, new TypeReference<List<Dtos.NarrationRefKind>>() {
                    });
            return list == null ? new ArrayList<>() : list;
        } catch (Exception e) {
            return new ArrayList<>();
        }
    }

    /** 拼成一行注入正文：`参考图分类（已确认）：1=人物·青年女性；2=道具·护手霜` */
    private static String refKindsText(List<Dtos.NarrationRefKind> kinds) {
        if (kinds == null || kinds.isEmpty()) {
            return "";
        }
        List<Dtos.NarrationRefKind> sorted = new ArrayList<>(kinds);
        sorted.sort((a, b) -> Integer.compare(
                a.index() == null ? 0 : a.index(), b.index() == null ? 0 : b.index()));
        StringBuilder sb = new StringBuilder();
        for (Dtos.NarrationRefKind k : sorted) {
            String kind = normKind(k.kind());
            if ("unknown".equals(kind)) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append("；");
            }
            sb.append(k.index()).append("=").append(KIND_CN.getOrDefault(kind, kind));
            String name = nz(k.name()).trim();
            if (!name.isEmpty()) {
                sb.append("·").append(name);
            }
            /* [v242] 人物带上年龄段：既让模型知道画面里人物的年龄感，也留痕「落库建了哪个年龄段」 */
            String age = normAge(k.age(), kind);
            if (!age.isEmpty()) {
                sb.append("（").append(age).append("）");
            }
        }
        return sb.length() == 0 ? "" : "参考图分类（已确认）：" + sb + "。";
    }

    private List<String> readJson(String json) {
        if (json == null || json.isBlank()) {
            return new ArrayList<>();
        }
        try {
            List<String> list = OM.readValue(json, new TypeReference<List<String>>() {
            });
            return list == null ? new ArrayList<>() : list;
        } catch (Exception e) {
            return new ArrayList<>();
        }
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    private static String slice(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max);
    }
}
