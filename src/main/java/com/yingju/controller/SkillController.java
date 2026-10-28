package com.yingju.controller;

import com.yingju.common.ApiException;
import com.yingju.dto.Dtos;
import com.yingju.security.LoginUser;
import com.yingju.security.UserContext;
import com.yingju.service.ProjectService;
import com.yingju.service.SkillLibraryService;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * [v271] 后台 skill 库（/admin/skills）+ 项目级绑定（/projects/{id}/skills）。
 *
 * <p>权限分两档：
 * <ul>
 *   <li>{@code /admin/**} 走 {@link #guard()} 要求 role=admin —— skill 会改变全平台的出片口径，
 *       不能让普通用户自建。</li>
 *   <li>{@code /projects/{id}/skills} 只要求项目归属（{@code requireOwned}）——
 *       用户可以在自己的项目里选「用哪套方法论」。</li>
 * </ul>
 *
 * <p>🔴 注意 {@code PUT /projects/{id}/skills} 是**全量覆盖**语义：传空数组 = 清空绑定，
 * 清空后回到全局默认。不要改成增量追加，否则用户没法「取消某个 skill」。
 */
@RestController
public class SkillController {

    private final SkillLibraryService skillService;
    private final ProjectService projectService;

    public SkillController(SkillLibraryService skillService, ProjectService projectService) {
        this.skillService = skillService;
        this.projectService = projectService;
    }

    private LoginUser guard() {
        LoginUser u = UserContext.get();
        if (u == null) {
            throw ApiException.authExpired();
        }
        if (!u.isAdmin()) {
            throw ApiException.forbidden("需要管理员权限");
        }
        return u;
    }

    private LoginUser user() {
        LoginUser u = UserContext.get();
        if (u == null) {
            throw ApiException.authExpired();
        }
        return u;
    }

    /* ---------------- 后台：skill 库 ---------------- */

    @GetMapping("/admin/skills")
    public Dtos.SkillListResp list(@RequestParam(value = "node", required = false) String node) {
        guard();
        return skillService.list(node);
    }

    @GetMapping("/admin/skills/{id}")
    public Dtos.SkillDetailResp detail(@PathVariable("id") String id) {
        guard();
        return skillService.detail(id);
    }

    @PostMapping("/admin/skills")
    public Dtos.SkillDto create(@RequestBody Dtos.SkillSaveReq req) {
        guard();
        return skillService.save(req);
    }

    @PutMapping("/admin/skills/{id}")
    public Dtos.SkillDto update(@PathVariable("id") String id, @RequestBody Dtos.SkillSaveReq req) {
        guard();
        /* id 以路径为准，避免 body 里带错 id 改到别的记录上 */
        Dtos.SkillSaveReq fixed = new Dtos.SkillSaveReq(id, req.code(), req.name(), req.description(),
                req.node(), req.version(), req.enabled(), req.scope(), req.priority(),
                req.body(), req.note());
        return skillService.save(fixed);
    }

    @DeleteMapping("/admin/skills/{id}")
    public Dtos.TnVoidResp delete(@PathVariable("id") String id) {
        guard();
        skillService.delete(id);
        return new Dtos.TnVoidResp(true, 1);
    }

    /**
     * 导入 .md。
     *
     * <p>用 JSON 传全文而不是 multipart 上传文件：前端读文件内容后直接提交，
     * 少一次临时落盘，也避免编码问题（Windows 下 multipart 文件名带中文很容易乱码）。
     */
    @PostMapping("/admin/skills/import")
    public Dtos.SkillDto importMd(@RequestBody Dtos.SkillImportReq req) {
        guard();
        return skillService.importMd(req);
    }

    /** 保存前校验（前端在「保存」按钮旁调用，把 errors 显示出来而不是让用户点了才报错） */
    @PostMapping("/admin/skills/validate")
    public Dtos.SkillValidateResp validate(@RequestBody Dtos.SkillValidateReq req) {
        guard();
        return skillService.validate(req.node(), req.body(), req.id());
    }

    /** 回滚到某个历史版本 */
    @PostMapping("/admin/skills/{id}/rollback/{versionId}")
    public Dtos.SkillDto rollback(@PathVariable("id") String id, @PathVariable("versionId") String versionId) {
        guard();
        return skillService.rollback(id, versionId);
    }

    /* ---------------- 用户侧：项目绑定 ---------------- */

    @GetMapping("/projects/{projectId}/skills")
    public Dtos.SkillBindResp listProjectSkills(@PathVariable("projectId") String projectId) {
        projectService.requireOwned(projectId, user());
        return skillService.listProjectSkills(projectId);
    }

    @PutMapping("/projects/{projectId}/skills")
    public Dtos.SkillBindResp bindProjectSkills(@PathVariable("projectId") String projectId,
                                                @RequestBody Dtos.SkillBindReq req) {
        projectService.requireOwned(projectId, user());
        return skillService.bindProject(projectId, req == null ? null : req.skillIds());
    }
}
