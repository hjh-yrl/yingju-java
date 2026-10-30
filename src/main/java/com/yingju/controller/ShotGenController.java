package com.yingju.controller;

import com.yingju.common.ApiException;
import com.yingju.dto.Dtos;
import com.yingju.entity.Shot;
import com.yingju.mapper.ShotMapper;
import com.yingju.security.LoginUser;
import com.yingju.security.UserContext;
import com.yingju.service.ContentVersionService;
import com.yingju.service.MediaKitAsrService;
import com.yingju.service.ProjectService;
import com.yingju.service.ShotGenService;
import com.yingju.service.reverse.VideoReverseService;   // [v164] 拆解任务取消分流
import com.yingju.service.workflow.ScriptGenOrchestrator;   // [v194] 剧本任务重试
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.List;

/** B4 分镜生成 + 视频任务控制器（/shots/generate、/shots/{id}/generate-video|video-task|cancel|regenerate） */
@RestController
public class ShotGenController {

    private final ShotGenService shotGenService;
    /** [v164] 视频拆解任务也落 script_tasks，取消入口共用本路由 → 按任务来源分流。 */
    private final VideoReverseService videoReverseService;
    /** [v194] 剧本生成任务的重试入口（只补跑失败集，已成功集不重跑、不重复扣费）。 */
    private final ScriptGenOrchestrator scriptGenOrchestrator;
    /* [v236] 视频复刻：参考视频原声 → 带时间戳台词（火山 AI MediaKit ASR） */
    private final MediaKitAsrService mediaKitAsrService;
    private final ShotMapper shotMapper;
    private final ProjectService projectService;
    /* [v274b] 分镜生成会覆盖现有分镜 —— 生成前自动存版本快照 */
    private final ContentVersionService contentVersionService;

    public ShotGenController(ShotGenService shotGenService, VideoReverseService videoReverseService,
                             ScriptGenOrchestrator scriptGenOrchestrator,
                             MediaKitAsrService mediaKitAsrService,
                             ShotMapper shotMapper, ProjectService projectService,
                             ContentVersionService contentVersionService) {
        this.shotGenService = shotGenService;
        this.videoReverseService = videoReverseService;
        this.scriptGenOrchestrator = scriptGenOrchestrator;
        this.mediaKitAsrService = mediaKitAsrService;
        this.shotMapper = shotMapper;
        this.projectService = projectService;
        this.contentVersionService = contentVersionService;
    }

    @PostMapping("/shots/generate")
    public Dtos.ShotsGenResp generate(@RequestBody Dtos.ShotsGenReq req) {
        /* [v274b] 生成前存档：分镜被整体重排后，旧分镜/镜头配置仍可回滚找回 */
        contentVersionService.autoSnapshot(req.projectId(), ContentVersionService.KIND_STORYBOARD,
                user(), "generate");
        return shotGenService.generate(user(), req);
    }

    /**
     * [v273] 分镜生成前的时长估算（打开生成弹窗时调一次）。
     *
     * <p>纯算术：不调模型、不扣积分、不落库，随便调。
     * <p>要 project_id 是为了做归属校验（别人的项目不该能算出内容量）；
     * 参数全部可选，缺省按 1.25x 语速 / 15 秒分镜算，与前端表单默认值一致。
     */
    @GetMapping("/shots/duration-estimate")
    public Dtos.DurationEstimateResp durationEstimate(@RequestParam("project_id") String projectId,
                                                      @RequestParam(value = "episode_id", required = false) String episodeId,
                                                      @RequestParam(value = "dialogue_speed", required = false) Double dialogueSpeed,
                                                      @RequestParam(value = "shot_avg", required = false) Double shotAvgDuration,
                                                      @RequestParam(value = "target_duration", required = false) Double targetDuration) {
        projectService.requireOwned(projectId, user());
        return shotGenService.estimateDuration(projectId, episodeId, dialogueSpeed, shotAvgDuration, targetDuration);
    }

