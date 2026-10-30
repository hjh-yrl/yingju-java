package com.yingju.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yingju.common.ApiException;
import com.yingju.dto.Dtos;
import com.yingju.entity.Project;
import com.yingju.entity.Series;
import com.yingju.mapper.ProjectMapper;
import com.yingju.mapper.SeriesMapper;
import com.yingju.security.LoginUser;
import com.yingju.security.ProjectPerm;
import com.yingju.util.Secure;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * [v274] 系列剧分组。
 *
 * <p>三件事：建/改/删系列、把项目挂到系列上、按系列找「同系列的其它项目」（供资产复用筛选）。
 *
 * <p>🔴 **系列绝不参与权限判定**。系列里的项目仍逐个项目走 {@link TeamAccessService}；
 * 否则随便建个系列把别人的项目 id 塞进来，就等于绕过团队权限。所以：
 * <ul>
 *   <li>挂项目进系列要求对该项目有 <b>EDIT</b> 权限；</li>
 *   <li>列系列时 projectCount 只统计<b>我有权限的项目</b>，不是数据库里 series_id 相同的总数。</li>
 * </ul>
 */
@Service
public class SeriesService {

    private static final Logger log = LoggerFactory.getLogger(SeriesService.class);

    private final SeriesMapper seriesMapper;
    private final ProjectMapper projectMapper;
    private final TeamAccessService teamAccess;

    public SeriesService(SeriesMapper seriesMapper, ProjectMapper projectMapper, TeamAccessService teamAccess) {
        this.seriesMapper = seriesMapper;
        this.projectMapper = projectMapper;
        this.teamAccess = teamAccess;
    }

    public Dtos.SeriesResp list(LoginUser user) {
        LambdaQueryWrapper<Series> qw = new LambdaQueryWrapper<>();
        if (user.isAdmin()) {
            /* admin 看全部（后台排障用）；普通用户只看自己建的 + 本租户的 */
        } else if (user.tenantId() != null && !user.tenantId().isBlank()) {
            String tid = user.tenantId();
            String uid = user.id();
            qw.and(w -> w.eq(Series::getCreatedBy, uid).or().eq(Series::getTenantId, tid));
        } else {
            qw.eq(Series::getCreatedBy, user.id());
        }
        qw.orderByDesc(Series::getCreatedAt);

        /* 一次查完我的全部可见项目，再在内存里分组 —— 避免每个系列来一次 count */
        Map<String, Integer> countBySeries = new LinkedHashMap<>();
        List<Project> mine = projectMapper.selectList(new LambdaQueryWrapper<Project>()
                .eq(Project::getOwnerId, user.id()));
        for (Project p : mine) {
            if (p.getSeriesId() != null) {
                countBySeries.merge(p.getSeriesId(), 1, Integer::sum);
            }
        }

        List<Dtos.SeriesDto> out = new ArrayList<>();
        for (Series s : seriesMapper.selectList(qw)) {
            out.add(new Dtos.SeriesDto(s.getId(), s.getName(), s.getDescription(),
                    countBySeries.getOrDefault(s.getId(), 0), fmt(s.getCreatedAt())));
        }
        return new Dtos.SeriesResp(out);
    }

    public Dtos.SeriesDto create(LoginUser user, Dtos.SeriesSaveReq req) {
        String name = req == null || req.name() == null ? "" : req.name().trim();
        if (name.isEmpty()) {
            throw ApiException.badRequest("系列名称不能为空");
        }
        if (name.length() > 80) {
            throw ApiException.badRequest("系列名称最长 80 个字");
        }
        /* 同名冲突：同租户下唯一。先查一次给出人话提示，别让用户看数据库唯一键报错 */
        Series dup = findByName(user, name);
        if (dup != null) {
            throw ApiException.badRequest("已存在同名系列「" + name + "」");
        }
        Series s = new Series();
        s.setId(Secure.uuid());
        s.setTenantId(user.tenantId());
        s.setName(name);
        s.setDescription(req.description() == null ? "" : req.description().trim());
        s.setCreatedBy(user.id());
        s.setCreatedAt(new Date());
        seriesMapper.insert(s);
        log.info("[series] {} 新建系列「{}」({})", user.id(), name, s.getId());
        return new Dtos.SeriesDto(s.getId(), s.getName(), s.getDescription(), 0, fmt(s.getCreatedAt()));
    }

    public Dtos.SeriesDto update(String seriesId, LoginUser user, Dtos.SeriesSaveReq req) {
        Series s = requireManageable(seriesId, user);
        String name = req == null || req.name() == null ? "" : req.name().trim();
        if (name.isEmpty()) {
            throw ApiException.badRequest("系列名称不能为空");
        }
        Series dup = findByName(user, name);
        if (dup != null && !dup.getId().equals(s.getId())) {
            throw ApiException.badRequest("已存在同名系列「" + name + "」");
        }
        s.setName(name);
        s.setDescription(req.description() == null ? "" : req.description().trim());
        seriesMapper.updateById(s);
        return new Dtos.SeriesDto(s.getId(), s.getName(), s.getDescription(), 0, fmt(s.getCreatedAt()));
    }

