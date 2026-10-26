package com.yingju.controller;

import com.yingju.common.ApiException;
import com.yingju.dto.Dtos;
import com.yingju.security.LoginUser;
import com.yingju.security.UserContext;
import com.yingju.service.PipelineService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * [V10] 一键生成流程控制器（用户 2026-10-10 需求）。
 *
 * <p>链路：分镜生成 → 分镜镜头生成 → 自动匹配资产 → 提示词提取 → 视频生成，
 * 后端后台执行（关页面也继续），支持暂停 / 恢复。
 */
@RestController
public class PipelineController {

    private final PipelineService pipelineService;

    public PipelineController(PipelineService pipelineService) {
        this.pipelineService = pipelineService;
    }

    /** 创建并启动一键流程（立即返回，进度看 GET /pipelines/{id} 或任务中心） */
    @PostMapping("/pipelines")
    public Dtos.PipelineDto create(@RequestBody Dtos.PipelineCreateReq req) {
        return pipelineService.create(user(), req);
    }

    /** 暂停（在阶段/分镜边界生效，不会打断进行中的上游调用） */
    @PostMapping("/pipelines/{id}/pause")
    public Dtos.PipelineDto pause(@PathVariable("id") String id) {
        return pipelineService.pause(user(), id);
    }

    /** 恢复：从断点续跑（已生成的分镜/已提交的视频不会重复执行） */
    @PostMapping("/pipelines/{id}/resume")
    public Dtos.PipelineDto resume(@PathVariable("id") String id) {
        return pipelineService.resume(user(), id);
    }

    /** [V12] 取消：终止流程（不可恢复），并退回「已提交但未出片」的视频预扣费 */
    @PostMapping("/pipelines/{id}/cancel")
    public Dtos.PipelineDto cancel(@PathVariable("id") String id) {
        return pipelineService.cancel(user(), id);
    }

    @GetMapping("/pipelines/{id}")
    public Dtos.PipelineDto detail(@PathVariable("id") String id) {
        return pipelineService.detail(user(), id);
    }

    @GetMapping("/pipelines")
    public Dtos.PipelineListResp list(@RequestParam(value = "project_id", required = false) String projectId) {
        return pipelineService.list(user(), projectId);
    }

    /**
     * [V12-问题1] 一键弹窗「起点」下拉的可用性预判：该集有多少分镜 / 有多少已生成镜头。
     *
     * <p>前端据此禁用不满足前置条件的起点（例：一个分镜都没有 → 不能「从自动匹配资产开始」），
     * 避免用户选了起点、点了开始，才被后端 400 打回。
     */
    @GetMapping("/pipelines/readiness")
    public Dtos.PipelineReadinessResp readiness(
            @RequestParam("project_id") String projectId,
            @RequestParam(value = "episode_id", required = false) String episodeId) {
        return pipelineService.readiness(user(), projectId, episodeId);
    }

    private LoginUser user() {
        LoginUser u = UserContext.get();
        if (u == null) {
            throw ApiException.authExpired();
        }
        return u;
    }
}
