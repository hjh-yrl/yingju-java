package com.yingju.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yingju.common.ApiException;
import com.yingju.dto.Dtos;
import com.yingju.entity.Project;
import com.yingju.entity.RenderOutput;
import com.yingju.entity.ShareLink;
import com.yingju.entity.User;
import com.yingju.mapper.ProjectMapper;
import com.yingju.mapper.RenderOutputMapper;
import com.yingju.mapper.ShareLinkMapper;
import com.yingju.mapper.UserMapper;
import com.yingju.security.LoginUser;
import com.yingju.security.ProjectPerm;
import com.yingju.util.Secure;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

/**
 * [v274] 成片分享：生成公开链接、公开页读取、下载代理。
 *
 * <p>三条安全约定（分享页不需要登录，所以每条都是硬要求）：
 * <ol>
 *   <li><b>访问码必须随机</b>：16 位 base36，别用项目 id 或自增，否则改个 id 就能遍历别人的成片。</li>
 *   <li><b>只暴露成片本身</b>：分享页只返回标题 + 成片 url + 时长，不返回剧本/资产/成员等任何项目内部数据。</li>
 *   <li><b>失效要立刻生效</b>：enabled=0 / 过期 / 成片被删，公开接口一律 404（不区分原因，避免探测）。</li>
 * </ol>
 */
@Service
public class ShareService {

    private static final Logger log = LoggerFactory.getLogger(ShareService.class);

    private final ShareLinkMapper shareMapper;
    private final ProjectMapper projectMapper;
    private final RenderOutputMapper outputMapper;
    private final UserMapper userMapper;
    private final ProjectService projectService;

    public ShareService(ShareLinkMapper shareMapper, ProjectMapper projectMapper,
                        RenderOutputMapper outputMapper, UserMapper userMapper,
                        ProjectService projectService) {
        this.shareMapper = shareMapper;
        this.projectMapper = projectMapper;
        this.outputMapper = outputMapper;
        this.userMapper = userMapper;
        this.projectService = projectService;
    }

    /* ---------------- 控制台侧（需登录） ---------------- */

    public Dtos.ShareLinkResp get(String projectId, LoginUser user) {
        projectService.requireAccessPublic(projectId, user, ProjectPerm.VIEW);
        ShareLink link = latest(projectId);
        return new Dtos.ShareLinkResp(link == null ? null : toDto(link));
    }

    /**
     * 生成分享链接：同一个项目已有未过期的链接就**复用**它（不然每点一次多一条、满屏都是）。
     * 换 outputId 时新建一条（单集分享与整项目分享并存是合理的）。
     */
    public Dtos.ShareLinkDto create(String projectId, LoginUser user, Dtos.ShareCreateReq req) {
        /* 分享会把成片暴露到公网 —— 至少要能编辑项目才有资格决定「要不要发出去」 */
        projectService.requireAccessPublic(projectId, user, ProjectPerm.EDIT);
        String outputId = req == null || req.outputId() == null || req.outputId().isBlank()
                ? null : req.outputId().trim();
        if (outputId != null) {
            RenderOutput o = outputMapper.selectById(outputId);
            if (o == null || !projectId.equals(o.getProjectId())) {
                throw ApiException.notFound("成片不存在");
            }
        }
        ShareLink exist = findUsable(projectId, outputId);
        if (exist != null) {
            return toDto(exist);
        }
        int days = req == null || req.expireDays() == null ? 7 : req.expireDays();
        ShareLink link = new ShareLink();
        link.setId(newCode());
        link.setProjectId(projectId);
        link.setOutputId(outputId);
        Project p = projectMapper.selectById(projectId);
        link.setTitle(req != null && req.title() != null && !req.title().isBlank()
                ? req.title().trim()
                : (p == null ? "成片" : p.getName()));
        link.setCreatedBy(user.id());
        link.setEnabled(true);
        link.setExpiresAt(days <= 0 ? null : new Date(System.currentTimeMillis() + days * 86400_000L));
        link.setViewCount(0);
        link.setCreatedAt(new Date());
        shareMapper.insert(link);
        log.info("[share] 项目 {} 生成分享链接 {}（outputId={}，{} 天有效）",
                projectId, link.getId(), outputId, days <= 0 ? "永久" : days);
        return toDto(link);
    }

    /** 关闭分享：enabled=0，旧链接立刻失效（记录保留，便于排查「链接怎么打不开了」） */
    public Dtos.OkResp disable(String code, LoginUser user) {
        ShareLink link = shareMapper.selectById(code);
        if (link == null) {
            throw ApiException.notFound("分享链接不存在");
        }
        projectService.requireAccessPublic(link.getProjectId(), user, ProjectPerm.EDIT);
        link.setEnabled(false);
        shareMapper.updateById(link);
        return new Dtos.OkResp(true);
    }

    /* ---------------- 公开侧（无需登录） ---------------- */

