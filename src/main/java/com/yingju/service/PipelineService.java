package com.yingju.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.yingju.common.ApiException;
import com.yingju.dto.Dtos;
import com.yingju.dto.Mappers;
import com.yingju.entity.Episode;
import com.yingju.entity.GenerationPipeline;
import com.yingju.entity.RenderOutput;
import com.yingju.entity.Scene;
import com.yingju.entity.ScriptTask;
import com.yingju.entity.Shot;
import com.yingju.entity.ShotLens;
import com.yingju.entity.User;
import com.yingju.mapper.EpisodeMapper;
import com.yingju.mapper.AssetGenerationTaskItemMapper; // [v164-P0] 资产阶段轮询明细终态
import com.yingju.mapper.AssetGenerationTaskMapper;     // [v164-P0] 资产阶段轮询任务终态
import com.yingju.mapper.AssetMapper;                   // [v166] 自愈「无图资产行」查漏
import com.yingju.mapper.GenerationPipelineMapper;
import com.yingju.mapper.RenderOutputMapper;
import com.yingju.mapper.SceneMapper;
import com.yingju.mapper.ScriptTaskMapper;
import com.yingju.mapper.ShotLensMapper;
import com.yingju.mapper.ShotMapper;
import com.yingju.mapper.UserMapper;
import com.yingju.security.LoginUser;
import com.yingju.util.Secure;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 一键生成流程编排（[V10] 用户 2026-10-10 需求）。
 *
 * <p>用户原话：「有一个按钮可以一键生成分镜、生成分镜镜头然后自动选中资产，
 * 自动进行视频提示词提取，默认视频生成模型 seedance2.0-mini，分辨率默认 480P」，
 * 并补充三点要求：
 * <ol>
 *   <li><b>一路跑到视频生成</b>——不止提示词提取，视频也要自动提交；</li>
 *   <li><b>后端后台跑 + 可暂停/重新开始</b>——关掉浏览器也继续，用户可主动暂停再恢复；</li>
 *   <li><b>结果全部落库</b>——参考图写 {@code shots.ref_images}、提示词写 {@code shots.prompt_video}。</li>
 * </ol>
 *
 * <h3>阶段划分</h3>
 * <pre>
 *   storyboard 分镜生成      → 一次 LLM（同步，分钟级）
 *   lens       分镜镜头生成  → N 个分镜各一次 LLM（异步，**最慢**，单镜 200~600s）
 *   asset      自动匹配资产  → 命中资产图写入 ref_images（快）
 *   prompt     提示词提取    → N 个分镜各一次 LLM（中速；**必须在 lens 之后**，
 *                              否则后端 v146 的「镜头数 == DB 镜头数」校验必然回退模板）
 *   video      视频生成      → N 个分镜各提交一次视频任务（异步，需后端自行轮询到终态）
 * </pre>
 *
 * <h3>暂停语义</h3>
 * 暂停不是「打断进行中的 LLM 调用」（无法安全中断），而是<b>阶段/分镜边界检查</b>：
 * 每开始一个新分镜前先读一次 DB 里的 status，若为 {@code paused} 就把当前阶段停在
 * 已完成的位置，下次恢复从这里接着跑。因此「暂停」最多让当前这一个分镜跑完。
 *
 * <h3>恢复语义（幂等）</h3>
 * 恢复时按 {@code stage} 从断点续跑，且用 {@code shot_ids}（分镜阶段产物）避免重复生成分镜；
 * 用 {@code video_shot_ids} 避免对同一分镜重复提交视频（重复提交 = 重复扣 180 积分）。
 *
 * <h3>为什么视频要后端轮询</h3>
 * 现有视频链路是「前端 5s 一次 GET /shots/{id}/video-task」。一键流程要「关页面也继续」，
 * 就必须由服务端自己轮询到终态（本类 {@link #pollVideoToEnd}），不能依赖浏览器。
 */
@Service
public class PipelineService {

    private static final Logger log = LoggerFactory.getLogger(PipelineService.class);

    /** 阶段常量（与 generation_pipelines.stage 对应，前端任务中心按此展示阶段名） */
    static final String STAGE_STORYBOARD = "storyboard";
    static final String STAGE_LENS = "lens";
    static final String STAGE_ASSET = "asset";
    static final String STAGE_PROMPT = "prompt";
    static final String STAGE_VIDEO = "video";
    /** [V11-②] 终点阶段之「最后组装成片」：所有视频出片后自动触发一次成片合成 */
    static final String STAGE_COMPOSE = "compose";
    static final String STAGE_DONE = "done";

    /** [V11] 阶段执行顺序，用于「终点阶段」比较（跑到 lastStage 结束就收尾） */
    private static final List<String> STAGE_ORDER =
            List.of(STAGE_STORYBOARD, STAGE_LENS, STAGE_ASSET, STAGE_PROMPT, STAGE_VIDEO, STAGE_COMPOSE);

    /** [V11] 判定「stage 是否已达到或越过 lastStage」——达到即应停止推进并收尾为 done。
     *  <p>例：lastStage=lens 时，跑完 lens 阶段返回 true → 不再进 asset/prompt/video。
     *  非法/空的 lastStage 视为 video（全跑，保持旧行为）。 */
    private static boolean reachedLastStage(String stage, String lastStage) {
        String last = (lastStage == null || lastStage.isBlank()) ? STAGE_VIDEO : lastStage.trim();
        int i = STAGE_ORDER.indexOf(stage);
        int j = STAGE_ORDER.indexOf(last);
        if (j < 0) {
            j = STAGE_ORDER.indexOf(STAGE_VIDEO);   /* 非法值一律按「全跑」处理 */
        }
        return i >= 0 && i >= j;
    }

    /**
     * [V12-问题1] 判定某阶段是否**早于用户选定的起点**（早于 = 应跳过）。
     *
     * <p>例：startStage=asset 时，storyboard / lens 都早于起点 → 返回 true → run() 跳过它们，
     * 既不重跑分镜（白扣 LLM 费），也不重跑镜头（白扣镜头费）。
     *
     * <p>取值为空/非法时按 storyboard 处理（= 没有阶段被跳过，保持旧行为）。
     */
    private static boolean isBeforeStart(GenerationPipeline p, String stage) {
        String start = normalizeStartStage(p.getStartStage());
        int i = STAGE_ORDER.indexOf(stage);
        int s = STAGE_ORDER.indexOf(start);
        return i >= 0 && s >= 0 && i < s;
    }

    /** 视频轮询上限：单条视频最长等 30 分钟（3000 × 600ms），与上游异步任务量级匹配 */
    private static final int VIDEO_POLL_MAX = 3000;
    private static final long VIDEO_POLL_INTERVAL_MS = 600L;

    /** [V11-②] 成片合成轮询：整片 ffmpeg 拼接约 1~3 分钟，上限 5 分钟（600 × 500ms）足够 */
    private static final int RENDER_POLL_MAX = 600;
    private static final long RENDER_POLL_INTERVAL_MS = 500L;

    /* 进行中的线程（防同一流程被重复启动：暂停后立刻恢复、或前端连点两次） */
    private static final Map<String, Boolean> ACTIVE = new ConcurrentHashMap<>();

    private final GenerationPipelineMapper pipelineMapper;
    private final ScriptTaskMapper scriptTaskMapper;
    private final ShotMapper shotMapper;
    private final EpisodeMapper episodeMapper;
    /* [V12-问题1] 起点阶段需要按「集」回查已有分镜（scene.episode_id → shots.scene_id） */
    private final SceneMapper sceneMapper;
    /* [V12-问题1] readiness 统计「已有镜头」的分镜数 */
    private final ShotLensMapper shotLensMapper;
    private final UserMapper userMapper;
    private final ProjectService projectService;
    private final ShotGenService shotGenService;
    private final ShotLensService shotLensService;
    private final AssetService assetService;
    /* [V11-②] 组装成片：终点 compose 时复用成片剪辑工作台的同一套渲染服务 */
    private final RenderService renderService;
    private final RenderOutputMapper renderOutputMapper;
    /* [v164-P0] 资产阶段真出图：提交批次（assetGenService.schedule）+ 轮询任务/明细表等终态。
       为什么必须走这条链：原先 runPerShotTail 的 3a 只调 assetService.suggestForShot
       —— 那个接口语义是「给分镜推荐候选资产」，根本**不出图、不建任务**，所以用户点
       「一键生成 → 自动匹配资产」时任务列表里那条卡片只是登记了个名字就秒变 done，
       分镜也没有任何参考图（用户反馈「没有生成分镜」的真因之一）。 */
    private final AssetGenService assetGenService;
    private final AssetGenerationTaskMapper assetTaskMapper;
    /* [v166] 资产阶段「无图资产行」自愈查漏需要直接读资产表 */
    private final AssetMapper assetMapper;

    public PipelineService(GenerationPipelineMapper pipelineMapper,
                          ScriptTaskMapper scriptTaskMapper,
                          ShotMapper shotMapper,
                          EpisodeMapper episodeMapper,
                          SceneMapper sceneMapper,
                          ShotLensMapper shotLensMapper,
                          UserMapper userMapper,
                          ProjectService projectService,
                          ShotGenService shotGenService,
                          ShotLensService shotLensService,
                          AssetService assetService,
                          RenderService renderService,
                          RenderOutputMapper renderOutputMapper,
                          /* [v164-P0] 资产阶段「真出图」需要：提交批次后拿到 taskId 轮询到终态。
                             依赖方向检查：AssetService → AssetGenService，AssetGenService 不引用
                             PipelineService，PipelineService ← AssetService 无环。 */
                          AssetGenService assetGenService,
                          AssetGenerationTaskMapper assetTaskMapper,
                          /* [v166] 自愈「无图资产行」需要直接读 assets 表 */
                          AssetMapper assetMapper) {
        this.pipelineMapper = pipelineMapper;
        this.scriptTaskMapper = scriptTaskMapper;
        this.shotMapper = shotMapper;
        this.episodeMapper = episodeMapper;
        this.sceneMapper = sceneMapper;
        this.shotLensMapper = shotLensMapper;
        this.userMapper = userMapper;
        this.projectService = projectService;
        this.shotGenService = shotGenService;
        this.shotLensService = shotLensService;
        this.assetService = assetService;
        this.renderService = renderService;
        this.renderOutputMapper = renderOutputMapper;
        this.assetGenService = assetGenService;
        this.assetTaskMapper = assetTaskMapper;
        this.assetMapper = assetMapper;
    }

    /* ===================== 创建 / 启动 ===================== */

    /**
     * 创建并启动一键流程（HTTP 立即返回，实体流程在后台线程里跑）。
     * <p>只做「校验 + 落库 + 起线程」，真正的链路在 {@link #run} 里异步执行，
     * 这样前端点一下就能拿到 pipelineId 去轮询进度，不用等 30 分钟。
     */
    public Dtos.PipelineDto create(LoginUser user, Dtos.PipelineCreateReq req) {
        String projectId = req.projectId() == null ? "" : req.projectId().trim();
        if (projectId.isEmpty()) {
            throw ApiException.badRequest("缺少 projectId");
        }
        projectService.requireOwned(projectId, user);

        /* 目标剧集：显式指定优先，否则用第一集（与 /shots/generate 的默认一致） */
        String episodeId = req.episodeId() == null ? "" : req.episodeId().trim();
        if (episodeId.isEmpty()) {
            List<Episode> eps = episodeMapper.selectList(new LambdaQueryWrapper<Episode>()
                    .eq(Episode::getProjectId, projectId)
                    .orderByAsc(Episode::getEpisodeNo));
            if (eps.isEmpty()) {
                throw ApiException.badRequest("请先生成剧本/集-幕，再使用一键生成");
            }
            episodeId = eps.get(0).getId();
        }

        String videoModel = blankTo(req.videoModel(), "doubao-seedance-2-0-mini-260615");
        /* 分辨率收口：只接受 480P / 720P（与前端 RESOLUTIONS / project.videoResolution 一致，
           用户要求默认 480P；传了别的值一律回退 480P，避免 settlement 时算错分辨率系数） */
        String resolution = "720P".equalsIgnoreCase(req.resolution()) ? "720P" : "480P";
        /* [V11] 终点阶段收口：只认 storyboard/lens/asset/prompt/video/compose，其余（含空）一律 video（全跑） */
        String lastStage = normalizeLastStage(req.lastStage());
        /* [V12-问题1] 起点阶段收口：只认 storyboard/lens/asset/prompt/video，其余（含空）一律 storyboard（全跑）。
           用户场景：「分镜和镜头已经生成好，只想一键跑选资产 → 提提示词 → 生成视频」→ startStage=asset。
           ⚠️ 起点不能晚于终点（startStage > lastStage 会跑出空区间），此时把起点回收到终点即「只跑终点那一步」。 */
        String startStage = normalizeStartStage(req.startStage());
        if (STAGE_ORDER.indexOf(startStage) > STAGE_ORDER.indexOf(lastStage)) {
            log.warn("[V12-问题1] 起点({})晚于终点({})，起点回收到终点", startStage, lastStage);
            startStage = lastStage;
        }
        /* [V11-②] 组装成片开关：终点是 compose 时必然组装；否则尊重前端勾选（默认 false）。 */
        boolean compose = STAGE_COMPOSE.equals(lastStage) || Boolean.TRUE.equals(req.renderCompose());
        /* [V11-②] 混入配音：用户明确要求一键流程**默认不勾选**（与成片工作台 Switch 默认 true 故意不同） */
        boolean withVoice = Boolean.TRUE.equals(req.renderWithVoice());

        /* [V12-问题1] 起点晚于 storyboard 时，必须把**该项目/该集已有的分镜**预填进 shot_ids ——
           否则 run() 的阶段 1 判断 `stage==storyboard || shotIds 为空` 会成立 → 误判成「分镜还没生成」
           而重跑阶段 1（多跑一次 LLM 分镜、白扣一次钱），完全违背「我已经生成好分镜了」的意图。 */
        List<String> preShotIds = List.of();
        if (!STAGE_STORYBOARD.equals(startStage)) {
            preShotIds = shotIdsOfEpisode(projectId, episodeId);
            if (preShotIds.isEmpty()) {
                throw ApiException.badRequest("该项目/该集还没有分镜，无法从「" + STAGE_LABEL_CN.getOrDefault(startStage, startStage)
                        + "」这一步开始。请先完成分镜生成，或把起点改回「分镜生成」。");
            }
        }
        /* [V13] 起点 = 组装成片：整条流程只剩「拼成片」一件事，其它阶段全跳过。
           必须前置校验「该集已有出片视频」，否则 runCompose → RenderService.render 会抛
           「该集还没有已生成视频的分镜，无法合成」，而该异常在 runCompose 里被 catch 成
           「视频完成（成片合成失败）」+ status=done —— 用户看到流程「完成」却没有任何成片，极易误解。
           口径与 readiness.videoCount 一致（video_status=done 或已有 video_url）。 */
        if (STAGE_COMPOSE.equals(startStage) && countDoneVideos(preShotIds) == 0) {
            throw ApiException.badRequest("该集还没有已生成视频的分镜，无法从「组装成片」开始。"
                    + "请先把分镜的视频生成出来，或把起点改回前面某一步。");
        }

        GenerationPipeline p = new GenerationPipeline();
        p.setId(Secure.uuid());
        p.setUserId(user.id());
        p.setProjectId(projectId);
        p.setEpisodeId(episodeId);
        p.setStatus("running");
        /* [V12-问题1] stage 初值 = startStage：run() 的各阶段门禁都是 `STAGE_XXX.equals(p.getStage())`，
           把初始 stage 直接设成起点，前面阶段的 if 天然不成立 → 跳过（无需额外加 skip 判断）。
           注意 shot_ids 已预填，阶段 1 的 `shotIds 为空` 这条兜底也不会误触发。 */
        p.setStage(startStage);
        p.setStartStage(startStage);
        p.setLastStage(lastStage);
        p.setRenderCompose(compose ? 1 : 0);
        p.setRenderWithVoice(withVoice ? 1 : 0);
        p.setStageDone(0);
        p.setStageTotal(0);
        p.setVideoModel(videoModel);
        p.setResolution(resolution);
        p.setPayload(Mappers.jsonOf(payloadOf(req)));
        /* [V12-问题1] 预填已有分镜（仅起点晚于 storyboard 时非空），让「跳过阶段 1」这件事对恢复也成立 */
        p.setShotIds(preShotIds.isEmpty() ? "[]" : Mappers.jsonOf(preShotIds));
        p.setVideoShotIds("[]");
        Date now = new Date();
        p.setCreatedAt(now);
        p.setUpdatedAt(now);
        pipelineMapper.insert(p);

        /* 后台起跑：HTTP 不等待 */
        startAsync(p.getId());
        log.info("[V10] 一键流程已创建 pipeline={} project={} episode={} videoModel={} resolution={} startStage={} lastStage={} preShots={} compose={} withVoice={}",
                p.getId(), projectId, episodeId, videoModel, resolution, startStage, lastStage, preShotIds.size(), compose, withVoice);
        return toDto(p);
    }

    /** [V12-问题1] 起点阶段收口：白名单外一律 storyboard（保持「全跑」的旧行为） */
    private static String normalizeStartStage(String s) {
        String v = s == null ? "" : s.trim();
        return STAGE_ORDER.contains(v) ? v : STAGE_STORYBOARD;
    }

    /** [V12-问题1] 阶段中文名（错误提示用，与前端 PIPELINE_STAGE_LABEL 同源） */
    private static final Map<String, String> STAGE_LABEL_CN = Map.of(
            STAGE_STORYBOARD, "分镜生成",
            STAGE_LENS, "分镜镜头生成",
            STAGE_ASSET, "自动匹配资产",
            STAGE_PROMPT, "提示词提取",
            STAGE_VIDEO, "视频生成",
            STAGE_COMPOSE, "组装成片");

    /**
     * [V12-问题1] 取「该项目该集」已有分镜 id（按幕序 + 分镜序），供起点阶段预填 shot_ids。
     *
     * <p>为什么要按**集**过滤而不是整个项目：一键流程是「按集」跑的（episodeId），
     * 后续阶段（资产/提示词/视频）都只处理这一集的分镜；若把所有集的分镜都塞进来，
     * 会顺手把别的集也跑一遍视频，白扣一大笔积分。
     *
     * <p>实现：先查该集的全部 scene id，再按 sceneId in (...) 查 shots —— 与
     * `GET /shots?project_id=` 的排序口径一致（sceneNo → shotNo）。
     */
    private List<String> shotIdsOfEpisode(String projectId, String episodeId) {
        List<Scene> scenes = sceneMapper.selectList(new LambdaQueryWrapper<Scene>()
                .eq(Scene::getEpisodeId, episodeId)
                .select(Scene::getId));
        if (scenes.isEmpty()) {
            return List.of();
        }
        List<String> sceneIds = new ArrayList<>();
        for (Scene sc : scenes) {
            sceneIds.add(sc.getId());
        }
        List<Shot> shots = shotMapper.selectList(new LambdaQueryWrapper<Shot>()
                .in(Shot::getSceneId, sceneIds)
                .orderByAsc(Shot::getSceneNo)
                .orderByAsc(Shot::getShotNo));
        List<String> ids = new ArrayList<>();
        for (Shot s : shots) {
            ids.add(s.getId());
        }
        return ids;
    }

    /** [V11] 终点阶段收口：白名单外一律 video（保持「全跑」的旧行为，避免拼错值把流程截断） */
    private static String normalizeLastStage(String s) {
        String v = s == null ? "" : s.trim();
        return STAGE_ORDER.contains(v) ? v : STAGE_VIDEO;
    }

    /**
     * [V13] 统计给定分镜里「已出片」的数量（{@code video_status=done} 或已有 {@code video_url}）。
     *
     * <p>用于「从组装成片开始」的前置校验，以及 readiness 的 {@code videoCount} 展示。
     * 两者共用同一口径，避免「前端放行 / 后端报错」的不一致。
     */
    private int countDoneVideos(List<String> shotIds) {
        if (shotIds == null || shotIds.isEmpty()) {
            return 0;
        }
        List<Shot> shots = shotMapper.selectList(new LambdaQueryWrapper<Shot>()
                .in(Shot::getId, shotIds)
                .select(Shot::getId, Shot::getVideoStatus, Shot::getVideoUrl));
        int n = 0;
        for (Shot s : shots) {
            if ("done".equals(s.getVideoStatus()) || (s.getVideoUrl() != null && !s.getVideoUrl().isBlank())) {
                n++;
            }
        }
        return n;
    }

    /** 异步启动：把整条链路丢到后台线程（HTTP 立即返回，关页面也继续） */
    public void startAsync(String pipelineId) {
        /* 单独线程跑：项目未启用 @EnableAsync，且一键流程是「分钟~小时级」超长任务，
           不适合占用 Spring 的默认 task executor（会与其他异步任务抢线程）。
           每流程一线程（同时最多几条流程，量级极小），互不干扰、便于排查。 */
        Thread t = new Thread(() -> run(pipelineId), "pipeline-" + pipelineId.substring(0, 8));
        t.setDaemon(true);
        t.start();
    }

    /**
     * [V11-③ P0 修复] 启动自恢复：把「DB 说 running、但线程早已不存在」的僵尸流程改成 paused。
     *
     * <p><b>为什么必须有</b>：一键流程跑在进程内的 daemon 线程里（{@link #startAsync}）。
     * 后端一重启（部署、崩溃、手工 kill），线程随进程消失，但 DB 里 {@code status} 仍是
     * {@code running}。前端只按 status 判断，于是给这个流程显示「进行中」——
     * 进度条停在老位置、耗时一直涨，用户点「暂停」也只是改个状态，
     * <b>点「继续」才会重新起线程</b>。结果就是用户看到的「暂停了还一直在跑」（其实是卡死了）。
     *
     * <p>改成 paused 之后，前端流程头显示「已暂停」+「继续」按钮，用户点一下就能真正重跑，
     * 语义与「暂停」一致（断点续跑，已生成的分镜/已提交的视频不会重做）。
     *
     * <p>⚠️ 这里**刻意不动** {@code script_tasks.status}：任务的真实语义是「这个阶段还没做完」
     * （仍是 running，恢复后接着跑），而列表展示的「已暂停」由前端按流程状态覆盖。
     * 若把子任务也写成 paused，前端 status 映射（running→running / failed→failed / 其余→done）
     * 会把它误判成「已完成」，反而更误导。
     */
    public void recoverOrphanPipelinesOnStartup() {
        try {
            List<GenerationPipeline> orphans = pipelineMapper.selectList(
                    new LambdaQueryWrapper<GenerationPipeline>()
                            .eq(GenerationPipeline::getStatus, "running"));
            /* ⚠️ 不能在这里 return —— 下面还有孤儿任务对账要跑（两者互不依赖）。
               曾因提前 return 导致对账被跳过（实测：库里 10/7 的孤立 running 任务没被清理）。 */
            for (GenerationPipeline p : orphans) {
                /* ACTIVE 里没有 = 本进程没在跑它（重启必然如此，但保留判断以防未来改成热加载） */
                if (ACTIVE.containsKey(p.getId())) {
                    continue;
                }
                pipelineMapper.update(null, new LambdaUpdateWrapper<GenerationPipeline>()
                        .set(GenerationPipeline::getStatus, "paused")
                        .set(GenerationPipeline::getUpdatedAt, new Date())
                        .eq(GenerationPipeline::getId, p.getId()));
                log.info("[V11-③] 启动自恢复：僵尸流程已置为可恢复 paused pipeline={} stage={}",
                        p.getId(), p.getStage());
            }
        } catch (Exception e) {
            log.warn("[V11-③] 启动自恢复失败（不阻断启动）: {}", e.getMessage());
        }
        reconcileOrphanTasksOnStartup();
    }

    /**
     * [V11-③] 孤儿任务对账：把「永远不可能再推进」的 running 脚本任务收成 failed。
     *
     * <p>背景：{@code script_tasks} 里的阶段任务也是进程内线程推进的。进程一重启，
     * 这些任务的推进者就没了，但状态仍是 running —— 前端会**永远显示「进行中」**。
     * 实测库里躺着 10/7、10/8 的「分镜生成（单集）」，挂了一周还在「进行中」。
     *
     * <p>判定为孤儿的两类（两者都不可能在本次进程内被推进）：
     * <ol>
     *   <li>{@code pipeline_id} 为空 → 独立任务（老链路 {@code /shots/generate} 登记），
     *       它的推进绑定在当时的 HTTP 请求线程上，请求早已结束；</li>
     *   <li>所属流程已 done/failed → 流程都结束了，子任务不可能还在跑。</li>
     * </ol>
     *
     * <p>为什么不标成 done：这些任务**并没有真的完成**（分镜/镜头是 `finished` 还是丢了一半无法判定），
     * 标 done 会给用户「已经生成好了」的错觉。标 failed 并写明原因，用户可据此重跑，
     * 语义诚实且可操作。
     *
     * <p>⚠️ 只处理「本进程启动前就存在」的记录，不动本次运行中新登记的任务（不会误杀在跑的）。
     */
    private void reconcileOrphanTasksOnStartup() {
        try {
            Date now = new Date();
            /* ① 无 pipelineId 的历史独立任务：推进线程随请求结束，永远卡住。
               ⚠️ 必须用嵌套 and(...) 包住 OR —— 直接 .isNull().or().eq() 会生成
               `pid IS NULL OR pid='' AND status='running'`，因 AND 优先级高于 OR
               会把「所有 pid 为 NULL 的记录（含已 done 的）」一并更新成 failed。 */
            int n1 = scriptTaskMapper.update(null, new LambdaUpdateWrapper<ScriptTask>()
                    .set(ScriptTask::getStatus, "failed")
                    .set(ScriptTask::getCurrentStep, "已中断")
                    .set(ScriptTask::getError, "服务重启导致任务中断，请重新发起")
                    .set(ScriptTask::getUpdatedAt, now)
                    .eq(ScriptTask::getStatus, "running")
                    .and(w -> w.isNull(ScriptTask::getPipelineId).or().eq(ScriptTask::getPipelineId, "")));
            /* ② 所属流程已结束（done/failed）却仍 running 的子任务：流程都完事了，它不可能在跑 */
            List<GenerationPipeline> closed = pipelineMapper.selectList(
                    new LambdaQueryWrapper<GenerationPipeline>()
                            .in(GenerationPipeline::getStatus, "done", "failed")
                            .select(GenerationPipeline::getId));
            int n2 = 0;
            for (GenerationPipeline c : closed) {
                n2 += scriptTaskMapper.update(null, new LambdaUpdateWrapper<ScriptTask>()
                        .set(ScriptTask::getStatus, "failed")
                        .set(ScriptTask::getCurrentStep, "已中断")
                        .set(ScriptTask::getError, "所属流程已结束，任务未正常收尾")
                        .set(ScriptTask::getUpdatedAt, now)
                        .eq(ScriptTask::getPipelineId, c.getId())
                        .eq(ScriptTask::getStatus, "running"));
            }
            if (n1 + n2 > 0) {
                log.info("[V11-③] 启动对账：清理孤儿任务 {} 条（无流程 {} / 流程已结束 {}）", n1 + n2, n1, n2);
            }
        } catch (Exception e) {
            log.warn("[V11-③] 孤儿任务对账失败（不阻断启动）: {}", e.getMessage());
        }
    }

    /** 供暂停中恢复：把状态改回 running 并重新起线程 */
    public Dtos.PipelineDto resume(LoginUser user, String pipelineId) {
        GenerationPipeline p = requireOwned(user, pipelineId);
        if ("done".equals(p.getStatus())) {
            throw ApiException.badRequest("该流程已完成，无需恢复");
        }
        /* [V12] 取消是终止态，不可恢复（否则用户取消后误点会重新扣一遍视频费） */
        if ("cancelled".equals(p.getStatus())) {
            throw ApiException.badRequest("该流程已取消，无法恢复");
        }
        if (ACTIVE.containsKey(p.getId())) {
            throw ApiException.badRequest("该流程正在运行中");
        }
        pipelineMapper.update(null, new LambdaUpdateWrapper<GenerationPipeline>()
                .set(GenerationPipeline::getStatus, "running")
                .set(GenerationPipeline::getError, null)
                .set(GenerationPipeline::getUpdatedAt, new Date())
                .eq(GenerationPipeline::getId, p.getId()));
        startAsync(p.getId());
        return toDto(pipelineMapper.selectById(p.getId()));
    }

    /**
     * 暂停：只置 DB 状态，不动正在跑的线程。
     * <p>为什么不做「立即中断」：正在执行的是一次上游 LLM / 视频提交调用，
     * 强行中断会留下「扣了费但没结果」的半成品。改为<b>边界检查</b>——线程在
     * 每个分镜开始前读一次状态，发现 paused 就停在当前位置，语义清晰且可安全恢复。
     */
    public Dtos.PipelineDto pause(LoginUser user, String pipelineId) {
        GenerationPipeline p = requireOwned(user, pipelineId);
        if ("done".equals(p.getStatus()) || "failed".equals(p.getStatus())) {
            throw ApiException.badRequest("该流程已结束，无法暂停");
        }
        /* [V12] 已取消的流程不能暂停（它是终止态，不是可继续的中间态） */
        if ("cancelled".equals(p.getStatus())) {
            throw ApiException.badRequest("该流程已取消，无法暂停");
        }
        pipelineMapper.update(null, new LambdaUpdateWrapper<GenerationPipeline>()
                .set(GenerationPipeline::getStatus, "paused")
                .set(GenerationPipeline::getUpdatedAt, new Date())
                .eq(GenerationPipeline::getId, p.getId()));
        log.info("[V10] 流程已请求暂停（当前阶段 {} 将在边界处停下）pipeline={}", p.getStage(), p.getId());
        return toDto(pipelineMapper.selectById(p.getId()));
    }

    /**
     * [V12] 取消流程：终止且<b>不可恢复</b>，与「暂停」是两回事。
     *
     * <p>与 {@link #pause} 的区别：
     * <ul>
     *   <li>pause = 停在边界、可 resume、已产生的费用和成片都保留；</li>
     *   <li>cancel = 终止整个流程，并把「已在飞但还没出片」的视频预扣费退回。</li>
     * </ul>
     *
     * <h3>退款口径（重要）</h3>
     * 只对 {@code video_status == 'generating'}（已提交上游、钱已预扣、还没出结果）的分镜退款，
     * 复用 {@link ShotGenService#cancelVideo} 这条已验证的链路（退款独立 {@code type=refund}）。
     * <ul>
     *   <li><b>已出片（{@code video_status=done} + 有 video_url）的分镜一律不动</b>——
     *       {@code cancelVideo()} 末尾会无条件清空 {@code video_url}，若对它调用会误删用户的成片；</li>
     *   <li>分镜/镜头/资产/提示词阶段的费用属于已交付成果，取消不退（与 pause 一致）；</li>
     *   <li>lens 阶段本身不计费，无需处理。</li>
     * </ul>
     *
     * <h3>线程怎么停</h3>
     * 与 pause 同语义，<b>不做强制中断</b>（正在跑的上游调用无法安全掐断）。
     * 把状态置为 {@code cancelled} 后，活线程在下一个 {@link #awaitResume} 边界读到
     * 非 running 状态即自行 return；已扣费但无结果的半成品由上面的退款兜住。
     */
    public Dtos.PipelineDto cancel(LoginUser user, String pipelineId) {
        GenerationPipeline p = requireOwned(user, pipelineId);
        if (STAGE_DONE.equals(p.getStage()) || "done".equals(p.getStatus())) {
            throw ApiException.badRequest("该流程已完成，无法取消");
        }
        if ("cancelled".equals(p.getStatus())) {
            throw ApiException.badRequest("该流程已取消");
        }
        /* 先退款、再置状态：反过来的话线程可能在退款前就被唤醒退出，留下在飞的扣费 */
        int refunded = refundInFlightVideos(user, p);
        patchTasksCancelled(p.getId());
        pipelineMapper.update(null, new LambdaUpdateWrapper<GenerationPipeline>()
                .set(GenerationPipeline::getStatus, "cancelled")
                .set(GenerationPipeline::getUpdatedAt, new Date())
                .eq(GenerationPipeline::getId, p.getId()));
        log.info("[V12] 流程已取消 pipeline={} stage={} 退回积分={}", p.getId(), p.getStage(), refunded);
        return toDto(pipelineMapper.selectById(p.getId()));
    }

    /** 取消时把该流程下的子任务统一标成「已取消」，让任务中心立刻停表。 */
    private void patchTasksCancelled(String pipelineId) {
        try {
            scriptTaskMapper.update(null, new LambdaUpdateWrapper<ScriptTask>()
                    .set(ScriptTask::getStatus, "done")
                    .set(ScriptTask::getCurrentStep, "已取消")
                    .set(ScriptTask::getUpdatedAt, new Date())
                    .eq(ScriptTask::getPipelineId, pipelineId)
                    /* [V12] 只动还在跑的：已经 done/failed 的任务不要被改写成「已取消」
                       （会让用户以为这一步没产出）；已被用户单独取消(suspended)的也不再覆盖。 */
                    .in(ScriptTask::getStatus, "running", "pending"));
        } catch (Exception e) {
            log.warn("[V12] 子任务标记取消失败（不阻断）pipeline={}: {}", pipelineId, e.getMessage());
        }
    }

    /**
     * 退回「已提交但未出片」的视频预扣费，返回退回积分总额。
     * <p>逐个分镜做，任一失败只记日志继续（不阻断取消本身，最坏是少退一笔）。
     */
    private int refundInFlightVideos(LoginUser user, GenerationPipeline p) {
        int total = 0;
        try {
            List<String> shotIds = Mappers.parseStringArray(p.getShotIds());
            for (String shotId : shotIds) {
                try {
                    Shot s = shotMapper.selectById(shotId);
                    if (s == null) {
                        continue;
                    }
                    /* 只处理「在飞」的：已出片(done)保留成片，failed 已由链路自行退款 */
                    if (!"generating".equals(s.getVideoStatus())) {
                        continue;
                    }
                    Dtos.ShotVideoCancelResp r = shotGenService.cancelVideo(user, shotId);
                    if (r != null && r.refunded() != null) {
                        total += r.refunded();
                    }
                } catch (Exception e) {
                    log.warn("[V12] 分镜 {} 视频退款失败（继续）: {}", shotId, e.getMessage());
                }
            }
        } catch (Exception e) {
            log.warn("[V12] 视频退款流程异常（继续取消）pipeline={}: {}", p.getId(), e.getMessage());
        }
        return total;
    }

    /* ===================== 查询 ===================== */

    public Dtos.PipelineListResp list(LoginUser user, String projectId) {
        LambdaQueryWrapper<GenerationPipeline> q = new LambdaQueryWrapper<GenerationPipeline>()
                .eq(GenerationPipeline::getUserId, user.id())
                .orderByDesc(GenerationPipeline::getUpdatedAt)
                .last("limit 20");
        if (projectId != null && !projectId.isBlank()) {
            q.eq(GenerationPipeline::getProjectId, projectId);
        }
        List<Dtos.PipelineDto> out = new ArrayList<>();
        for (GenerationPipeline p : pipelineMapper.selectList(q)) {
            out.add(toDto(p));
        }
        return new Dtos.PipelineListResp(out);
    }

    public Dtos.PipelineDto detail(LoginUser user, String pipelineId) {
        return toDto(requireOwned(user, pipelineId));
    }

    /**
     * [V12-问题1] 查「该项目该集」已有分镜数量，供前端一键弹窗预判「能否从后面某一步开始」。
     *
     * <p>用户场景：前端要在「起点」下拉里禁用那些前置条件不满足的选项
     * （例：该集一个分镜都没有 → 不能选「从自动匹配资产开始」）。
     * 与其让前端自己拉一遍 shots 再过滤，不如后端直接给个计数（前端拉的是整个项目的分镜）。
     *
     * <p>返回：{@code shotCount}（分镜数）、{@code lensCount}（已有镜头的分镜数）、
     * {@code promptCount}（已提取提示词的分镜数）—— 分别对应 asset / prompt 两个起点是否可用。
     */
    public Dtos.PipelineReadinessResp readiness(LoginUser user, String projectId, String episodeId) {
        projectService.requireOwned(projectId, user);
        String epId = episodeId == null ? "" : episodeId.trim();
        if (epId.isEmpty()) {
            List<Episode> eps = episodeMapper.selectList(new LambdaQueryWrapper<Episode>()
                    .eq(Episode::getProjectId, projectId)
                    .orderByAsc(Episode::getEpisodeNo));
            epId = eps.isEmpty() ? "" : eps.get(0).getId();
        }
        if (epId.isEmpty()) {
            return new Dtos.PipelineReadinessResp(0, 0, 0, 0, epId);
        }
        List<String> shotIds = shotIdsOfEpisode(projectId, epId);
        if (shotIds.isEmpty()) {
            return new Dtos.PipelineReadinessResp(0, 0, 0, 0, epId);
        }
        /* 已有镜头的分镜数：逐分镜查 shot_lenses 太碎 → 一次 group by 查（MyBatis-Plus 用 selectCount + in） */
        int lensCount = 0;
        int promptCount = 0;
        int videoCount = 0;
        List<Shot> shots = shotMapper.selectList(new LambdaQueryWrapper<Shot>()
                .in(Shot::getId, shotIds)
                .select(Shot::getId, Shot::getPromptVideo, Shot::getVideoStatus, Shot::getVideoUrl));
        for (Shot s : shots) {
            if (s.getPromptVideo() != null && !s.getPromptVideo().isBlank()) {
                promptCount++;
            }
            /* [V13] 已出片判定：「video_status=done」或「已有 video_url」——
               两者取或，兼容历史上只落了 URL 没落状态的老数据。
               口径与 RenderService.collectShots（只收已出片分镜）保持一致，
               否则前端会放行「从组装成片开始」但后端合成时抛「该集还没有已生成视频的分镜」。 */
            if ("done".equals(s.getVideoStatus()) || (s.getVideoUrl() != null && !s.getVideoUrl().isBlank())) {
                videoCount++;
            }
        }
        /* 镜头数用 shot_lenses 的去重 shot_id 计数 */
        try {
            List<ShotLens> lenses = shotLensMapper.selectList(new LambdaQueryWrapper<ShotLens>()
                    .in(ShotLens::getShotId, shotIds)
                    .select(ShotLens::getShotId));
            java.util.Set<String> hasLens = new java.util.HashSet<>();
            for (ShotLens l : lenses) {
                hasLens.add(l.getShotId());
            }
            lensCount = hasLens.size();
        } catch (Exception e) {
            log.warn("[V12-问题1] 统计已有镜头数失败（忽略）: {}", e.getMessage());
        }
        return new Dtos.PipelineReadinessResp(shotIds.size(), lensCount, promptCount, videoCount, epId);
    }

    /* ===================== 主链路 ===================== */

    /**
     * 真正跑一键链路。每个阶段执行前都用 {@link #awaitResume} 做暂停检查，
     * 保证「暂停请求 → 下一个边界停住」；每个阶段结束都写一次 stage/stage_done，
     * 这样暂停后恢复能精确从断点续跑。
     */
    public void run(String pipelineId) {
        if (ACTIVE.putIfAbsent(pipelineId, Boolean.TRUE) != null) {
            log.warn("[V10] 流程已在运行中，忽略重复启动 pipeline={}", pipelineId);
            return;
        }
        try {
            GenerationPipeline p = pipelineMapper.selectById(pipelineId);
            if (p == null) {
                return;
            }
            LoginUser user = asUser(p.getUserId());
            if (user == null) {
                fail(p, "用户不存在或已停用");
                return;
            }
            Map<String, Object> payload = Mappers.parseMap(p.getPayload());

            /* ---- 阶段 1：分镜生成（已生成过则跳过，支持恢复） ----
               [V12-问题1] 增加 `!reachedStartStage` 条件：起点晚于 storyboard 时（用户明确说
               「分镜已经生成好了」），即使 shot_ids 因故为空也**绝不重跑分镜** —— 那会白扣一次 LLM 费用。
               （正常情况下 create() 已预填 shot_ids，这里是第二道保险。） */
            boolean beforeStart = isBeforeStart(p, STAGE_STORYBOARD);
            if (!beforeStart && (STAGE_STORYBOARD.equals(p.getStage()) || "[]".equals(nz(p.getShotIds())))) {
                if (!awaitResume(p)) {
                    return;
                }
                p = pipelineMapper.selectById(pipelineId);
                if (!runStoryboard(p, user, payload)) {
                    return;   /* 内部已按 failed / 已暂停处理 */
                }
                p = pipelineMapper.selectById(pipelineId);
            }
            /* [V11] 终点判定：用户只要分镜 → 到此收尾，不进镜头/资产/提示词/视频 */
            if (reachedLastStage(STAGE_STORYBOARD, p.getLastStage())) {
                finish(p, "分镜生成完成");
                return;
            }

            /* ---- 阶段 2：分镜镜头生成（最慢，逐分镜检查暂停） ----
               [V12-问题1] 同理：起点是 asset/prompt/video 时跳过（用户说镜头也已生成好）。 */
            if (!isBeforeStart(p, STAGE_LENS) && STAGE_LENS.equals(p.getStage())) {
                if (!runLens(p, user, payload)) {
                    return;
                }
                p = pipelineMapper.selectById(pipelineId);
            }
            /* [V11] 终点判定：只要分镜 + 镜头 → 到此收尾（不再选资产/提提示词/生成视频） */
            if (reachedLastStage(STAGE_LENS, p.getLastStage())) {
                finish(p, "分镜镜头生成完成");
                return;
            }

            /* ---- 阶段 3+4+5：逐分镜「选资产 → 提提示词 → 提交视频」 ---- */
            if (STAGE_ASSET.equals(p.getStage()) || STAGE_PROMPT.equals(p.getStage())
                    || STAGE_VIDEO.equals(p.getStage())) {
                if (!runPerShotTail(p, user, payload)) {
                    return;
                }
                p = pipelineMapper.selectById(pipelineId);
            }
            /* [V11] 终点判定：只要到「视频生成」为止 → 视频跑完即收尾（不组装成片） */
            if (reachedLastStage(STAGE_VIDEO, p.getLastStage()) && !isComposeWanted(p)) {
                finish(p, "视频生成完成");
                return;
            }

            /* ---- 阶段 6：[V11-②] 组装成片（所有视频出片后自动合成一条成片记录） ---- */
            if (isComposeWanted(p) && (STAGE_COMPOSE.equals(p.getStage())
                    || STAGE_VIDEO.equals(p.getStage()) || STAGE_DONE.equals(p.getStage()))) {
                runCompose(p, user);
                p = pipelineMapper.selectById(pipelineId);
            }

            /* ---- 收尾 ---- */
            if (STAGE_DONE.equals(p.getStage())) {
                /* [V12] 最后一道门禁：这一行在取消与边界检查之间还有一个窗口（runXxx 内部
                   的 advance 把 stage 推到 done、但 status 仍是 running），必须再确认一次。 */
                if (!stillOwnedByRunner(p.getId())) {
                    log.info("[V12] 流程已易主（取消/暂停），跳过终态写入 pipeline={}", pipelineId);
                    return;
                }
                advance(p, STAGE_DONE, 0, 0, "全部完成", "done", null);
                log.info("[V10] 一键流程完成 pipeline={}", pipelineId);
            }
        } catch (Exception e) {
            log.error("[V10] 一键流程异常 pipeline={}: {}", pipelineId, e.getMessage(), e);
            GenerationPipeline p = pipelineMapper.selectById(pipelineId);
            if (p != null) {
                fail(p, "流程异常：" + e.getMessage());
            }
        } finally {
            ACTIVE.remove(pipelineId);
        }
    }

    /**
     * [V11] 按「终点阶段」提前收尾：把流程置为 done 并推进到 STAGE_DONE。
     *
     * <p>与正常跑到视频末尾的收尾区别：这里不轮询视频（压根没提交），只把
     * stage/stageTotal 收正、状态置 done，让任务中心显示「全部完成」而不是卡在中间阶段。
     * <p>⚠️ 各阶段自身的子任务（一键·分镜生成 / 一键·分镜镜头生成）已在各自 runXxx 里
     * 置为 done，无需在此重复处理。
     */
    private void finish(GenerationPipeline p, String note) {
        /* [V12] 终态门禁：只有流程仍是 running 才允许收尾成 done。
           `finish()` 全在「阶段边界之后」被调用，而阶段边界用 `p`（本线程缓存的旧对象）
           来判断该不该进这个阶段——旧对象的 stage 与 DB 同值，所以边界检查对 cancelled 不生效
           （cancelled 只改 status 不改 stage）。若这里不重新读 DB，取消就会在边界处漏网：
           用户点取消 → 下一个边界 awaitResume 拿 p 查 stage、发现没走到目标阶段 → 先调 finish()
           变 done → 下一轮才读到 cancelled，但已经是 done 了。
           让 finish() 自己拒绝写入，是这条链上最后一道、也是最关键的一道闸。 */
        if (!stillOwnedByRunner(p.getId())) {
            log.info("[V12] 流程已易主（取消/暂停），跳过收尾为 done（{}）pipeline={}", note, p.getId());
            return;
        }
        pipelineMapper.update(null, new LambdaUpdateWrapper<GenerationPipeline>()
                .set(GenerationPipeline::getStage, STAGE_DONE)
                .set(GenerationPipeline::getStageDone, 0)
                .set(GenerationPipeline::getStageTotal, 0)
                .set(GenerationPipeline::getStatus, "done")
                .set(GenerationPipeline::getError, null)
                .set(GenerationPipeline::getUpdatedAt, new Date())
                .eq(GenerationPipeline::getId, p.getId()));
        log.info("[V11] 一键流程按终点阶段收尾（{}）pipeline={} lastStage={}",
                note, p.getId(), p.getLastStage());
    }

    /**
     * 阶段 1：分镜生成。
     * <p>关键点：走 {@code shotGenService.generate(user, req, false)} —— <b>关闭自动镜头联动</b>。
     * 否则 /shots/generate 会自己再起一批后台镜头任务，与阶段 2 重复，等于同一批镜头
     * 生成两遍、扣两遍钱。
     */
    private boolean runStoryboard(GenerationPipeline p, LoginUser user, Map<String, Object> payload) {
        advance(p, STAGE_STORYBOARD, 0, 0, "分镜生成中", null, null);
        String taskId = registerTask(p, user, "一键·分镜生成", 1);
        try {
            Dtos.ShotsGenResp resp = shotGenService.generate(user, new Dtos.ShotsGenReq(
                    p.getProjectId(), p.getEpisodeId(), str(payload, "model"),
                    dbl(payload, "targetDuration"), dbl(payload, "dialogueSpeed"),
                    null, null,
                    dbl(payload, "shotAvgDuration"), dbl(payload, "shotMaxDuration"),
                    dbl(payload, "lensAvgDuration"), dbl(payload, "lensMaxDuration"),
                    intOrNull(payload, "shotCountLimit"), intOrNull(payload, "customShotCount"),
                    str(payload, "prompt"), taskId), false);
            List<String> shotIds = new ArrayList<>();
            if (resp.shots() != null) {
                for (Dtos.ShotDto s : resp.shots()) {
                    shotIds.add(s.id());
                }
            }
            /* [V12] 取消门禁（本阶段是唯一没有 awaitResume 边界检查的漫长阶段）：
               用户可能在这次 LLM 调用进行中点了取消。此时**已产出的分镜按约定保留**
               （与取消提示「已生成的分镜/镜头保留」一致），但：
                 · 不 doneTask（子任务已被 cancel() 标成「已取消」，改回「完成」是自相矛盾）；
                 · 不推进 stage 到 lens（否则取消被「复活」，会继续跑镜头）；
                 · 线程在此直接退出。
               只补记 shot_ids，让用户下次重跑时知道这批分镜已生成过。 */
            if (!stillOwnedByRunner(p.getId())) {
                if (!shotIds.isEmpty()) {
                    pipelineMapper.update(null, new LambdaUpdateWrapper<GenerationPipeline>()
                            .set(GenerationPipeline::getShotIds, Mappers.jsonOf(shotIds))
                            .set(GenerationPipeline::getUpdatedAt, new Date())
                            .eq(GenerationPipeline::getId, p.getId()));
                }
                log.info("[V12] 分镜生成返回时流程已被取消，保留 {} 个已生成分镜、不推进阶段 pipeline={}",
                        shotIds.size(), p.getId());
                return false;
            }
            if (shotIds.isEmpty()) {
                failTask(taskId, "分镜生成未产出任何分镜");
                fail(p, "分镜生成未产出任何分镜");
                return false;
            }
            doneTask(taskId, shotIds.size());
            /* 落 shot_ids：恢复时据此判断分镜阶段已完成，不重复生成 */
            pipelineMapper.update(null, new LambdaUpdateWrapper<GenerationPipeline>()
                    .set(GenerationPipeline::getShotIds, Mappers.jsonOf(shotIds))
                    .set(GenerationPipeline::getStage, STAGE_LENS)
                    .set(GenerationPipeline::getStageDone, 0)
                    .set(GenerationPipeline::getStageTotal, shotIds.size())
                    .set(GenerationPipeline::getError, null)
                    .set(GenerationPipeline::getUpdatedAt, new Date())
                    .eq(GenerationPipeline::getId, p.getId()));
            return true;
        } catch (Exception e) {
            failTask(taskId, e.getMessage());
            fail(p, "分镜生成失败：" + e.getMessage());
            return false;
        }
    }

    /**
     * 阶段 2：分镜镜头生成（逐分镜串行 + 边界检查暂停）。
     * <p>为什么不并行：底层 {@code KeyGate} 按 api_key 串行，同 key 多线程实际仍是串行，
     * 排进去只是把「等待」从线程池挪到一个排队链上，还会让暂停粒度变粗（一次要等一批）。
     * 串行 + 每个分镜前查暂停，暂停响应最及时、进度最直观。
     */
    private boolean runLens(GenerationPipeline p, LoginUser user, Map<String, Object> payload) {
        List<String> shotIds = Mappers.parseStringArray(p.getShotIds());
        if (shotIds.isEmpty()) {
            return true;  /* 无分镜（理论不该发生）→ 跳过 */
        }
        int done = p.getStageDone() == null ? 0 : p.getStageDone();
        String taskId = registerTask(p, user, "一键·分镜镜头生成", shotIds.size());
        /* 恢复场景：把已完成的进度先补回任务表，避免显示从 0 开始 */
        if (done > 0) {
            patchTask(taskId, "running", "镜头生成中", done, shotIds.size(), null);
        }
        Double lensAvg = dbl(payload, "lensAvgDuration");
        Double lensMax = dbl(payload, "lensMaxDuration");
        String model = str(payload, "model");

        for (int i = done; i < shotIds.size(); i++) {
            if (!awaitResume(p)) {
                /* 暂停在分镜边界：任务留在 running（恢复后继续推进），流程置 paused 由 awaitResume 负责 */
                return false;
            }
            String shotId = shotIds.get(i);
            try {
                shotLensService.generate(user, shotId,
                        new Dtos.ShotLensGenReq(model, null, null, lensAvg, lensMax));
            } catch (Exception e) {
                /* 单个分镜镜头失败不阻断整条流程（与 v138 后台联动同口径），
                   否则一个分镜卡住会让整集都跑不完 */
                log.warn("[V10] 分镜 {} 镜头生成失败（继续下一个）: {}", shotId, e.getMessage());
            }
            /* 原子推进管道阶段进度 + 同步任务表进度 */
            pipelineMapper.update(null, new LambdaUpdateWrapper<GenerationPipeline>()
                    .set(GenerationPipeline::getStageDone, i + 1)
                    .set(GenerationPipeline::getUpdatedAt, new Date())
                    .eq(GenerationPipeline::getId, p.getId()));
            patchTask(taskId, i + 1 >= shotIds.size() ? "done" : "running",
                    i + 1 >= shotIds.size() ? "完成" : "镜头生成中", i + 1, shotIds.size(), null);
            p = pipelineMapper.selectById(p.getId());
        }
        /* 阶段收尾：再检查一次暂停。
           ⚠️ 必须查：暂停请求可能发生在「最后一个分镜已经在跑」的时候，
           该分镜跑完时循环自然结束，若这里无条件推进阶段，界面会显示
           「已暂停 · 自动匹配资产 0/2」——但实际一个资产都没匹配，用户会困惑。
           停在当前阶段（进度已是 n/n）才是所见即所得。 */
        if (!awaitResume(p)) {
            return false;
        }
        /* 阶段完成 → 进资产 */
        /* [V12-问题1] 起点晚于 lens（即 startStage 在 asset/prompt/video）时，本阶段根本不该被跑到；
           但若上次运行因故把 stage 推到了 lens（或用户把起点设成 lens），这里推进到 asset 就是正确行为。
           起点判断由 run() 把初始 stage 设成 startStage 完成，此处无需额外逻辑。 */
        advance(p, STAGE_ASSET, 0, shotIds.size(), "自动匹配资产中", null, null);
        return true;
    }

    /** 资产阶段出图等待：轮询间隔 2s（图片单张 22~58s，2s 粒度足够且不压库） */
    private static final long ASSET_WAIT_POLL_MS = 2000L;
    /**
     * 资产阶段出图等待上限。
     *
     * <p>为什么必须封顶：单张 gpt-image-2 实测 22~58s，4 个资产**并发**出图约 1~2 分钟；
     * 取 8 分钟给足余量。超时**不判失败**（图片可能还在跑），只记录并继续后续阶段 ——
     * 与「单个分镜失败不阻断整条流程」的既有口径一致。
     */
    private static final long ASSET_WAIT_TIMEOUT_MS = 8L * 60 * 1000;

    /**
     * [v164-P0] 把「本集剧本里的人物/场地/道具」提交成一轮资产生成批次，并等待出图完成。
     *
     * <p><b>为什么需要这个方法</b>：资产阶段原先只调 {@code suggestForShot}（给分镜推荐候选，
     * <b>不出图</b>）。项目里没有带图资产时候选恒为空 → 分镜拿不到参考图；任务卡也因为没有
     * 真实批次而「登记完就 done」。用户点「一键生成 → 自动匹配资产」的预期是
     * <b>真的把资产画出来再挂到分镜上</b>（与其「导入视频默认生成资产」的口径一致）。
     *
     * <p><b>幂等性（关键，避免重复扣费）</b>：
     * <ol>
     *   <li>候选只取「资产库里还没有的」（{@code autoCandidates} 的 existing 标记）——
     *       已经生成过的资产不会二次出图；</li>
     *   <li>若本集所有候选都已存在（用户重跑流程、或上次已出完图）→ 直接返回，<b>零请求零扣费</b>；
     *   <li>已存在带图资产 → {@code suggestForShot} 后续仍能正常打分命中，不必重复生成。</li>
     * </ol>
     *
     * <p><b>失败容忍</b>：提交失败（积分不足/无可用图像模型/候选为空）只记日志并返回，
     * 不抛异常 —— 资产出图失败不该阻断「提示词提取 / 视频生成」。轮询超时同理。
     */
    /**
     * [v165-优化点1] 等待「本项目已在跑的资产生图批次」全部到达终态。
     *
     * <p><b>用户需求原话</b>：「导入视频的一键自动匹配资产还是不对，应该是等资产全部生成完成
     * 之后再去匹配」。
     *
     * <p><b>为什么必须有这一步（v164 之前一直匹配不到参考图的真正原因）</b>：
     * <ol>
     *   <li>视频拆解落库（{@code VideoReverseService.commit}）时**已经**提交了一轮资产生图
     *       —— 它先落资产草稿行、再把同一份候选清单交给 {@code AssetGenService.schedule}；</li>
     *   <li>那批图单张 22~58s，且提交后还有约 30s 的提示词富化窗口
     *       （{@code ENRICH_WINDOW_MS}，期间 {@code nextResumeAt} 被有意前移），
     *       所以「一键生成」起跑时图基本都还没出来；</li>
     *   <li>原来的资产阶段**上来就查候选**：资产行此时已存在（草稿态、{@code image_url} 为空）
     *       → {@code existing=true} → 待生成清单为空 → 直接返回「跳过出图」；</li>
     *   <li>而 {@code suggestForShot} 的口径是「<b>仅返回有图资产</b>」→ 全部被过滤 →
     *       {@code ref_images} 一条都写不进去。用户看到的就是「匹配跑过了，但一张参考图都没有」。</li>
     * </ol>
     *
     * <p><b>修正口径</b>：等图先出完 → 再取候选 → 再补漏出图 → 最后匹配。
     * 本方法只负责第一步，并且是<b>幂等、零扣费</b>的：只轮询既有的任务行，不提交任何新批次。
     *
     * <p><b>与暂停/取消的配合</b>：等待期间按 {@link #awaitResume} 做边界检查，
     * 用户暂停则立刻退出等待（图片批次仍会在后台自己跑完，已花的钱不浪费）。
     */
    private void awaitInFlightAssetBatches(GenerationPipeline p, String uiTaskId) {
        long deadline = System.currentTimeMillis() + ASSET_WAIT_TIMEOUT_MS;
        try {
            while (System.currentTimeMillis() < deadline) {
                List<com.yingju.entity.AssetGenerationTask> running =
                        assetTaskMapper.selectList(new LambdaQueryWrapper<com.yingju.entity.AssetGenerationTask>()
                                .eq(com.yingju.entity.AssetGenerationTask::getProjectId, p.getProjectId())
                                .eq(com.yingju.entity.AssetGenerationTask::getStatus, "running"));
                if (running == null || running.isEmpty()) {
                    return;   /* 没有在跑的批次（或已全部到终态）→ 图已就绪，可以进入匹配 */
                }
                int doneSum = 0;
                int totalSum = 0;
                for (com.yingju.entity.AssetGenerationTask t : running) {
                    doneSum += t.getDone() == null ? 0 : t.getDone();
                    totalSum += t.getTotal() == null ? 0 : t.getTotal();
                    /* 🔴 必须主动触发续跑：AssetGenService 是「查询侧驱动」的（无后台驻留），
                       没人查它就永远停在 pending —— 这正是「资产一直不出图」的另一个成因。
                       [v166] ⚠️ 但**必须尊重 nextResumeAt 闸门**：`tryResume` 本身故意无视节流
                       （它的历史语义就是「立即推一轮」，前端轮询侧由 AssetService 的 isDue 过滤），
                       服务端内部直接调就会绕过 `schedule` 里那个富化窗口
                       （ENRICH_WINDOW_MS ≈ 45s）→ 图片拿兜底的「名称」当提示词出图 → 画质降级。
                       窗口结束后 nextResumeAt 被回拨到 now，此处自然放行，不会卡死。 */
                    if (!assetGenService.notDueYet(t.getId())) {
                        assetGenService.tryResume(t.getId());
                    }
                }
                /* 进度上屏：否则任务卡会一直停在「匹配资产中」不动，用户以为卡死 */
                patchTask(uiTaskId, "running",
                        "等待资产出图 " + doneSum + "/" + totalSum, doneSum, totalSum, null);
                /* 暂停/取消边界检查：用户已在等待期间按下暂停 → 立刻退出，不阻塞后续恢复 */
                if (!awaitResume(p)) {
                    log.info("[v165] 等待在跑资产批次时被暂停/取消打断 pipeline={}", p.getId());
                    return;
                }
                Thread.sleep(ASSET_WAIT_POLL_MS);
            }
            log.warn("[v165] 等待在跑资产批次超时（{}ms），继续进入匹配 pipeline={}",
                    ASSET_WAIT_TIMEOUT_MS, p.getId());
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();   /* 恢复中断标记，让外层感知 */
        } catch (Exception e) {
            /* 等待失败不阻断：退化为旧行为（候选为空则匹配不到图），但绝不因此让整条流程挂掉 */
            log.warn("[v165] 等待在跑资产批次异常（继续）pipeline={}: {}", p.getId(), e.toString());
        }
    }

    /**
     * [v166] 「资产行存在、但没有任何生图批次」的自愈。
     *
     * <p><b>为什么必须有这一段</b>（真实故障，可复现）：
     * 视频拆解落库是「① 先落空壳资产行 → ② 建 scenes/props → ③ 再把同一份清单喂给
     * {@code schedule} 开生图」。若时序上**先建行还没建 props**（或该轮 schedule 因任何原因
     * 没建出批次），{@code extractCandidates} 此刻读到的 props 是空的 →
     * 候选清单与已落的资产行**对不上** → 那些对不上的空壳资产行永远没有批次去补图
     * （状态停在 {@code pending}、{@code image_url} 空）。
     * 后果有两层：
     * <ol>
     *   <li>资产库里出现「永远不会出图的空壳」；</li>
     *   <li>{@code autoCandidates} 的 {@code existing} 只按「同项目 + 同 kind + 同名」判，
     *       <b>不看有没有图</b> → 这些空壳也算 existing → 待生成清单为空 → 直接 return
     *       「候选均已存在，跳过出图」→ <b>连后面靠 props 兜底能补上的那部分也不补了</b>。</li>
     * </ol>
     *
     * <p>修法：进入匹配前先捞一遍「本项目的 pending 空壳资产」（{@code status != done} 或
     * {@code image_url} 为空），若存在且当前**没有任何在跑的批次**，就用
     * {@code autoCandidates} 的候选名 + 这些空壳名合并成清单提交一轮补漏出图。
     * 幂等：{@code schedule} 内部按 (kind, name) 查已有资产复用同一行，绝不重复插行。
     *
     * @return true 表示确实提交了自愈批次（外层应重新等待）
     */
    private boolean selfHealMissingAssetBatches(GenerationPipeline p, LoginUser user) {
        try {
            List<com.yingju.entity.AssetGenerationTask> running =
                    assetTaskMapper.selectList(new LambdaQueryWrapper<com.yingju.entity.AssetGenerationTask>()
                            .eq(com.yingju.entity.AssetGenerationTask::getProjectId, p.getProjectId())
                            .eq(com.yingju.entity.AssetGenerationTask::getStatus, "running"));
            if (running != null && !running.isEmpty()) {
                return false;   /* 有批次在跑就不插手，交给 awaitInFlightAssetBatches */
            }
            /* 本项目「还没图」的资产行：**判据只看 image_url 是否为空**。
               ⚠️ [v166] 刻意**不带 status 条件**：历史数据里存在「有图但 status 仍是 pending」
               的资产行（预置空壳行被补图时旧代码没写 status），若把 status 也算进判据，
               就会对**已有图的资产重复提交批次 → 白扣费**。以 image_url 这个事实为准。 */
            List<com.yingju.entity.Asset> needImg = assetMapper.selectList(
                    new LambdaQueryWrapper<com.yingju.entity.Asset>()
                            .eq(com.yingju.entity.Asset::getProjectId, p.getProjectId())
                            .and(w -> w.isNull(com.yingju.entity.Asset::getImageUrl)
                                    .or().eq(com.yingju.entity.Asset::getImageUrl, "")));
            /* 只补「本项目已存在、但还没图」的资产行。
               ⚠️ [v166] 这里**刻意不并 autoCandidates 的额外候选**（原 v164 会并）：
               那段逻辑会引入 extractCandidates 的口径，而它与视频拆解的口径**不一致** ——
               extractCandidates 把「幕标题」当场地名（幕标题是叙事标题，如「飞剑酌月」），
               拆解则用视觉模型 assets[] 里真实的地点名（如「月夜云海」）。两者一对不上，
               `existing`（只按 kind+name 判、不看有没有图）就会认为「飞剑酌月」这个场地还没有
               → 凭空多提交一批 total=1 → 用户看到「资产库里多出一个孤零零的『飞剑酌月』」，
               并且白扣一张图的钱（实测 200 分）。「剧本里有、资产库没有」的补漏职责
               留给下方 ①②③ 段，那段的口径问题已在 AssetService.extractCandidates 一并修正。 */
            if (needImg == null || needImg.isEmpty()) {
                return false;   /* 所有资产行都已有图 → 无需自愈 */
            }
            Map<String, Dtos.BatchCandidate> todo = new LinkedHashMap<>();
            for (com.yingju.entity.Asset a : needImg) {
                String name = nz(a.getName()).trim();
                if (name.isEmpty()) {
                    continue;
                }
                String kind = nz(a.getKind()).trim();
                todo.putIfAbsent(kind + "\u0000" + name,
                        new Dtos.BatchCandidate(kind, name,
                                /* desc 优先用资产行自己的描述（拆解落行时写的是视觉模型的画面提示词），
                                   兜底才用名称 —— 避免又拿名称出图导致画质降级 */
                                nz(a.getDescription()).isBlank() ? name : slice(nz(a.getDescription()), 500)));
            }
            if (todo.isEmpty()) {
                return false;
            }
            List<Dtos.BatchCandidate> list = new ArrayList<>(todo.values());
            Dtos.BatchGenResp resp = assetService.scheduleBatch(user,
                    new Dtos.BatchGenReq(p.getProjectId(), "character,location,prop", null, list));
            log.warn("[v166] 🔧 自愈：发现 {} 个无图资产行且无在跑批次，已提交补漏出图批次 task={} pipeline={}",
                    needImg.size(), resp.taskId(), p.getId());
            return true;
        } catch (Exception e) {
            log.warn("[v166] 自愈补漏出图失败（继续）pipeline={}: {}", p.getId(), e.toString());
            return false;
        }
    }

    private void awaitAssetImagesReady(GenerationPipeline p, LoginUser user, int shotTotal, String uiTaskId) {
        try {
            /* [v165-优化点1] 🔴 顺序修正第一环：先把「本项目已经在跑的资产生图批次」等完。
               用户原话：「导入视频的一键自动匹配资产还是不对，应该是等资产全部生成完成之后再去匹配」。
               为什么原实现必然匹配不到（真实故障链，逐环可复现）：
                 ① 视频拆解 commit 时**已经** schedule 了一轮资产生图（VideoReverseService.commit
                    的 [v162d] 注释：先落资产草稿行 → 再把同一份清单喂给 schedule）；
                 ② 那批图单张 22~58s、并发也要 1~2 分钟，且提交后还有约 30s 提示词富化窗口
                    （AssetGenService ENRICH_WINDOW_MS），期间 nextResumeAt 被有意前移；
                 ③ 而本方法原先**上来就查 autoCandidates** —— 此刻资产行已存在（草稿态、
                    image_url 为空）→ `existing=true` → todo 为空 → 直接 return
                    「候选均已存在，跳过出图」；
                 ④ 紧接着 suggestForShot 打分，而它的取数口径是「仅返回有图资产」→ 全部被过滤
                    → ref_images 一条都写不进去 → 用户看到「匹配跑了，但一张参考图都没有」。
               修正后的顺序：① 等在跑批次到终态 → ② 再取候选（此时行 + 图都齐）→ ③ 补漏出图 → ④ 匹配。
               ⚠️ 候选必须在等待**之后**再取：批次跑完才把 image_url 回写资产行，提前取的快照是过期的。 */
            awaitInFlightAssetBatches(p, uiTaskId);

            /* [v166] 🔴 顺序修正第二环：等完之后**再自愈一遍**「无图资产行」。
               为什么必须在等待之后：等待只保证「已经在跑的批次」跑完；而存在一种情况是
               **压根没有批次**（拆解落行 ↔ 建 props 的时序错位，或那轮 schedule 没建出批次），
               那些空壳资产行等多久都不会有图，且因为 existing 判定不看图，后面必然
               「跳过出图」→ 空壳永远没图、匹配也匹配不到。此处补一轮漏。 */
            if (selfHealMissingAssetBatches(p, user)) {
                /* 真的补了一批 → 必须再等它出完，否则又回到「图没出来就匹配」的老问题 */
                awaitInFlightAssetBatches(p, uiTaskId);
            }

            /* ① 取本集剧本的资产候选，并过滤掉资产库里已经存在的（防重复出图/重复扣费） */
            Dtos.AutoCandidatesResp cand = assetService.autoCandidates(user, p.getProjectId(),
                    "character,location,prop");
            List<Dtos.BatchCandidate> todo = new ArrayList<>();
            if (cand != null && cand.candidates() != null) {
                for (Dtos.CandidateDto c : cand.candidates()) {
                    if (Boolean.TRUE.equals(c.existing())) {
                        continue;   /* 已存在（同项目同 kind 同名）→ 跳过，不重复生成 */
                    }
                    todo.add(new Dtos.BatchCandidate(c.kind(), c.name(), c.desc()));
                }
            }
            if (todo.isEmpty()) {
                log.info("[v164] 资产阶段：候选资产均已存在（且上一轮出图已等完），跳过出图（不扣费）pipeline={}",
                        p.getId());
                return;
            }
            /* ② 提交批次（真出图）。用后台默认图像模型（model 传 null → 走 image 默认） */
            Dtos.BatchGenResp resp = assetService.scheduleBatch(user,
                    new Dtos.BatchGenReq(p.getProjectId(), "character,location,prop", null, todo));
            String assetTaskId = resp.taskId();
            log.info("[v164] 资产阶段已提交出图批次 task={} 候选={} pipeline={}",
                    assetTaskId, todo.size(), p.getId());

            /* ③ 轮询到批次终态。AssetGenService 是「查询侧驱动」的（无后台驻留：
               前端查 /assets/generation-task/{id} 时 tryResume）—— 这里主动调
               tryResume 充当那个触发器，否则没人触发就永远停在 pending。 */
            long deadline = System.currentTimeMillis() + ASSET_WAIT_TIMEOUT_MS;
            int lastDone = -1;
            while (System.currentTimeMillis() < deadline) {
                if (!awaitResume(p)) {
                    /* 用户暂停/取消：立刻退出等待（图片批次继续在后台跑完，不浪费已花的钱） */
                    log.info("[v164] 资产阶段等待被暂停/取消打断 pipeline={}", p.getId());
                    return;
                }
                com.yingju.entity.AssetGenerationTask t = assetTaskMapper.selectById(assetTaskId);
                if (t == null) {
                    return;
                }
                String st = nz(t.getStatus());
                int done = t.getDone() == null ? 0 : t.getDone();
                if (done != lastDone) {
                    lastDone = done;
                    /* 进度回写流水线阶段，让任务卡上的「N/M」跟着涨（用户要看得到在跑） */
                    pipelineMapper.update(null, new LambdaUpdateWrapper<GenerationPipeline>()
                            .set(GenerationPipeline::getStageTotal, shotTotal)
                            .set(GenerationPipeline::getUpdatedAt, new Date())
                            .eq(GenerationPipeline::getId, p.getId()));
                }
                if ("done".equals(st) || "failed".equals(st)) {
                    log.info("[v164] 资产阶段出图结束 task={} status={} done={}/{} pipeline={}",
                            assetTaskId, st, done, t.getTotal(), p.getId());
                    return;
                }
                /* 关键：主动触发一轮续跑（等价于前端轮询 generation-task/{id} 的效果） */
                assetGenService.tryResume(assetTaskId);
                Thread.sleep(ASSET_WAIT_POLL_MS);
            }
            log.warn("[v164] 资产阶段等待出图超时（{}ms），继续后续阶段 pipeline={} task={}",
                    ASSET_WAIT_TIMEOUT_MS, p.getId(), assetTaskId);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();   /* 恢复中断标记，让外层感知 */
        } catch (Exception e) {
            /* 资产出图失败不阻断提示词/视频阶段 —— 与「单分镜失败继续」同一口径 */
            log.warn("[v164] 资产阶段出图失败（继续后续阶段）pipeline={}: {}", p.getId(), e.toString());
        }
    }

    /**
     * 阶段 3+4+5：逐分镜「自动匹配资产 → 提示词提取 → 提交视频」。
     *
     * <p>把三件事放在同一个 per-shot 循环里，是因为它们**天然按分镜推进**：
     * 每个分镜选完资产、提完提示词就能立刻提交视频，不用等所有分镜都提完提示词
     * （那样用户要多等十几分钟才看到第一条视频在跑）。同时这样「暂停粒度」也是单个分镜。
     *
     * <p>顺序强约束：
     * <ul>
     *   <li>资产必须在提示词提取**之前**——提示词模板的【主体与参考定义】要引用参考图
     *       （{@code @ImageN}）与已关联资产；</li>
     *   <li>提示词必须在镜头生成**之后**（上一阶段保证），否则 v146 的镜头数校验会把
     *       提取结果整个回退成服务端模板，等于白提；</li>
     *   <li>视频必须在提示词之后——提交视频时用 {@code prompt_video} 作为主体提示词。</li>
     * </ul>
     */
    private boolean runPerShotTail(GenerationPipeline p, LoginUser user, Map<String, Object> payload) {
        List<String> shotIds = Mappers.parseStringArray(p.getShotIds());
        if (shotIds.isEmpty()) {
            advance(p, STAGE_DONE, 0, 0, "全部完成", "done", null);
            return true;
        }
        /* [V11] 按终点阶段决定本段要跑哪几件事，并且只登记真的要跑的任务 ——
           若用户只要资产，就不该在任务中心出现「一键·视频生成」把用户搞糊涂。
           ⚠️ 用下标比较而不是逐值判断：lastStage=compose（第 6 阶段）时，
           提示词与视频都必须跑，否则成片会拼出一堆没提示词/没视频的段。 */
        int lastIdx = STAGE_ORDER.indexOf(normalizeLastStage(p.getLastStage()));
        /* [V12-问题1] 起点门禁：本段三件事也要按 startStage 判断是否该跑 ——
           只靠 run() 把初始 stage 设成起点是**不够**的：一旦 stage 被推到 asset，
           这里就会从 3a 一路跑到 3c 并登记提示词/视频任务。用户说「我已经生成好分镜和
           分镜镜头了，想从自动匹配资产开始」时若选了 video 起点，结果仍然会重跑提示词
           （白扣一次 LLM）。所以这里逐项与起点比较。
           ⚠️ 起点晚于本项时**完全不进入该 if 分支**（不只是跳过登记任务），
           否则 "先算再丢" 会白跑 LLM/白扣积分。 */
        String startStage = normalizeStartStage(p.getStartStage());
        int startIdx = STAGE_ORDER.indexOf(startStage);
        boolean doAsset = startIdx <= STAGE_ORDER.indexOf(STAGE_ASSET);          /* 资产是提示词的输入 */
        boolean doPrompt = startIdx <= STAGE_ORDER.indexOf(STAGE_PROMPT) && lastIdx >= STAGE_ORDER.indexOf(STAGE_PROMPT);
        boolean doVideo = startIdx <= STAGE_ORDER.indexOf(STAGE_VIDEO) && lastIdx >= STAGE_ORDER.indexOf(STAGE_VIDEO);
        /* 起点晚于 video（理论上只在 compose 起点出现）时本段无事可做 → 直接收尾 */
        if (!doAsset && !doPrompt && !doVideo) {
            if (!stillOwnedByRunner(p.getId())) {
                return false;
            }
            advance(p, STAGE_DONE, 0, 0, "全部完成", "done", null);
            return true;
        }

        List<String> videoShotIds = new ArrayList<>(Mappers.parseStringArray(p.getVideoShotIds()));
        int done = p.getStageDone() == null ? 0 : p.getStageDone();
        String assetTaskId = doAsset ? registerTask(p, user, "一键·自动匹配资产", shotIds.size()) : null;
        String promptTaskId = doPrompt ? registerTask(p, user, "一键·提示词提取", shotIds.size()) : null;
        String videoTaskId = doVideo ? registerTask(p, user, "一键·视频生成", shotIds.size()) : null;
        if (done > 0) {
            if (assetTaskId != null) patchTask(assetTaskId, "running", "匹配资产中", done, shotIds.size(), null);
            if (promptTaskId != null) patchTask(promptTaskId, "running", "提示词提取中", done, shotIds.size(), null);
            if (videoTaskId != null) patchTask(videoTaskId, "running", "视频生成中", done, shotIds.size(), null);
        }

        /* [v165-优化点1] 🔴 进逐分镜循环**之前**先把资产图等出来（只做一次；出图是项目级批次，
           与「第几个分镜」无关）。用户原话：「导入视频的一键自动匹配资产还是不对，
           应该是等资产全部生成完成之后再去匹配」。
           放在循环外的另一个收益：等图期间一行分镜都没改，任务卡进度
           「等待资产出图 2/5 → 匹配资产到分镜中」的因果顺序与真实执行顺序完全一致。 */
        if (doAsset) {
            awaitAssetImagesReady(p, user, shotIds.size(), assetTaskId);
        }

        for (int i = done; i < shotIds.size(); i++) {
            if (!awaitResume(p)) {
                return false;
            }
            String shotId = shotIds.get(i);
            p = pipelineMapper.selectById(p.getId());
            if (p == null) {
                return false;
            }

            /* --- 3a. 自动匹配资产（后端按 @引用/文本命中/类型权重打分，并落资产引用关系） --- */
            /* [v159] 资产子任务的进度必须在这里推进 —— 否则「一键·自动匹配资产」会一直停在
               「准备中 0/N」（用户反馈：所有阶段都跑完了，它还显示进行中）。
               本方法末尾的收尾分支负责把它补成 done，两处缺一不可。 */
            if (doAsset) {
                patchTask(assetTaskId, "running", "匹配资产中", i + 1, shotIds.size(), null);
            }
            try {
                /* [v164-P0] 🔴 顺序修正：必须**先让资产真的出图**，再谈「匹配到分镜」。
                   原先这里只有 suggestForShot（= 给分镜推荐候选，不出图），于是：
                     · 项目里一个带图资产都没有 → 候选为空 → 什么都不写；
                     · 用户选的「自动匹配资产」29ms 就 done，分镜无参考图、任务卡一闪而过
                       （用户反馈「没有生成分镜」「任务看不出来」）。
                   现在的口径（与用户「导入视频默认生成资产」一致）：
                     ① 先把「本集剧本里出现的人物/场地/道具」提交成一轮资产生成批次（真出图）；
                     ② 轮询到该批次终态，等图片落到资产库；
                     ③ 再跑原来那套 suggestForShot 打分 + 写 ref_images
                        —— 此时候选非空，分镜一定能拿到参考图。
                   ⚠️ 出图等待已提前到循环外（见 runPerShotTail 开头的 [v165-优化点1]），
                   这里只管「打分 + 把命中的图写进分镜」，不再重复等待。 */
                /* [V12-问题1] doAsset=false（起点晚于资产）时直接把 sug 置空 → 整段写入逻辑天然短路，
                   既不查 DB 也不覆盖用户已维护的 ref_images。 */
                Dtos.SuggestAssetsResp sug = doAsset ? assetService.suggestForShot(user, shotId, 6) : null;
                /* 把命中的资产图写入 shots.ref_images，用户打开分镜就能看到参考图已就绪。
                   ⚠️ 只补不覆盖：用户手工调过参考图时不破坏（仅在为空时填入）。
                   取值的 imageUrl 与前端 handleAutoMatchAssets 同源（suggest 返回的 imageUrl），
                   保证「一键跑出来的结果」和「用户手点自动匹配」完全一致。

                   [V12-问题2] 两处修正（用户反馈）：
                   ① **不再写 first_frame_url**。原先这里 `.set(firstFrameUrl, urls.get(0))` 会把
                      评分最高的那张资产图无条件塞进首帧槽位 → 用户看到「每个分镜莫名其妙多了
                      一张首帧图」。首帧属于生成模式语义（参考生模式根本不需要），不该由资产阶段
                      擅自决定；用户要首帧会在工作台显式指定。ShotGenService 提交视频时已改为
                      「首帧槽位只接受显式指定的首帧」，这里是同类 bug 的漏网点。
                   ② **按「场地→人物→道具」排序后再落库**。suggestForShot 返回的是**评分降序**
                      （已@引用 1000 > 本镜命中 300+ > 同幕 150+ > 类型权重），与前端
                      ShotMakePanel 的 sortedRefImageUrls（场地→人物→道具）口径不一致 →
                      后端 templatedCore 按 DB 数组顺序编号 @ImageN，与前端面板显示的编号对不上，
                      表现为「主体与参考定义顺序完全是乱的，没按引用参考图序号来」。
                      这里改成与前端同口径排序，DB 顺序 = 前端编号 = 下发上游 images[] 下标，
                      三方对齐后 @ImageN 才真正稳定。 */
                if (sug != null && sug.assets() != null && !sug.assets().isEmpty()) {
                    /* 保序去重（同图只留第一次出现），同时记住 kind 供分组排序 */
                    List<String> urls = new ArrayList<>();
                    Map<String, String> kindOf = new HashMap<>();
                    for (Dtos.SuggestedAssetDto a : sug.assets()) {
                        String u = a.imageUrl();
                        if (u == null || u.isBlank() || urls.contains(u)) {
                            continue;
                        }
                        urls.add(u);
                        kindOf.put(u, nz(a.kind()));
                    }
                    /* 分组排序：场地(0) → 人物(1) → 道具(2) → 其它(3)；同组内保持评分原序（稳定排序） */
                    urls.sort(java.util.Comparator.comparingInt(u -> refKindRank(kindOf.get(u))));
                    Shot cur = shotMapper.selectById(shotId);
                    List<String> exist = cur == null ? List.of() : Mappers.parseStringArray(cur.getRefImages());
                    if (!urls.isEmpty() && exist.isEmpty()) {
                        shotMapper.update(null, new LambdaUpdateWrapper<Shot>()
                                .set(Shot::getRefImages, Mappers.jsonOf(urls))
                                .set(Shot::getUpdatedAt, new Date())
                                .eq(Shot::getId, shotId));
                    }
                }
            } catch (Exception e) {
                log.warn("[V10] 分镜 {} 自动匹配资产失败（继续）: {}", shotId, e.getMessage());
            }
            /* [V11] 终点是 asset 时停在 asset 阶段（不推进 stage），finish() 会统一收尾。
               [V12-问题1] ⚠️ 这里必须用 doPrompt 判断，**不能**用 doVideo ——
               原来写的是 `if (!doPrompt) continue;` 是对的，但紧随其后还有一段 `if (!doVideo) continue;`，
               当 doPrompt=false（起点=video）时前者会先把本分镜整个跳过，导致视频压根没提交
               （用户选了「从视频生成开始」，结果一个视频都没跑）。现改为：
                 · 起点晚于提示词 且 需要跑视频 → 跳过提示词、直接进视频提交（fallthrough）；
                 · 需要跑提示词 → 正常跑。 */
            boolean skipPrompt = !doPrompt;
            if (!doVideo && skipPrompt) {
                /* 提示词与视频都不跑（终点=asset 或起点晚于提示词但终点也够不着）→ 本分镜就到此为止 */
                continue;
            }            if (!skipPrompt) {
                pipelineMapper.update(null, new LambdaUpdateWrapper<GenerationPipeline>()
                        .set(GenerationPipeline::getStage, STAGE_PROMPT)
                        .set(GenerationPipeline::getStageDone, i + 1)
                        .set(GenerationPipeline::getUpdatedAt, new Date())
                        .eq(GenerationPipeline::getId, p.getId()));

                /* --- 3b. 提示词提取（结果由后端写回 shots.prompt_video；失败则沿用原提示词） --- */
                try {
                    /* [v156] 透传用户在弹窗里确认的 LLM 模型，与分镜/镜头阶段保持同一模型，
                       避免「分镜用 A 模型、提示词偷偷用默认 B 模型」的口径不一致。
                       传 null 时 expandPrompt 内部按默认 chat 模型兜底。 */
                    String promptModel = str(payload, "model");
                    shotGenService.expandPrompt(user, shotId,
                            promptModel.isBlank() ? null : new Dtos.PromptExpandReq(promptModel));
                } catch (Exception e) {
                    log.warn("[V10] 分镜 {} 提示词提取失败（继续，沿用原提示词）: {}", shotId, e.getMessage());
                }
                patchTask(promptTaskId, i + 1 >= shotIds.size() ? "done" : "running",
                        i + 1 >= shotIds.size() ? "完成" : "提示词提取中", i + 1, shotIds.size(), null);
            }
            /* [V11] 终点是 prompt 时停在 prompt 阶段（不推进 stage），finish() 会统一收尾 */
            if (!doVideo) {
                continue;
            }
            pipelineMapper.update(null, new LambdaUpdateWrapper<GenerationPipeline>()
                    .set(GenerationPipeline::getStage, STAGE_VIDEO)
                    .set(GenerationPipeline::getUpdatedAt, new Date())
                    .eq(GenerationPipeline::getId, p.getId()));

            /* --- 3c. 提交视频生成（幂等：已提交过的分镜不重复提交，避免重复扣费） --- */
            if (!videoShotIds.contains(shotId)) {
                try {
                    Shot cur = shotMapper.selectById(shotId);
                    String promptVideo = cur == null ? "" : nz(cur.getPromptVideo());
                    List<String> refImages = cur == null ? List.of() : Mappers.parseStringArray(cur.getRefImages());
                    shotGenService.generateVideo(user, shotId, new Dtos.ShotVideoGenReq(
                            null,                 /* aspectRatio 走项目默认 */
                            p.getResolution(),    /* 一键默认 480P */
                            p.getVideoModel(),    /* 一键默认 seedance2.0-mini */
                            null,                 /* parameters：时长由后端按分镜取默认 */
                            null, refImages.isEmpty() ? null : refImages,
                            promptVideo.isBlank() ? null : promptVideo,
                            null, null, null));
                    videoShotIds.add(shotId);
                    pipelineMapper.update(null, new LambdaUpdateWrapper<GenerationPipeline>()
                            .set(GenerationPipeline::getVideoShotIds, Mappers.jsonOf(videoShotIds))
                            .set(GenerationPipeline::getUpdatedAt, new Date())
                            .eq(GenerationPipeline::getId, p.getId()));
                } catch (Exception e) {
                    /* 单个视频提交失败不阻断其他分镜（失败分镜的视频可由用户在工作台重试） */
                    log.warn("[V10] 分镜 {} 视频提交失败（继续）: {}", shotId, e.getMessage());
                }
            }
            patchTask(videoTaskId, i + 1 >= shotIds.size() ? "running" : "running",
                    i + 1 >= shotIds.size() ? "等待视频出片" : "视频生成中", i + 1, shotIds.size(), null);
            pipelineMapper.update(null, new LambdaUpdateWrapper<GenerationPipeline>()
                    .set(GenerationPipeline::getStageDone, i + 1)
                    .set(GenerationPipeline::getUpdatedAt, new Date())
                    .eq(GenerationPipeline::getId, p.getId()));
        }

        /* --- 收尾 ---
           [V11] 终点阶段分支：
             · lastStage=video  → 把所有已提交的视频轮询到终态（关页面也继续）；
             · lastStage=asset/prompt（doVideo=false）→ 视频压根没提交，不能去轮询，
               直接把流程收正为 done（各子任务已在循环内置 done）。 */
        if (!doVideo) {
            /* [V12] 收尾前门禁：取消发生在尾段处理中时，不能把 cancelled 覆盖成 done */
            if (!stillOwnedByRunner(p.getId())) {
                log.info("[V12] 流程已易主（取消/暂停），跳过收尾 pipeline={}", p.getId());
                return false;
            }
            /* [v159] 资产子任务收尾：循环里只把它推到「匹配资产中 N/N」，
               这里必须补最后一步写成 done —— 否则「一键·自动匹配资产」会永远停在
               「进行中 · 准备中 0/N」（用户反馈：「所有任务已经完成之后，自动匹配资产还在进行中」）。
               ⚠️ 放在 doVideo 分支之外，是为了同时覆盖三种收尾路径：
                 ① 终点=asset（doPrompt/doVideo 均为 false）
                 ② 终点=prompt 且起点=video（doPrompt=false，资产跑了但没跑提示词）
                 ③ 终点=prompt（doPrompt=true，上方第 3a 段已在每轮推进，这里补齐收口）
               用 doneTask(..., shotIds.size()) 而非手动拼参数，与本轮实际处理的分镜数一致。 */
            if (doAsset) {
                doneTask(assetTaskId, shotIds.size());
            }
            advance(p, STAGE_DONE, 0, 0, "全部完成", "done", null);
            log.info("[V11] 一键流程在「{}」阶段收尾（按用户选择的终点）pipeline={}",
                    p.getLastStage(), p.getId());
            return true;
        }
        /* [V12] 进轮询前先确认流程还归本线程 —— 取消可能发生在最后一个分镜的视频提交之后、
           轮询开始之前，此时不能再改流程状态（否则会把 cancelled 拉回 running/done）。 */
        if (!stillOwnedByRunner(p.getId())) {
            log.info("[V12] 流程已易主（取消/暂停），跳过视频轮询 pipeline={}", p.getId());
            return false;
        }
        /* [v159] 资产子任务收尾（与上方 !doVideo 分支同理）：
           终点=视频时走的是这条路，而 pollVideoToEnd 只管视频任务、不会碰资产任务，
           所以这里必须补一次 doneTask —— 否则用户选「全流程」跑完后，
           「一键·自动匹配资产」永远停在「进行中 · 准备中 0/N」。
           位置放在 stillOwnedByRunner 门禁之后：取消/暂停时不会把子任务改回「完成」。 */
        if (doAsset) {
            doneTask(assetTaskId, shotIds.size());
        }
        pollVideoToEnd(p, user, videoTaskId, videoShotIds);
        return true;
    }

    /**
     * 后端自查视频终态：逐个分镜调 {@code videoTask} 直到 done/failed。
     * <p>这一步是「关掉浏览器也继续跑完」的关键——原链路靠前端 5s 轮询，
     * 页面一关就没人推进，视频状态会永远停在 generating。
     */
    private boolean pollVideoToEnd(GenerationPipeline p, LoginUser user, String taskId, List<String> shotIds) {
        if (shotIds.isEmpty()) {
            /* [V12] 门禁 + 短路：流程已易主时绝不能写 done / 把子任务改回「完成」 */
            if (!stillOwnedByRunner(p.getId())) {
                return false;
            }
            advance(p, STAGE_DONE, 0, 0, "全部完成", "done", null);
            doneTask(taskId, 0);
            return true;
        }
        /* 轮询前先查暂停：暂停中就不要去轮询上游（省请求，也让「已暂停」真的静止） */
        if (!awaitResume(p)) {
            return false;
        }
        int finished = 0;
        for (String shotId : shotIds) {
            Shot s = shotMapper.selectById(shotId);
            if (s == null || (!"generating".equals(s.getVideoStatus()))) {
                finished++;
                continue;
            }
            boolean ok = false;
            for (int i = 0; i < VIDEO_POLL_MAX; i++) {
                try {
                    Thread.sleep(VIDEO_POLL_INTERVAL_MS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
                if (!awaitResume(p)) {
                    return false;   /* 暂停/取消：视频仍在上游跑，恢复后本方法会重新接管轮询 */
                }
                Dtos.ShotVideoPollResp r;
                try {
                    r = shotGenService.videoTask(user, shotId);
                } catch (Exception e) {
                    log.warn("[V10] 视频轮询异常 shot={}: {}", shotId, e.getMessage());
                    continue;
                }
                if (r != null && ("completed".equals(r.status()) || "failed".equals(r.status()))) {
                    ok = true;
                    break;
                }
            }
            finished++;
            patchTask(taskId, finished >= shotIds.size() ? "done" : "running",
                    finished >= shotIds.size() ? "完成" : "视频生成中", finished, shotIds.size(), null);
            if (!ok) {
                log.warn("[V10] 视频轮询超时未出终态 shot={}（仍在上游队列）", shotId);
            }
        }
        /* 收尾同样先查暂停/取消，避免「已暂停/已取消」却显示成「全部完成」 */
        if (!awaitResume(p)) {
            return false;
        }
        /* [V12] 收尾门禁：轮询期间用户可能点了取消 → 不能再把流程改成 compose/done，
           也不能把子任务（已被 cancel() 标成「已取消」）改回「完成」。 */
        if (!stillOwnedByRunner(p.getId())) {
            log.info("[V12] 流程已易主（取消/暂停），跳过轮询收尾 pipeline={}", p.getId());
            return false;
        }
        /* [V11-②] 需要组装成片时，视频轮询完还不能收尾为 done —— 要停在 compose 阶段继续跑，
           否则流程会先变 done、再被 runCompose 拉回，前端进度条会闪一下「全部完成」。 */
        if (isComposeWanted(p)) {
            advance(p, STAGE_COMPOSE, shotIds.size(), shotIds.size(), "组装成片中", "running", null);
            doneTask(taskId, shotIds.size());
            return true;
        }
        advance(p, STAGE_DONE, shotIds.size(), shotIds.size(), "全部完成", "done", null);
        doneTask(taskId, shotIds.size());
        return true;
    }

    /** [V11-②] 本流程是否需要在视频都出片后自动组装成片 */
    private static boolean isComposeWanted(GenerationPipeline p) {
        return p != null && STAGE_COMPOSE.equals(normalizeLastStage(p.getLastStage()));
    }

    /**
     * [V12] 收尾竞态门禁：<b>只有「流程仍归本线程推进」时才允许写终结状态</b>。
     *
     * <p><b>为什么必须有</b>（实测到的真实竞态，不是理论风险）：
     * 取消走的是<b>边界检查</b>语义（见 {@link #cancel} 注释）——用户在「分镜生成」这一
     * 唯一没有边界检查的漫长阶段里点取消时，{@code cancel()} 已经把 DB 置为 {@code cancelled}，
     * 但正在跑的 HTTP 请求无法被掐断，它会照常返回。此时线程继续往下走：
     * <ul>
     *   <li>{@code runStoryboard} 里 {@code doneTask(分镜生成)} → 把子任务从「已取消」改回「完成」；</li>
     *   <li>{@code finish()} / {@code pollVideoToEnd()} 的 {@code advance(..., "done", ...)}
     *       → 把流程从「已取消」改回「已完成」。</li>
     * </ul>
     * 结果用户看到「我明明取消了，它却显示已完成」——这比慢更不可接受。
     *
     * <p>判定口径：重新读一次 DB，只有 {@code status == "running"}（流程确实还在本线程手上）
     * 才返回 true。{@code cancelled}/{@code paused}/{@code done}/{@code failed} 一律 false。
     * 与 {@link #awaitResume} 的区别：awaitResume 用于「阶段/分镜边界」的<b>停</b>判断，
     * 本方法用于「终结写入前」的<b>防覆盖</b>判断，两者都读 DB、不缓存线程内变量。
     */
    private boolean stillOwnedByRunner(String pipelineId) {
        if (pipelineId == null) {
            return false;
        }
        try {
            GenerationPipeline cur = pipelineMapper.selectById(pipelineId);
            return cur != null && "running".equals(cur.getStatus());
        } catch (Exception e) {
            return false;   /* 读不出来就当已易主，宁可不写终结态也不覆盖用户的取消 */
        }
    }

    /**
     * [V11-②] 阶段 6：组装成片。
     *
     * <p>复用成片剪辑工作台的 {@link RenderService#render} —— 与用户在成片工作台点
     * 「组装成片」走完全同一条链路（同样的时间线解析 / ffmpeg 拼接 / 落 render_outputs），
     * 避免出现「一键跑出来的成片」和「手动组装出来的成片」规格不一致。
     *
     * <p>混音开关取 {@code render_with_voice}（一键流程默认 false=不混入配音）。用户明确要求
     * 默认不勾选：配音链路未就绪时默认开会让成片合成变慢甚至失败。
     */
    private void runCompose(GenerationPipeline p, LoginUser user) {
        boolean withVoice = p.getRenderWithVoice() != null && p.getRenderWithVoice() == 1;
        advance(p, STAGE_COMPOSE, 0, 1, "组装成片中", "running", null);
        String taskId = registerTask(p, user, "一键·组装成片", 1);
        Integer epNo = null;
        Episode ep = episodeMapper.selectById(p.getEpisodeId());
        if (ep != null) {
            epNo = ep.getEpisodeNo();
        }
        String outputId = null;
        try {
            Dtos.RenderSubmitResp resp = renderService.render(user, p.getProjectId(), epNo, withVoice, null);
            outputId = resp.outputId();
            if (outputId == null || outputId.isBlank()) {
                throw new IllegalStateException(resp.message() == null ? "合成任务未启动" : resp.message());
            }
        } catch (Exception e) {
            log.warn("[V11] 组装成片提交失败 pipeline={}: {}", p.getId(), e.getMessage());
            patchTask(taskId, "failed", "组装失败", 0, 1, cut(e.getMessage(), 200));
            advance(p, STAGE_DONE, 1, 1, "视频完成（成片合成失败）", "done", null);
            return;
        }
        /* 轮询成片记录到终态（rendering → done/failed），关页面也继续 */
        for (int i = 0; i < RENDER_POLL_MAX; i++) {
            if (!awaitResume(p)) {
                return;   /* 暂停：成片仍在上游跑，恢复后本方法会重新接管轮询 */
            }
            try {
                Thread.sleep(RENDER_POLL_INTERVAL_MS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            }
            RenderOutput o = renderOutputMapper.selectById(outputId);
            if (o == null) {
                continue;
            }
            if ("done".equals(o.getStatus())) {
                advance(p, STAGE_DONE, 1, 1, "全部完成", "done", null);
                doneTask(taskId, 1);
                log.info("[V11] 一键流程含成片全部完成 pipeline={} output={} withVoice={}",
                        p.getId(), outputId, withVoice);
                return;
            }
            if ("failed".equals(o.getStatus())) {
                patchTask(taskId, "failed", "组装失败", 0, 1, cut(o.getError(), 200));
                advance(p, STAGE_DONE, 1, 1, "视频完成（成片合成失败）", "done", null);
                log.warn("[V11] 成片合成失败 pipeline={} output={} err={}", p.getId(), outputId, o.getError());
                return;
            }
        }
        /* 轮询超时：不阻塞流程收尾（成片大概率仍在上游合成，用户可在成片工作台看） */
        log.warn("[V11] 成片轮询超时未出终态 pipeline={} output={}", p.getId(), outputId);
        advance(p, STAGE_DONE, 1, 1, "全部完成", "done", null);
        doneTask(taskId, 1);
    }

    /* ===================== 暂停检查 / 阶段推进 ===================== */

    /**
     * 暂停边界检查。返回 true = 可继续，false = 已请求暂停（本方法负责把流程置为 paused 并返回）。
     * <p>每次调用都重新读 DB（而不是靠线程内变量），这样前端一点暂停立即生效，
     * 不需要任何跨线程通信。
     */
    private boolean awaitResume(GenerationPipeline p) {
        GenerationPipeline cur = pipelineMapper.selectById(p.getId());
        if (cur == null) {
            return false;
        }
        /* [V12] 已取消 = 终止态：与 paused 一样返回 false 让线程退出，但不写日志为「暂停」，
           且后续 resume() 会拒绝重启（cancelled 不可恢复）。 */
        if ("cancelled".equals(cur.getStatus())) {
            log.info("[V12] 流程已在边界取消，线程退出 pipeline={} stage={} stageDone={}",
                    cur.getId(), cur.getStage(), cur.getStageDone());
            return false;
        }
        if ("paused".equals(cur.getStatus())) {
            log.info("[V10] 流程已在边界暂停 pipeline={} stage={} stageDone={}",
                    cur.getId(), cur.getStage(), cur.getStageDone());
            return false;
        }
        return true;
    }

    /** 推进阶段（同时刷新 stage / 进度 / 步骤文案 / 可选状态） */
    private void advance(GenerationPipeline p, String stage, int done, int total,
                         String step, String status, String error) {
        LambdaUpdateWrapper<GenerationPipeline> w = new LambdaUpdateWrapper<GenerationPipeline>()
                .set(GenerationPipeline::getStage, stage)
                .set(GenerationPipeline::getStageDone, done)
                .set(GenerationPipeline::getStageTotal, total)
                .set(GenerationPipeline::getUpdatedAt, new Date())
                .eq(GenerationPipeline::getId, p.getId());
        if (status != null) {
            w.set(GenerationPipeline::getStatus, status);
        }
        if (error != null) {
            w.set(GenerationPipeline::getError, error);
        }
        pipelineMapper.update(null, w);
    }

    private void fail(GenerationPipeline p, String msg) {
        advance(p, p.getStage(), p.getStageDone() == null ? 0 : p.getStageDone(),
                p.getStageTotal() == null ? 0 : p.getStageTotal(), null, "failed", cut(msg, 300));
    }

    /* ===================== 子任务（任务中心可见） ===================== */

    /** 登记一条带 pipelineId 的阶段任务，任务中心按流程折叠展示 */
    private String registerTask(GenerationPipeline p, LoginUser user, String label, int total) {
        try {
            ScriptTask t = new ScriptTask();
            t.setId(Secure.uuid());
            t.setUserId(user.id());
            t.setProjectId(p.getProjectId());
            t.setPipelineId(p.getId());
            t.setModelName("");
            t.setTaskLabel(label);
            t.setTotal(Math.max(1, total));
            t.setDone(0);
            t.setCurrentStep("准备中");
            t.setStatus("running");
            Date now = new Date();
            t.setCreatedAt(now);
            t.setUpdatedAt(now);
            scriptTaskMapper.insert(t);
            return t.getId();
        } catch (Exception e) {
            log.warn("[V10] 登记阶段任务失败（不阻断流程）: {}", e.getMessage());
            return "";
        }
    }

    private void patchTask(String taskId, String status, String step, Integer done, Integer total, String error) {
        if (taskId == null || taskId.isBlank()) {
            return;
        }
        try {
            ScriptTask t = scriptTaskMapper.selectById(taskId);
            if (t == null) {
                return;
            }
            LambdaUpdateWrapper<ScriptTask> w = new LambdaUpdateWrapper<ScriptTask>()
                    .set(ScriptTask::getUpdatedAt, new Date())
                    .eq(ScriptTask::getId, taskId);
            if (status != null) {
                w.set(ScriptTask::getStatus, status);
            }
            if (step != null) {
                w.set(ScriptTask::getCurrentStep, step);
            }
            if (done != null) {
                w.set(ScriptTask::getDone, done);
            }
            if (total != null && total > 0) {
                w.set(ScriptTask::getTotal, total);
            }
            if (error != null) {
                w.set(ScriptTask::getError, cut(error, 200));
            }
            scriptTaskMapper.update(null, w);
        } catch (Exception e) {
            // 状态回写失败不阻断主流程
        }
    }

    private void doneTask(String taskId, int total) {
        patchTask(taskId, "done", "完成", total, total, null);
    }

    private void failTask(String taskId, String msg) {
        if (taskId == null || taskId.isBlank()) {
            return;
        }
        try {
            ScriptTask t = scriptTaskMapper.selectById(taskId);
            patchTask(taskId, "failed", "失败", t == null ? 0 : t.getDone(),
                    t == null ? 0 : t.getTotal(), msg);
        } catch (Exception ignored) {
            // ignore
        }
    }

    /* ===================== 工具 ===================== */

    private GenerationPipeline requireOwned(LoginUser user, String pipelineId) {
        GenerationPipeline p = pipelineMapper.selectById(pipelineId);
        if (p == null) {
            throw ApiException.notFound("流程不存在");
        }
        if (!p.getUserId().equals(user.id()) && !user.isAdmin()) {
            throw new ApiException(403, "无权访问该流程");
        }
        return p;
    }

    /** 后台线程没有 UserContext，用 userId 重建 LoginUser（与 AuthInterceptor 填充的字段口径一致） */
    private LoginUser asUser(String userId) {
        User u = userMapper.selectById(userId);
        if (u == null) {
            return null;
        }
        return new LoginUser(u.getId(), u.getUsername(), u.getNickname(), u.getTenantId(),
                u.getRole(), u.getCredits(), u.getMemberLevel(), u.getStatus());
    }

    private Dtos.PipelineDto toDto(GenerationPipeline p) {
        List<String> shotIds = Mappers.parseStringArray(p.getShotIds());
        return new Dtos.PipelineDto(p.getId(), p.getProjectId(), p.getEpisodeId(), p.getStatus(), p.getStage(),
                p.getStartStage() == null ? STAGE_STORYBOARD : p.getStartStage(),
                p.getLastStage() == null ? STAGE_VIDEO : p.getLastStage(),
                p.getRenderCompose() != null && p.getRenderCompose() == 1,
                p.getRenderWithVoice() != null && p.getRenderWithVoice() == 1,
                p.getStageDone() == null ? 0 : p.getStageDone(),
                p.getStageTotal() == null ? 0 : p.getStageTotal(),
                p.getVideoModel(), p.getResolution(), shotIds.size(),
                p.getError() == null ? "" : p.getError(),
                Secure.fmtCn(p.getCreatedAt()), Secure.fmtCn(p.getUpdatedAt()));
    }

    /** 把创建请求转成 Map 存进 payload（恢复时原样复用，保证前后参数一致） */
    private Map<String, Object> payloadOf(Dtos.PipelineCreateReq req) {
        Map<String, Object> m = new java.util.LinkedHashMap<>();
        m.put("model", req.model());
        m.put("targetDuration", req.targetDuration());
        m.put("dialogueSpeed", req.dialogueSpeed());
        m.put("shotAvgDuration", req.shotAvgDuration());
        m.put("shotMaxDuration", req.shotMaxDuration());
        m.put("lensAvgDuration", req.lensAvgDuration());
        m.put("lensMaxDuration", req.lensMaxDuration());
        m.put("shotCountLimit", req.shotCountLimit());
        m.put("customShotCount", req.customShotCount());
        m.put("prompt", req.prompt());
        m.put("videoModel", req.videoModel());
        m.put("resolution", req.resolution());
        m.put("lastStage", req.lastStage());   /* [V11] 终点阶段（恢复时同样复用） */
        m.put("renderCompose", req.renderCompose());       /* [V11-②] 组装成片开关 */
        m.put("renderWithVoice", req.renderWithVoice());   /* [V11-②] 是否混入配音（默认 false） */
        return m;
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    /** [v166] 按字符截断（自愈补漏出图时给 desc 收口，避免超长提示词）。 */
    private static String slice(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max);
    }

    /**
     * [V12-问题2] 参考图分组序号：把自动匹配到的资产图按「场地→人物→道具→其它」重排。
     *
     * <p>为什么必须排：{@code AssetService.suggestForShot} 返回的是**评分降序**（已@引用 1000、
     * 本镜命中 300+、同幕 150+、再按 人物30/场地20/道具10 加权），而前端 {@code ShotMakePanel}
     * 的 {@code sortedRefImageUrls} 是按「场地→人物→道具」分组排的。两套口径不一致时，
     * 后端 {@code templatedCore} 按 DB 数组顺序编 {@code @Image1..N}，与前端面板显示的序号对不上，
     * 用户看到的就是「主体与参考定义顺序完全是乱的」。
     *
     * <p>本方法只决定**落库顺序**（= 前端编号 = 下发上游 images[] 下标），不改匹配结果本身。
     */
    private static int refKindRank(String kind) {
        String k = nz(kind);
        if ("场地".equals(k) || "location".equalsIgnoreCase(k)) {
            return 0;
        }
        if ("人物".equals(k) || "character".equalsIgnoreCase(k)) {
            return 1;
        }
        if ("道具".equals(k) || "prop".equalsIgnoreCase(k)) {
            return 2;
        }
        return 3;
    }

    private static String blankTo(String s, String def) {
        return s == null || s.isBlank() ? def : s.trim();
    }

    private static String cut(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max);
    }

    /**
     * 取 payload 里的字符串参数。
     *
     * <p>🔴 [v164-P0] <b>必须返回 "" 而不是 null</b>。
     * <p>背景：视频拆解「一键生成」起的流程 payload 里 model/prompt 全是 null
     * （拆解不需要这些参数，前端就没传），而 Mappers.parseMap 会把 JSON 的 null
     * 原样放进 Map → {@code str(payload,"model")} 拿到 null。
     * <p>调用点 {@code 1083: String promptModel = str(payload, "model");} 紧接着写
     * {@code promptModel.isBlank()} → <b>NPE</b> → 被 catch 成
     * 「提示词提取失败（继续，沿用原提示词）」→ 用户选了「加到提示词提取」却<b>一张都没提</b>，
     * 且流程 29ms 就收尾成 done（任务卡一闪而过，看似什么都没发生）。
     * <p>下游 {@code ShotGenService.expandPrompt} 与 {@code generate} 都是先判
     * {@code req.model()==null ? "" : ...}，所以返回空串与传 null 语义完全一致 ——
     * 统一收敛成空串最省事，也让所有 {@code str(...).isBlank()} 的调用点天然安全。
     */
    private static String str(Map<String, Object> m, String k) {
        Object v = m.get(k);
        return v == null ? "" : String.valueOf(v);
    }

    private static Double dbl(Map<String, Object> m, String k) {
        Object v = m.get(k);
        if (v == null) {
            return null;
        }
        if (v instanceof Number n) {
            return n.doubleValue();
        }
        try {
            return Double.parseDouble(String.valueOf(v));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Integer intOrNull(Map<String, Object> m, String k) {
        Double d = dbl(m, k);
        return d == null ? null : d.intValue();
    }
}
