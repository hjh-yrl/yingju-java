package com.yingju.controller;

import com.yingju.common.ApiException;
import com.yingju.dto.Dtos;
import com.yingju.security.LoginUser;
import com.yingju.security.UserContext;
import com.yingju.service.TeamAccessService;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * [v274] 团队成员与权限（编剧 / 审片 / 只读）。
 *
 * <p>团队挂在 tenant 上，不按项目逐个授权：加入团队即共享该团队下全部项目。
 * 权限强弱的唯一判据在 {@link TeamAccessService}，这里只做参数透传与用户态获取。
 */
@RestController
public class TeamController {

    private final TeamAccessService teamAccess;

    public TeamController(TeamAccessService teamAccess) {
        this.teamAccess = teamAccess;
    }

    private LoginUser user() {
        LoginUser u = UserContext.get();
        if (u == null) {
            throw ApiException.authExpired();
        }
        return u;
    }

    /** GET /team/members：团队成员列表 + 我的角色 + 我是否有管理权 */
    @GetMapping("/team/members")
    public Dtos.TeamMembersResp list() {
        return teamAccess.listMembers(user());
    }

    /** POST /team/members：按手机号或用户名邀请已注册账号，body={account, role} */
    @PostMapping("/team/members")
    public Dtos.TeamMemberDto invite(@RequestBody Dtos.TeamInviteReq req) {
        return teamAccess.invite(user(), req.account(), req.role());
    }

    /** PUT /team/members/{id}/role：改角色，body={role} */
    @PutMapping("/team/members/{id}/role")
    public Dtos.OkResp updateRole(@PathVariable("id") String memberId, @RequestBody Dtos.TeamRoleReq req) {
        return teamAccess.updateRole(user(), memberId, req.role());
    }

    /** DELETE /team/members/{id}：移除成员（软删除，保留邀请痕迹） */
    @DeleteMapping("/team/members/{id}")
    public Dtos.OkResp remove(@PathVariable("id") String memberId) {
        return teamAccess.remove(user(), memberId);
    }
}
