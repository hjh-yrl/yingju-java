package com.yingju.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yingju.common.ApiException;
import com.yingju.dto.Dtos;
import com.yingju.security.LoginUser;
import com.yingju.security.UserContext;
import com.yingju.service.ProjectService;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.List;

/**
 * 项目/集/幕 控制器（对线上 /projects、/projects/{id}/episodes、/episodes/{id}、/scenes 路由）。
 * 全部需登录；权限在 service 层按 owner/admin 校验。
 */
@RestController
public class ProjectController {

    private final ProjectService projectService;
    private final ObjectMapper objectMapper;

    public ProjectController(ProjectService projectService, ObjectMapper objectMapper) {
        this.projectService = projectService;
        this.objectMapper = objectMapper;
    }

    private LoginUser user() {
        LoginUser u = UserContext.get();
        if (u == null) {
            throw ApiException.authExpired();
        }
        return u;
    }

    /* ---------------- /projects ---------------- */

    /** [v274] 支持搜索/筛选/排序；参数全为可选，不传时等价于「按创建时间倒序的我的项目」 */
    @GetMapping("/projects")
    public Dtos.ProjectsResp listProjects(
            @RequestParam(value = "keyword", required = false) String keyword,
            @RequestParam(value = "status", required = false) String status,
            @RequestParam(value = "type", required = false) String type,
            @RequestParam(value = "sort", required = false) String sort,
            @RequestParam(value = "order", required = false) String order) {
        return projectService.listMine(user(), keyword, status, type, sort, order);
    }

    @PostMapping("/projects")
    public Dtos.ProjectResp createProject(@RequestBody Dtos.ProjectCreateReq req) {
        return projectService.create(user(), req);
    }

    @GetMapping("/projects/{id}")
    public Dtos.ProjectResp getProject(@PathVariable("id") String id) {
        return projectService.detail(id, user());
    }

    /**
     * [v274] GET /projects/{id}/access：我对该项目的权限等级。
     *
     * <p>单独开一个轻量端点而不是塞进 {@link Dtos.ProjectDto}：那个 record 有 4 处构造点，
     * 加字段漏一处就会静默丢值（历史上已经因此踩过）。前端进页面拉一次即可，
     * 用来把「只读成员看得见但点不了」的按钮直接隐藏，而不是等他点出 403。
     */
    @GetMapping("/projects/{id}/access")
    public java.util.Map<String, Object> projectAccess(@PathVariable("id") String id) {
        LoginUser u = user();
        com.yingju.security.ProjectPerm perm = projectService.permOf(id, u);
        return java.util.Map.of(
                "perm", perm.name(),
                "canView", perm.atLeast(com.yingju.security.ProjectPerm.VIEW),
                "canReview", perm.atLeast(com.yingju.security.ProjectPerm.REVIEW),
                "canEdit", perm.atLeast(com.yingju.security.ProjectPerm.EDIT),
                "canManage", perm.atLeast(com.yingju.security.ProjectPerm.MANAGE));
    }

    @PutMapping("/projects/{id}")
    public Dtos.ProjectResp updateProject(@PathVariable("id") String id, @RequestBody Dtos.ProjectUpdateReq req) {
        return projectService.update(id, user(), req);
    }

    @PatchMapping("/projects/{id}")
    public Dtos.ProjectResp patchProject(@PathVariable("id") String id, @RequestBody Dtos.ProjectUpdateReq req) {
        return projectService.update(id, user(), req);
    }

    @DeleteMapping("/projects/{id}")
    public Dtos.OkResp deleteProject(@PathVariable("id") String id) {
        return projectService.delete(id, user());
    }

    /* ---------------- /projects/{id}/episodes ---------------- */

    @GetMapping("/projects/{pid}/episodes")
    public Dtos.EpisodesResp listEpisodes(@PathVariable("pid") String pid) {
        return projectService.listEpisodes(pid, user());
    }

    @PostMapping("/projects/{pid}/episodes")
    public Dtos.EpisodeResp createEpisode(@PathVariable("pid") String pid, @RequestBody Dtos.EpisodeCreateReq req) {
        return projectService.createEpisode(pid, user(), req);
    }

    /* ---------------- /episodes/{id} ---------------- */

    /** PATCH/PUT：body 含 reorderList 走批量重排，否则字段级更新（与线上分支一致） */
    @PatchMapping("/episodes/{id}")
    public Object updateEpisode(@PathVariable("id") String id, @RequestBody JsonNode body) {
        return doUpdateEpisode(id, body);
    }

    @PutMapping("/episodes/{id}")
    public Object putEpisode(@PathVariable("id") String id, @RequestBody JsonNode body) {
        return doUpdateEpisode(id, body);
    }

    private Object doUpdateEpisode(String id, JsonNode body) {
        LoginUser u = user();
        if (body.has("reorderList") && body.get("reorderList").isArray()) {
            List<String> list = new ArrayList<>();
            body.get("reorderList").forEach(n -> list.add(n.asText()));
            return projectService.updateEpisode(id, u, null, list);
        }
        Dtos.EpisodeUpdateReq req = objectMapper.convertValue(body, Dtos.EpisodeUpdateReq.class);
        return projectService.updateEpisode(id, u, req, null);
    }

    @DeleteMapping("/episodes/{id}")
    public Dtos.OkResp deleteEpisode(@PathVariable("id") String id) {
        return projectService.deleteEpisode(id, user());
    }

    /* ---------------- /scenes ---------------- */

    @PostMapping("/scenes")
    public Dtos.SceneResp createScene(@RequestBody(required = false) Dtos.SceneCreateReq req) {
        String episodeId = req == null ? null : req.episodeId();
        /* [v220] 透传 title：前端「场景添加」弹窗一直有名称输入框，但这里只取 episodeId →
           用户填的名字被静默丢弃、库里恒为「新幕N」（实测确认）。 */
        String title = req == null ? null : req.title();
        return projectService.createScene(user(), episodeId, title);
    }

    @PostMapping("/scenes/reorder")
    public Dtos.ScenesResp reorderScenes(@RequestBody Dtos.SceneReorderReq req) {
        return projectService.reorderScenes(user(), req.episodeId(), req.sceneIds());
    }

    @PatchMapping("/scenes/{id}")
    public Dtos.SceneResp updateScene(@PathVariable("id") String id, @RequestBody Dtos.SceneUpdateReq req) {
        return projectService.updateScene(id, user(), req);
    }

    @PutMapping("/scenes/{id}")
    public Dtos.SceneResp putScene(@PathVariable("id") String id, @RequestBody Dtos.SceneUpdateReq req) {
        return projectService.updateScene(id, user(), req);
    }

    @DeleteMapping("/scenes/{id}")
    public Dtos.OkResp deleteScene(@PathVariable("id") String id) {
        return projectService.deleteScene(id, user());
    }
}