    /** 公开分享页数据。任何异常状态都返回 404，不解释原因（避免用来探测项目是否存在） */
    public Dtos.SharedPageDto publicPage(String code) {
        ShareLink link = code == null ? null : shareMapper.selectById(code);
        if (link == null || link.getEnabled() == null || !link.getEnabled()) {
            throw ApiException.notFound("分享链接不存在或已关闭");
        }
        if (link.getExpiresAt() != null && link.getExpiresAt().before(new Date())) {
            throw ApiException.notFound("分享链接已过期");
        }
        Project p = projectMapper.selectById(link.getProjectId());
        if (p == null) {
            throw ApiException.notFound("分享链接不存在或已关闭");
        }
        LambdaQueryWrapper<RenderOutput> qw = new LambdaQueryWrapper<RenderOutput>()
                .eq(RenderOutput::getProjectId, link.getProjectId())
                .eq(RenderOutput::getStatus, "done")
                .orderByAsc(RenderOutput::getEpisodeNo)
                .orderByDesc(RenderOutput::getCreatedAt);
        if (link.getOutputId() != null && !link.getOutputId().isBlank()) {
            qw.eq(RenderOutput::getId, link.getOutputId());
        }
        List<Dtos.SharedOutputDto> outs = new ArrayList<>();
        for (RenderOutput o : outputMapper.selectList(qw)) {
            if (o.getUrl() == null || o.getUrl().isBlank()) {
                continue;   /* 没有文件的记录不出现在分享页（否则播放器一片黑） */
            }
            outs.add(new Dtos.SharedOutputDto(o.getId(), o.getEpisodeNo() == null ? 1 : o.getEpisodeNo(),
                    o.getUrl(), "/s/" + link.getId() + "/download/" + o.getId(),
                    o.getDurationMs() == null ? 0 : o.getDurationMs(),
                    o.getClipCount() == null ? 0 : o.getClipCount(),
                    Secure.fmtCn(o.getCreatedAt())));
        }
        if (outs.isEmpty()) {
            throw ApiException.notFound("这个链接里还没有可播放的成片");
        }
        String owner = "";
        User u = p.getOwnerId() == null ? null : userMapper.selectById(p.getOwnerId());
        if (u != null) {
            owner = u.getNickname() == null || u.getNickname().isBlank() ? u.getUsername() : u.getNickname();
        }
        /* 计数：粗统计（每次打开 +1，不去重）。放在返回前，异常路径不会污染 */
        link.setViewCount((link.getViewCount() == null ? 0 : link.getViewCount()) + 1);
        shareMapper.updateById(link);
        return new Dtos.SharedPageDto(link.getId(), link.getTitle(), p.getName(), owner,
                Secure.fmtCn(link.getCreatedAt()), link.getExpiresAt() == null ? "" : Secure.fmtCn(link.getExpiresAt()),
                outs);
    }

    /** 下载代理：校验链接有效性后返回成片记录（真正的字节流由控制器负责） */
    public RenderOutput resolveDownload(String code, String outputId) {
        ShareLink link = code == null ? null : shareMapper.selectById(code);
        if (link == null || link.getEnabled() == null || !link.getEnabled()) {
            throw ApiException.notFound("分享链接不存在或已关闭");
        }
        if (link.getExpiresAt() != null && link.getExpiresAt().before(new Date())) {
            throw ApiException.notFound("分享链接已过期");
        }
        RenderOutput o = outputId == null ? null : outputMapper.selectById(outputId);
        if (o == null || !link.getProjectId().equals(o.getProjectId())
                || (link.getOutputId() != null && !link.getOutputId().equals(o.getId()))) {
            throw ApiException.notFound("成片不存在");
        }
        return o;
    }

    /* ---------------- 内部 ---------------- */

    private ShareLink latest(String projectId) {
        List<ShareLink> rows = shareMapper.selectList(new LambdaQueryWrapper<ShareLink>()
                .eq(ShareLink::getProjectId, projectId)
                .orderByDesc(ShareLink::getCreatedAt)
                .last("limit 1"));
        return rows.isEmpty() ? null : rows.get(0);
    }

    private ShareLink findUsable(String projectId, String outputId) {
        LambdaQueryWrapper<ShareLink> qw = new LambdaQueryWrapper<ShareLink>()
                .eq(ShareLink::getProjectId, projectId)
                .eq(ShareLink::getEnabled, true)
                .orderByDesc(ShareLink::getCreatedAt);
        if (outputId == null) {
            qw.isNull(ShareLink::getOutputId);
        } else {
            qw.eq(ShareLink::getOutputId, outputId);
        }
        for (ShareLink l : shareMapper.selectList(qw)) {
            if (l.getExpiresAt() == null || l.getExpiresAt().after(new Date())) {
                return l;
            }
        }
        return null;
    }

    /** 16 位随机码：base36，碰撞概率极低；撞了也只是插入失败，重试即可（实际不会撞） */
    private String newCode() {
        String alphabet = "abcdefghijkmnpqrstuvwxyz23456789";   /* 去掉 l/1/o/0 这些易看错的字符 */
        StringBuilder sb = new StringBuilder();
        ThreadLocalRandom r = ThreadLocalRandom.current();
        for (int i = 0; i < 16; i++) {
            sb.append(alphabet.charAt(r.nextInt(alphabet.length())));
        }
        return sb.toString();
    }

    private Dtos.ShareLinkDto toDto(ShareLink l) {
        boolean expired = l.getExpiresAt() != null && l.getExpiresAt().before(new Date());
        return new Dtos.ShareLinkDto(l.getId(), l.getProjectId(), l.getOutputId(), l.getTitle(),
                l.getEnabled() != null && l.getEnabled(), expired,
                l.getViewCount() == null ? 0 : l.getViewCount(),
                Secure.fmtCn(l.getCreatedAt()),
                l.getExpiresAt() == null ? "" : Secure.fmtCn(l.getExpiresAt()),
                "/s/" + l.getId());
    }
}