    /** 删系列：只解开项目归属，**不碰项目本身**（用户的剧不能因为删分组而消失） */
    @Transactional
    public Dtos.OkResp delete(String seriesId, LoginUser user) {
        Series s = requireManageable(seriesId, user);
        List<Project> projects = projectMapper.selectList(new LambdaQueryWrapper<Project>()
                .eq(Project::getSeriesId, seriesId));
        for (Project p : projects) {
            p.setSeriesId(null);
            projectMapper.updateById(p);
        }
        seriesMapper.deleteById(seriesId);
        log.info("[series] 删系列「{}」({})，解绑 {} 个项目", s.getName(), seriesId, projects.size());
        return new Dtos.OkResp(true);
    }

    /* ---------------- 项目 ↔ 系列 ---------------- */

    public Dtos.ProjectSeriesDto projectSeries(String projectId, LoginUser user) {
        Project p = requireVisibleProject(projectId, user);
        Series s = p.getSeriesId() == null ? null : seriesMapper.selectById(p.getSeriesId());
        return new Dtos.ProjectSeriesDto(p.getId(), p.getSeriesId(), s == null ? null : s.getName());
    }

    public Dtos.ProjectSeriesDto setProjectSeries(String projectId, LoginUser user, Dtos.ProjectSeriesReq req) {
        Project p = projectMapper.selectById(projectId);
        if (p == null) {
            throw ApiException.notFound("项目不存在");
        }
        if (!teamAccess.permOf(p, user).atLeast(ProjectPerm.EDIT)) {
            throw ApiException.forbidden("无权修改该项目");
        }
        String sid = req == null || req.seriesId() == null || req.seriesId().isBlank() ? null : req.seriesId().trim();
        Series s = null;
        if (sid != null) {
            s = seriesMapper.selectById(sid);
            if (s == null) {
                throw ApiException.notFound("系列不存在");
            }
            /* 只能挂到自己的（或本租户的）系列上，避免把项目塞进别人的系列做旁路探测 */
            boolean ok = user.isAdmin() || user.id().equals(s.getCreatedBy())
                    || (s.getTenantId() != null && s.getTenantId().equals(user.tenantId()));
            if (!ok) {
                throw ApiException.forbidden("无权使用该系列");
            }
        }
        p.setSeriesId(sid);
        projectMapper.updateById(p);
        return new Dtos.ProjectSeriesDto(p.getId(), sid, s == null ? null : s.getName());
    }

    /** 同系列其它项目 id（不含自己）—— 资产复用对话框按这个筛源项目 */
    public List<String> siblingProjectIds(String projectId) {
        Project p = projectMapper.selectById(projectId);
        if (p == null || p.getSeriesId() == null) {
            return new ArrayList<>();
        }
        List<Project> all = projectMapper.selectList(new LambdaQueryWrapper<Project>()
                .eq(Project::getSeriesId, p.getSeriesId()));
        List<String> ids = new ArrayList<>();
        for (Project x : all) {
            if (!x.getId().equals(projectId)) {
                ids.add(x.getId());
            }
        }
        return ids;
    }

    /* ---------------- 工具 ---------------- */

    private Series findByName(LoginUser user, String name) {
        LambdaQueryWrapper<Series> qw = new LambdaQueryWrapper<Series>().eq(Series::getName, name);
        if (user.tenantId() != null && !user.tenantId().isBlank()) {
            qw.eq(Series::getTenantId, user.tenantId());
        } else {
            qw.eq(Series::getCreatedBy, user.id());
        }
        qw.last("limit 1");
        List<Series> rows = seriesMapper.selectList(qw);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private Series requireManageable(String seriesId, LoginUser user) {
        Series s = seriesMapper.selectById(seriesId);
        if (s == null) {
            throw ApiException.notFound("系列不存在");
        }
        boolean ok = user.isAdmin() || user.id().equals(s.getCreatedBy())
                || ("tenant_admin".equals(user.role()) && s.getTenantId() != null
                    && s.getTenantId().equals(user.tenantId()));
        if (!ok) {
            throw ApiException.forbidden("无权修改该系列");
        }
        return s;
    }

    private Project requireVisibleProject(String projectId, LoginUser user) {
        Project p = projectMapper.selectById(projectId);
        if (p == null) {
            throw ApiException.notFound("项目不存在");
        }
        if (!teamAccess.permOf(p, user).atLeast(ProjectPerm.VIEW)) {
            throw ApiException.forbidden("无权查看该项目");
        }
        return p;
    }

    private static String fmt(Date d) {
        return d == null ? "" : new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm").format(d);
    }
}
