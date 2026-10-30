package com.yingju.controller;

import com.yingju.common.ApiException;
import com.yingju.dto.Dtos;
import com.yingju.security.LoginUser;
import com.yingju.security.UserContext;
import com.yingju.service.ContentVersionService;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * [v274] 剧本 / 分镜 版本历史与回滚。
 *
 * <p>存档（POST）与回滚（POST /rollback）要求 EDIT；查看列表/详情只要 VIEW ——
 * 只读成员应该能看到「有过哪些版本」，只是不能建也不能回。
 * 权限校验在 {@link ContentVersionService} 内部完成，控制器只做透传。
 */
@RestController
public class VersionController {

    private final ContentVersionService versionService;

    public VersionController(ContentVersionService versionService) {
        this.versionService = versionService;
    }

    private LoginUser user() {
        LoginUser u = UserContext.get();
        if (u == null) {
            throw ApiException.authExpired();
        }
        return u;
    }

    /** GET /projects/{id}/versions?kind=script|storyboard */
    @GetMapping("/projects/{id}/versions")
    public Dtos.VersionsResp list(@PathVariable("id") String projectId,
                                  @RequestParam(value = "kind", required = false, defaultValue = "script") String kind) {
        return versionService.list(projectId, kind, user());
    }

    /** POST /projects/{id}/versions?kind=script|storyboard —— 手动存档当前状态 */
    @PostMapping("/projects/{id}/versions")
    public Dtos.VersionDto create(@PathVariable("id") String projectId,
                                  @RequestParam(value = "kind", required = false, defaultValue = "script") String kind) {
        return versionService.create(projectId, kind, user(), "manual");
    }

    /** GET /versions/{vid} —— 含快照正文，用于回滚前预览 */
    @GetMapping("/versions/{vid}")
    public Dtos.VersionDetailDto detail(@PathVariable("vid") String versionId) {
        return versionService.detail(versionId, user());
    }

    /** POST /versions/{vid}/rollback —— 回滚（会先把当前状态存一条，保证可逆） */
    @PostMapping("/versions/{vid}/rollback")
    public Dtos.VersionDto rollback(@PathVariable("vid") String versionId) {
        return versionService.rollback(versionId, user());
    }

    /** DELETE /versions/{vid} */
    @DeleteMapping("/versions/{vid}")
    public Dtos.OkResp delete(@PathVariable("vid") String versionId) {
        return versionService.delete(versionId, user());
    }
}
