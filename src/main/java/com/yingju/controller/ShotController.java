package com.yingju.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.yingju.common.ApiException;
import com.yingju.dto.Dtos;
import com.yingju.security.LoginUser;
import com.yingju.security.UserContext;
import com.yingju.service.ShotService;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 分镜 + 任务侧栏控制器（对线上 /shots、/video-tasks、/script-tasks 路由）。
 */
@RestController
public class ShotController {

    private final ShotService shotService;

    public ShotController(ShotService shotService) {
        this.shotService = shotService;
    }

    private LoginUser user() {
        LoginUser u = UserContext.get();
        if (u == null) {
            throw ApiException.authExpired();
        }
        return u;
    }

    /* ---------------- /shots ---------------- */

    @GetMapping("/shots")
    public Dtos.ShotsResp listShots(@RequestParam(value = "project_id", required = false) String projectId) {
        return shotService.listByProject(projectId, user());
    }

    @GetMapping("/shots/{id}")
    public Dtos.ShotResp getShot(@PathVariable("id") String id) {
        return shotService.getOne(id, user());
    }

    @PostMapping("/shots")
    public Dtos.ShotResp createShot(@RequestBody Dtos.ShotCreateReq req) {
        return shotService.create(user(), req);
    }

    @PatchMapping("/shots/{id}")
    public Dtos.ShotResp patchShot(@PathVariable("id") String id, @RequestBody JsonNode body) {
        return shotService.update(id, user(), body);
    }

    @PutMapping("/shots/{id}")
    public Dtos.ShotResp putShot(@PathVariable("id") String id, @RequestBody JsonNode body) {
        return shotService.update(id, user(), body);
    }

    @DeleteMapping("/shots/{id}")
    public Dtos.OkResp deleteShot(@PathVariable("id") String id) {
        return shotService.delete(id, user());
    }

    /* ---------------- /video-tasks ---------------- */

    @GetMapping("/video-tasks")
    public Dtos.VideoTasksResp videoTasks(@RequestParam(value = "status", required = false) String status) {
        return shotService.videoTasks(user(), status);
    }

    /* ---------------- /script-tasks ---------------- */

    @GetMapping("/script-tasks")
    public Dtos.ScriptTaskListResp listScriptTasks() {
        return shotService.listScriptTasks(user());
    }

    @PostMapping("/script-tasks")
    public Dtos.TaskCreatedResp createScriptTask(@RequestBody Dtos.ScriptTaskCreateReq req) {
        return shotService.createScriptTask(user(), req);
    }

    @PatchMapping("/script-tasks/{id}")
    public Dtos.OkResp patchScriptTask(@PathVariable("id") String id, @RequestBody JsonNode body) {
        return shotService.patchScriptTask(id, user(), body);
    }
}
