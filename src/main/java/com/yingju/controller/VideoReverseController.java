package com.yingju.controller;

import com.yingju.common.ApiException;
import com.yingju.dto.Dtos;
import com.yingju.security.LoginUser;
import com.yingju.security.UserContext;
import com.yingju.service.reverse.VideoReverseService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;

/**
 * [B6] 视频拆解（外链导入）：抖音链接 / 本地上传视频 → 剧本初稿。
 * 两段式：先 preview（异步任务 + 轮询拿结果预览）→ 再 commit（确认落库）。
 */
@RestController
public class VideoReverseController {

    private final VideoReverseService reverseService;

    public VideoReverseController(VideoReverseService reverseService) {
        this.reverseService = reverseService;
    }

    /**
     * POST /video-reverse/upload：先上传视频文件拿 uploadToken（file 模式前置）。
     * 不走 JSON 请求体传视频，避免大文件进 chat/日志链路。
     */
    @PostMapping("/video-reverse/upload")
    public Dtos.VideoReverseUploadResp upload(@RequestParam("file") MultipartFile file) {
        if (file == null || file.isEmpty()) {
            throw ApiException.badRequest("缺少上传文件");
        }
        try {
            return reverseService.saveUpload(user(),
                    file.getOriginalFilename() == null ? "" : file.getOriginalFilename(), file.getBytes());
        } catch (IOException e) {
            throw ApiException.badRequest("视频读取失败：" + e.getMessage());
        }
    }

    /**
     * POST /video-reverse/preview：提交拆解任务（异步），立即返回 taskId。
     * body: {source:"url"|"file", link, uploadToken, projectId?, taskId?}
     * [v164] taskId 由前端预生成（前端要毫秒级乐观插入任务卡）；
     *        projectId 回传（任务卡点击要跳到「剧本编辑页」，此刻是唯一能拿到目标项目的时机）。
     */
    @PostMapping("/video-reverse/preview")
    public Dtos.VideoReverseSubmitResp preview(@RequestBody Dtos.VideoReverseReq req) {
        String taskId = reverseService.submitPreview(user(), req);
        return new Dtos.VideoReverseSubmitResp(true, taskId, "",
                req == null || req.projectId() == null ? "" : req.projectId());
    }

    /** GET /video-reverse/task/{id}：轮询任务状态与预览结果 */
    @GetMapping("/video-reverse/task/{id}")
    public Dtos.VideoReverseTaskResp task(@PathVariable("id") String id) {
        return reverseService.poll(user(), id);
    }

    /**
     * POST /video-reverse/commit：确认落库。
     * body: {taskId, projectId?, projectName?, projectType?, aspectRatio?, totalEpisodes?,
     *        autoLastStage?, autoVideoModel?, autoResolution?}；
     *       projectId 为空则用 projectName 新建项目（[v162] 附带题材/画面比例/集数）；
     *       [v163-需求4] autoLastStage 非空时落库后自动起一键生成流水线（只跑到该阶段）。
     */
    @PostMapping("/video-reverse/commit")
    public Dtos.VideoReverseCommitResp commit(@RequestBody Dtos.VideoReverseCommitReq req) {
        // [B6-fix] 返回结构改为专用 Resp（带真正的 projectId），原先把 pid 塞进 message 导致前端取不到
        VideoReverseService.CommitResult r = reverseService.commit(user(), req.taskId(), req.projectId(),
                req.projectName(), req.projectType(), req.aspectRatio(), req.totalEpisodes(),
                req.autoLastStage(), req.autoVideoModel(), req.autoResolution());
        return new Dtos.VideoReverseCommitResp(true, r.projectId(), r.episodes(), r.scenes(),
                r.shots(), r.assets(), "", r.episodeId(), r.pipelineId());
    }

    /**
     * [v169] POST /video-reverse/retry/{taskId}：拆解失败后**复用同一条任务**重新拆解。
     *
     * <p>用户原话：「还有就是视频拆解失败的时候，右侧的任务希望有个按钮可以重试」——
     * 关键诉求是**不用重新粘贴链接**（链接一旦丢了就找不回来）。
     *
     * <p>body 用 {@link Dtos.VideoReverseReq} 承载来源参数（link / uploadToken）与落库参数快照。
     * 之所以要前端回传而不是从后端取：{@code script_tasks} 表没有来源列，
     * {@code tasks} 内存态进程重启即丢 —— 前端 localStorage 是唯一可靠来源
     * （见前端 {@code videoReverseRetryParams}）。
     *
     * <p>返回复用 {@link Dtos.VideoReverseSubmitResp}，taskId 与请求路径中的**同一个**
     * （前端乐观卡片原地转圈，不新增记录）。
     */
    @PostMapping("/video-reverse/retry/{taskId}")
    public Dtos.VideoReverseSubmitResp retry(@PathVariable("taskId") String taskId,
                                             @RequestBody(required = false) Dtos.VideoReverseReq req) {
        reverseService.retryReverseTask(user(), req, taskId);
        return new Dtos.VideoReverseSubmitResp(true, taskId, "",
                req == null || req.projectId() == null ? "" : req.projectId());
    }

    private LoginUser user() {
        LoginUser u = UserContext.get();
        if (u == null) {
            throw ApiException.authExpired();
        }
        return u;
    }
}
