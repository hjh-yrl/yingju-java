package com.yingju.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yingju.common.ApiException;
import com.yingju.dto.Dtos;
import com.yingju.entity.Project;
import com.yingju.entity.TeamMember;
import com.yingju.entity.User;
import com.yingju.mapper.TeamMemberMapper;
import com.yingju.mapper.UserMapper;
import com.yingju.security.LoginUser;
import com.yingju.security.ProjectPerm;
import com.yingju.util.Secure;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * [v274] 团队与项目权限的唯一判据来源。
 *
 * <p>所有「这个人能不能对这个项目做这件事」的判断都必须走这里，不要在别处再写
 * {@code ownerId.equals(user.id())} —— 那样加一个角色就要改一圈，必然漏。
 *
 * <p>权限取值见 {@link ProjectPerm}；团队角色 → 权限的映射集中在 {@link #permFromRole}，
 * 调整角色能力只改那一个 switch。
 */
@Service
public class TeamAccessService {

    private static final Logger log = LoggerFactory.getLogger(TeamAccessService.class);

    private static final Set<String> VALID_ROLES = Set.of("owner", "writer", "reviewer", "viewer");

    private final TeamMemberMapper memberMapper;
    private final UserMapper userMapper;
    private final com.yingju.mapper.ProjectMapper projectMapper;

    public TeamAccessService(TeamMemberMapper memberMapper, UserMapper userMapper,
                             com.yingju.mapper.ProjectMapper projectMapper) {
        this.memberMapper = memberMapper;
        this.userMapper = userMapper;
        this.projectMapper = projectMapper;
    }

    /* ---------------- 权限判定 ---------------- */

    /**
     * 解析当前用户对某个项目的权限。
     *
     * <p>判据顺序（前者命中即返回，不要随意调换）：
     * 平台 admin → 租户管理员（且同租户）→ 项目 owner → 团队成员记录 → 无。
     */
    public ProjectPerm permOf(Project p, LoginUser u) {
        if (p == null || u == null) {
            return ProjectPerm.NONE;
        }
        if (u.isAdmin()) {
            return ProjectPerm.MANAGE;
        }
        if ("tenant_admin".equals(u.role()) && p.getTenantId() != null
                && p.getTenantId().equals(u.tenantId())) {
            return ProjectPerm.MANAGE;
        }
        if (u.id() != null && u.id().equals(p.getOwnerId())) {
            return ProjectPerm.MANAGE;
        }
        TeamMember m = activeMemberOf(u.id());
        if (m == null) {
            return ProjectPerm.NONE;
        }
        /* 跨租户护栏：成员记录必须与项目属于同一租户。
           少了这一句，一个人被 A 公司邀请后能看遍 A 公司的项目（正确），
           但若项目 tenant_id 因历史数据为空/错乱，就会错误放行。 */
        if (p.getTenantId() == null || !p.getTenantId().equals(m.getTenantId())) {
            return ProjectPerm.NONE;
        }
        return permFromRole(m.getRole());
    }

    private static ProjectPerm permFromRole(String role) {
        return switch (role == null ? "" : role) {
            case "owner" -> ProjectPerm.MANAGE;
            case "writer" -> ProjectPerm.EDIT;
            case "reviewer" -> ProjectPerm.REVIEW;
            case "viewer" -> ProjectPerm.VIEW;
            default -> ProjectPerm.NONE;
        };
    }

    /** 当前用户在某租户下的团队成员记录（仅 active）；没有则 null。一个用户通常只属于一个团队。 */
    public TeamMember activeMemberOf(String userId) {
        if (userId == null) {
            return null;
        }
        List<TeamMember> rows = memberMapper.selectList(new LambdaQueryWrapper<TeamMember>()
                .eq(TeamMember::getUserId, userId)
                .eq(TeamMember::getStatus, "active")
                .orderByDesc(TeamMember::getCreatedAt)
                .last("limit 1"));
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** 我加入的团队所属租户列表 —— 项目列表据此把「团队项目」一并查出来 */
    public List<String> joinedTenantIds(String userId) {
        if (userId == null) {
            return new ArrayList<>();
        }
        List<TeamMember> rows = memberMapper.selectList(new LambdaQueryWrapper<TeamMember>()
                .eq(TeamMember::getUserId, userId)
                .eq(TeamMember::getStatus, "active"));
        List<String> out = new ArrayList<>();
        for (TeamMember m : rows) {
            if (m.getTenantId() != null && !out.contains(m.getTenantId())) {
                out.add(m.getTenantId());
            }
        }
        return out;
    }

    /* ---------------- 团队成员管理 ---------------- */

    /** 团队成员列表。任何团队成员都能看（协作需要知道有谁），但只有能管的人看到 canManage=true。 */
    public Dtos.TeamMembersResp listMembers(LoginUser u) {
        String tenantId = u.tenantId();
        if (tenantId == null || tenantId.isBlank()) {
            throw ApiException.badRequest("当前账号还没有归属团队");
        }
        List<TeamMember> rows = memberMapper.selectList(new LambdaQueryWrapper<TeamMember>()
                .eq(TeamMember::getTenantId, tenantId)
                .eq(TeamMember::getStatus, "active")
                .orderByAsc(TeamMember::getCreatedAt));
        Set<String> userIds = new HashSet<>();
        for (TeamMember m : rows) {
            userIds.add(m.getUserId());
        }
        /* 项目 owner 也是事实上的团队成员，即使没走邀请 —— 一并列出，否则「团队里看不到项目归谁」 */
        Map<String, User> users = new HashMap<>();
        if (!userIds.isEmpty()) {
            for (User uu : userMapper.selectBatchIds(userIds)) {
                users.put(uu.getId(), uu);
            }
        }
        List<Dtos.TeamMemberDto> out = new ArrayList<>();
        for (TeamMember m : rows) {
            User uu = users.get(m.getUserId());
            out.add(new Dtos.TeamMemberDto(m.getId(), m.getUserId(),
                    uu == null ? "" : uu.getUsername(),
                    uu == null ? "（账号已注销）" : uu.getNickname(),
                    uu == null ? "" : maskPhone(uu.getPhone()),
                    m.getRole(), m.getStatus(), fmt(m.getCreatedAt())));
        }
        TeamMember me = activeMemberOf(u.id());
        String myRole;
        if (me != null && tenantId.equals(me.getTenantId())) {
            myRole = me.getRole();
        } else if (u.isAdmin() || "tenant_admin".equals(u.role())) {
            myRole = "owner";
        } else {
            /* 还没走邀请、但自己就有项目 → 他就是这个团队的主人，前端据此渲染管理入口 */
            myRole = ownsAnyProjectInMyTenant(u) ? "owner" : "viewer";
        }
        boolean canManage = canManageTeam(u);
        return new Dtos.TeamMembersResp(out, myRole, canManage);
    }

    /**
     * 能否邀请/改角色/移除成员：平台 admin、租户管理员、团队 owner，
     * 以及**在该租户下拥有项目的人**。
     *
     * <p>最后那一条不是随手加的：team_members 初始为空，如果只认「表里的 owner」，
     * 那么任何普通用户都永远无法邀请第一个人（没人能给他发 owner 角色）——
     * 功能等于锁死。有项目 = 这个团队是他自己做起来的，让他当主人是唯一自洽的起点。
     */
    public boolean canManageTeam(LoginUser u) {
        if (u.isAdmin() || "tenant_admin".equals(u.role())) {
            return true;
        }
        TeamMember me = activeMemberOf(u.id());
        if (me != null && "owner".equals(me.getRole())) {
            return true;
        }
        return ownsAnyProjectInMyTenant(u);
    }

    /** 我在自己租户下是否有项目（有 = 事实上的团队主人） */
    private boolean ownsAnyProjectInMyTenant(LoginUser u) {
        String tenantId = u.tenantId();
        if (tenantId == null || tenantId.isBlank()) {
            return false;
        }
        Long n = projectMapper.selectCount(new LambdaQueryWrapper<Project>()
                .eq(Project::getOwnerId, u.id())
                .eq(Project::getTenantId, tenantId));
        return n != null && n > 0;
    }

    /**
     * 邀请成员。按「手机号或用户名」找人 —— 只允许已注册账号，
     * 不做「发邀请链接给未注册的人」（那要另做一套注册-绑定流程，本期不做）。
     */
    @Transactional
    public Dtos.TeamMemberDto invite(LoginUser u, String account, String role) {
        if (!canManageTeam(u)) {
            throw new ApiException(403, "只有团队所有者或管理员可以邀请成员");
        }
        String tenantId = u.tenantId();
        if (tenantId == null || tenantId.isBlank()) {
            throw ApiException.badRequest("当前账号还没有归属团队");
        }
        String acc = account == null ? "" : account.trim();
        if (acc.isEmpty()) {
            throw ApiException.badRequest("请填写手机号或用户名");
        }
        String r = role == null || role.isBlank() ? "writer" : role.trim();
        if (!VALID_ROLES.contains(r)) {
            throw ApiException.badRequest("角色不合法");
        }
        if ("owner".equals(r) && !u.isAdmin() && !"tenant_admin".equals(u.role())) {
            /* 不允许自己造出另一个 owner：owner 能删项目、能移除成员，等同把团队交出去。
               真要转移所有权，走「改角色」，那也应该由现任 owner 或管理员操作。 */
            throw new ApiException(403, "只有平台管理员或租户管理员可以授予「所有者」角色");
        }
        List<User> found = userMapper.selectList(new LambdaQueryWrapper<User>()
                .and(w -> w.eq(User::getPhone, acc).or().eq(User::getUsername, acc))
                .last("limit 1"));
        if (found.isEmpty()) {
            throw ApiException.notFound("没有找到该账号，请确认对方已注册");
        }
        User target = found.get(0);
        if (target.getId().equals(u.id())) {
            throw ApiException.badRequest("不需要邀请自己");
        }
        /* [v274] 同租户兜底：团队成员记录的 tenant 取自邀请者，若被邀请人本身属于其它租户，
           这条记录就会和他自己的 users.tenant_id 打架 ——
           表现是「他在你的团队里能看你的项目，但租户后台的用户列表里没有他」，
           两套口径对不上，排查起来极难。所以跨租户协作必须先把账号归到同一租户（平台管理员做）。 */
        if (target.getTenantId() == null || !target.getTenantId().equals(tenantId)) {
            throw ApiException.badRequest("该账号属于其它租户，不能加入本团队。"
                    + "如需跨公司协作，请平台管理员先把账号归到本租户名下");
        }
        /* 已被别的团队占用 → 拒绝。跨团队共享靠 tenant 隔离，一个人同时属于两个团队
           会让「项目列表按团队查」出现语义歧义，本期不做多团队归属。 */
        TeamMember exists = activeMemberOf(target.getId());
        if (exists != null) {
            if (tenantId.equals(exists.getTenantId())) {
                throw ApiException.badRequest("该账号已在团队中，可直接修改角色");
            }
            throw ApiException.badRequest("该账号已加入其它团队");
        }
        TeamMember m = new TeamMember();
        m.setId(Secure.uuid());
        m.setTenantId(tenantId);
        m.setUserId(target.getId());
        m.setRole(r);
        m.setStatus("active");
        m.setInvitedBy(u.id());
        memberMapper.insert(m);
        log.info("[team] {} 邀请 {} 加入团队 {} 角色={}", u.id(), target.getId(), tenantId, r);
        return new Dtos.TeamMemberDto(m.getId(), target.getId(), target.getUsername(),
                target.getNickname(), maskPhone(target.getPhone()), m.getRole(), m.getStatus(),
                fmt(m.getCreatedAt()));
    }

    @Transactional
    public Dtos.OkResp updateRole(LoginUser u, String memberId, String role) {
        if (!canManageTeam(u)) {
            throw new ApiException(403, "只有团队所有者或管理员可以修改角色");
        }
        TeamMember m = requireMemberInMyTeam(u, memberId);
        String r = role == null ? "" : role.trim();
        if (!VALID_ROLES.contains(r)) {
            throw ApiException.badRequest("角色不合法");
        }
        if ("owner".equals(r) && !u.isAdmin() && !"tenant_admin".equals(u.role())) {
            throw new ApiException(403, "只有平台管理员或租户管理员可以授予「所有者」角色");
        }
        m.setRole(r);
        m.setUpdatedAt(new Date());
        memberMapper.updateById(m);
        return new Dtos.OkResp(true);
    }

    @Transactional
    public Dtos.OkResp remove(LoginUser u, String memberId) {
        if (!canManageTeam(u)) {
            throw new ApiException(403, "只有团队所有者或管理员可以移除成员");
        }
        TeamMember m = requireMemberInMyTeam(u, memberId);
        if (m.getUserId().equals(u.id())) {
            throw ApiException.badRequest("不能移除自己");
        }
        /* 软删除：保留邀请痕迹，便于排查「谁什么时候被移出」 */
        m.setStatus("removed");
        m.setUpdatedAt(new Date());
        memberMapper.updateById(m);
        return new Dtos.OkResp(true);
    }

    private TeamMember requireMemberInMyTeam(LoginUser u, String memberId) {
        TeamMember m = memberMapper.selectById(memberId);
        if (m == null || !"active".equals(m.getStatus())) {
            throw ApiException.notFound("成员不存在");
        }
        if (u.tenantId() == null || !u.tenantId().equals(m.getTenantId())) {
            throw new ApiException(403, "无权操作其它团队的成员");
        }
        return m;
    }

    /** 手机号脱敏：团队成员列表是协作界面，不该把别人完整手机号铺在主列表里 */
    private static String maskPhone(String phone) {
        if (phone == null || phone.length() < 7) {
            return phone == null ? "" : phone;
        }
        return phone.substring(0, 3) + "****" + phone.substring(phone.length() - 4);
    }

    private static String fmt(Date d) {
        if (d == null) {
            return "";
        }
        return new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm").format(d);
    }
}