    @PostMapping("/shots/{id}/generate-video")
    public Dtos.ShotVideoSubmitResp generateVideo(@PathVariable("id") String id,
                                                  @RequestBody Dtos.ShotVideoGenReq req) {
        return shotGenService.generateVideo(user(), id, req);
    }

    @GetMapping("/shots/{id}/video-task")
    public Dtos.ShotVideoPollResp videoTask(@PathVariable("id") String id) {
        return shotGenService.videoTask(user(), id);
    }

    @PostMapping("/shots/{id}/video-task/cancel")
    public Dtos.ShotVideoCancelResp cancelVideo(@PathVariable("id") String id) {
        return shotGenService.cancelVideo(user(), id);
    }

    @PostMapping("/shots/{id}/regenerate")
    public Dtos.ShotRegenResp regenerate(@PathVariable("id") String id) {
        return shotGenService.regenerate(user(), id);
    }

    /**
     * [V12] 取消「分镜生成 / 分镜镜头生成」这类进行中的 script_task。
     * <p>协作式取消（不硬中断线程）：落取消意图后，工作线程在各自边界自行放弃，
     * 最多再跑完当前这一个分镜。分镜脚本费按口径不退（属已交付成果）。
     *
     * <p>[v164] <b>先分流给视频拆解</b>：拆解任务（task_label=视频拆解）也写这张表，
     * 但它的取消意图要落在 {@code VideoReverseService} 自己的内存态上（详见该类
     * {@code cancelReverseTask} 的说明：两个内存集合互不可见）。
     * 判断依据用 {@code model_name=video-reverse}（落库时写死的内部标识），
     * 避免按标题中文串匹配（标题将来可能改文案）。
     */
    @PostMapping("/script-tasks/{id}/cancel")
    public Dtos.ScriptTaskCancelResp cancelScriptTask(@PathVariable("id") String id) {
        LoginUser u = user();
        if (videoReverseService.cancelReverseTask(id)) {
            /* 拆解任务：内存态已命中（本进程持有） → 直接返回取消结果，不走 ShotGenService */
            return new Dtos.ScriptTaskCancelResp(true, "suspended", "已取消", true, 0);
        }
        return shotGenService.cancelScriptTask(u, id);
    }

    /**
     * [v194] 重试失败的剧本生成任务（任务中心父卡第 1 行右侧的「重试」按钮）。
     *
     * <p>语义 = **只补跑失败的那几集**，已成功的集不重跑、不重复扣费（用户明确要求的方案）。
     * 复用原任务 id：卡片由 failed 就地翻回 running 继续轮询，界面所见即所得。
     *
     * <p>为什么不复用 {@code /script/generate}：那条路会走完整五阶段，而落库开头就
     * {@code deleteEpisodesCascade} 清空全部集 —— 已成功的 19 集会被一并抹掉重跑，白花钱。
     * 详见 {@link ScriptGenOrchestrator#retryFailedEpisodes}。
     */
    @PostMapping("/script-tasks/{id}/retry")
    public Dtos.ScriptRetryResp retryScriptTask(@PathVariable("id") String id) {
        return scriptGenOrchestrator.retryFailedEpisodes(user(), id);
    }

    /** [v65-问题1] LLM 提示词扩写 */
    @PostMapping("/shots/{id}/expand-prompt")
    public Dtos.PromptExpandResp expandPrompt(@PathVariable("id") String id,
                                              @RequestBody(required = false) Dtos.PromptExpandReq req) {
        return shotGenService.expandPrompt(user(), id, req);
    }

