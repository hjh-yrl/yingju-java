package com.yingju.service.reverse;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yingju.common.ApiException;
import com.yingju.dto.Dtos;
import com.yingju.entity.Asset;
import com.yingju.entity.Episode;
import com.yingju.entity.ModelCatalog;   // [v174-需求6] 查目标视频模型的最大单段时长
import com.yingju.entity.ModelProvider;
import com.yingju.entity.Project;
import com.yingju.entity.Scene;
import com.yingju.entity.ScriptTask;   // [v164] 拆解任务落 script_tasks，让任务中心可见可取消
import com.yingju.entity.Shot;
import com.yingju.entity.ShotLens;
import com.yingju.entity.User;
import com.yingju.mapper.AssetMapper;
import com.yingju.mapper.EpisodeMapper;
import com.yingju.mapper.ModelCatalogMapper;   // [v174-需求6]
import com.yingju.mapper.ProjectMapper;
import com.yingju.mapper.SceneMapper;
import com.yingju.mapper.ScriptTaskMapper;   // [v164]
import com.yingju.mapper.ShotLensMapper;
import com.yingju.mapper.ShotMapper;
import com.yingju.mapper.UserMapper;        // [v165-优化点2] 自动落库按 userId 重建 LoginUser
import com.yingju.security.LoginUser;
import com.yingju.service.PipelineService;
import com.yingju.service.ModelGatewayService;   // [v174-需求6] 复用视频最大时长口径决定分段长度
import com.yingju.service.PromptTemplateService;   // [v174-需求9] 拆解理解指令可后台配模板
import com.yingju.service.ProjectService;
import com.yingju.service.ScriptImportService;
import com.yingju.service.director.DirectorDict;
import com.yingju.storage.StorageService;
import com.yingju.util.MediaBin;
import com.yingju.util.Secure;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * [B6] 视频拆解引擎：抖音链接 / 本地上传视频 → 抽帧 → 视觉模型读图 →
 * 结构化「剧本 JSON（集-幕-分镜）+ 资产清单 + 提示词」，支持「先预览、再确认落库」。
 *
 * <p><b>设计要点：</b>
 * <ul>
 *   <li><b>异步长任务</b>：抖音解析 + 抽帧 + 视觉理解实测 30~60s，同步 HTTP 必超时。
 *       故提交后立即返回 taskId，前端轮询 {@code GET /video-reverse/task/{id}}。</li>
 *   <li><b>两段式</b>：{@code preview} 只拆解 + 缓存结果（不写库）；{@code commit} 把缓存结果落库。
 *       落库链复用 {@link ScriptImportService#persistParsed}，episodes/scenes 写入逻辑零重复。</li>
 *   <li><b>任务状态在内存</b>（ConcurrentHashMap）：进程重启任务丢失可接受——拆解属一次性操作，
 *       重跑成本低（下线任务无残留脏数据，因为预览阶段不写库）。</li>
 *   <li><b>成本</b>：走视觉模型，免费（不扣积分）。与「剧本导入」同档。</li>
 * </ul>
 */
@Service
public class VideoReverseService {

    private static final Logger log = LoggerFactory.getLogger(VideoReverseService.class);

    /** 送视觉模型的最大帧数（**仅兜底路径**用；原生视频路径不抽帧） */
    private static final int MAX_FRAMES = 6;
    /** 抽帧 fps（每秒 1 帧） */
    private static final int FRAME_FPS = 1;
    /** 上传视频体积上限 */
    private static final int MAX_UPLOAD_MB = 200;
    /** 链接模式下载体积上限（抖音短视频通常 < 50MB） */
    private static final int MAX_DOWNLOAD_MB = 200;
    /**
     * [v157] 超过这个体积就不走「base64 内联原生视频」，改走抽帧兜底。
     * base64 会膨胀 4/3，客户端手搓大 body + 上游解码都很吃内存；实测 10MB 视频内联可用（13.7MB body），
     * 但再大就不划算——抖音常见的几十 MB 片子直接走公网 URL。
     */
    private static final int MAX_INLINE_BASE64_MB = 20;

    /* ============ [v174-需求6] 长视频分段拆解 ============ */

    /**
     * 尾片容差：只有「时长 > 单段秒数 + 该容差」才值得切片。
     * 例：段长 15s、视频 16.2s → 切成 15s + 1.2s，尾段信息量太低还多一次模型调用与转码，
     * 不如整段理解。3s 容差正好放过这类「略超一段」的片子。
     */
    private static final long SEGMENT_TAIL_TOLERANCE_MS = 3000L;
    /** 用户不做视频 / 未选目标模型时的默认单段时长（用户口径：默认 15s） */
    private static final int DEFAULT_SEGMENT_SEC = 15;
    /** 段长保护区间：防止后台把 max_duration 配成 1s（切上百段）或 600s（等于不切）把链路拖垮 */
    private static final int SEGMENT_SEC_MIN = 5;
    private static final int SEGMENT_SEC_MAX = 60;

    private final DouyinLinkResolver douyin;
    private final VisionClient vision;
    private final ScriptImportService scriptImport;
    private final ProjectService projectService;
    private final ProjectMapper projectMapper;
    private final EpisodeMapper episodeMapper;
    private final SceneMapper sceneMapper;
    private final ShotMapper shotMapper;
    /** [v162] 视频拆解改为「分镜 → 镜头」两级落库，需要写 shot_lenses */
    private final ShotLensMapper shotLensMapper;
    private final AssetMapper assetMapper;
    private final StorageService storage;
    /** [v163-需求4] 视频拆解落库后可顺手起一条生成流水线（导入弹窗里的「一键生成」） */
    private final PipelineService pipelineService;
    /** [v164] 拆解任务落 script_tasks —— 任务中心（右侧栏）据此显示进度与「取消」按钮。
     *  改前拆解状态**只在本进程内存**（tasks map），任务中心看不到、也无从取消，
     *  用户只能盯着弹窗内联进度干等（原话：「一直卡在这个页面了，又不能点击取消」）。 */
    private final ScriptTaskMapper scriptTaskMapper;
    /** [v165-优化点2] 自动落库要从 userId 重建 LoginUser（后台线程没有 UserContext） */
    private final UserMapper userMapper;
    /** [v174-需求6] 分段拆解要按用户所选的「目标视频模型」决定单段时长（读 model_catalog.max_duration） */
    private final ModelCatalogMapper catalogMapper;
    /** [v174-需求9] 视频拆解理解指令（node=video_reverse）可后台配模板 */
    private final PromptTemplateService promptTemplateService;

    private final String ffmpegBin;
    private final String ffprobeBin;

    private final ExecutorService executor = Executors.newFixedThreadPool(2);
    /** taskId → 任务状态（内存态，含预览结果缓存） */
    private final Map<String, TaskState> tasks = new ConcurrentHashMap<>();
    /** uploadToken → 已落盘的临时视频路径 */
    private final Map<String, UploadedFile> uploads = new ConcurrentHashMap<>();

    public VideoReverseService(DouyinLinkResolver douyin, VisionClient vision,
                               ScriptImportService scriptImport, ProjectService projectService,
                               ProjectMapper projectMapper, EpisodeMapper episodeMapper,
                               SceneMapper sceneMapper, ShotMapper shotMapper,
                               ShotLensMapper shotLensMapper,
                               AssetMapper assetMapper,
                               StorageService storage,
                               /* [v163-需求4] 懒加载注入：VideoReverseService ← PipelineService 无环依赖
                                  （PipelineService 不引用本类），构造器直注即可。 */
                               PipelineService pipelineService,
                               /* [v164] 拆解任务落库（任务中心可见/可取消） */
                               ScriptTaskMapper scriptTaskMapper,
                               /* [v165-优化点2] 自动落库要按 userId 重建 LoginUser */
                               UserMapper userMapper,
                               /* [v174-需求6] 分段拆解的段长按目标视频模型配置决定 */
                               ModelCatalogMapper catalogMapper,
                               /* [v174-需求9] 拆解理解指令模板 */
                               PromptTemplateService promptTemplateService,
                               @Value("${yingju.render.ffmpeg-bin:./ffmpeg/bin/ffmpeg.exe}") String ffmpegBin,
                               @Value("${yingju.render.ffprobe-bin:./ffmpeg/bin/ffprobe.exe}") String ffprobeBin) {
        this.douyin = douyin;
        this.vision = vision;
        this.scriptImport = scriptImport;
        this.projectService = projectService;
        this.projectMapper = projectMapper;
        this.episodeMapper = episodeMapper;
        this.sceneMapper = sceneMapper;
        this.shotMapper = shotMapper;
        this.shotLensMapper = shotLensMapper;
        this.assetMapper = assetMapper;
        this.storage = storage;
        this.pipelineService = pipelineService;
        this.scriptTaskMapper = scriptTaskMapper;
        this.userMapper = userMapper;
        this.catalogMapper = catalogMapper;   // [v174-需求6]
        this.promptTemplateService = promptTemplateService;   // [v174-需求9]
        this.ffmpegBin = MediaBin.resolve(ffmpegBin);
        this.ffprobeBin = MediaBin.resolve(ffprobeBin);
    }

    /* ---------------- 任务状态 ---------------- */

    /** 落库所需的最小上下文（预览阶段就要记下，确认落库时用） */
    public record EpSceneDraft(int episodeNo, String episodeTitle, int sceneNo, String sceneTitle,
                               String dayNight, String indoorOutdoor, String content,
                               List<String> chars, List<String> props) {
    }

    public record ShotDraft(int shotNo, String sceneNo, int startSec, int durationSec, String title,
                            String shotSize, String cameraAngle, String cameraMovement,
                            String visualDescription, String motionDescription, String characterAction,
                            String promptImage, String promptVideo, String dialogue, String narration,
                            /* [v162] 该条目所属「分镜」序号（同一分镜内的镜头共用同一个 groupNo）。
                               落库时据此拆「分镜 → 镜头」两级；0 = 模型未给，退化为每条一个分镜。 */
                            int groupNo) {
    }

    public record AssetDraft(String kind, String name, String description, String promptImage) {
    }

    /** 预览结果（可直接回给前端渲染） */
    public record Preview(String title, String logline, String videoType, String summary, String visualStyle,
                          boolean hasDialogue, boolean hasNarration, int durationMs, String coverUrl,
                          String sourceVideoUrl, List<EpSceneDraft> scenes, List<ShotDraft> shots,
                          List<AssetDraft> assets) {
    }

    /** [B6-fix] 确认落库结果：带 projectId 与实际写入条数，供 Controller 组装响应。
     *  [v163-需求4] 补 episodeId / pipelineId —— 一键生成时前端要拿 episodeId 打开分镜页、
     *  拿 pipelineId 轮询流程进度（null = 本次未触发一键生成）。 */
    public record CommitResult(String projectId, int episodes, int scenes, int shots, int assets,
                               String episodeId, String pipelineId) {
    }

    /** 任务状态机 */
    static final class TaskState {
        volatile String status = "queued";
        volatile String stage = "已提交，排队中";
        volatile int progress = 0;
        volatile String error = null;
        volatile String projectId = null;
        /** [v163-需求4] 一键生成起的流程 id（幂等分支复用/前端跳转用） */
        volatile String pipelineId = null;
        /* [v165-优化点2] 「拆解完成后自动落库」的落库参数快照。
           为什么要存类字段：拆解完成与用户点「开始任务」之间可能隔很久（用户去干别的了、
           甚至刷新过页面），而落库参数（项目名/画面比例/集数/风格/终点）是**发起时**用户
           已经确认过的内容。提交时快照一次，自动落库直接用快照 —— 保证「用户看到的选项」
           与「实际落库的口径」完全一致。 */
        volatile CommitCtx commitCtx = null;
        /** [v165-优化点2] 本次拆解已成功自动落库（幂等：避免重复建项目/重复起流水线） */
        volatile boolean committed = false;
        volatile Preview preview = null;
        volatile String userId = null;
        /** [v164] 用户取消标记（协作式取消：工作线程在各阶段边界读到后自行退出） */
        volatile boolean cancelled = false;
        /** [v164] 对应的 script_tasks.id（= taskId），任务中心凭它显示与取消 */
        volatile String scriptTaskId = null;
        /** 预览用临时视频（commit 后可选删除） */
        volatile Path tmpVideo = null;
        final long createdAt = System.currentTimeMillis();
    }

    private record UploadedFile(Path path, String fileName, long size) {
    }

    /**
     * [v165-优化点2] 落库参数快照（提交拆解时记录，拆解完成后自动落库复用）。
     *
     * <p><b>用户需求原话</b>：「视频拆解完成之后，不需要再弹那个视频拆解的框再让用户确认，
     * 且视频拆解那个框的开始拆解这个按钮名称改为开始任务」。
     *
     * <p>即：点「开始任务」= 用户已经对「项目名 / 画面比例 / 集数 / 风格 / 一键生成终点」做过一次确认，
     * 拆解跑完就直接把这些内容落库，不再让人回来点第二次「确认导入」。
     *
     * @param projectId     落库目标项目（空 = 新建，用 projectName）
     * @param projectName   新建项目时的名称
     * @param projectType   题材（当前固定短剧，保留字段以对齐旧 commit 口径）
     * @param aspectRatio   画面比例
     * @param totalEpisodes 集数
     * @param styleId       视觉风格（仅新建项目时绑定）
     * @param autoLastStage 一键生成终点阶段（空 = 仅导入不生成）
     */
    public record CommitCtx(String projectId, String projectName, String projectType,
                            String aspectRatio, Integer totalEpisodes, String styleId,
                            String autoLastStage, String autoVideoModel, String autoResolution) {
    }

    /* ---------------- 对外：提交拆解 ---------------- */

    /** 提交拆解任务（异步）。返回 taskId 供轮询。 */
    public String submitPreview(LoginUser user, Dtos.VideoReverseReq req) {
        if (req == null) {
            throw ApiException.badRequest("缺少请求参数");
        }
        String source = req.source() == null ? "" : req.source().trim();
        // [B6-fix] 兼容前端语义："link"/"upload" 与后端早期写的 "url"/"file" 都接受；
        // 只要带了 link 就按链接处理（兜底最稳）
        boolean byUrl = "url".equalsIgnoreCase(source) || "link".equalsIgnoreCase(source)
                || (req.link() != null && !req.link().isBlank());
        Path localVideo = null;
        String sourceLabel;
        if (byUrl) {
            if (req.link() == null || req.link().isBlank()) {
                throw ApiException.badRequest("请填写抖音分享链接");
            }
            sourceLabel = trimLabel(req.link());
        } else {
            String token = req.uploadToken() == null ? "" : req.uploadToken().trim();
            UploadedFile up = uploads.get(token);
            if (up == null) {
                throw ApiException.badRequest("上传已过期或不存在，请重新选择视频文件");
            }
            localVideo = up.path();
            sourceLabel = up.fileName();
        }
        /* [v164] taskId 优先用前端预生成的：前端要能在 HTTP 返回前就乐观插入任务卡，
           后端若自己生成 id，前端无法预知 key → 只能等下一次轮询才出现（用户要求「毫秒级出现」）。
           同时这个 id 就是 script_tasks.id，任务中心的「取消」按钮按它调 /script-tasks/{id}/cancel。 */
        String taskId = req.taskId() == null || req.taskId().isBlank() ? Secure.uuid() : req.taskId().trim();
        TaskState st = new TaskState();
        st.userId = user.id();
        st.projectId = req.projectId() == null ? "" : req.projectId();
        /* [v165-优化点2] 记录落库参数快照：拆解跑完要**自动落库**，不再让用户回来点第二次确认，
           所以发起时的这些选择就是最终口径（见 TaskState.commitCtx 注释）。 */
        st.commitCtx = new CommitCtx(
                req.projectId() == null ? "" : req.projectId().trim(),
                req.projectName() == null ? "" : req.projectName().trim(),
                req.projectType(), req.aspectRatio(), req.totalEpisodes(),
                req.styleId(), req.autoLastStage(), req.autoVideoModel(), req.autoResolution());
        tasks.put(taskId, st);
        /* [v164] 🔴 关键改造：把拆解任务落一行 script_tasks，让右侧任务中心能看见、能取消。
           改前拆解状态只在本进程内存里（tasks map），任务中心完全不知道有这个任务 ——
           用户点「开始拆解」后只能盯着弹窗内联进度干等，且没有任何取消入口。
           这里用 **try-catch 包住**：落库失败只是「任务列表看不到」，绝不能因此让拆解起不来。 */
        try {
            ScriptTask task = new ScriptTask();
            task.setId(taskId);
            task.setUserId(user.id());
            task.setProjectId(st.projectId);
            task.setParentId(null);
            task.setPipelineId(null);
            task.setModelName("video-reverse");       /* 内部标识，标题由 task_label 承载 */
            task.setTaskLabel("视频拆解");
            task.setTotal(100);                       /* 总进度单位取百分比 100，与 stage 一一对应 */
            task.setDone(0);
            task.setCurrentStep("已提交，排队中");
            task.setStatus("running");
            task.setError("");
            Date now = new Date();
            task.setCreatedAt(now);
            task.setUpdatedAt(now);
            scriptTaskMapper.insert(task);
            st.scriptTaskId = taskId;
        } catch (Exception e) {
            log.warn("[v164] 拆解任务落库失败（不影响拆解本身，仅任务列表不可见）: {}", e.toString());
        }
        final Path uploaded = localVideo;
        final String label = sourceLabel;
        final String link = byUrl ? req.link() : null;
        executor.submit(() -> runPreview(taskId, link, uploaded, label));
        return taskId;
    }

    /**
     * [v164] 协作式取消：把 script_tasks 落成「已取消」。
     *
     * <p><b>为什么是协作式而不是硬中断</b>：拆解此刻阻塞在一次出网调用上（下载视频 / 视觉模型），
     * Java 无法安全掐断这种 I/O 等待。所以前端点取消 → 这里只把 DB 状态落成 suspended，
     * 工作线程在 {@link #runPreview} 的每个阶段边界读 DB 自行退出（最多再跑完当前这一步）。
     * 口径与 {@code ShotGenService.cancelScriptTask}（分镜/镜头取消）完全一致。
     *
     * <p><b>为什么要放在这里而不是复用 ShotGenService.cancelScriptTask</b>：
     * 后者会往 ShotGenService 自己的 {@code cancelledTasks} 内存集合里登记，
     * 而拆解线程读的是**本类的 DB 状态**——两个内存集合互不可见，登记了也没人看。
     * 故取消入口统一走 {@code POST /script-tasks/{id}/cancel}，由本方法按任务来源分流。
     *
     * @return true 表示确实是本类持有的拆解任务（已被处理）
     */
    public boolean cancelReverseTask(String taskId) {
        TaskState st = tasks.get(taskId);
        if (st != null) {
            st.cancelled = true;
            st.status = "cancelled";
            st.stage = "已取消";
        }
        /* DB 侧：只改 running/pending 的行，绝不覆盖已落地的终态
           （取消与线程收尾可能并发——用户点取消的同一瞬间拆解正好完成，
             若不带条件就会把「已拆解成功」改回「已取消」，用户以为白跑了）。 */
        try {
            scriptTaskMapper.update(null, new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<ScriptTask>()
                    .set(ScriptTask::getStatus, "suspended")
                    .set(ScriptTask::getCurrentStep, "已取消")
                    .set(ScriptTask::getError, "用户取消")
                    .set(ScriptTask::getUpdatedAt, new Date())
                    .eq(ScriptTask::getId, taskId)
                    .in(ScriptTask::getStatus, "running", "pending"));
        } catch (Exception e) {
            log.warn("[v164] 标记拆解任务取消失败 task={}: {}", taskId, e.toString());
        }
        log.info("[v164] 视频拆解任务已取消 task={} 内存态命中={}", taskId, st != null);
        return st != null;
    }

    /** [v164] 该拆解任务是否已被用户取消（工作线程在各阶段边界读它决定是否退出） */
    private boolean isReverseCancelled(String taskId) {        TaskState st = tasks.get(taskId);
        if (st != null && st.cancelled) {
            return true;
        }
        /* 内存态可能因进程重启而丢（tasks 是 ConcurrentHashMap）→ 以 DB 为准兜底 */
        // [v169] 格式化：原实现把方法体首行挤在签名后，顺手拆行
        try {
            ScriptTask t = scriptTaskMapper.selectById(taskId);
            return t != null && ("suspended".equals(nz(t.getStatus())) || "cancelled".equals(nz(t.getStatus())));
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * [v169] 拆解失败重试：**复用同一个 taskId** 重新跑一遍拆解。
     *
     * <p><b>用户原话</b>：「还有就是视频拆解失败的时候，右侧的任务希望有个按钮可以重试」。
     *
     * <p><b>为什么复用 taskId 而不是新建一条</b>：
     * 用户心智是「这条任务失败了 → 重试它」，卡片原地由红转蓝继续跑；
     * 若新建任务，列表会留下一条永不消逝的失败记录，用户还得手动删。
     *
     * <p><b>状态怎么初始化</b>：
     * <ul>
     *   <li>`tasks` 里的旧 {@code TaskState} 可能还在（含上次的 error/preview）→ **整体换新对象**，
     *       只继承 {@code userId} 与 {@code commitCtx}（落库参数是用户发起时确认过的口径，
     *       重试不该让用户重填）；</li>
     *   <li>{@code cancelled} 必须显式置 false —— 复用新对象天然满足，这里只做说明；</li>
     *   <li>DB 行无条件重置回 running（**不带 status 条件**）：调用方已判过是 failed/超时残留，
     *       此刻旧线程不可能还在写这一行（失败即线程已退出）。</li>
     * </ul>
     *
     * <p><b>为什么把来源参数收在请求体而不是从 DB/内存取</b>：
     * {@code script_tasks} 表**没有**存原始链接/上传 token（见表结构），而 {@code tasks} 内存态
     * 在进程重启后会丢 → 两者都无法作为重试的来源。故由前端把「发起时的那份参数」持久化
     * （localStorage，见 {@code videoReverseRetryParams}）并在重试时回传，后端只做校验与重跑。
     * 这与「用户链接丢了也能重试」的诉求完全对齐 —— 参数压根不依赖用户再输入一次。
     *
     * @return true 表示已受理并已起跑
     */
    public boolean retryReverseTask(LoginUser user, Dtos.VideoReverseReq req, String taskId) {
        if (taskId == null || taskId.isBlank()) {
            throw ApiException.badRequest("缺少任务 id");
        }
        String id = taskId.trim();
        ScriptTask row = scriptTaskMapper.selectById(id);
        if (row == null) {
            throw ApiException.badRequest("该任务不存在或已被清理，请重新发起拆解");
        }
        if (!user.id().equals(row.getUserId())) {
            throw ApiException.forbidden("无权操作该任务");
        }
        /* 只允许「失败 / 取消」重试；running 不允许（会与在跑的线程并发写同一 id）。
           committed/done 也没有重试语义（成果已落库，重跑会重复建项目）。 */
        String st0 = nz(row.getStatus());
        boolean retryable = "failed".equals(st0) || "suspended".equals(st0) || "cancelled".equals(st0);
        if (!retryable) {
            throw ApiException.badRequest("该任务当前状态（" + st0 + "）不支持重试，请查看任务结果");
        }
        /* 来源参数校验：与 submitPreview 同口径（链接非空 或 上传 token 有效） */
        String source = req == null || req.source() == null ? "" : req.source().trim();
        boolean byUrl = "url".equalsIgnoreCase(source) || "link".equalsIgnoreCase(source)
                || (req != null && req.link() != null && !req.link().isBlank());
        Path localVideo = null;
        String sourceLabel;
        if (byUrl) {
            if (req == null || req.link() == null || req.link().isBlank()) {
                throw ApiException.badRequest("重试需要原始链接，但本次未提供（可能来源信息已过期），请重新发起拆解");
            }
            sourceLabel = trimLabel(req.link());
        } else {
            String token = req == null || req.uploadToken() == null ? "" : req.uploadToken().trim();
            UploadedFile up = uploads.get(token);
            if (up == null) {
                /* 🔴 上传文件在内存里，进程重启/超 2 小时清理后就没了 → 必须给明确指引，
                   不能让用户对着「重试」按钮反复点。 */
                throw ApiException.badRequest("原始上传文件已过期（服务重启或超过 2 小时），请重新上传视频后重试");
            }
            localVideo = up.path();
            sourceLabel = up.fileName();
        }
        /* 旧 TaskState 里可能有上次的 preview/error —— 先取出来（下面 CAS 通过后要整体换新，
           只继承它的 commitCtx）。⚠️ 不要在这里就 tasks.put：闸门没过就不能动内存态。 */
        TaskState old = tasks.get(id);
        /* 🔴 [v169] 「让状态流转本身当闸门」——不用「先读后判再无条件重置」。
           为什么必须这样（本项目踩过多次的真 bug，见 v162e-2）：
             · 用户手快点两下「重试」，或前端重试请求被重复发出 → 两个线程**都**读到 failed，
               都通过上面的入口校验，然后都无条件把行改回 running 并各起一条 runPreview
               —— 同一 taskId 被两条线程同时写 (进度互相覆盖、preview 互相覆盖)，
               而且**两次上游视觉模型调用 = 两倍真金白银**。
             · 把「failed → running」写成**带旧状态条件**的原子 UPDATE，
               affected rows 就是锁：命中 1 行的是唯一赢家，0 行的直接退出。
               零 DDL、零额外依赖，与 cancelReverseTask 的条件更新同一套路。
           ⚠️ 顺序要求：来源参数校验（上面）必须在这次 CAS **之前**完成 ——
              否则参数缺失时已经把行翻成 running，任务会卡在「排队中」永远不动。 */
        int flipped;
        try {
            flipped = scriptTaskMapper.update(null,
                    new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<ScriptTask>()
                            .set(ScriptTask::getStatus, "running")
                            .set(ScriptTask::getCurrentStep, "已重新提交，排队中")
                            .set(ScriptTask::getDone, 0)
                            .set(ScriptTask::getError, "")
                            .set(ScriptTask::getUpdatedAt, new Date())
                            .eq(ScriptTask::getId, id)
                            .in(ScriptTask::getStatus, "failed", "suspended", "cancelled"));
        } catch (Exception e) {
            log.warn("[v169] 重置拆解任务状态失败 task={}: {}", id, e.toString());
            throw ApiException.badRequest("重试失败，请稍后再试");
        }
        if (flipped == 0) {
            throw ApiException.badRequest("该任务已在重新拆解中，请勿重复提交");
        }
        /* 换新 TaskState：旧的 preview/error 必须丢掉（否则前端会先看到上次失败的结果），
           commitCtx 继承 —— 落库参数是用户发起时确认过的口径，重试不该让他重填。 */
        TaskState st = new TaskState();
        st.userId = user.id();
        st.projectId = req.projectId() == null ? "" : req.projectId();
        st.scriptTaskId = id;
        if (old != null && old.commitCtx != null) {
            st.commitCtx = old.commitCtx;
        } else if (req != null) {
            st.commitCtx = new CommitCtx(
                    req.projectId() == null ? "" : req.projectId().trim(),
                    req.projectName() == null ? "" : req.projectName().trim(),
                    req.projectType(), req.aspectRatio(), req.totalEpisodes(),
                    req.styleId(), req.autoLastStage(), req.autoVideoModel(), req.autoResolution());
        }
        tasks.put(id, st);
        final Path uploaded = localVideo;
        final String label = sourceLabel;
        final String link = byUrl ? req.link() : null;
        executor.submit(() -> runPreview(id, link, uploaded, label));
        log.info("[v169] 视频拆解重试已受理 task={} 来源={} 内存态命中={}", id, byUrl ? "link" : "upload", old != null);
        return true;
    }

    /**
     * [v164] 同步拆解任务进度到 script_tasks（任务中心卡片读这张表）。
     *
     * <p>只在状态**真的活着**（running/pending）时更新，避免把已取消/已完成的行改回来 ——
     * 这是取消与进度上报并发时最容易出错的地方（详见 {@link #cancelReverseTask} 的说明）。
     */
    private void syncTask(String taskId, String step, int progress, String status, String error) {
        if (taskId == null) {
            return;
        }
        try {
            com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<ScriptTask> w =
                    new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<ScriptTask>()
                            .set(ScriptTask::getCurrentStep, step == null ? "" : step)
                            .set(ScriptTask::getDone, Math.max(0, Math.min(100, progress)))
                            .set(ScriptTask::getTotal, 100)
                            .set(ScriptTask::getUpdatedAt, new Date())
                            .eq(ScriptTask::getId, taskId)
                            .in(ScriptTask::getStatus, "running", "pending");
            if (status != null) {
                w.set(ScriptTask::getStatus, status);
            }
            if (error != null) {
                w.set(ScriptTask::getError, error);
            }
            scriptTaskMapper.update(null, w);
        } catch (Exception e) {
            log.debug("[v164] 同步拆解任务进度失败（忽略）task={}: {}", taskId, e.toString());
        }
    }

    /** 轮询任务状态 */
    public Dtos.VideoReverseTaskResp poll(LoginUser user, String taskId) {
        TaskState st = tasks.get(taskId);
        if (st == null) {
            throw ApiException.badRequest("任务不存在或已过期，请重新提交");
        }
        if (st.userId != null && !st.userId.equals(user.id())) {
            throw ApiException.forbidden("无权查看该任务");
        }
        Dtos.VideoReverseResultDto result = st.preview == null ? null : toResultDto(st.preview);
        return new Dtos.VideoReverseTaskResp(taskId, st.status, st.stage, st.progress, st.error,
                st.projectId, result);
    }

    /** 预览结果结构 → DTO（前端渲染用） */
    private Dtos.VideoReverseResultDto toResultDto(Preview p) {
        List<Dtos.EpisodeDto> eps = new ArrayList<>();
        // 按 episodeNo 归组（一个 episode 下挂多幕）
        Map<Integer, List<EpSceneDraft>> byEp = new LinkedHashMap<>();
        for (EpSceneDraft s : p.scenes()) {
            byEp.computeIfAbsent(s.episodeNo(), k -> new ArrayList<>()).add(s);
        }
        for (Map.Entry<Integer, List<EpSceneDraft>> e : byEp.entrySet()) {
            List<EpSceneDraft> list = e.getValue();
            List<Dtos.SceneDto> scDtos = new ArrayList<>();
            for (EpSceneDraft d : list) {
                /* [v193-需求1] place 传 null —— 反向拆解链路的场地信息在 `assets[]` 里
                   （真地名），幕级这里没有地点，保持 null 让下游回落 title。 */
                scDtos.add(new Dtos.SceneDto("", "", d.sceneNo(), d.sceneTitle(), null, d.dayNight(),
                        d.indoorOutdoor(), "", d.chars(), d.props(), d.content(), "", ""));
            }
            eps.add(new Dtos.EpisodeDto("", "", e.getKey(), list.get(0).episodeTitle(),
                    p.logline(), "", "", scDtos));
        }
        List<Dtos.ReversedShotDto> shots = new ArrayList<>();
        for (ShotDraft s : p.shots()) {
            shots.add(new Dtos.ReversedShotDto(s.shotNo(), s.sceneNo(), s.startSec(), s.durationSec(),
                    s.title(), s.shotSize(), s.cameraAngle(), s.cameraMovement(),
                    s.visualDescription(), s.motionDescription(), s.characterAction(),
                    s.promptImage(), s.promptVideo(), s.dialogue(), s.narration()));
        }
        /* [v162] 同时回传「分镜 → 镜头」二级结构，让前端预览与落库结果一致
           （前端统计条要显示 分镜 N / 镜头 M，而不是把镜头数误报成 N 个分镜）。 */
        List<Dtos.ReversedShotGroupDto> groups = buildGroups(p);
        List<Dtos.ReversedAssetDto> assets = new ArrayList<>();
        for (AssetDraft a : p.assets()) {
            assets.add(new Dtos.ReversedAssetDto(a.kind(), a.name(), a.description(), a.promptImage()));
        }
        /* [v172-优化点4] 透出源视频地址（优先 MinIO 永久对象 URL）——
           原先 Preview.sourceVideoUrl 取了值却没进 DTO，导致前端拿不到、无法展示可播放的源地址。 */
        return new Dtos.VideoReverseResultDto(p.videoType(), p.hasDialogue(), p.hasNarration(),
                p.summary(), p.visualStyle(), p.title(), p.logline(), p.coverUrl(), p.durationMs(),
                p.sourceVideoUrl(), eps, shots, groups, assets);
    }

    /* ---------------- 对外：上传视频（file 模式前置） ---------------- */

    /* ================= [v162] 分镜 → 镜头 两级分组 =================

       用户口径（优化点3）：
         - 15 秒以内：整个视频 = 1 个分镜，内部的镜头切换点拆成 N 个镜头；
         - 超过 15 秒：由大模型判断出几个分镜、每个分镜几个镜头。

       实现要点：不靠「时长段」这种脆的启发式，而是直接用**模型自己给的 startSec 边界**。
       buildInstruction 已明确要求模型「按视频里真实的镜头切换点切分镜，镜头一变就新起一条」，
       并按「AI 看不见就留空」写明了「能确认切点时才填 startSec>0」——
       所以在这条链路里，`startSec > 0` 就是「AI 确认的镜头切换点」，即分镜边界；
       `startSec == 0` 表示 AI 无法确认（例如抽帧兜底路径只能看到静帧）。

       由此得到两条规则，且天然与「15 秒」对齐：
         ① 视频 ≤ 15s 且模型给了时间码 → 必然只有第一条 startSec == 0
            → 全部落进同一个分镜 → 结果就是「1 分镜 + N 镜头」；
         ② 视频 > 15s 且模型给了多个切点 → 多个 startSec == 0 的条目
            → 拆出多个分镜 → 就是「多分镜 + 各自若干镜头」。
       若模型完全没给时间码（全 0）→ 退化为「每条一个分镜」，与改造前行为一致，
       不硬猜分组，避免把真实分镜错误合并。 */

    /** 视频时长（秒）阈值：以内按单分镜处理（仅用于日志/兜底判断，分组本体靠 startSec 边界） */
    private static final int SINGLE_SHOT_MAX_SEC = 15;

    /** [v162] 合法画面比例白名单（与前端「新建项目」弹窗的 5 个选项一致）。
     *  导入视频新建项目时用它做校验，避免前端传入非法值导致后续视频生成取不到比例。 */
    private static final java.util.Set<String> SHOT_RATIOS =
            java.util.Set.of("9:16", "16:9", "4:3", "3:4", "1:1");

    /** 一条 lens 分组：一个分镜 + 挂在其下的镜头 */
    public record ShotGroupDraft(int shotNo, String sceneNo, int startSec, int durationSec,
                                String title, String shotSize, String cameraAngle, String cameraMovement,
                                String visualDescription, String motionDescription, String characterAction,
                                String promptImage, String promptVideo, String dialogue, String narration,
                                List<LensDraft> lenses) {
    }

    /** 一个镜头（分镜内的一个切点区间） */
    public record LensDraft(int lensNo, int startSec, int durationSec, String title, String shotSize,
                            String cameraAngle, String cameraMovement, String description,
                            String characterAction, String dialogue, String narration) {
    }

    /**
     * 把模型的平铺 shots[] 折叠成「分镜 → 镜头」两级。
     *
     * 分组依据 = 模型显式给出的 `groupNo`（见 buildInstruction 的规则说明）：
     *   - 15s 以内 → 模型只给 groupNo=1 → 结果「1 分镜 + N 镜头」；
     *   - 超 15s   → 模型按「每场戏一个分镜」给 groupNo=1/2/3… → 「多分镜 + 各自镜头」。
     *
     * 兜底（按优先级）：
     *   ① groupNo 全为 0（模型没给，例如抽帧兜底路径或旧提示词）→
     *      退化为「每条一个分镜」，与改造前行为完全一致，绝不硬猜合并；
     *   ② groupNo 稀疏/跳跃（模型只给部分）→ 按出现顺序重新编号，保证连续。
     * 另外：若模型给了 groupNo 但同一组内出现多个 startSec==0，
     * 说明模型把「分镜边界」标在了组内，此时以 startSec==0 的位置再切一刀，避免把多个分镜压成一个。
     */
    private List<ShotGroupDraft> groupShots(List<ShotDraft> flat, int durationMs) {
        List<ShotGroupDraft> groups = new ArrayList<>();
        if (flat == null || flat.isEmpty()) {
            return groups;
        }
        boolean anyGroupNo = flat.stream().anyMatch(s -> s.groupNo() > 0);
        if (!anyGroupNo) {
            /* [v162] 点3 硬兜底：模型没给 groupNo 时，若视频总时长 ≤ 15s，
               按用户明确口径「15s 内 = 1 个分镜 + N 个镜头」折叠成**一个**分镜，
               而不是旧行为「每条一个分镜」。否则用户点开分镜看不到任何镜头
               （镜头挂在分镜下，N 条分镜各 0 镜头 ≠ 1 分镜 N 镜头）。 */
            if (durationMs > 0 && durationMs <= SINGLE_SHOT_MAX_SEC * 1000L) {
                groups.add(toGroup(1, flat));
                return groups;
            }
            /* ① 超 15s 且模型没给分组 → 无法判断分镜边界，保守退化为「每条一个分镜」（旧行为），
                  绝不硬猜合并（与改造前一致）。 */
            int no = 0;
            for (ShotDraft s : flat) {
                groups.add(toGroup(++no, List.of(s)));
            }
            return groups;
        }
        /* ② 按 groupNo 顺序聚合；组内如遇 startSec==0 且不是首条 → 再切一刀 */
        int groupNo = 0;
        List<ShotDraft> cur = new ArrayList<>();
        for (ShotDraft s : flat) {
            boolean newGroup = cur.isEmpty() || s.groupNo() != cur.get(0).groupNo();
            /* 组内出现第二个「分镜起点」→ 也切开（防御模型把多个分镜塞进同一个 groupNo） */
            boolean innerBoundary = !cur.isEmpty() && s.startSec() == 0;
            if (newGroup || innerBoundary) {
                if (!cur.isEmpty()) {
                    groups.add(toGroup(++groupNo, cur));
                }
                cur = new ArrayList<>();
            }
            cur.add(s);
        }
        if (!cur.isEmpty()) {
            groups.add(toGroup(++groupNo, cur));
        }
        return groups;
    }

    /** 一个分镜（含其镜头列表）：分镜自身字段取该组**第一条**（分镜边界那条，语义化标题在这里） */
    private ShotGroupDraft toGroup(int shotNo, List<ShotDraft> members) {
        ShotDraft head = members.get(0);
        /* [v162] 分镜在原片中的起始秒 = 组内**最小** startSec。
           不直接用 head.startSec()：模型有时把分镜首条标成 0 以外的值（尤其抽帧兜底路径），
           取最小值才能保证「分镜起点 ≤ 所有镜头起点」，镜头偏移不会出现负数被夹成 0 而堆叠。 */
        int groupStart = head.startSec();
        for (ShotDraft m : members) {
            if (m.startSec() < groupStart) {
                groupStart = m.startSec();
            }
        }
        int groupDur = 0;
        List<LensDraft> lenses = new ArrayList<>();
        int lensNo = 0;
        for (ShotDraft m : members) {
            groupDur += Math.max(1, m.durationSec());
            lenses.add(new LensDraft(++lensNo,
                    /* 分镜内偏移 = 该条目在该分镜中的相对秒（首镜头通常为 0） */
                    Math.max(0, m.startSec() - groupStart),
                    Math.max(1, m.durationSec()),
                    nz(m.title()), nz(m.shotSize()), nz(m.cameraAngle()), nz(m.cameraMovement()),
                    firstNonBlank(m.visualDescription(), m.motionDescription()),
                    nz(m.characterAction()),
                    firstNonBlank(m.dialogue(), m.narration()),
                    nz(m.narration())));
        }
        /* 分镜整体字段：景别/运镜取首镜头；画面描述拼接全组镜头描述（避免只留一个镜头的描述） */
        StringBuilder vd = new StringBuilder();
        for (LensDraft l : lenses) {
            if (vd.length() > 0) {
                vd.append(" ");
            }
            vd.append(nz(l.description()));
        }
        return new ShotGroupDraft(shotNo, head.sceneNo(), groupStart, groupDur,
                nz(head.title()), nz(head.shotSize()), nz(head.cameraAngle()), nz(head.cameraMovement()),
                slice(vd.toString().trim(), 500), nz(head.motionDescription()), nz(head.characterAction()),
                nz(head.promptImage()), nz(head.promptVideo()),
                nz(head.dialogue()), nz(head.narration()), lenses);
    }

    /** 分组结果 → DTO（预览回传前端，结构与落库一致） */
    private List<Dtos.ReversedShotGroupDto> buildGroups(Preview p) {
        List<Dtos.ReversedShotGroupDto> out = new ArrayList<>();
        for (ShotGroupDraft g : groupShots(p.shots(), p.durationMs())) {
            List<Dtos.ReversedLensDto> lensDtos = new ArrayList<>();
            for (LensDraft l : g.lenses()) {
                lensDtos.add(new Dtos.ReversedLensDto(l.lensNo(), l.startSec(), l.durationSec(),
                        l.title(), l.shotSize(), l.cameraAngle(), l.cameraMovement(),
                        l.description(), l.characterAction(), l.dialogue()));
            }
            out.add(new Dtos.ReversedShotGroupDto(g.shotNo(), g.sceneNo(), g.startSec(), g.durationSec(),
                    g.title(), g.shotSize(), g.cameraAngle(), g.cameraMovement(),
                    g.visualDescription(), g.motionDescription(), g.characterAction(),
                    g.promptImage(), g.promptVideo(), g.dialogue(), g.narration(), lensDtos));
        }
        return out;
    }

    private static String firstNonBlank(String a, String b) {
        return a != null && !a.isBlank() ? a : nz(b);
    }

    /* ---------------- 对外：上传视频（file 模式前置） ---------------- */

    /** 保存上传的视频，返回 uploadToken */
    public Dtos.VideoReverseUploadResp saveUpload(LoginUser user, String fileName, byte[] data) {
        if (data == null || data.length == 0) {
            throw ApiException.badRequest("缺少上传文件");
        }
        if (data.length > (long) MAX_UPLOAD_MB * 1024 * 1024) {
            throw ApiException.badRequest("视频超过 " + MAX_UPLOAD_MB + "MB 上限");
        }
        String lower = fileName == null ? "" : fileName.toLowerCase();
        if (!lower.matches(".*\\.(mp4|mov|m4v|webm|avi|mkv)$")) {
            throw ApiException.badRequest("仅支持 mp4 / mov / m4v / webm / avi / mkv 格式");
        }
        try {
            Path dir = Path.of(System.getProperty("java.io.tmpdir"), "yingju-reverse", "uploads");
            Files.createDirectories(dir);
            String token = Secure.uuid();
            Path dest = dir.resolve(token + ".mp4");
            Files.write(dest, data);
            uploads.put(token, new UploadedFile(dest, fileName == null ? "uploaded.mp4" : fileName, data.length));
            purgeStaleUploads();
            log.info("[B6] 上传视频已保存 token={} name={} size={}", token, fileName, data.length);
            return new Dtos.VideoReverseUploadResp(true, token, fileName, (long) data.length, "");
        } catch (IOException e) {
            throw new ApiException(500, "视频暂存失败：" + e.getMessage());
        }
    }

    /** 清理超过 2 小时的上传暂存（避免磁盘堆积） */
    private void purgeStaleUploads() {
        Path dir = Path.of(System.getProperty("java.io.tmpdir"), "yingju-reverse", "uploads");
        long cutoff = System.currentTimeMillis() - 2 * 3600_000L;
        try (var stream = Files.list(dir)) {
            stream.filter(p -> {
                try {
                    return Files.getLastModifiedTime(p).toMillis() < cutoff;
                } catch (IOException e) {
                    return false;
                }
            }).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                }
            });
        } catch (IOException ignored) {
        }
    }

    /* ---------------- 对外：确认落库 ---------------- */

    /**
     * [v165-优化点2] 拆解完成后自动落库（无需用户再确认）。
     *
     * <p><b>为什么单独抽一个方法而不是直接调 {@link #commit}</b>：
     * {@code commit} 是「HTTP 请求驱动」的入口，它要求传 {@link LoginUser}、
     * 且内部会做权限校验（{@code requireOwned}）。而这里是**后台工作线程**在拆解收尾时调用，
     * 手上只有 {@code TaskState} 里记的 userId —— 需要先把用户查出来。
     *
     * <p><b>幂等</b>：{@code st.committed} 与 {@code st.projectId} 双闸门。
     * 拆解收尾只会走到一次，但用户可能同时点了「确认导入」（前端在结果页仍保留了该按钮作为
     * 降级路径），两个线程并发进来时必须只有一个真的落库 —— 否则会建出两个项目、
     * 或对同一集重复起流水线（重复扣费）。
     *
     * <p><b>线程安全</b>：用 {@code synchronized (st)} 把「检查 + 落库 + 标记」串成原子段。
     */
    private void autoCommit(TaskState st, String taskId, CommitCtx ctx) {
        synchronized (st) {
            /* 幂等闸门：已经落过库（用户手动抢先、或收尾被重入）→ 直接复用结果 */
            if (st.committed && st.projectId != null && !st.projectId.isBlank()) {
                log.info("[v165] 拆解任务已落库过，跳过自动落库 task={} project={}", taskId, st.projectId);
                return;
            }
            if (st.preview == null) {
                throw new IllegalStateException("拆解结果为空，无法导入");
            }
            User owner = userMapper.selectById(st.userId);
            if (owner == null) {
                throw new IllegalStateException("用户不存在，无法导入");
            }
            /* 后台线程没有 UserContext，用 userId 重建 LoginUser
               （与 PipelineService.asUser / AuthInterceptor 填充的字段口径一致） */
            LoginUser lu = new LoginUser(owner.getId(), owner.getUsername(), owner.getNickname(),
                    owner.getTenantId(), owner.getRole(), owner.getCredits(),
                    owner.getMemberLevel(), owner.getStatus());
            /* 走 commit 的完整重载（含自动绑定视觉风格、起一键生成流水线）。
               题材传 null —— v162c 起前端已移除该选项，后端按「短剧」兜底。 */
            CommitResult r = commit(lu, taskId, ctx.projectId(), ctx.projectName(),
                    ctx.projectType(), ctx.aspectRatio(), ctx.totalEpisodes(),
                    ctx.autoLastStage(), ctx.autoVideoModel(), ctx.autoResolution());
            st.projectId = r.projectId();
            st.pipelineId = r.pipelineId();
            st.committed = true;
            log.info("[v165] 自动落库成功 task={} project={} 集={} 幕={} 分镜={} 资产={} 流程={}",
                    taskId, r.projectId(), r.episodes(), r.scenes(), r.shots(), r.assets(), r.pipelineId());
        }
    }
    /**
     * 把预览结果落库。若 projectId 为空则新建项目（用 projectName）。
     *
     * [v162] 重载：带「新建项目基础信息」（题材 / 画面比例 / 集数）。
     * 用户优化点 1/12：「导入视频下面填写项目的时候，要有新建项目的那些信息」，
     * 明确为「题材 + 画面比例 + 集数」。此前这三项在导入流程里完全写死
     * （type=短剧、aspectRatio=9:16、totalEpisodes=大模型推断的集数），
     * 用户导入完还得进项目设置重新改一遍 —— 现在与「新建项目」弹窗口径对齐。
     */
    public CommitResult commit(LoginUser user, String taskId, String projectId, String projectName) {
        return commit(user, taskId, projectId, projectName, null, null, null);
    }

    /** [v162] 完整版：projectType/aspectRatio/totalEpisodes 为空时回退旧行为（短剧 / 9:16 / 模型推断）。 */
    public CommitResult commit(LoginUser user, String taskId, String projectId, String projectName,
                               String projectType, String aspectRatio, Integer totalEpisodes) {
        return commit(user, taskId, projectId, projectName, projectType, aspectRatio, totalEpisodes,
                null, null, null);
    }

    /**
     * [v163-需求4] 最完整版：带「一键生成」参数——导入落库后自动接一条生成流水线。
     *
     * <p>用户原话：「导入视频那个弹窗需要加一个一键生成功能，像之前的分镜管理一键生成那样，
     * 但这次只需要跑到哪一步为止」。因此这里只暴露**终点阶段** {@code autoLastStage}，
     * 起点固定为「自动匹配资产」（视频拆解已经把剧本 / 幕 / 分镜 / 镜头 / 资产全部落库，
     * 分镜与镜头阶段再跑一遍纯属白扣费）。
     *
     * <p>{@code autoLastStage} 取值 storyboard/lens/asset/prompt/video/compose；
     * 为空 = 用户没勾一键生成（或选了「仅导入」，只落库不生成）。返回体里的
     * {@code pipelineId} 供前端跳转到流程进度。
     */
    public CommitResult commit(LoginUser user, String taskId, String projectId, String projectName,
                               String projectType, String aspectRatio, Integer totalEpisodes,
                               String autoLastStage, String autoVideoModel, String autoResolution) {
        TaskState st = tasks.get(taskId);
        if (st == null) {
            throw ApiException.badRequest("任务不存在或已过期，请重新拆解");
        }
        if (st.userId != null && !st.userId.equals(user.id())) {
            throw ApiException.forbidden("无权操作该任务");
        }
        // [B6-fix] 幂等：同一任务重复提交（前端重试/双击）不再新建第二个项目，直接返回首次结果
        if ("committed".equals(st.status) && st.projectId != null && !st.projectId.isBlank()) {
            log.info("[B6] 任务 {} 已落库过，幂等返回 project={}", taskId, st.projectId);
            Preview pc = st.preview;
            int epCount = 0;
            if (pc != null) {
                // 集数 = 幕里出现过的不同 episodeNo 个数
                java.util.Set<Integer> nos = new java.util.HashSet<>();
                for (EpSceneDraft d : pc.scenes()) {
                    nos.add(d.episodeNo());
                }
                epCount = Math.max(1, nos.size());
            }
            return new CommitResult(st.projectId,
                    epCount,
                    pc == null ? 0 : pc.scenes().size(),
                    /* [v162] 分镜条数 = 分组后的分镜数（不是模型返回的平铺条目数） */
                    pc == null ? 0 : groupShots(pc.shots(), pc.durationMs()).size(),
                    pc == null ? 0 : pc.assets().size(),
                    /* [v163-需求4] 幂等分支不重跑一键生成（避免双击重复起流水线重复扣费） */
                    null, null);
        }
        Preview p = st.preview;
        if (p == null) {
            throw ApiException.badRequest("该任务尚未拆解完成，无法导入");
        }
        String pid = projectId == null ? "" : projectId.trim();
        /* [v163-需求2] 本次落库目标是否为「已有项目」（而非新建）——决定追加集还是覆盖集 */
        final boolean targetIsExistingProject = !pid.isEmpty();
        if (pid.isEmpty()) {
            // 新建项目：名称取自请求，兜底用视频标题
            String name = projectName == null || projectName.isBlank()
                    ? (p.title() == null || p.title().isBlank() ? "视频拆解剧本" : p.title())
                    : projectName.trim();
            Project project = new Project();
            project.setId(Secure.uuid());
            project.setName(slice(name, 60));
            /* [v162] 新建项目的基础信息改为「请求优先，兜底旧行为」：
               type        ← projectType（短剧/漫剧），空则短剧
               aspectRatio ← aspectRatio（9:16/16:9/4:3/3:4/1:1），空则 9:16
               totalEpisodes ← totalEpisodes（用户填的 1-99），空则按拆解出的集数推断
               ⚠️ 只做白名单校验，不信任前端任意串（否则会写进非法画幅，后续视频生成拿不到对应比例）。 */
            String reqType = projectType == null ? "" : projectType.trim();
            project.setType(("漫剧".equals(reqType) || "短剧".equals(reqType)) ? reqType : "短剧");
            project.setStatus("draft");
            project.setCurrentNode("script");
            String reqRatio = aspectRatio == null ? "" : aspectRatio.trim();
            project.setAspectRatio(SHOT_RATIOS.contains(reqRatio) ? reqRatio : "9:16");
            project.setVideoResolution("720P");
            project.setOwnerId(user.id());
            project.setTenantId(user.tenantId());
            int inferredEp = Math.max(1, p.scenes().stream()
                    .mapToInt(EpSceneDraft::episodeNo).max().orElse(1));
            /* [v181] 总集数不再限死 99，由用户指定（拆解场景） */
            project.setTotalEpisodes(totalEpisodes == null || totalEpisodes < 1
                    ? inferredEp
                    : totalEpisodes);
            project.setExportProgress(0);
            project.setCreatedAt(new Date());
            project.setUpdatedAt(new Date());
            projectMapper.insert(project);
            pid = project.getId();
            log.info("[B6] 拆解落库：新建项目 {} ({})", project.getName(), pid);
        } else {
            projectService.requireOwned(pid, user);
        }
        /* [v163-需求2] 「挂到已有项目」时改为**追加新集**（用户原话：「在已有的剧本导入视频的时候，
           需要新建一集，不能覆盖掉之前的」）。
           原先无论新建还是挂已有项目，persistParsed 都会走覆盖语义 deleteEpisodesCascade（删该项目全部
           集/幕/分镜），于是往已有项目导入视频会把原有剧本 + 分镜 + 已出片视频一并清掉。
           现在按分支区分：新建项目 = 项目本来就是空的，覆盖/追加等价 → 保持 appendEpisodes=false；
           挂已有项目 = appendEpisodes=true（集号顺延、旧集原样保留）。
           ⚠️ 追加模式下 `epBase` 会让新集号从「现有最大集号」往后排，因此本方法里所有依赖
           「本次导入集号」的判断（分镜落库的幕映射）都要用**加了偏移的集号**，见下方 ② 段。 */
        boolean appendEpisodes = targetIsExistingProject;
        /* [v163-需求2] 记录「本次导入前的最大集号」——persistParsed 之后的 ② 段要靠它把
           「本次新增的集」从旧集里筛出来（否则旧集里同名的幕会抢走分镜的 scene_id，见 ② 段注释）。 */
        int epBaseBefore = 0;
        if (appendEpisodes) {
            List<Episode> preEps = episodeMapper.selectList(new LambdaQueryWrapper<Episode>()
                    .eq(Episode::getProjectId, pid));
            for (Episode e : preEps) {
                if (e.getEpisodeNo() != null && e.getEpisodeNo() > epBaseBefore) {
                    epBaseBefore = e.getEpisodeNo();
                }
            }
        }

        // ① 落 episodes + scenes + script 快照（复用剧本导入落库链）
        List<ScriptImportService.ImportedEpisode> eps = new ArrayList<>();
        Map<Integer, List<EpSceneDraft>> byEp = new LinkedHashMap<>();
        for (EpSceneDraft s : p.scenes()) {
            byEp.computeIfAbsent(s.episodeNo(), k -> new ArrayList<>()).add(s);
        }
        for (Map.Entry<Integer, List<EpSceneDraft>> e : byEp.entrySet()) {
            List<ScriptImportService.ImportedScene> scs = new ArrayList<>();
            for (EpSceneDraft d : e.getValue()) {
                scs.add(new ScriptImportService.ImportedScene(d.sceneNo(), d.sceneTitle(),
                        d.dayNight(), d.indoorOutdoor(), new ArrayList<>(d.chars()),
                        new ArrayList<>(d.props()), d.content(), new ArrayList<>()));
            }
            String epTitle = e.getValue().get(0).episodeTitle();
            eps.add(new ScriptImportService.ImportedEpisode(e.getKey(),
                    epTitle == null || epTitle.isBlank() ? ("第" + e.getKey() + "集") : epTitle,
                    scs, new ArrayList<>()));
        }
        String snapshot = buildSnapshot(p);
        /* [v162d] 用户优化点2：「导入视频的时候自动新建资产的同时，然后自动生成资产图片」。
           原先这里传 autoAssets=false（注释理由是「拆解已有资产清单」），但后果是**只建了空的草稿资产、
           永远不出图**，用户进资产库看到的全是没有封面的空壳。
           现改为两步走，并把顺序调整为「先建资产草稿 → 再触发生图」：
             ① 先把拆解出的资产落成草稿行（原 ③ 段，原本在 persistParsed 之后）；
             ② 把同一份清单作为 candidates 传给 schedule 开启生图。
           ⚠️ **顺序是关键**：`schedule` 内部会 `tryResume` 在后台线程立刻跑 `generateOneImage`，
           它按「同项目 + 同名 + 同 kind」查已有资产来决定复用还是新建（AssetGenService v137 去重）。
           若资产行还没落库就先触发生图，会先建出新资产行，随后 ① 的 `existsAsset` 检查又插一条
           → **同名资产重复两行**。先建后触发则天然复用同一行（图回写进该行 + asset_images 历史）。
           ⚠️ 按 (kind, name) 去重后再喂给 schedule：同一资产在拆解结果里出现多次时，
           若原样传下去会生成多个 task item → **同一张图重复扣费**。
           ⚠️ desc 用 `promptImage` 优先：那是视觉模型给的画面提示词，比 description 更贴图；
           两者都空才回落到名称。 */
        List<Dtos.BatchCandidate> reverseCandidates = new ArrayList<>();
        Map<String, Boolean> seedKeys = new LinkedHashMap<>();
        /* 资产行时间戳：不能复用下方 shots 段才声明的 `now`（作用域在后面，前面引用会编译不过） */
        Date assetNow = new Date();
        for (AssetDraft a : p.assets()) {
            String k = normalizeKind(a.kind());
            String fullName = slice(nz(a.name(), "未命名"), 60);
            String d = nz(a.promptImage(), nz(a.description(), a.name() == null ? "未命名" : a.name()));
            /* 同一 (kind, name) 只处理一次：既避免重复插资产行，也避免重复计费的 task item */
            String key = k + "\u0000" + fullName;
            if (seedKeys.putIfAbsent(key, Boolean.TRUE) != null) {
                continue;
            }
            if (!existsAsset(pid, k, fullName)) {
                Asset seed = new Asset();
                seed.setId(Secure.uuid());
                seed.setProjectId(pid);
                seed.setKind(k);
                seed.setName(fullName);
                seed.setDescription(slice(d, 1000));
                seed.setImageUrl("");
                seed.setStatus("pending");
                seed.setUserId(user.id());
                seed.setVisibility("private");
                seed.setPublicStatus("private");
                /* [v162e-3] 自动链路（视频拆解）产出的资产默认 **approved**：
                   用户口径「自动生成的资产全部默认已批准」，不区分类型。
                   此处先落空壳行、真正的图由随后的 AssetGenService 批量生成补上并把资产置 approved；
                   提前置 approved 是为了「图还没出来时资产卡片也处于已批准态」，不出现 draft→approved 闪变。 */
                seed.setReviewStatus("approved");
                seed.setCreatedAt(assetNow);
                assetMapper.insert(seed);
            }
            reverseCandidates.add(new Dtos.BatchCandidate(k, slice(nz(a.name(), "未命名"), 40), slice(d, 500)));
        }
        scriptImport.persistParsed(user, pid, new ScriptImportService.Parsed(eps, new ArrayList<>()),
                "video-reverse", p.title() == null ? "视频拆解" : p.title(), snapshot, true,
                reverseCandidates, appendEpisodes);

        // ② 落 shots（映射到 scene_id：按 sceneNo 找本项目的幕）
        /* [v163-需求2] ⚠️ 追加模式下必须**只在本集范围内**找幕。
           原实现「selectList(该项目的全部幕) + sceneNo 首次出现即占位（putIfAbsent）」，
           在挂到已有项目时会命中**旧集**里同号幕（sceneNo 都是 1、2、3…），
           于是新导入的分镜被挂到旧集的分镜下 —— 表现在前端就是「新集是空的、旧集多出一批分镜」。
           修正：追加时先把 episodeNo > epBaseBefore 的「本次新增集」id 捞出来，只在这些集下建 sceneNo 映射。 */
        List<Episode> epRows = episodeMapper.selectList(new LambdaQueryWrapper<Episode>()
                .eq(Episode::getProjectId, pid));
        List<String> epIds = new ArrayList<>();
        for (Episode e : epRows) {
            int no = e.getEpisodeNo() == null ? 0 : e.getEpisodeNo();
            if (appendEpisodes && no <= epBaseBefore) {
                continue;   /* 旧集：不参与本次分镜的幕映射 */
            }
            epIds.add(e.getId());
        }
        Map<Integer, String> sceneIdByNo = new LinkedHashMap<>();
        if (!epIds.isEmpty()) {
            List<Scene> scenes = sceneMapper.selectList(
                    new LambdaQueryWrapper<Scene>().in(Scene::getEpisodeId, epIds));
            for (Scene s : scenes) {
                sceneIdByNo.putIfAbsent(s.getSceneNo(), s.getId());
            }
        }
        Date now = new Date();
        int seq = 0;
        /* [v162] 视频拆解改为「分镜 → 镜头」两级落库（判定规则详见 groupShots() 上方长注释）：
             - 15s 以内 → 1 个分镜 + N 个镜头；
             - 超 15s → 大模型给几个切点就拆几个分镜，各自带自己的镜头。
           每个分镜写 1 行 shots，其镜头逐条写进 shot_lenses。 */
        List<ShotGroupDraft> groups = groupShots(p.shots(), p.durationMs());
        int lensTotal = 0;
        for (ShotGroupDraft g : groups) {
            seq++;
            Shot row = new Shot();
            row.setId(Secure.uuid());
            row.setProjectId(pid);
            row.setSceneId(sceneIdByNo.get(parseSceneNo(g.sceneNo())));
            row.setUserId(user.id());
            row.setSceneNo(g.sceneNo() == null ? "1" : g.sceneNo());
            row.setShotNo(g.shotNo() > 0 ? g.shotNo() : seq);
            /* 分镜标题取该分镜第一条（分镜边界那条）的语义化标题 */
            row.setTitle(slice(nz(g.title(), "分镜" + seq), 60));
            row.setShotSize(slice(nz(g.shotSize(), "中景"), 10));
            /* [v161] 运镜归一化（视觉理解模型返回的是自由文本，如「缓慢推进」）→
               不归一化会让前端 9 项下拉框渲染空白。见 ShotService.create() 的同类说明。 */
            row.setCameraMovement(DirectorDict.normMovement(g.cameraMovement()));
            /* 分镜描述 = 该分镜下所有镜头描述拼接（单个镜头描述覆盖不了整段分镜） */
            row.setVisualDescription(slice(nz(g.visualDescription()), 500));
            row.setMotionDescription(slice(nz(g.motionDescription()), 300));
            row.setCameraMovementDescription(slice(nz(g.cameraAngle()), 100));
            row.setCharacterAction(slice(nz(g.characterAction()), 300));
            String dlg = nz(g.dialogue());
            String narr = nz(g.narration());
            String combined = dlg.isBlank() ? narr : (narr.isBlank() ? dlg : narr + "\n" + dlg);
            row.setOriginalDialogue(slice(combined, 800));
            row.setDialogue(slice(combined, 800));
            row.setNarration("");
            row.setSubtitleText(slice(combined, 800));
            row.setPromptImage(slice(nz(g.promptImage()), 1000));
            row.setPromptVideo(slice(nz(g.promptVideo()), 1000));
            row.setTtsVoice("zh-CN-XiaoxiaoNeural");
            row.setTtsSpeed(BigDecimal.valueOf(1.0));
            int dur = g.durationSec() > 0 ? g.durationSec() : 5;
            row.setDurationSec(BigDecimal.valueOf(Math.max(1, Math.min(60, dur))));
            row.setStartCharacterState("");
            row.setEndCharacterState("");
            row.setStatus("pending");
            row.setVideoStatus("pending");
            row.setVoiceStatus("pending");
            row.setVideoProgress(0);
            row.setAssetMap("{}");
            row.setRefImages("[]");
            row.setLinkedAssets("[]");
            row.setImageUrl("");
            row.setVideoUrl("");
            row.setRefVideoUrl("");
            row.setFirstFrameUrl("");
            row.setLastFrameUrl("");
            row.setGenerationParams("{}");
            row.setCreatedAt(now);
            row.setUpdatedAt(now);
            shotMapper.insert(row);

            /* 该分镜的镜头（SH01/SH02…）—— 用户要求「放在分镜镜头里面」的落点 */
            int lensNo = 0;
            for (LensDraft l : g.lenses()) {
                ShotLens le = new ShotLens();
                le.setId(Secure.uuid());
                le.setShotId(row.getId());
                le.setProjectId(pid);
                le.setLensNo(++lensNo);
                le.setTitle(slice(nz(l.title(), "镜头" + lensNo), 120));
                le.setShotSize(slice(DirectorDict.normShotSize(nz(l.shotSize(), "中景")), 32));
                le.setCameraPosition(slice(DirectorDict.normAngle(nz(l.cameraAngle(), "平视")), 255));
                le.setCameraMovement(slice(DirectorDict.normMovement(nz(l.cameraMovement(), "固定")), 64));
                le.setMood("");
                le.setCameraDescription(slice(nz(l.description()), 1000));
                le.setCharacterAction(slice(nz(l.characterAction()), 1000));
                le.setOriginalDialogue(slice(nz(l.dialogue()), 1000));
                le.setNarration("");
                le.setDurationSec(BigDecimal.valueOf(Math.max(1, l.durationSec())));
                /* [v162] 分镜内起始秒（V14 新增列，实体新增 startSec 字段） */
                le.setStartSec(BigDecimal.valueOf(Math.max(0, l.startSec())));
                /* [v154 导演表] 与 ShotLensService.create() 同款默认值，避免校验判空违规 */
                le.setAxis("-");
                le.setBeat("推进");
                le.setSoundDesign("环境声");
                le.setCreatedAt(now);
                le.setUpdatedAt(now);
                shotLensMapper.insert(le);
                lensTotal++;
            }
        }

        // ③ assets 已在 persistParsed 之前落库（见上方 [v162d] 注释：必须先建行再生图，
        //    否则 generateOneImage 的「同项目+同名+同 kind」去重查不到行，会与这里插成两条）。
        //    ⚠️ 这里**不能**用「项目资产总数」当返回体：挂到已有项目时会把该项目原有的资产也算进去，
        //    前端会看到「本次拆出 3 个资产」却显示 12 个。口径固定为「本次清单去重后的条数」。
        int assetCount = reverseCandidates.size();
        st.projectId = pid;
        st.status = "committed";
        st.stage = "已导入";
        // [B6-fix] scenes 变量在 if 块作用域内，此处改用 preview 的幕数量
        log.info("[B6] 拆解落库完成 project={} 集={} 幕={} 分镜={} 镜头={} 资产={}",
                pid, eps.size(), p.scenes().size(), groups.size(), lensTotal, assetCount);

        /* [v163-需求4] 一键生成：落库后按用户选的终点阶段接一条生成流水线。
           起点固定 asset（拆解已把 剧本/幕/分镜/镜头/资产 全部落库，无需重跑 storyboard/lens）；
           失败**不阻断导入** —— 剧本与分镜已经写好了，流水线只是「顺手多跑一步」，
           不能因为起流水线失败就抛异常让用户以为整单导入失败。 */
        String episodeId = null;
        String pipelineId = null;
        if (autoLastStage != null && !autoLastStage.isBlank()) {
            List<Episode> newEps = episodeMapper.selectList(new LambdaQueryWrapper<Episode>()
                    .eq(Episode::getProjectId, pid)
                    .orderByDesc(Episode::getEpisodeNo));
            if (!newEps.isEmpty()) {
                episodeId = newEps.get(0).getId();   /* 本次导入的最新一集（追加模式下即新集） */
            }
            try {
                Dtos.PipelineDto dto = pipelineService.create(user, new Dtos.PipelineCreateReq(
                        pid,
                        episodeId,
                        /* 分镜生成参数：8 项（targetDuration / dialogueSpeed / shotAvg / shotMax /
                           lensAvg / lensMax / shotCountLimit / customShotCount）——起点非 storyboard，
                           这些一律用不到，传 null 走后端默认值。 */
                        null, null, null, null, null, null, null, null,
                        null,                                             /* model：提示词提取用默认 chat 模型 */
                        null,                                             /* prompt：自定义分镜提示词，用不到 */
                        autoVideoModel, autoResolution,
                        autoLastStage,
                        "asset",
                        /* 终点=compose 时后端必然组装；其余情况不额外勾选（保持与分镜管理同口径） */
                        null, null));
                pipelineId = dto.id();
                st.pipelineId = pipelineId;
                log.info("[v163] 视频拆解一键生成已起流程 pipeline={} project={} episode={} lastStage={}",
                        pipelineId, pid, episodeId, autoLastStage);
            } catch (Exception e) {
                log.warn("[v163] 视频拆解一键生成起流程失败（导入本身已成功）: {}", e.toString());
            }
        }
        /* [v162] CommitResult 的 shots 字段语义改为「落库的分镜条数」（原先是模型返回的平铺条目数） */
        return new CommitResult(pid, eps.size(), p.scenes().size(), groups.size(), assetCount,
                episodeId, pipelineId);
    }

    /* ---------------- 主流程（后台线程） ---------------- */

    /** [v164] 拆解阶段推进：同时写内存态与 script_tasks（任务中心读后者）。
     *
     *  <p>顺带做**取消检查**：返回 true 表示用户已取消，工作线程应立即收工。
     *  把「推进 + 取消检查」合成一个动作，是为了避免漏检 —— 拆解链路上有 10 个阶段点位，
     *  如果每个点位都要调用方记得单独加一行取消判断，早晚会漏掉某处（改前就没有任何取消检查）。 */
    private boolean stage(TaskState st, String taskId, String step, int progress) {
        if (isReverseCancelled(taskId)) {
            return true;
        }
        st.stage = step;
        st.progress = progress;
        syncTask(taskId, step, progress, null, null);
        return false;
    }

    private void runPreview(String taskId, String link, Path uploadedVideo, String label) {
        TaskState st = tasks.get(taskId);
        if (st == null) {
            return;
        }
        Path work = null;
        long t0 = System.currentTimeMillis();
        String videoArgForCleanup = null;
        try {
            /* [v164] 开工前先确认没被取消（用户可能在排队期间就点了取消） */
            if (isReverseCancelled(taskId)) {
                st.status = "cancelled";
                st.stage = "已取消";
                log.info("[v164] 拆解任务在开跑前已被取消 task={}", taskId);
                return;
            }
            Path video;
            String title;
            String author;
            Integer durationMs;
            String coverUrl = null;
            if (uploadedVideo != null) {
                if (stage(st, taskId, "读取上传视频", 10)) { return; }
                video = uploadedVideo;
                title = stripExt(label);
                author = "";
                durationMs = (int) probeDurationMs(video);
            } else {
                if (stage(st, taskId, "解析抖音链接", 10)) { return; }
                DouyinLinkResolver.Resolved r = douyin.resolve(link);
                title = r.title();
                author = r.author();
                durationMs = r.durationMs() == null ? 0 : r.durationMs().intValue();
                if (stage(st, taskId, "下载视频", 22)) { return; }
                video = douyin.download(r, MAX_DOWNLOAD_MB);
                st.tmpVideo = video;
                if (durationMs <= 0) {
                    durationMs = (int) probeDurationMs(video);
                }
            }
            if (durationMs <= 0) {
                durationMs = 15000; // 兜底，避免除零
            }

            /* [v157] 主路径 = 原生视频理解（不再抽帧）
             *
             * 为什么换掉抽帧（2026-10-12 实测）：通道本来就收原生视频，
             * 同一条 14s 片子——原生视频拆出 8 个分镜、startSec 精确对上剪辑点；
             * 抽帧 6 张只拆出 6 个、时间码全挤在前 6 秒（帧被标成「第 N 秒」，模型只能顺着标签编）。
             * 抽帧保留为兜底（存储不可公网访问 / 视频过大 / 原生调用失败）。
             *
             * [v174-需求6] 🔴 长视频改为「按目标视频模型单段时长切片 → 逐段理解 → 合并」。
             * 用户报「长视频拆解失败」，根因是**一次性把整条长片送模型**：上行体积大、
             * 单次理解跨度长（8api 在大请求下会间歇 502，库里已留 5 条超时记录），
             * 且模型对长片的时间轴切分本就不稳。切片后每段的体积与时长都受控。
             * 段长口径：seedance2.0 → 15s / seedance2.5 → 30s（读 model_catalog.max_duration，
             * 与视频生成的时长上限同源）；**不做视频 / 未选模型时默认 15s**。
             * 各段结果按时间偏移合并到**同一集**（一个视频 = 一个故事）。 */
            int segSec = segmentSecondsFor(st.commitCtx);
            long segMs = segSec * 1000L;
            boolean segmented = durationMs > segMs + SEGMENT_TAIL_TOLERANCE_MS;
            /* coverUrl 复用本方法开头已声明的同名变量（原 [v157] 逻辑就在用） */
            Preview preview = null;

            if (segmented) {
                /* 原片先转存：① 用户明确要求源视频永久保留；② 作为 sourceVideoUrl 与整段兜底基准 */
                videoArgForCleanup = resolveNativeVideoArg(video, taskId, durationMs, "");
                if (stage(st, taskId, "转存预览封面", 32)) { return; }
                coverUrl = extractAndSaveCover(video, taskId);
                if (stage(st, taskId, "按 " + segSec + " 秒切分视频", 42)) { return; }
                work = Files.createTempDirectory("vrev_" + taskId.substring(0, 8));
                List<Segment> segs = splitVideo(video, durationMs, segSec, work);
                if (segs.size() <= 1) {
                    /* 切不出多段（源文件异常等）→ 退回整段路径，不阻断任务 */
                    log.warn("[v174] 分段结果不足 2 段，回退整段拆解 task={} 段数={}", taskId, segs.size());
                } else {
                    List<Preview> parts = new ArrayList<>();
                    for (int i = 0; i < segs.size(); i++) {
                        Segment sg = segs.get(i);
                        int pFrom = 48 + (int) (38.0 * i / segs.size());
                        Preview part = understandOneVideo(st, taskId, sg.path(), sg.durationMs(),
                                title, author, coverUrl, null,
                                "AI 正在拆解第 " + (i + 1) + "/" + segs.size() + " 段视频",
                                "_p" + (i + 1), pFrom);
                        if (part == null) {
                            /* 用户取消（协作式取消）：已完成的段结果不落库，直接结束 */
                            st.status = "cancelled";
                            st.stage = "已取消";
                            st.progress = 100;
                            log.info("[v174] 分段拆解被取消 task={} 已完成 {}/{} 段", taskId, i, segs.size());
                            return;
                        }
                        parts.add(part);
                    }
                    if (stage(st, taskId, "合并分段拆解结果", 88)) { return; }
                    preview = mergePreviews(parts, title, durationMs, coverUrl,
                            sourceUrlOf(videoArgForCleanup, link));
                }
            }

            if (preview == null) {
                /* ---- 整段路径（未达分段阈值 / 分段失败时走这里；原 [v157] 逻辑）---- */
                ModelProvider provider = vision.pickProvider();
                String modelName = vision.fallbackModelName();
                if (provider == null || nz(provider.getApiKey()).isBlank()) {
                    throw new IllegalStateException("没有可用的视觉模型供应商（请在后台配置模型供应商 API Key）");
                }

                if (stage(st, taskId, "上传视频到识别通道", 38)) { return; }
                String videoArg = resolveNativeVideoArg(video, taskId, durationMs);
                boolean useNative = videoArg != null && !videoArg.isBlank();
                videoArgForCleanup = videoArg;

                VisionClient.VisionResult vr;
                if (useNative) {
                    if (stage(st, taskId, "AI 正在观看完整视频", 60)) { return; }
                    vr = vision.invokeVideo(provider, modelName, videoArg,
                            buildInstruction(title, author, durationMs, true), st.userId, taskId);
                } else {
                    vr = new VisionClient.VisionResult(false, null, null, null, null, "跳过原生视频（不可用）");
                }

                if (!vr.ok()) {
                    /* 兜底：抽帧。失败原因写进日志（前端 stage 保持友好措辞，不暴露技术细节） */
                    log.warn("[B6] 原生视频路径不可用，回退抽帧。原因={}", vr.error());
                    if (stage(st, taskId, "抽取画面帧", 48)) { return; }
                    work = Files.createTempDirectory("vrev_" + taskId.substring(0, 8));
                    List<Path> frames = extractFrames(video, work);
                    if (frames.isEmpty()) {
                        throw new IllegalStateException("视频抽帧失败（可能不是有效视频文件）");
                    }
                    List<Path> picked = pickEvenly(frames, MAX_FRAMES);
                    List<String> labels = new ArrayList<>();
                    for (Path f : picked) {
                        labels.add(frameLabel(f, durationMs));
                    }
                    // 封面（首帧转存，供预览展示）
                    if (stage(st, taskId, "转存预览封面", 52)) { return; }
                    coverUrl = saveCover(picked.get(0), taskId);
                    if (stage(st, taskId, "AI 正在阅读画面", 60)) { return; }
                    vr = vision.invoke(provider, modelName, picked, labels,
                            buildInstruction(title, author, durationMs, false), st.userId, taskId);
                } else {
                    /* 原生视频路径也要封面——改用 ffmpeg 抽 1 帧（不再是「抽帧送模型」） */
                    if (stage(st, taskId, "转存预览封面", 85)) { return; }
                    coverUrl = extractAndSaveCover(video, taskId);
                }
                if (!vr.ok()) {
                    throw new IllegalStateException(vr.error() == null ? "视觉模型调用失败" : vr.error());
                }
                if (stage(st, taskId, "整理拆解结果", 92)) { return; }
                preview = parseVisionOutput(vr.content(), title, durationMs, coverUrl,
                        sourceUrlOf(videoArg, link));
            }

            /* 视觉模型已返回、用户此刻点取消：结果照样保留（钱已经花了，丢掉纯浪费），
               但任务状态落成「已取消」，且不置 done —— 与「已产出的成果保留」的既有口径一致。 */
            if (isReverseCancelled(taskId)) {
                st.preview = preview;
                st.status = "cancelled";
                st.stage = "已取消（拆解结果已保留）";
                st.progress = 100;
                log.info("[v164] 拆解在出结果后被用户取消，结果保留 task={}", taskId);
                return;
            }
            st.preview = preview;
            log.info("[B6] 拆解完成 task={} 耗时={}ms 模式={} 幕={} 分镜={} 资产={}",
                    taskId, System.currentTimeMillis() - t0,
                    segmented ? ("分段 " + segSec + "s/段") : "整段",
                    preview.scenes().size(), preview.shots().size(), preview.assets().size());

            /* [v165-优化点2] 🔴 拆解完成即**自动落库**，不再弹回确认框让用户点第二次。
               用户原话：「视频拆解完成之后，不需要再弹那个视频拆解的框再让用户确认，
               且视频拆解那个框的开始拆解这个按钮名称改为开始任务」。
               为什么可以放心自动落库：落库参数（项目名 / 画面比例 / 集数 / 风格 / 一键生成终点）
               是用户点「开始任务」时就在同一个弹窗里确认过的（见 TaskState.commitCtx 快照），
               所以这不是「替用户做决定」，而是用户已经做过的决定被真正执行。
               落库失败**不算拆解失败**：预览结果仍然可用，用户还能走老的「确认导入」路径
               （前端发现 status=done 且 projectId 为空时会保留确认按钮），故只记日志。 */
            if (isReverseCancelled(taskId)) {
                st.status = "cancelled";
                st.stage = "已取消（拆解结果已保留）";
                st.progress = 100;
                log.info("[v165] 拆解在自动落库前被用户取消，结果保留但不落库 task={}", taskId);
                return;
            }
            if (stage(st, taskId, "正在导入项目", 96)) { return; }
            try {
                CommitCtx ctx = st.commitCtx == null
                        ? new CommitCtx("", "", null, null, null, null, null, null, null)
                        : st.commitCtx;
                autoCommit(st, taskId, ctx);
                st.status = "committed";
                st.stage = st.pipelineId != null ? "已导入，生成已在后台运行" : "已导入";
                st.progress = 100;
                /* [v165-优化点2] 落库成功 → 任务状态写 **committed**（不是 done）：
                   前端据此区分「已导入」与「拆解完但没落库」，任务卡文案才不会继续提示
                   「待确认导入」（用户已无需确认）。script_tasks.status 是 VARCHAR(24)，
                   存量值 running/pending/done/failed/suspended 之外新增 committed 无需 DDL。
                   ⚠️ 前端 buildItems 的 status 映射把非 running/failed 一律归 done 分组，
                   故 committed 在任务中心仍显示为「已完成」，不破坏既有分组。 */
                syncTask(taskId, st.stage, 100, "committed", null);
                log.info("[v165] 拆解完成并已自动落库 task={} 项目={} 流程={}",
                        taskId, st.projectId, st.pipelineId);
            } catch (Exception ce) {
                /* 自动落库失败 → 降级为「拆解完成待确认」：预览态可用，前端仍会给出确认入口 */
                st.status = "done";
                st.stage = "拆解完成（导入失败，可手动重试）";
                st.progress = 100;
                st.error = "自动导入失败：" + (ce.getMessage() == null ? ce.toString() : ce.getMessage());
                syncTask(taskId, "拆解完成，导入待重试", 100, "done", st.error);
                log.warn("[v165] 拆解完成但自动落库失败（保留预览待用户确认）task={}: {}", taskId, ce.toString());
            }
        } catch (Exception e) {
            st.status = "failed";
            st.stage = "拆解失败";
            st.error = e.getMessage() == null ? e.toString() : e.getMessage();
            syncTask(taskId, "拆解失败", st.progress, "failed", st.error);   /* [v164] 失败原因带给任务卡 */
            log.warn("[B6] 拆解失败 task={}: {}", taskId, e.toString());
        } finally {
            if (work != null) {
                deleteQuietly(work);
            }
            /* [v172-优化点4] 🔴 用户明确要求：「把视频链接解析之后，把视频存储到 minio，不要删除掉」。
               旧行为（[v157]）是拆解一结束就把转存的源视频删掉（当时理由：上游已下载完、留着白占存储）。
               但现在源视频本身就是交付物的一部分 —— 用户要拿它做后续参考、回看、复用，
               删掉等于「导入完就找不到了」，与「导入视频」的直觉不符。
               故改为**永久保留**；对象路径含 taskId，天然可按任务溯源。
               ⚠️ 只在对象确实是本存储的 reverse 转存对象时才记日志（判断见 keepNativeSource）。 */
            keepNativeSource(videoArgForCleanup, taskId);
        }
    }

    /**
     * [v172-优化点4] 保留 MinIO 上转存的**源视频**（不再删除）。
     *
     * <p><b>用户需求原话</b>：「把视频链接解析之后，把视频存储到 minlo，不要删除掉」。
     *
     * <p>为什么值得保留：① 用户导入视频后想回看/复用原片是很自然的诉求；
     * ② 拆解出的分镜要拿来「重制」，原片是唯一的时间码与画面基准；
     * ③ 对象路径含 taskId，天然可按任务溯源，不必额外建表。
     *
     * <p>只读校验不写库：日志里记下最终公网 URL，便于后续在 MinIO 控制台按前缀检索。
     */
    private void keepNativeSource(String videoArg, String taskId) {
        if (videoArg == null || !videoArg.contains("/videos/reverse/")) {
            /* 内联 base64 或非本存储的直链：没有需要保留的对象，静默跳过 */
            return;
        }
        log.info("[v172] 源视频已永久保存在 MinIO（不再删除）task={} url={}", taskId, videoArg);
    }

    /* ============ [v174-需求6] 长视频分段拆解：切片 / 逐段理解 / 合并 ============ */

    /** 一段切片：临时文件 + 它在整片中的起始毫秒 + 该段实际时长 */
    private record Segment(Path path, long startMs, long durationMs) {
    }

    /**
     * [v174-需求6] 决定「单段拆解时长（秒）」。
     *
     * <p>用户口径：拆解时按**用户选择用来生成视频的那个模型**的单段时长切 ——
     * seedance2.0 → 15s、seedance2.5 → 30s，以后台模型配置（{@code model_catalog.max_duration}）为准；
     * **用户不生成视频 / 没选模型时默认 15s**。
     *
     * <p>复用 {@link ModelGatewayService#videoMaxDurationSec} 的同一套口径（配置优先、否则按模型族回退），
     * 避免本项目出现「第二份 15/30 规则」日后慢慢走偏。
     */
    private int segmentSecondsFor(CommitCtx ctx) {
        String code = ctx == null ? "" : nz(ctx.autoVideoModel()).trim();
        if (code.isEmpty()) {
            return DEFAULT_SEGMENT_SEC;
        }
        ModelCatalog row = null;
        try {
            row = catalogMapper.selectOne(new LambdaQueryWrapper<ModelCatalog>()
                    .eq(ModelCatalog::getModelCode, code).last("limit 1"));
        } catch (Exception e) {
            log.warn("[v174] 查目标视频模型失败，段长回退默认 {}s code={} err={}",
                    DEFAULT_SEGMENT_SEC, code, e.toString());
        }
        int sec = ModelGatewayService.videoMaxDurationSec(row);
        return Math.max(SEGMENT_SEC_MIN, Math.min(SEGMENT_SEC_MAX, sec));
    }

    /**
     * [v174-需求6] 把原片按固定段长切成多段，落到临时目录。
     *
     * <p>为什么**重编码**而不是 {@code -c copy}：`-c copy` 只能从关键帧起切，
     * 实际段起点会早于请求的秒数（误差 = GOP 长度，可达数秒），逐段累加后整片时间轴会漂移；
     * 而合并后的 startSec 正是分镜要用的时间码。重编码可保证段边界精确、每段首帧都是关键帧，
     * 上游模型解析也更稳。代价是转码耗时（veryfast/crf28 约为原片时长的 0.3~0.6 倍），
     * 相对一次视觉理解（几十秒）完全可以接受。
     *
     * <p>`-map 0:a?` 的问号让「无音轨视频」不报错（AI 生成的视频大多没有音轨）。
     */
    private List<Segment> splitVideo(Path src, long totalMs, int segmentSec, Path workDir) throws Exception {
        List<Segment> out = new ArrayList<>();
        long segMs = segmentSec * 1000L;
        int idx = 0;
        for (long start = 0; start < totalMs; start += segMs) {
            long dur = Math.min(segMs, totalMs - start);
            /* 末尾残片太短（<1.2s）不值得单独理解一次，直接并入上一段（少一次模型调用） */
            if (dur < 1200 && !out.isEmpty()) {
                break;
            }
            Path dst = workDir.resolve(String.format("seg_%02d.mp4", ++idx));
            List<String> cmd = new ArrayList<>(List.of(ffmpegBin, "-nostdin", "-y",
                    "-ss", String.format(java.util.Locale.ROOT, "%.3f", start / 1000.0),
                    "-i", src.toAbsolutePath().toString(),
                    "-t", String.format(java.util.Locale.ROOT, "%.3f", dur / 1000.0),
                    "-map", "0:v:0", "-map", "0:a?",
                    "-c:v", "libx264", "-preset", "veryfast", "-crf", "28",
                    "-c:a", "aac", "-b:a", "64k",
                    "-movflags", "+faststart",
                    dst.toAbsolutePath().toString()));
            runProcess(cmd, 600, "视频切片");
            long actual = probeDurationMs(dst);
            if (actual <= 0) {
                actual = dur;
            }
            out.add(new Segment(dst, start, actual));
        }
        log.info("[v174] 视频切片完成 总时长={}ms 段长={}s 实际段数={}", totalMs, segmentSec, out.size());
        return out;
    }

    /**
     * [v174-需求6] 对**一个视频文件**做一次视觉理解（原生视频优先，失败回退抽帧）。
     *
     * <p>抽成独立方法的目的：分段路径的每一段与整段路径共用同一套兜底逻辑。
     *
     * @param coverUrl     已生成的封面（null / 空 → 本方法按需生成；分段路径由调用方传原片封面）
     * @param srcKeySuffix 转存对象名后缀（分段用 "_p1/_p2…" 避免各段互相覆盖）
     * @param stageText    阶段文案（分段时带「第 i/N 段」）
     * @param progressFrom 该段占用的进度起点
     * @return 解析后的 Preview；**null = 任务已被用户取消**（调用方需立即结束）
     */
    private Preview understandOneVideo(TaskState st, String taskId, Path video, long durationMs,
                                       String title, String author, String coverUrl, String sourceUrl,
                                       String stageText, String srcKeySuffix, int progressFrom) {
        ModelProvider provider = vision.pickProvider();
        String modelName = vision.fallbackModelName();
        if (provider == null || nz(provider.getApiKey()).isBlank()) {
            throw new IllegalStateException("没有可用的视觉模型供应商（请在后台配置模型供应商 API Key）");
        }
        if (stage(st, taskId, stageText, progressFrom)) {
            return null;   // 已取消
        }
        String cover = coverUrl;
        String videoArg = resolveNativeVideoArg(video, taskId, (int) durationMs, srcKeySuffix);
        boolean useNative = videoArg != null && !videoArg.isBlank();

        VisionClient.VisionResult vr;
        if (useNative) {
            vr = vision.invokeVideo(provider, modelName, videoArg,
                    buildInstruction(title, author, (int) durationMs, true), st.userId, taskId);
        } else {
            vr = new VisionClient.VisionResult(false, null, null, null, null, "跳过原生视频（不可用）");
        }

        if (!vr.ok()) {
            log.warn("[v174] 该段原生视频不可用，回退抽帧。原因={}", vr.error());
            Path frameDir = null;
            try {
                frameDir = Files.createTempDirectory("vrevf_" + taskId.substring(0, 8));
                List<Path> frames = extractFrames(video, frameDir);
                if (frames.isEmpty()) {
                    throw new IllegalStateException("视频抽帧失败（可能不是有效视频文件）");
                }
                List<Path> picked = pickEvenly(frames, MAX_FRAMES);
                List<String> labels = new ArrayList<>();
                for (Path f : picked) {
                    labels.add(frameLabel(f, (int) durationMs));
                }
                if (cover == null || cover.isBlank()) {
                    cover = saveCover(picked.get(0), taskId);
                }
                vr = vision.invoke(provider, modelName, picked, labels,
                        buildInstruction(title, author, (int) durationMs, false), st.userId, taskId);
            } catch (Exception fe) {
                /* 抽帧是 checklist 里的兜底路径，失败原因包装成 IllegalStateException 交给上层统一收口 */
                throw new IllegalStateException(fe.getMessage() == null ? fe.toString() : fe.getMessage());
            } finally {
                if (frameDir != null) {
                    deleteQuietly(frameDir);
                }
            }
        } else if (cover == null || cover.isBlank()) {
            cover = extractAndSaveCover(video, taskId);
        }
        if (!vr.ok()) {
            throw new IllegalStateException(vr.error() == null ? "视觉模型调用失败" : vr.error());
        }
        return parseVisionOutput(vr.content(), title, (int) durationMs, cover, sourceUrl);
    }

    /**
     * [v174-需求6] 把各分段的拆解结果合并成一份完整 Preview（落库口径 = **一个视频合并到同一集**）。
     *
     * <p>合并规则：
     * <ul>
     *   <li><b>幕</b>：各段按顺序拼接，场景号全局连续重新编号（episodeNo 保持各段返回值 = 同一集）；</li>
     *   <li><b>分镜</b>：各段 shots 按顺序拼接，{@code startSec} 加上「该段之前的累计时长」
     *       折算回整片时间轴；shotNo / groupNo 全局重新编号，
     *       避免不同段出现相同 groupNo 被落库逻辑误判成同一分镜；</li>
     *   <li>某段**完全没给 groupNo**（模型退化输出）→ 该段整体算**一个分镜**
     *       （与「单段 = 1 分镜 N 镜头」的既有口径一致，而不是每条镜头一个分镜）；</li>
     *   <li><b>资产</b>：按 kind + name 去重合并（不同段常重复提到同一角色/道具）。</li>
     * </ul>
     * 标题/简介/风格取第一段（同一部片子的整体描述），hasDialogue/hasNarration 取各段的或值。
     */
    private Preview mergePreviews(List<Preview> parts, String fallbackTitle, long totalMs,
                                  String coverUrl, String sourceUrl) {
        if (parts == null || parts.isEmpty()) {
            throw new IllegalStateException("分段拆解没有产出任何结果");
        }
        Preview first = parts.get(0);
        List<EpSceneDraft> scenes = new ArrayList<>();
        List<ShotDraft> shots = new ArrayList<>();
        Map<String, AssetDraft> assetMap = new LinkedHashMap<>();
        int sceneSeq = 0;
        int groupSeq = 0;
        int shotSeq = 0;
        long offsetMs = 0;
        boolean hasDialogue = false;
        boolean hasNarration = false;

        for (Preview p : parts) {
            hasDialogue = hasDialogue || p.hasDialogue();
            hasNarration = hasNarration || p.hasNarration();
            for (EpSceneDraft sc : p.scenes()) {
                scenes.add(new EpSceneDraft(sc.episodeNo(), sc.episodeTitle(), ++sceneSeq, sc.sceneTitle(),
                        sc.dayNight(), sc.indoorOutdoor(), sc.content(), sc.chars(), sc.props()));
            }
            boolean anyGroup = p.shots().stream().anyMatch(s -> s.groupNo() > 0);
            int fallbackGroup = ++groupSeq;   // 本段默认分镜号（模型未给分组 → 整段算一个分镜）
            Map<Integer, Integer> gmap = new LinkedHashMap<>();
            int offsetSec = (int) (offsetMs / 1000);
            for (ShotDraft s : p.shots()) {
                int gg;
                if (anyGroup && s.groupNo() > 0) {
                    Integer cached = gmap.get(s.groupNo());
                    if (cached == null) {
                        gg = ++groupSeq;
                        gmap.put(s.groupNo(), gg);
                    } else {
                        gg = cached;
                    }
                } else {
                    gg = fallbackGroup;
                }
                shots.add(new ShotDraft(++shotSeq, s.sceneNo(), s.startSec() + offsetSec, s.durationSec(),
                        s.title(), s.shotSize(), s.cameraAngle(), s.cameraMovement(),
                        s.visualDescription(), s.motionDescription(), s.characterAction(),
                        s.promptImage(), s.promptVideo(), s.dialogue(), s.narration(), gg));
            }
            for (AssetDraft a : p.assets()) {
                assetMap.putIfAbsent(nz(a.kind()) + "\u0000" + nz(a.name()), a);
            }
            offsetMs += Math.max(0, p.durationMs());
        }
        log.info("[v174] 分段结果合并：段数={} 幕={} 镜头={} 资产={}",
                parts.size(), scenes.size(), shots.size(), assetMap.size());
        String useTitle = (first.title() == null || first.title().isBlank()) ? fallbackTitle : first.title();
        return new Preview(useTitle, first.logline(), first.videoType(), first.summary(), first.visualStyle(),
                hasDialogue, hasNarration, (int) totalMs, coverUrl, sourceUrl,
                scenes, shots, new ArrayList<>(assetMap.values()));
    }

    /**
     * [v172-优化点4] 求「源视频引用」写进预览结果（前端「源视频」链接、后续复用）。
     *
     * <p>优先级：① **本存储的 MinIO 公网对象 URL**（真正可播放、永久保留的原片）
     * → ② 抖音分享链接（没有转存对象时的兜底，至少能让用户回到原作品）。
     *
     * <p>为什么要区分：旧实现无条件写抖音链接，用户点「源视频」还得跳回抖音（可能已失效）；
     * 现在优先给 MinIO 直链，是**真正属于本平台、永久可用**的原片地址。
     */
    private static String sourceUrlOf(String videoArg, String link) {
        if (videoArg != null && videoArg.contains("/videos/reverse/")) {
            return videoArg;
        }
        return link == null ? "" : link;
    }

    /* ---------------- 抽帧（兜底路径 + 封面） ---------------- */

    /**
     * [v157] 求「喂给原生视频通道」的视频引用。
     *
     * <p>优先级：① 公网可达 URL（内含 MinIO 转存）→ ② 小体积 base64 内联 → ③ null（调用方回退抽帧）。
     *
     * <p>为什么本地上传路径不直接读文件：上传的视频落在本机临时目录（`java.io.tmpdir`），
     * 云端模型**无法下载 localhost**，必须转存到对象存储拿公网 URL；转存失败再退 base64。
     */
    private String resolveNativeVideoArg(Path video, String taskId, int durationMs) {
        return resolveNativeVideoArg(video, taskId, durationMs, "");
    }

    /**
     * [v174-需求6] 带 key 后缀的重载：分段拆解时每一段都要单独转存一次，
     * 若共用 `{taskId}_src.mp4` 会**互相覆盖**（MinIO 同名 put 是覆盖写），最终只剩最后一段。
     * 故分段时传 `_p1/_p2…` 作为后缀区分对象。
     */
    private String resolveNativeVideoArg(Path video, String taskId, int durationMs, String keySuffix) {
        if (video == null || !Files.isRegularFile(video)) {
            return null;
        }
        // ① 先试公网 URL：本地路径必转存；http 链接直接判断是否公网可达
        try {
            String s = video.toString();
            String publicUrl;
            if (s.startsWith("http://") || s.startsWith("https://")) {
                publicUrl = s;
            } else {
                byte[] data = Files.readAllBytes(video);
                publicUrl = storage.put("videos/reverse/" + taskId + nz(keySuffix) + "_src.mp4", data, "video/mp4");
            }
            if (publicUrl != null && isPubliclyFetchable(publicUrl)) {
                log.info("[B6] 原生视频走公网 URL: {}", publicUrl);
                return publicUrl;
            }
            log.warn("[B6] 视频 URL 非公网可fetch，尝试 base64 内联: {}", publicUrl);
        } catch (Exception e) {
            log.warn("[B6] 视频转存失败，尝试 base64 内联: {}", VisionClient.describeErr(e));
        }
        // ② 小体积 → base64 内联
        try {
            long size = Files.size(video);
            if (size > (long) MAX_INLINE_BASE64_MB * 1024 * 1024) {
                log.warn("[B6] 视频 {}/MB 超过内联上限 {}/MB，回退抽帧", size / 1048576, MAX_INLINE_BASE64_MB);
                return null;
            }
            byte[] data = Files.readAllBytes(video);
            String b64 = java.util.Base64.getEncoder().encodeToString(data);
            log.info("[B6] 原生视频走 base64 内联（{} MB → {} MB）", size / 1048576, b64.length() / 1048576);
            return "data:video/mp4;base64," + b64;
        } catch (Exception e) {
            log.warn("[B6] base64 内联失败，回退抽帧: {}", VisionClient.describeErr(e));
            return null;
        }
    }

    /**
     * [v157] 探一次 URL 是否公网可达（模型侧能下载）。
     * 用 HEAD，405/501 回落 GET——有些 CDN 不支持 HEAD（踩过：picsum 会 405）。
     */
    private boolean isPubliclyFetchable(String url) {
        if (url == null || url.isBlank()) {
            return false;
        }
        String host = java.net.URI.create(url).getHost();
        // localhost / 内网地址模型一定拉不到，直接否掉
        if (host == null || host.equals("localhost") || host.equals("127.0.0.1")
                || host.startsWith("192.168.") || host.startsWith("10.") || host.startsWith("172.")) {
            return false;
        }
        try {
            java.net.http.HttpClient http = java.net.http.HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(8))
                    .followRedirects(java.net.http.HttpClient.Redirect.NORMAL)
                    .build();
            java.net.http.HttpRequest head = java.net.http.HttpRequest.newBuilder(java.net.URI.create(url))
                    .timeout(Duration.ofSeconds(12)).method("HEAD",
                            java.net.http.HttpRequest.BodyPublishers.noBody()).build();
            int code = http.send(head, java.net.http.HttpResponse.BodyHandlers.discarding()).statusCode();
            if (code >= 200 && code < 300) {
                return true;
            }
            if (code == 405 || code == 501) {
                java.net.http.HttpRequest get = java.net.http.HttpRequest.newBuilder(java.net.URI.create(url))
                        .timeout(Duration.ofSeconds(15)).GET().build();
                int g = http.send(get, java.net.http.HttpResponse.BodyHandlers.discarding()).statusCode();
                return g >= 200 && g < 300;
            }
            return false;
        } catch (Exception e) {
            log.warn("[B6] 可达性探测失败 url={} err={}", url, VisionClient.describeErr(e));
            return false;
        }
    }

    /** [v157] 抽 1 帧当封面并转存；失败返回 null（不阻断主流程） */
    private String extractAndSaveCover(Path video, String taskId) {
        Path dir = null;
        try {
            dir = Files.createTempDirectory("vrev_cov_" + taskId.substring(0, 8));
            Path out = dir.resolve("cover.jpg");
            runProcess(List.of(ffmpegBin, "-nostdin", "-y", "-i", video.toString(),
                    "-vf", "fps=1", "-frames:v", "1", "-q:v", "3", out.toString()), 60, "抽封面");
            if (Files.isRegularFile(out)) {
                byte[] cover = Files.readAllBytes(out);
                return storage.put("videos/reverse/" + taskId + "_cover.jpg", cover, "image/jpeg");
            }
        } catch (Exception e) {
            log.warn("[B6] 封面生成失败（不阻断）: {}", VisionClient.describeErr(e));
        } finally {
            if (dir != null) {
                deleteQuietly(dir);
            }
        }
        return null;
    }

    /** [v157] 把已有帧图当封面转存 */
    private String saveCover(Path frame, String taskId) {
        try {
            byte[] cover = Files.readAllBytes(frame);
            return storage.put("videos/reverse/" + taskId + "_cover.jpg", cover, "image/jpeg");
        } catch (Exception e) {
            log.warn("[B6] 封面转存失败（不阻断）: {}", VisionClient.describeErr(e));
            return null;
        }
    }

    /** ffmpeg fps=1 抽帧 → 返回按文件名排序的 jpg 列表（**兜底路径**） */
    private List<Path> extractFrames(Path video, Path outDir) throws Exception {
        Path pattern = outDir.resolve("f_%03d.jpg");
        List<String> cmd = List.of(ffmpegBin, "-nostdin", "-y", "-i", video.toString(),
                "-vf", "fps=" + FRAME_FPS, "-q:v", "3", pattern.toString());
        runProcess(cmd, 120, "抽帧");
        List<Path> frames = new ArrayList<>();
        try (var stream = Files.list(outDir)) {
            stream.filter(p -> p.getFileName().toString().startsWith("f_")
                            && p.getFileName().toString().endsWith(".jpg"))
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .forEach(frames::add);
        }
        return frames;
    }

    private static List<Path> pickEvenly(List<Path> all, int max) {
        if (all.size() <= max) {
            return all;
        }
        List<Path> out = new ArrayList<>();
        double step = all.size() / (double) max;
        for (int i = 0; i < max; i++) {
            out.add(all.get(Math.min(all.size() - 1, (int) (i * step))));
        }
        return out;
    }

    /** 由 f_003.jpg + 总时长推算该帧对应秒数（fps=1，故序号即秒） */
    private static String frameLabel(Path f, int durationMs) {
        String n = f.getFileName().toString().replaceAll("\\D", "");
        try {
            int sec = Integer.parseInt(n);
            int total = Math.max(1, durationMs / 1000);
            if (sec > total) {
                sec = total;
            }
            return "第 " + sec + " 秒";
        } catch (NumberFormatException e) {
            return "画面帧";
        }
    }

    /** ffprobe 取时长（毫秒）；失败返回 0 */
    private long probeDurationMs(Path video) {
        try {
            List<String> cmd = List.of(ffprobeBin, "-v", "error", "-show_entries", "format=duration",
                    "-of", "default=noprint_wrappers=1:nokey=1", video.toString());
            String out = runProcess(cmd, 30, "探测时长").trim();
            if (out.isEmpty()) {
                return 0;
            }
            double sec = Double.parseDouble(out.split("\\s+")[0]);
            return (long) (sec * 1000);
        } catch (Exception e) {
            log.warn("[B6] ffprobe 时长探测失败: {}", e.getMessage());
            return 0;
        }
    }

    /** 通用进程执行（stdin 关闭 + 输出后台读空 + 超时强杀），与 RenderService 同套防阻塞写法 */
    private String runProcess(List<String> cmd, int timeoutSec, String what) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        Process p = pb.start();
        try {
            p.getOutputStream().close();
        } catch (IOException ignored) {
        }
        StringBuilder sb = new StringBuilder();
        Thread reader = new Thread(() -> {
            try (var in = p.getInputStream()) {
                sb.append(new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
            } catch (IOException ignored) {
            }
        }, "reverse-proc-reader");
        reader.setDaemon(true);
        reader.start();
        boolean done = p.waitFor(timeoutSec, TimeUnit.SECONDS);
        if (!done) {
            p.destroyForcibly();
            throw new IOException(what + "超时（" + timeoutSec + "s）");
        }
        reader.join(3000);
        if (p.exitValue() != 0) {
            String tail = sb.length() > 400 ? sb.substring(sb.length() - 400) : sb.toString();
            throw new IOException(what + "失败（exit=" + p.exitValue() + "）：" + tail);
        }
        return sb.toString();
    }

    /* ---------------- 视觉输出解析 ---------------- */

    /**
     * 构造给视觉模型的指令（JSON schema 必须与 parseVisionOutput 对齐）。
     *
     * @param nativeVideo true=喂的是**完整视频**（模型能看到运镜与时间流逝，须按真实剪辑点切分镜）
     *                    false=喂的是**离散抽帧**（模型只能看到若干静帧，须提醒它别编精确时间码）
     */
    private String buildInstruction(String title, String author, int durationMs, boolean nativeVideo) {
        String head = nativeVideo
                ? "你是资深短剧分镜分析师。下面是**一条完整的短视频**（含画面与声音）以及平台元数据。\n\n"
                : "你是资深短剧分镜分析师。下面是同一条短视频按时间顺序抽取的画面帧，以及平台元数据。\n\n";
        /* [v162] 时间码规则（用户优化点3）：15s 以内 = 1 分镜 + N 镜头；超 15s = 大模型判断分镜数。
           分组靠 shots[] 里显式的 groupNo 字段（比「靠 startSec 猜边界」稳得多，见 groupShots 注释）。 */
        String timingRule = nativeVideo
                ? "3. **按视频里真实的镜头切换点切条目**：镜头一变就新起一条，每条的 startSec 必须对应真实剪辑点"
                + "（例如原片在 3s / 5s / 7s 切镜，就输出 startSec=0/3/5 这样的值），不要平均分配。\n"
                + "   ⚠️ **同时用 groupNo 标出每条属于哪个「分镜」**：\n"
                + "     · 视频**不超过 15 秒** → 整段视频算**一个分镜**，所有条目的 groupNo 都写 1\n"
                + "       （结果就是「1 个分镜 + 若干镜头」，这是最常见的情况）。\n"
                + "     · 视频**超过 15 秒** → 先判断它包含**几个分镜**（一场戏 / 一个场景段落 = 一个分镜；"
                + "换场地、换时间、换叙事段落就新起一个分镜），按顺序给 groupNo 编 1、2、3…，"
                + "**每个分镜的 groupNo 必须连续、从 1 开始**，同一分镜内的所有镜头共用同一个 groupNo。\n"
                + "   ⚠️ 每条都要写 groupNo，**不允许留空或写 0**。\n"
                + "   同时如实描述每条条目的**运镜**（推/拉/摇/移/跟/升降/环绕/固定）与**主体运动轨迹**——"
                + "这些是文生视频提示词里最关键的要素。\n"
                : "3. **如实说明画面帧的时间不精确**：你看到的是离散静帧，不要杜撰精确的时间码；"
                + "startSec/durationSec 按帧顺序粗略估算即可；把每个分镜的第一个条目的 startSec 写 0。\n"
                /* [v162] 点3 补齐：抽帧兜底路径原先**没要求 groupNo**（只有 nativeVideo 分支要求），
                   导致模型不返回该字段 → groupShots 走「groupNo 全 0 → 每条一个分镜」的旧退化分支，
                   落库后每个分镜的镜头数恒为 0，用户点开分镜看不到镜头（这正是点3 要修的现象）。
                   这里与原生视频分支对齐：同样要求按 15s 规则标 groupNo。 */
                + "   ⚠️ **同时用 groupNo 标出每条属于哪个「分镜」**：\n"
                + "     · 视频**不超过 15 秒** → 整段视频算**一个分镜**，所有条目的 groupNo 都写 1\n"
                + "       （结果就是「1 个分镜 + 若干镜头」，这是最常见的情况）。\n"
                + "     · 视频**超过 15 秒** → 先判断它包含**几个分镜**（一场戏 / 一个场景段落 = 一个分镜；"
                + "换场地、换时间、换叙事段落就新起一个分镜），按顺序给 groupNo 编 1、2、3…，"
                + "**每个分镜的 groupNo 必须连续、从 1 开始**，同一分镜内的所有镜头共用同一个 groupNo。\n"
                + "   ⚠️ 每条都要写 groupNo，**不允许留空或写 0**。\n";
        String structRule = nativeVideo
                ? "2. 按「集 → 幕 → 分镜」拆解结构。视频很短且单一场景时，就只输出 1 集 1 幕。\n"
                + "   注意：这是**可编辑初稿**，忠实还原画面所见，不要虚构画面里没有的情节。\n"
                : "2. 按「集 → 幕 → 分镜」拆解结构。视频很短且单一场景时，就只输出 1 集 1 幕 1~3 个分镜。\n"
                + "   注意：这是**可编辑初稿**，忠实还原画面所见，不要虚构画面里没有的情节。\n";
        /* [v174-需求9] 内置文案 + 后台模板覆盖（node=video_reverse）。
           ⚠️ 模板里的 JSON 结构必须与 parseVisionOutput 的解析字段保持一致 ——
              改模板时不要改字段名，否则解析会静默丢字段（表现为「拆出来是空的」）。 */
        String defaultInstruction = head
                + "【平台元数据】\n标题: " + nz(title, "(无)") + "\n作者: " + nz(author, "(未知)")
                + "\n时长: " + durationMs + " 毫秒\n\n"
                + "请完成三件事，并**只输出一个 JSON 对象**（不要 markdown 代码块、不要任何解释文字）：\n\n"
                + "1. 判断视频形态：是「剧情短剧 / 单镜头展示 / 口播讲解 / 其他」，是否有对白或旁白。\n"
                + structRule
                + timingRule
                + "4. 反推提示词：为每条条目写可直接用于文生视频的中文提示词；"
                + "为出现的人物/场地/道具写可直接用于文生图的中文提示词。\n\n"
                + "⚠️ 关于对白/旁白：**只填你确实听到的内容**；你若无法获取音轨，"
                + "就把 has_dialogue/has_narration 置 false 且 dialogue/narration 留空，"
                + "**绝对不要根据画面猜测或编造台词**。\n\n"
                + "严格按此 JSON 结构输出：\n"
                + "{\n"
                + "  \"video_type\": \"剧情短剧|单镜头展示|口播讲解|其他\",\n"
                + "  \"has_dialogue\": false,\n"
                + "  \"has_narration\": false,\n"
                + "  \"summary\": \"一句话概括这条视频在讲什么\",\n"
                + "  \"visual_style\": \"整体画面风格\",\n"
                + "  \"script\": {\n"
                + "    \"title\": \"标题\",\n"
                + "    \"logline\": \"一句话故事梗概\",\n"
                + "    \"episodes\": [\n"
                + "      {\"episodeNo\": 1, \"title\": \"集标题\", \"scenes\": [\n"
                + "        {\"sceneNo\": \"1\", \"title\": \"幕标题\", \"content\": \"这一幕发生了什么（含动作/对白/旁白，供后续拆分镜）\",\n"
                + "          \"characters\": [\"出场人物名\"], \"props\": [\"出现道具名\"],\n"
                + "          \"dayNight\": \"day|night\", \"indoorOutdoor\": \"indoor|outdoor\"}}\n"
                + "      ]}\n"
                + "    ]\n"
                + "  },\n"
                + "  \"shots\": [\n"
                + "    {\"shotNo\": 1, \"sceneNo\": \"1\", \"groupNo\": 1, \"startSec\": 0, \"durationSec\": 5,\n"
                + "      \"title\": \"语义化标题（禁止用机位/序号拼凑）\",\n"
                + "      \"shotSize\": \"远景|全景|中景|近景|特写\",\n"
                + "      \"cameraAngle\": \"平视|俯视|仰视|侧面|斜侧\",\n"
                + "      \"cameraMovement\": \"固定|推|拉|摇|移|跟|升降|环绕\",\n"
                + "      \"visualDescription\": \"这个条目画面里发生了什么\",\n"
                + "      \"motionDescription\": \"画面内主体的运动\",\n"
                + "      \"characterAction\": \"人物动作\",\n"
                + "      \"promptImage\": \"该条关键帧的文生图提示词\",\n"
                + "      \"promptVideo\": \"可直接用于文生视频的中文提示词，含主体动作、场景、光线、镜头、风格、画质\",\n"
                + "      \"dialogue\": \"对白原文，没有则为空字符串\",\n"
                + "      \"narration\": \"旁白原文，没有则为空字符串\"}\n"
                + "  ],\n"
                + "  \"assets\": [\n"
                + "    {\"kind\": \"character|location|prop\", \"name\": \"名称\",\n"
                + "      \"description\": \"外观与特征的详细描述（供后续生成资产图使用，50-120字）\",\n"
                + "      \"promptImage\": \"可直接用于文生图的中文提示词\"}\n"
                + "  ]\n"
                + "}";
        return promptTemplateService.applyOrDefault(PromptTemplateService.NODE_VIDEO_REVERSE,
                defaultInstruction,
                Map.of("head", head,
                        "title", nz(title, "(无)"),
                        "author", nz(author, "(未知)"),
                        "durationMs", String.valueOf(durationMs),
                        "structRule", structRule == null ? "" : structRule,
                        "timingRule", timingRule == null ? "" : timingRule));
    }

    /** 解析视觉模型输出 → Preview（容错：剥 markdown 包裹、字段缺失兜底） */
    private Preview parseVisionOutput(String raw, String fallbackTitle, int durationMs,
                                      String coverUrl, String sourceUrl) {
        String txt = raw == null ? "" : raw.trim();
        if (txt.startsWith("```")) {
            int nl = txt.indexOf('\n');
            if (nl > 0) {
                txt = txt.substring(nl + 1);
            }
            int end = txt.lastIndexOf("```");
            if (end > 0) {
                txt = txt.substring(0, end);
            }
            txt = txt.trim();
        }
        if (txt.startsWith("json")) {
            txt = txt.substring(4).trim();
        }
        JsonNode root = null;
        try {
            root = new ObjectMapper().readTree(txt);
        } catch (Exception e) {
            // 兜底：截取第一个 { 到最后一个 }
            int s = txt.indexOf('{');
            int e2 = txt.lastIndexOf('}');
            if (s >= 0 && e2 > s) {
                try {
                    root = new ObjectMapper().readTree(txt.substring(s, e2 + 1));
                } catch (Exception ignored) {
                }
            }
        }
        if (root == null) {
            throw new IllegalStateException("视觉模型输出不是合法 JSON，无法解析（原始输出片段："
                    + (txt.length() > 200 ? txt.substring(0, 200) + "…" : txt) + "）");
        }

        String title = root.path("script").path("title").asText("");
        if (title.isBlank()) {
            title = nz(fallbackTitle, "视频拆解剧本");
        }
        String logline = root.path("script").path("logline").asText("");

        List<EpSceneDraft> scenes = new ArrayList<>();
        for (JsonNode ep : root.path("script").path("episodes")) {
            int epNo = ep.path("episodeNo").asInt(1);
            String epTitle = ep.path("title").asText("第" + epNo + "集");
            for (JsonNode sc : ep.path("scenes")) {
                List<String> chars = strList(sc.path("characters"));
                List<String> props = strList(sc.path("props"));
                scenes.add(new EpSceneDraft(epNo, epTitle, sc.path("sceneNo").asInt(1),
                        sc.path("title").asText("第1幕"), normDn(sc.path("dayNight").asText("day")),
                        normIo(sc.path("indoorOutdoor").asText("outdoor")),
                        sc.path("content").asText(""), chars, props));
            }
        }
        if (scenes.isEmpty()) {
            scenes.add(new EpSceneDraft(1, title, 1, title, "day", "outdoor",
                    root.path("summary").asText(""), new ArrayList<>(), new ArrayList<>()));
        }

        List<ShotDraft> shots = new ArrayList<>();
        for (JsonNode s : root.path("shots")) {
            shots.add(new ShotDraft(
                    s.path("shotNo").asInt(shots.size() + 1),
                    String.valueOf(s.path("sceneNo").asText("1")),
                    s.path("startSec").asInt(0),
                    s.path("durationSec").asInt(5),
                    s.path("title").asText(""),
                    s.path("shotSize").asText("中景"),
                    s.path("cameraAngle").asText("平视"),
                    s.path("cameraMovement").asText("固定"),
                    s.path("visualDescription").asText(""),
                    s.path("motionDescription").asText(""),
                    s.path("characterAction").asText(""),
                    s.path("promptImage").asText(""),
                    s.path("promptVideo").asText(""),
                    s.path("dialogue").asText(""),
                    s.path("narration").asText(""),
                    /* [v162] 模型给的分镜序号；缺失/0 → 落库时退化为「每条一个分镜」 */
                    s.path("groupNo").asInt(0)));
        }

        List<AssetDraft> assets = new ArrayList<>();
        for (JsonNode a : root.path("assets")) {
            assets.add(new AssetDraft(a.path("kind").asText("prop"), a.path("name").asText(""),
                    a.path("description").asText(""), a.path("promptImage").asText("")));
        }
        log.info("[B6] 解析视觉输出：幕={} 分镜={} 资产={}", scenes.size(), shots.size(), assets.size());
        return new Preview(title, logline, root.path("video_type").asText("其他"),
                root.path("summary").asText(""), root.path("visual_style").asText(""),
                root.path("has_dialogue").asBoolean(false), root.path("has_narration").asBoolean(false),
                durationMs, coverUrl, sourceUrl, scenes, shots, assets);
    }

    private String buildSnapshot(Preview p) {
        try {
            ObjectMapper om = new ObjectMapper();
            Map<String, Object> root = new LinkedHashMap<>();
            root.put("title", p.title());
            root.put("logline", p.logline());
            root.put("summary", p.summary());
            root.put("visualStyle", p.visualStyle());
            root.put("videoType", p.videoType());
            root.put("source", "video-reverse");
            List<Map<String, Object>> eps = new ArrayList<>();
            Map<Integer, Integer> sceneCount = new LinkedHashMap<>();
            for (EpSceneDraft s : p.scenes()) {
                sceneCount.merge(s.episodeNo(), 1, Integer::sum);
            }
            for (Map.Entry<Integer, Integer> e : sceneCount.entrySet()) {
                Map<String, Object> o = new LinkedHashMap<>();
                o.put("episodeNo", e.getKey());
                o.put("title", "第" + e.getKey() + "集");
                o.put("logline", "");
                o.put("scenes", e.getValue());
                eps.add(o);
            }
            root.put("episodes", eps);
            return om.writeValueAsString(root);
        } catch (Exception e) {
            return "{\"title\":\"" + nz(p.title()) + "\",\"episodes\":[]}";
        }
    }

    /* ---------------- 小工具 ---------------- */

    private static List<String> strList(JsonNode arr) {
        List<String> out = new ArrayList<>();
        if (arr != null && arr.isArray()) {
            for (JsonNode n : arr) {
                String s = n.asText("");
                if (!s.isBlank()) {
                    out.add(s.trim());
                }
            }
        }
        return out;
    }

    private static String normDn(String s) {
        String t = nz(s).toLowerCase();
        if (t.contains("night") || t.contains("夜")) {
            return "night";
        }
        return "day";
    }

    private static String normIo(String s) {
        String t = nz(s).toLowerCase();
        if (t.contains("indoor") || t.contains("内")) {
            return "indoor";
        }
        return "outdoor";
    }

    private static String normalizeKind(String kind) {
        String t = nz(kind).toLowerCase();
        if (t.contains("character") || t.contains("人物") || t.contains("角色")) {
            return "人物";
        }
        if (t.contains("location") || t.contains("场地") || t.contains("场景")) {
            return "场地";
        }
        return "道具";
    }

    private boolean existsAsset(String projectId, String kind, String name) {
        if (name == null || name.isBlank()) {
            return true;
        }
        Long n = assetMapper.selectCount(new LambdaQueryWrapper<Asset>()
                .eq(Asset::getProjectId, projectId).eq(Asset::getKind, kind).eq(Asset::getName, name));
        return n != null && n > 0;
    }

    /** sceneNo（字符串）→ Integer，用于按幕号匹配 scene_id；异常回退 1 */
    private static Integer parseSceneNo(String sceneNo) {
        try {
            return Integer.parseInt(sceneNo);
        } catch (Exception e) {
            return 1;
        }
    }

    private static String stripExt(String fileName) {
        if (fileName == null) {
            return "上传视频";
        }
        int i = fileName.lastIndexOf('.');
        return i > 0 ? fileName.substring(0, i) : fileName;
    }

    private static String trimLabel(String link) {
        String t = nz(link).trim();
        return t.length() > 120 ? t.substring(0, 120) : t;
    }

    private static String slice(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max);
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    private static String nz(String s, String dft) {
        return s == null || s.isBlank() ? dft : s;
    }

    private static void deleteQuietly(Path dir) {
        try (var stream = Files.walk(dir)) {
            stream.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                }
            });
        } catch (IOException ignored) {
        }
    }
}
