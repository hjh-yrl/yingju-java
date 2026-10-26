package com.yingju.controller;

import com.yingju.common.ApiException;
import com.yingju.dto.Dtos;
import com.yingju.security.LoginUser;
import com.yingju.security.UserContext;
import com.yingju.service.VideoTaskService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/** 视频任务轮询代理（B1 批）：GET /videos/{taskId} */
@RestController
public class VideoTaskController {

    private final VideoTaskService videoTaskService;

    public VideoTaskController(VideoTaskService videoTaskService) {
        this.videoTaskService = videoTaskService;
    }

    @GetMapping("/videos/{taskId}")
    public Dtos.VideoPollResp poll(@PathVariable("taskId") String taskId) {
        return videoTaskService.poll(taskId, user());
    }

    private LoginUser user() {
        LoginUser u = UserContext.get();
        if (u == null) {
            throw ApiException.authExpired();
        }
        return u;
    }
}