    /**
     * [v236] 视频复刻：把参考视频的原声自动转成带时间戳的台词，回填到视频提示词框。
     *
     * <p><b>链路：</b>参考视频 → ffmpeg 分离音频（12MB 视频 → 约 200KB mp3）→ 上传得到公网 URL
     * → 火山 AI MediaKit {@code POST /api/v1/tools/asr-subtitles}（传 {@code audio_url}）
     * → 轮询 {@code GET /api/v1/tasks/{task_id}} → 解析 {@code result.subtitles[]} 拼成
     * 「0.2-1.6s：台词」的多行文本。
     *
     * <p><b>为什么要有这个接口：</b>大模型听不了音频（实测 glm/deepseek/qwen 传 input_audio
     * 全部无效），台词时间戳只能来自 ASR 引擎的帧级对齐。<b>不要**改成"让大模型听音频猜时间轴"，
     * 那条路走不通。
     *
     * <p><b>鉴权：</b>先按 shotId 校验分镜归属（防止越权拿别人的视频去转写）。
     * <p><b>日志：</b>每一次音频分离 / 提交 / 终态轮询都写 third_party_call_logs。
     */
    @PostMapping("/shots/asr-extract")
    public Dtos.AsrExtractResp asrExtract(@RequestBody Dtos.AsrExtractReq req) {
        LoginUser u = user();
        if (req == null || req.shotId() == null || req.shotId().isBlank()) {
            throw ApiException.badRequest("缺少 shotId");
        }
        Shot shot = shotMapper.selectById(req.shotId());
        if (shot == null) {
            throw ApiException.badRequest("分镜不存在");
        }
        /* 越权防护：不持有该项目的人不能借这个接口把任意 URL 送出去转写 */
        projectService.requireOwned(shot.getProjectId(), u);

        String videoUrl = req.videoUrl() == null ? "" : req.videoUrl().trim();
        if (videoUrl.isEmpty()) {
            throw ApiException.badRequest("请先上传参考视频，再提取台词");
        }
        /* 只接受 http(s)：避免把 file:// 等本地路径交给 ffmpeg 读（与 VideoEditController 同口径） */
        if (!videoUrl.startsWith("http://") && !videoUrl.startsWith("https://")) {
            throw ApiException.badRequest("参考视频地址无效");
        }

        MediaKitAsrService.AsrResult r = mediaKitAsrService.transcribeFromVideo(videoUrl, u.id());
        List<Dtos.AsrSegmentDto> segs = new ArrayList<>();
        for (MediaKitAsrService.Segment s : r.segments()) {
            segs.add(new Dtos.AsrSegmentDto(s.start(), s.end(), s.text()));
        }
        String warning = segs.isEmpty() ? "未识别到语音内容，请确认参考视频里有人声" : null;
        return new Dtos.AsrExtractResp(true, r.text(), segs, r.durationSec(),
                r.taskId(), r.audioUrl(), warning);
    }

    /** [v130] 提示词优化：基于当前提示词 + 项目风格 + 参考图 + 优化方向，LLM 精炼 */
    @PostMapping("/shots/{id}/optimize-prompt")
    public Dtos.PromptExpandResp optimizePrompt(@PathVariable("id") String id,
                                                 @RequestBody Dtos.PromptOptimizeReq req) {
        return shotGenService.optimizePrompt(user(), id, req);
    }

    /** [v66-问题2] 查询某分镜的视频生成历史（倒序，最新在前，需持有该项目） */
    @GetMapping("/shots/{id}/video-history")
    public Dtos.VideoHistoryResp videoHistory(@PathVariable("id") String id) {
        return new Dtos.VideoHistoryResp(shotGenService.videoHistory(user(), id));
    }

    /** [v66-问题2] 查询某项目的所有镜头视频历史（倒序，最新在前，需持有该项目），工作台合并预览区汇总用 */
    @GetMapping("/shots/video-history")
    public Dtos.VideoHistoryResp videoHistoryByProject(@RequestParam("project_id") String projectId) {
        return new Dtos.VideoHistoryResp(shotGenService.videoHistoryByProject(user(), projectId));
    }

    /** [v81] 审核某条镜头视频历史（candidate / approved / rejected），对齐资产生成记录审核流 */
    @PostMapping("/shots/video-history/{historyId}/review")
    public Dtos.VideoHistoryItem reviewVideoHistory(@PathVariable("historyId") String historyId,
                                                    @RequestBody(required = false) Dtos.VideoHistoryReviewReq req) {
        return shotGenService.reviewVideoHistory(user(), historyId, req == null ? null : req.status());
    }

    private LoginUser user() {
        LoginUser u = UserContext.get();
        if (u == null) {
            throw ApiException.authExpired();
        }
        return u;
    }
}
