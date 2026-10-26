package com.yingju.controller;

import com.yingju.common.ApiException;
import com.yingju.dto.Dtos;
import com.yingju.security.LoginUser;
import com.yingju.security.UserContext;
import com.yingju.service.RenderService;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** M2-① 成片渲染 / v59 剪辑工作台控制器
 *  （POST /projects/{id}/render、GET .../render-status、GET|PUT .../timeline、GET|DELETE .../render-outputs） */
@RestController
public class RenderController {

    private final RenderService renderService;

    public RenderController(RenderService renderService) {
        this.renderService = renderService;
    }

    /** 触发单集成片合成（按时间线渲染）；episodeNo 省略 = 整剧；withVoice=false 时不混入配音音轨（v55） */
    @PostMapping("/projects/{id}/render")
    public Dtos.RenderSubmitResp render(@PathVariable("id") String projectId,
                                        @RequestParam(value = "episodeNo", required = false) Integer episodeNo,
                                        @RequestParam(value = "withVoice", required = false) Boolean withVoice,
                                        @RequestParam(value = "burnSubtitle", required = false) Boolean burnSubtitle) {
        return renderService.render(user(), projectId, episodeNo, withVoice, burnSubtitle);
    }

    /** 查询渲染进度 */
    @GetMapping("/projects/{id}/render-status")
    public Dtos.RenderStatusResp status(@PathVariable("id") String projectId) {
        return renderService.status(user(), projectId);
    }

    /* ---------------- v59 剪辑工作台 ---------------- */

    /** 读取该集时间线（无保存记录则按已出片分镜自动初始化） */
    @GetMapping("/projects/{id}/timeline")
    public Dtos.TimelineResp timeline(@PathVariable("id") String projectId,
                                      @RequestParam(value = "episodeNo", required = false) Integer episodeNo) {
        return renderService.getTimeline(user(), projectId, episodeNo);
    }

    /** 保存该集时间线（片段顺序 / 裁剪区间 / 配音静音 / 混音开关） */
    @PutMapping("/projects/{id}/timeline")
    public Dtos.TimelineResp saveTimeline(@PathVariable("id") String projectId,
                                          @RequestBody Dtos.TimelineSaveReq req) {
        Dtos.TimelineSaveReq body = new Dtos.TimelineSaveReq(projectId, req.episodeNo(), req.clips(),
                req.withVoice(), req.burnSubtitle());
        return renderService.saveTimeline(user(), body);
    }

    /** 成片记录列表（每次组装一条，可对比/下载/删除） */
    @GetMapping("/projects/{id}/render-outputs")
    public Dtos.RenderOutputsResp renderOutputs(@PathVariable("id") String projectId,
                                                @RequestParam(value = "episodeNo", required = false) Integer episodeNo) {
        return renderService.listOutputs(user(), projectId, episodeNo);
    }

    /** 删除成片记录（含磁盘文件） */
    @DeleteMapping("/projects/{id}/render-outputs/{outputId}")
    public Dtos.OkResp deleteRenderOutput(@PathVariable("id") String projectId,
                                          @PathVariable("outputId") String outputId) {
        return renderService.deleteOutput(user(), projectId, outputId);
    }

    private LoginUser user() {
        LoginUser u = UserContext.get();
        if (u == null) {
            throw ApiException.authExpired();
        }
        return u;
    }
}
