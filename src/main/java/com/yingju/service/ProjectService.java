package com.yingju.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.yingju.common.ApiException;
import com.yingju.dto.Dtos;
import com.yingju.dto.Mappers;
import com.yingju.entity.Asset;
import com.yingju.entity.AssetImage;
import com.yingju.entity.AssetReference;
import com.yingju.entity.ContentVersion;
import com.yingju.entity.Episode;
import com.yingju.entity.Project;
import com.yingju.entity.Scene;
import com.yingju.entity.ShareLink;
import com.yingju.entity.Script;
import com.yingju.entity.Shot;
import com.yingju.entity.ShotLens;
import com.yingju.entity.ShotVideoHistory;
import com.yingju.entity.Storyboard;
import com.yingju.mapper.AssetImageMapper;
import com.yingju.mapper.AssetMapper;
import com.yingju.mapper.AssetReferenceMapper;
import com.yingju.mapper.ContentVersionMapper;
import com.yingju.mapper.EpisodeMapper;
import com.yingju.mapper.ProjectMapper;
import com.yingju.mapper.SceneMapper;
import com.yingju.mapper.ScriptMapper;
import com.yingju.mapper.ShareLinkMapper;
import com.yingju.mapper.ShotLensMapper;
import com.yingju.mapper.ShotMapper;
import com.yingju.mapper.ShotVideoHistoryMapper;
import com.yingju.mapper.StoryboardMapper;
import com.yingju.security.LoginUser;
import com.yingju.security.ProjectPerm;
import com.yingju.service.workflow.WorkflowModels;   /* [v185] stripAiSections：剥离 AI 段还原用户原话 */
import com.yingju.storage.StorageService;
import com.yingju.util.Secure;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 项目/集/幕 服务（对齐线上 /projects /episodes /scenes 全部语义）。
 * 权限：owner 或 admin；级联：删项目/集/幕时同步清理子级（episodes/scenes/shots/scripts/storyboards/assets）。
 */
@Service
public class ProjectService {

    private final ProjectMapper projectMapper;
    private final EpisodeMapper episodeMapper;
    private final SceneMapper sceneMapper;
    private final ScriptMapper scriptMapper;
    private final StoryboardMapper storyboardMapper;
    private final AssetMapper assetMapper;
    private final ShotMapper shotMapper;
    private final ShotLensMapper shotLensMapper;
    private final ShotVideoHistoryMapper shotVideoHistoryMapper;
    private final AssetImageMapper assetImageMapper;
    private final AssetReferenceMapper assetReferenceMapper;
    /* [v274] 版本快照连坐清理（此前漏删，删项目后 content_versions 留孤儿行） */
    private final ContentVersionMapper contentVersionMapper;
    /* [v274] 存储回收：共用 URL 的资产文件不能盲删 */
    private final StorageGc storageGc;
    /* [v274] 分享链接连坐清理（项目删了，/s/xxx 必须立刻 404，不能留孤儿行） */
    private final ShareLinkMapper shareLinkMapper;
    private final StorageService storage;
    /* [v185] upsertScript 合并用（保留服务端字段，见该方法注释） */
    private final com.fasterxml.jackson.databind.ObjectMapper om;
    /* [v274] 权限判据唯一来源（团队角色 → ProjectPerm） */
    private final TeamAccessService teamAccess;

    private static final Logger log = LoggerFactory.getLogger(ProjectService.class);

    public ProjectService(ProjectMapper projectMapper, EpisodeMapper episodeMapper, SceneMapper sceneMapper,
                          ScriptMapper scriptMapper, StoryboardMapper storyboardMapper, AssetMapper assetMapper,
                          ShotMapper shotMapper, ShotLensMapper shotLensMapper,
                          ShotVideoHistoryMapper shotVideoHistoryMapper, AssetImageMapper assetImageMapper,
                          AssetReferenceMapper assetReferenceMapper,
                          ContentVersionMapper contentVersionMapper,
                          StorageGc storageGc,
                          ShareLinkMapper shareLinkMapper,
                          StorageService storage,
                          com.fasterxml.jackson.databind.ObjectMapper om,
                          TeamAccessService teamAccess) {
        this.om = om;
        this.teamAccess = teamAccess;
        this.projectMapper = projectMapper;
        this.episodeMapper = episodeMapper;
        this.sceneMapper = sceneMapper;
        this.scriptMapper = scriptMapper;
        this.storyboardMapper = storyboardMapper;
        this.assetMapper = assetMapper;
        this.shotMapper = shotMapper;
        this.shotLensMapper = shotLensMapper;
        this.shotVideoHistoryMapper = shotVideoHistoryMapper;
        this.assetImageMapper = assetImageMapper;
        this.assetReferenceMapper = assetReferenceMapper;
        this.contentVersionMapper = contentVersionMapper;
        this.storageGc = storageGc;
        this.shareLinkMapper = shareLinkMapper;
        this.storage = storage;
    }

    /* ---------------- 权限 ---------------- */

    /**
     * [v274] 取项目并校验**可写**权限（EDIT 及以上）；缺失 404 / 越权 403（消息与线上一致）。
     *
     * <p>⚠️ 全项目 30+ 处调用它，语义刻意保持「可写」而不是「可见」——
     * 这些路径里绝大多数是生成/上传/改剧本等写操作，若放宽成 VIEW，
     * 只读成员就能触发生成（花 owner 的积分）。要放行只读，请用 {@link #requireVisible}。
     */
    public Project requireOwned(String projectId, LoginUser user) {
        return requireAccess(projectId, user, ProjectPerm.EDIT);
    }

    /** [v274] 取项目并校验**仅可见**（VIEW 及以上）—— 只读/审片成员要读的接口必须用它 */
    public Project requireVisible(String projectId, LoginUser user) {
        return requireAccess(projectId, user, ProjectPerm.VIEW);
    }

    private Project requireAccess(String projectId, LoginUser user, ProjectPerm need) {
        Project p = projectMapper.selectById(projectId);
        if (p == null) {
            throw ApiException.notFound("项目不存在");
        }
        if (!teamAccess.permOf(p, user).atLeast(need)) {
            throw new ApiException(403, "无权访问该项目");
        }
        return p;
    }

    /** [v274] 供其它 service 复用的权限校验入口（版本回滚、导出等），避免各自重复写判据 */
    public Project requireAccessPublic(String projectId, LoginUser user, ProjectPerm need) {
        return requireAccess(projectId, user, need);
    }

    /** [v274] 当前用户对项目的权限等级（前端据此灰掉不能做的按钮） */
    public ProjectPerm permOf(String projectId, LoginUser user) {
        Project p = projectMapper.selectById(projectId);
        return p == null ? ProjectPerm.NONE : teamAccess.permOf(p, user);
    }

    private boolean owned(Project p, LoginUser user) {
        return teamAccess.permOf(p, user).atLeast(ProjectPerm.EDIT);
    }

    /* ---------------- 项目 CRUD ---------------- */

    /**
     * [v274] 项目列表支持搜索 / 筛选 / 排序。
     *
     * <p>为什么参数放在服务端而不是前端内存过滤：`background` 这类长文本也在可搜范围内，
     * 前端全量拉取后过滤在项目数增长后会拖慢首屏；且后续接团队成员（非 owner 也可见）时
     * 前端拿到的本来就只是一部分，过滤逻辑必须跟可见性判定放在同一处。
     *
     * @param keyword 关键词，模糊匹配「项目名称」或「一句话概括」，空则不过滤
     * @param status  draft / producing / completed，空则不过滤
     * @param type    短剧 / 漫剧，空则不过滤
     * @param sort    createdAt(默认) / updatedAt / name
     * @param order   desc(默认) / asc
     */
    public Dtos.ProjectsResp listMine(LoginUser user, String keyword, String status, String type,
                                      String sort, String order) {
        LambdaQueryWrapper<Project> w = new LambdaQueryWrapper<>();
        /* [v274] 可见范围 = 我创建的 + 我所在团队的全部项目。
           「团队项目」这一项刻意按 tenant_id 放行，而不是逐项目授权 —— 这是产品选择：
           加入团队即共享该团队下的所有项目，一次邀请覆盖全部现有与将来新建的项目。
           ⚠️ 安全前提是「加入团队」必须显式：team_members 没有记录时这里走的是纯 owner 分支，
           行为与改造前完全一致。 */
        List<String> teamTenants = teamAccess.joinedTenantIds(user.id());
        if (teamTenants.isEmpty()) {
            w.eq(Project::getOwnerId, user.id());
        } else {
            w.and(q -> q.eq(Project::getOwnerId, user.id())
                    .or().in(Project::getTenantId, teamTenants));
        }
        String kw = keyword == null ? "" : keyword.trim();
        if (!kw.isEmpty()) {
            /* 必须用 and(...) 包一层：否则 or 会和外层的 owner_id 条件并列，
               变成「我的项目 OR 别人项目里名字匹配的」—— 越权泄露。 */
            w.and(q -> q.like(Project::getName, kw).or().like(Project::getLogline, kw));
        }
        if (status != null && !status.isBlank()) {
            w.eq(Project::getStatus, status.trim());
        }
        if (type != null && !type.isBlank()) {
            w.eq(Project::getType, type.trim());
        }
        boolean asc = "asc".equalsIgnoreCase(order);
        String sortKey = sort == null || sort.isBlank() ? "createdAt" : sort.trim();
        /* [v274-fix] 「名称」这一档不能交给 MySQL 默认 collation：utf8mb4 对中文是按 Unicode
           码点排的（测 U+6D4B < 豪 U+8C6A < 跳 U+8DF3 < 镜 U+955C），用户点「名称正序」看到的
           是完全乱序。GBK 码位对 GB2312 常用汉字约等于拼音序，实测能把 彩/测/豪/口 排成预期。
           ⚠️ 用了 last() 就**不能**再叠加 orderBy —— 否则 SQL 里出现两个 ORDER BY 直接 500。
           拼接的是常量串（asc/desc 来自枚举判断），无用户输入，无注入面。 */
        if ("name".equals(sortKey)) {
            w.last("ORDER BY CONVERT(name USING gbk) " + (asc ? "ASC" : "DESC") + ", id DESC");
        } else {
            switch (sortKey) {
                case "updatedAt" -> w.orderBy(true, asc, Project::getUpdatedAt);
                default -> w.orderBy(true, asc, Project::getCreatedAt);
            }
            /* 排序键可能重复（同名/同一毫秒创建）→ 补一个稳定次序，避免翻页抖动 */
            w.orderByDesc(Project::getId);
        }
        List<Project> rows = projectMapper.selectList(w);
        List<Dtos.ProjectDto> out = new ArrayList<>();
        for (Project p : rows) {
            out.add(detailDto(p));
        }
        return new Dtos.ProjectsResp(out);
    }

    public Dtos.ProjectResp detail(String projectId, LoginUser user) {
        /* [v274] 读接口 → VIEW：只读/审片成员也要能打开项目 */
        Project p = requireVisible(projectId, user);
        return new Dtos.ProjectResp(detailDto(p));
    }

    public Dtos.ProjectResp create(LoginUser user, Dtos.ProjectCreateReq req) {
        if (req.name() == null || req.name().trim().isEmpty()) {
            throw ApiException.badRequest("项目名称不能为空");
        }
        Project p = new Project();
        p.setId(Secure.uuid());
        p.setName(req.name().trim());
        /* [v162] 项目基础信息：一句话概括 + 项目背景（生成剧本时会喂给大模型） */
        p.setLogline(req.logline() == null ? "" : cut(req.logline().trim(), 500));
        p.setBackground(req.background() == null ? "" : cut(req.background().trim(), 2000));
        /* [v185] 同步沉淀**用户原始输入** —— AI 只读这一对列（ScriptGenOrchestrator 读它当 Step0 输入），
           永不写入。新建项目时前端只可能传用户手输的内容，但为统一口径也过一遍 stripAiSections
           （防止「复制粘贴别人项目里含 AI 段的文本」把 AI 内容当原话固化下来）。
           为什么这里必须做：用户每次改表单都会 PATCH 这两个字段，若只写 logline/background，
           而 *_original 一直为空，编排器的「优先读 original → 空则退回当前值」就会把
           「用户原话 + 上轮 AI 段」当成原话沉淀 → 滚雪球从另一条路径复发。 */
        p.setLoglineOriginal(cut(WorkflowModels.stripAiSections(req.logline()), 500));
        p.setBackgroundOriginal(cut(WorkflowModels.stripAiSections(req.background()), 2000));
        p.setType(req.type() == null || req.type().isBlank() ? "短剧" : req.type());
        p.setStatus("draft");
        p.setCurrentNode("script");
        // CRUD 上限 10（与线上一致；剧本生成的 totalEpisodes 上限为 99）
        p.setTotalEpisodes(clampEpisodes(req.totalEpisodes()));
        p.setAspectRatio(req.aspectRatio() == null || req.aspectRatio().isBlank() ? "9:16" : req.aspectRatio());
        p.setVideoResolution(req.videoResolution() == null || req.videoResolution().isBlank() ? "720P" : req.videoResolution());
        /* [v211] 是否需要剧本：默认需要；不需剧本 → 前端不渲染「剧本管理」，分镜里手动搭拍摄脚本 */
        p.setNeedScript(req.needScript() == null ? Boolean.TRUE : req.needScript());
        p.setTenantId(user.tenantId());
        p.setOwnerId(user.id());
        Date now = new Date();
        p.setCreatedAt(now);
        p.setUpdatedAt(now);
        projectMapper.insert(p);
        return new Dtos.ProjectResp(detailDto(p));
    }

    @Transactional
    /**
     * [v280] 覆盖项目剧本标签（AI 生成 / 导入识别落库时调用）。
     *
     * <p>为什么单开一个方法：三个写入方（生成、导入、用户手改）必须共用同一份清洗口径，
     * 且**清空**时要真的写成 NULL —— 走 updateById 会被 MyBatis-Plus 的 null 跳过策略静默忽略。
     *
     * @param tags 已清洗的标签；传空列表表示清空
     */
    public void replaceTags(String projectId, java.util.List<String> tags) {
        String json = com.yingju.util.ScriptTags.toJson(om, tags);
        projectMapper.update(null, new LambdaUpdateWrapper<Project>()
                .eq(Project::getId, projectId)
                .set(Project::getTags, json)
                .set(Project::getUpdatedAt, new Date()));
    }

    public Dtos.ProjectResp update(String projectId, LoginUser user, Dtos.ProjectUpdateReq req) {
        Project p = requireOwned(projectId, user);
        if (req.name() != null) {
            p.setName(req.name());
        }
        /* [v211] 「需要剧本」可后期切换（顶部导航随之增减） */
        if (req.needScript() != null) {
            p.setNeedScript(req.needScript());
        }
        /* [v162] 项目基础信息（前端「项目信息」面板可编辑，null 表示本次不改） */
        if (req.logline() != null) {
            p.setLogline(cut(req.logline().trim(), 500));
            /* [v185] 用户手改了原话 → original 列同步跟着变（否则改了原话，生成时用的还是旧原话）。
               剥掉 AI 段：用户看到的输入框里可能含上一轮 AI 追加的内容，把它当原话沉淀会污染下一轮。 */
            p.setLoglineOriginal(cut(WorkflowModels.stripAiSections(req.logline()), 500));
        }
        if (req.background() != null) {
            p.setBackground(cut(req.background().trim(), 2000));
            /* [v185] 同上 */
            p.setBackgroundOriginal(cut(WorkflowModels.stripAiSections(req.background()), 2000));
        }
        /* [v185] 前端「项目信息」输入框现在直接编辑 original 列（原话区），AI 走向另在只读区。
           传了 original 时：
             ① 用剥过 AI 段的值覆盖 original（用户框里若残留 AI 段不会沉淀）；
             ② **同时重置 logline/background 为纯原话** —— 旧的 AI 走向属于上一轮选定方向，
                用户既然改了原话，那段走向已失效，留着只会让大模型读到过期设定。
                下次生成时 Step0 会重新拼「新原话 + 新走向」。 */
        if (req.loglineOriginal() != null) {
            String v = cut(WorkflowModels.stripAiSections(req.loglineOriginal()), 500);
            p.setLoglineOriginal(v);
            p.setLogline(v);
        }
        if (req.backgroundOriginal() != null) {
            String v = cut(WorkflowModels.stripAiSections(req.backgroundOriginal()), 2000);
            p.setBackgroundOriginal(v);
            p.setBackground(v);
        }
        /* [v280] 剧本标签：null=不改；[] = 清空。
           🔴 必须走 UpdateWrapper 显式 set：MyBatis-Plus 的 updateById 默认跳过 null 字段，
           而「清空标签」的落库值正好是 null → 用 updateById 会**静默清不掉**（用户删完标签刷新又回来了）。 */
        if (req.tags() != null) {
            /* 落库与 AI 写入共用同一条路径（replaceTags），避免两套清洗口径 */
            replaceTags(projectId, req.tags());
            p.setTags(com.yingju.util.ScriptTags.toJson(om, req.tags()));
        }
        if (req.type() != null) {
            p.setType(req.type());
        }
        if (req.status() != null) {
            p.setStatus(req.status());
        }
        if (req.currentNode() != null) {
            p.setCurrentNode(req.currentNode());
        }
        if (req.aspectRatio() != null) {
            p.setAspectRatio(req.aspectRatio());
        }
        if (req.videoResolution() != null) {
            p.setVideoResolution(req.videoResolution());
        }
        if (req.totalEpisodes() != null) {
            p.setTotalEpisodes(clampEpisodes(req.totalEpisodes()));
        }
        if (req.exportProgress() != null) {
            p.setExportProgress(req.exportProgress());
        }
        if (req.exportUrl() != null) {
            p.setExportUrl(req.exportUrl());
        }
        if (req.subtitles() != null) {
            p.setSubtitles(Mappers.stringify(req.subtitles()));
        }
        p.setUpdatedAt(new Date());
        projectMapper.updateById(p);

        // 剧本/旧分镜 整存整取
        if (req.script() != null) {
            upsertScript(projectId, req.script().toString());
        }
        if (req.storyboards() != null) {
            Storyboard sb = storyboardMapper.selectById(projectId);
            if (sb == null) {
                sb = new Storyboard();
                sb.setProjectId(projectId);
                sb.setContent(req.storyboards().toString());
                sb.setUpdatedAt(new Date());
                storyboardMapper.insert(sb);
            } else {
                sb.setContent(req.storyboards().toString());
                sb.setUpdatedAt(new Date());
                storyboardMapper.updateById(sb);
            }
        }
        // 资产全量替换（与线上一致：有 assets 字段则先删后插）
        if (req.assets() != null) {
            assetMapper.delete(new LambdaQueryWrapper<Asset>().eq(Asset::getProjectId, projectId));
            for (Dtos.ProjectAssetDto a : req.assets()) {
                if (a.name() == null || a.name().isBlank()) {
                    continue;
                }
                Asset asset = new Asset();
                String rawId = a.id();
                asset.setId(rawId == null || rawId.length() < 30 || rawId.startsWith("as-") ? Secure.uuid() : rawId);
                asset.setProjectId(projectId);
                asset.setKind(a.kind());
                asset.setName(a.name());
                asset.setDescription(a.description() == null ? "" : a.description());
                asset.setImageUrl(a.imageUrl() == null ? "" : a.imageUrl());
                asset.setStatus(a.status() == null ? "pending" : a.status());
                asset.setVisibility("private");
                asset.setPublicStatus("private");
                assetMapper.insert(asset);
            }
        }
        return new Dtos.ProjectResp(detailDto(p));
    }

    @Transactional
    public Dtos.OkResp delete(String projectId, LoginUser user) {
        requireOwned(projectId, user);
        List<Episode> eps = episodeMapper.selectList(new LambdaQueryWrapper<Episode>().eq(Episode::getProjectId, projectId));
        List<String> epIds = new ArrayList<>();
        for (Episode e : eps) {
            epIds.add(e.getId());
        }
        if (!epIds.isEmpty()) {
            List<Scene> scenes = sceneMapper.selectList(new LambdaQueryWrapper<Scene>().in(Scene::getEpisodeId, epIds));
            List<String> sceneIds = new ArrayList<>();
            for (Scene sc : scenes) {
                sceneIds.add(sc.getId());
            }
            if (!sceneIds.isEmpty()) {
                /* deleteShotsStorage 内部已连坐清理分镜镜头 + 视频历史 + 资产引用（[v120c/d]） */
                deleteShotsStorage(new LambdaQueryWrapper<Shot>().in(Shot::getSceneId, sceneIds));
                shotMapper.delete(new LambdaQueryWrapper<Shot>().in(Shot::getSceneId, sceneIds));
                /* [v120d] 幕级资产引用连坐清理 */
                assetReferenceMapper.delete(new LambdaQueryWrapper<AssetReference>()
                        .in(AssetReference::getSceneId, sceneIds));
            }
            sceneMapper.delete(new LambdaQueryWrapper<Scene>().in(Scene::getEpisodeId, epIds));
        }
        // 项目级兜底（含游离 scene 数据清理）
        deleteShotsStorage(new LambdaQueryWrapper<Shot>().eq(Shot::getProjectId, projectId));
        shotMapper.delete(new LambdaQueryWrapper<Shot>().eq(Shot::getProjectId, projectId));
        /* [v120d] 项目级资产引用连坐清理（此前漏删，项目删除后资产仍被判"被引用"而无法删除） */
        assetReferenceMapper.delete(new LambdaQueryWrapper<AssetReference>()
                .eq(AssetReference::getProjectId, projectId));
        episodeMapper.delete(new LambdaQueryWrapper<Episode>().eq(Episode::getProjectId, projectId));
        scriptMapper.deleteById(projectId);
        storyboardMapper.deleteById(projectId);
        /* [v120c] 项目级资产（project_id 归属，非用户资产库引用）存储对象同步删除
           [v274] 改成「先收集 URL，行删完再回收」—— 见下方 StorageGc 注释 */
        List<Asset> projAssets = assetMapper.selectList(new LambdaQueryWrapper<Asset>().eq(Asset::getProjectId, projectId));
        List<String> projAssetIds = new ArrayList<>();
        List<String> assetStorageUrls = new ArrayList<>();
        for (Asset pa : projAssets) {
            projAssetIds.add(pa.getId());
            assetStorageUrls.add(pa.getImageUrl());
            List<AssetImage> paImgs = assetImageMapper.selectList(new LambdaQueryWrapper<AssetImage>()
                    .eq(AssetImage::getAssetId, pa.getId()));
            for (AssetImage pi : paImgs) {
                assetStorageUrls.add(pi.getImageUrl());
            }
        }
        if (!projAssetIds.isEmpty()) {
            /* [v120d] 被删资产自身的引用记录一并清掉 */
            assetReferenceMapper.delete(new LambdaQueryWrapper<AssetReference>()
                    .in(AssetReference::getAssetId, projAssetIds));
            /* [v120d] 资产图片历史行连坐删除，避免残留孤儿图片记录 */
            assetImageMapper.delete(new LambdaQueryWrapper<AssetImage>()
                    .in(AssetImage::getAssetId, projAssetIds));
        }
        assetMapper.delete(new LambdaQueryWrapper<Asset>().eq(Asset::getProjectId, projectId));
        /* [v274] 存储文件回收放在「行删完之后」：跨项目复用的资产共用同一个图片 URL，
           此时若还有别的项目的资产行引用它，StorageGc 会跳过删除（否则另一部剧的图直接 404）。
           先删行再回收也是这里顺带修掉的老 bug 方向 —— 回收失败不该影响行删除。 */
        for (String url : assetStorageUrls) {
            storageGc.deleteIfOrphan(url, null, projectId);
        }
        /* [v274] 分享链接连坐删除：否则 /s/旧码 仍能打开（虽然项目已不存在会 404，但孤儿行白占） */
        shareLinkMapper.delete(new LambdaQueryWrapper<ShareLink>()
                .eq(ShareLink::getProjectId, projectId));
        /* [v274b] 版本快照连坐清理：快照 mediumtext 体积大，不删会留孤儿行占空间 */
        contentVersionMapper.delete(new LambdaQueryWrapper<ContentVersion>()
                .eq(ContentVersion::getProjectId, projectId));
        projectMapper.deleteById(projectId);
        return new Dtos.OkResp(true);
    }

    /* ---------------- 集 ---------------- */

    /** GET /projects/{id}/episodes：批量拉取消除 N+1（对齐 v45 episodeListDto） */
    public Dtos.EpisodesResp listEpisodes(String projectId, LoginUser user) {
        /* [v274] 读接口 → VIEW */
        requireVisible(projectId, user);
        List<Episode> eps = episodeMapper.selectList(new LambdaQueryWrapper<Episode>()
                .eq(Episode::getProjectId, projectId)
                .orderByAsc(Episode::getEpisodeNo)
                .last("limit 500"));
        if (eps.isEmpty()) {
            return new Dtos.EpisodesResp(List.of());
        }
        List<String> epIds = new ArrayList<>();
        for (Episode e : eps) {
            epIds.add(e.getId());
        }
        List<Scene> allScenes = sceneMapper.selectList(new LambdaQueryWrapper<Scene>()
                .in(Scene::getEpisodeId, epIds)
                .orderByAsc(Scene::getSceneNo)
                .last("limit 5000"));
        Map<String, List<Dtos.SceneDto>> byEpisode = new HashMap<>();
        for (Scene s : allScenes) {
            byEpisode.computeIfAbsent(s.getEpisodeId(), k -> new ArrayList<>()).add(Mappers.toSceneDto(s));
        }
        List<Dtos.EpisodeDto> out = new ArrayList<>();
        for (Episode e : eps) {
            out.add(Mappers.toEpisodeDto(e, byEpisode.getOrDefault(e.getId(), List.of())));
        }
        return new Dtos.EpisodesResp(out);
    }

    public Dtos.EpisodeResp createEpisode(String projectId, LoginUser user, Dtos.EpisodeCreateReq req) {
        requireOwned(projectId, user);
        Episode max = episodeMapper.selectOne(new LambdaQueryWrapper<Episode>()
                .eq(Episode::getProjectId, projectId)
                .orderByDesc(Episode::getEpisodeNo)
                .last("limit 1"));
        int episodeNo = (max == null ? 0 : max.getEpisodeNo()) + 1;
        Episode e = new Episode();
        e.setId(Secure.uuid());
        e.setProjectId(projectId);
        e.setEpisodeNo(episodeNo);
        e.setTitle(req.title() == null || req.title().trim().isEmpty() ? "第" + episodeNo + "集" : req.title().trim());
        e.setLogline(req.logline() == null ? "" : req.logline());
        e.setCoreConflict(req.coreConflict() == null ? "" : req.coreConflict());
        e.setPositioning(req.positioning() == null ? "" : req.positioning());
        Date now = new Date();
        e.setCreatedAt(now);
        e.setUpdatedAt(now);
        episodeMapper.insert(e);
        return new Dtos.EpisodeResp(Mappers.toEpisodeDto(e, List.of()));
    }

    /** PATCH /episodes/{id}：body 带 reorderList 走批量重排（线上同分支） */
    @Transactional
    public Object updateEpisode(String episodeId, LoginUser user, Dtos.EpisodeUpdateReq req, List<String> reorderList) {
        Episode ep = requireEpisode(episodeId, user);
        if (reorderList != null) {
            for (int i = 0; i < reorderList.size(); i++) {
                Episode upd = new Episode();
                upd.setId(reorderList.get(i));
                upd.setEpisodeNo(i + 1);
                upd.setUpdatedAt(new Date());
                episodeMapper.updateById(upd);
            }
            return listEpisodes(ep.getProjectId(), user);
        }
        if (req != null) {
            if (req.episodeNo() != null) {
                ep.setEpisodeNo(req.episodeNo());
            }
            if (req.title() != null) {
                ep.setTitle(req.title());
            }
            if (req.logline() != null) {
                ep.setLogline(req.logline());
            }
            if (req.coreConflict() != null) {
                ep.setCoreConflict(req.coreConflict());
            }
            if (req.positioning() != null) {
                ep.setPositioning(req.positioning());
            }
            ep.setUpdatedAt(new Date());
            episodeMapper.updateById(ep);
        }
        List<Scene> scenes = sceneMapper.selectList(new LambdaQueryWrapper<Scene>()
                .eq(Scene::getEpisodeId, episodeId).orderByAsc(Scene::getSceneNo));
        List<Dtos.SceneDto> sceneDtos = new ArrayList<>();
        for (Scene s : scenes) {
            sceneDtos.add(Mappers.toSceneDto(s));
        }
        return new Dtos.EpisodeResp(Mappers.toEpisodeDto(ep, sceneDtos));
    }

    @Transactional
    public Dtos.OkResp deleteEpisode(String episodeId, LoginUser user) {
        requireEpisode(episodeId, user);
        List<Scene> scenes = sceneMapper.selectList(new LambdaQueryWrapper<Scene>().eq(Scene::getEpisodeId, episodeId));
        List<String> sceneIds = new ArrayList<>();
        for (Scene sc : scenes) {
            sceneIds.add(sc.getId());
        }
        if (!sceneIds.isEmpty()) {
            /* deleteShotsStorage 内部已连坐清理分镜镜头 + 视频历史 + 资产引用（[v120c/d]） */
            deleteShotsStorage(new LambdaQueryWrapper<Shot>().in(Shot::getSceneId, sceneIds));
            shotMapper.delete(new LambdaQueryWrapper<Shot>().in(Shot::getSceneId, sceneIds));
            /* [v120d] 幕级资产引用连坐清理 */
            assetReferenceMapper.delete(new LambdaQueryWrapper<AssetReference>()
                    .in(AssetReference::getSceneId, sceneIds));
        }
        sceneMapper.delete(new LambdaQueryWrapper<Scene>().eq(Scene::getEpisodeId, episodeId));
        episodeMapper.deleteById(episodeId);
        return new Dtos.OkResp(true);
    }

    /* ---------------- 幕 ---------------- */

    public Dtos.SceneResp createScene(LoginUser user, String episodeId, String title) {
        if (episodeId == null || episodeId.isBlank()) {
            throw ApiException.badRequest("缺少 episodeId");
        }
        Episode ep = episodeMapper.selectById(episodeId);
        if (ep == null) {
            throw ApiException.notFound("集不存在");
        }
        requireOwned(ep.getProjectId(), user);
        Scene max = sceneMapper.selectOne(new LambdaQueryWrapper<Scene>()
                .eq(Scene::getEpisodeId, episodeId)
                .orderByDesc(Scene::getSceneNo)
                .last("limit 1"));
        int sceneNo = (max == null ? 0 : max.getSceneNo()) + 1;
        Scene s = new Scene();
        s.setId(Secure.uuid());
        s.setEpisodeId(episodeId);
        s.setSceneNo(sceneNo);
        /* [v220] 用户填了名称就用它；留空才兜底「新幕N」（与「添加剧集」的「第N集」同口径）。
           此前无条件覆盖成「新幕N」，弹窗里输入的名称永远不生效。 */
        String finalTitle = title == null || title.trim().isEmpty() ? "新幕" + sceneNo : title.trim();
        s.setTitle(finalTitle);
        s.setDayNight("day");
        s.setIndoorOutdoor("indoor");
        s.setSummary("");
        s.setCharacters("[]");
        s.setProps("[]");
        s.setContent("");
        s.setEndState("");
        s.setShootNotes("");
        Date now = new Date();
        s.setCreatedAt(now);
        s.setUpdatedAt(now);
        sceneMapper.insert(s);
        return new Dtos.SceneResp(Mappers.toSceneDto(s));
    }

    @Transactional
    public Dtos.ScenesResp reorderScenes(LoginUser user, String episodeId, List<String> sceneIds) {
        if (episodeId == null || episodeId.isBlank()) {
            throw ApiException.badRequest("缺少 episodeId");
        }
        if (sceneIds == null || sceneIds.isEmpty()) {
            throw ApiException.badRequest("缺少 episodeId 或 sceneIds");
        }
        Episode ep = episodeMapper.selectById(episodeId);
        if (ep == null) {
            throw ApiException.notFound("集不存在");
        }
        requireOwned(ep.getProjectId(), user);
        for (int i = 0; i < sceneIds.size(); i++) {
            Scene upd = new Scene();
            upd.setId(sceneIds.get(i));
            upd.setSceneNo(i + 1);
            upd.setUpdatedAt(new Date());
            sceneMapper.update(upd, new LambdaQueryWrapper<Scene>()
                    .eq(Scene::getId, sceneIds.get(i))
                    .eq(Scene::getEpisodeId, episodeId));
        }
        List<Scene> scenes = sceneMapper.selectList(new LambdaQueryWrapper<Scene>()
                .eq(Scene::getEpisodeId, episodeId).orderByAsc(Scene::getSceneNo));
        List<Dtos.SceneDto> out = new ArrayList<>();
        for (Scene s : scenes) {
            out.add(Mappers.toSceneDto(s));
        }
        return new Dtos.ScenesResp(out);
    }

    public Dtos.SceneResp updateScene(String sceneId, LoginUser user, Dtos.SceneUpdateReq req) {
        Scene scene = requireScene(sceneId, user);
        if (req.sceneNo() != null) {
            scene.setSceneNo(req.sceneNo());
        }
        if (req.title() != null) {
            scene.setTitle(req.title());
        }
        if (req.dayNight() != null) {
            scene.setDayNight(req.dayNight());
        }
        if (req.indoorOutdoor() != null) {
            scene.setIndoorOutdoor(req.indoorOutdoor());
        }
        if (req.summary() != null) {
            scene.setSummary(req.summary());
        }
        if (req.characters() != null) {
            scene.setCharacters(Mappers.stringify(req.characters()));
        }
        if (req.props() != null) {
            scene.setProps(Mappers.stringify(req.props()));
        }
        if (req.content() != null) {
            scene.setContent(req.content());
        }
        if (req.endState() != null) {
            scene.setEndState(req.endState());
        }
        if (req.shootNotes() != null) {
            scene.setShootNotes(req.shootNotes());
        }
        scene.setUpdatedAt(new Date());
        sceneMapper.updateById(scene);
        /* [v193-需求1] 地点必须**清得掉**（清空 = 该幕出图回落幕标题），故 place 单独走一条
           条件 update 覆盖上面的实体回写结果。
           ⚠️ 为什么不能只靠 updateById：MyBatis-Plus 默认 NOT_NULL 字段策略会把 **null 字段
           从 SET 子句里剔掉** → 传空串（Java 侧归一成 null）时 SET 里根本没有 place → 旧值纹丝不动。
           实测现场：前端清空地点 → 接口 200 → DB 里旧地名还在。
           写法：空/空白 → SQL 里显式 `NULL`；非空 → trim 后的值。只作用于 place，不扩大改动面。 */
        String place = req.place() == null || req.place().isBlank() ? null : req.place().trim();
        sceneMapper.update(null, Wrappers.<Scene>lambdaUpdate()
                .eq(Scene::getId, scene.getId())
                .set(Scene::getPlace, place));
        scene.setPlace(place);
        return new Dtos.SceneResp(Mappers.toSceneDto(scene));
    }

    @Transactional
    public Dtos.OkResp deleteScene(String sceneId, LoginUser user) {
        requireScene(sceneId, user);
        /* [v115] 级联删除：先收集该场景下的分镜 id，连坐删除其分镜镜头（shot_lenses）与视频历史（shot_video_history），
           再删分镜与场景本身，避免删场景后留下孤儿镜头/历史数据 */
        List<Shot> sceneShots = shotMapper.selectList(new LambdaQueryWrapper<Shot>().eq(Shot::getSceneId, sceneId));
        List<String> shotIds = new ArrayList<>();
        for (Shot s : sceneShots) {
            shotIds.add(s.getId());
        }
        if (!shotIds.isEmpty()) {
            /* [v120c] 删除前先同步删存储对象：分镜首帧图 + 视频 + 视频历史里的视频/封面 */
            deleteShotsStorage(new LambdaQueryWrapper<Shot>().in(Shot::getId, shotIds));
            shotLensMapper.delete(new LambdaQueryWrapper<ShotLens>().in(ShotLens::getShotId, shotIds));
            shotVideoHistoryMapper.delete(new LambdaQueryWrapper<ShotVideoHistory>().in(ShotVideoHistory::getShotId, shotIds));
        }
        /* [v120d] 幕级资产引用连坐清理 */
        assetReferenceMapper.delete(new LambdaQueryWrapper<AssetReference>()
                .eq(AssetReference::getSceneId, sceneId));
        shotMapper.delete(new LambdaQueryWrapper<Shot>().eq(Shot::getSceneId, sceneId));
        sceneMapper.deleteById(sceneId);
        return new Dtos.OkResp(true);
    }

    /* ---------------- 内部 ---------------- */

    private Episode requireEpisode(String episodeId, LoginUser user) {
        Episode ep = episodeMapper.selectById(episodeId);
        if (ep == null) {
            throw ApiException.notFound("集不存在");
        }
        Project p = projectMapper.selectById(ep.getProjectId());
        if (p != null && !owned(p, user)) {
            throw new ApiException(403, "无权访问该项目");
        }
        return ep;
    }

    private Scene requireScene(String sceneId, LoginUser user) {
        Scene s = sceneMapper.selectById(sceneId);
        if (s == null) {
            throw ApiException.notFound("幕不存在");
        }
        Episode ep = episodeMapper.selectById(s.getEpisodeId());
        if (ep != null) {
            Project p = projectMapper.selectById(ep.getProjectId());
            if (p != null && !owned(p, user)) {
                throw new ApiException(403, "无权访问该项目");
            }
        }
        return s;
    }

    /** [v120c] 按查询条件批量删除分镜及其视频历史的存储对象（MinIO/本地）；失败只告警不影响删记录 */
    public void deleteShotsStorage(LambdaQueryWrapper<Shot> qw) {
        try {
            List<Shot> shots = shotMapper.selectList(qw);
            List<String> shotIds = new ArrayList<>();
            for (Shot shot : shots) {
                shotIds.add(shot.getId());
                deleteStorageQuiet(shot.getImageUrl());
                deleteStorageQuiet(shot.getFirstFrameUrl());
                deleteStorageQuiet(shot.getVideoUrl());
                List<ShotVideoHistory> vh = shotVideoHistoryMapper.selectList(
                        new LambdaQueryWrapper<ShotVideoHistory>().eq(ShotVideoHistory::getShotId, shot.getId()));
                for (ShotVideoHistory v : vh) {
                    deleteStorageQuiet(v.getVideoUrl());
                    deleteStorageQuiet(v.getCoverUrl());
                }
            }
            /* [v120c] 连坐删 DB：分镜镜头 + 视频历史（此前删项目/集/幕时漏删，留下孤儿行） */
            if (!shotIds.isEmpty()) {
                shotLensMapper.delete(new LambdaQueryWrapper<ShotLens>().in(ShotLens::getShotId, shotIds));
                shotVideoHistoryMapper.delete(new LambdaQueryWrapper<ShotVideoHistory>().in(ShotVideoHistory::getShotId, shotIds));
                /* [v120d] 连坐删资产引用（此前漏删 → 资产被幽灵引用锁死无法删除） */
                assetReferenceMapper.delete(new LambdaQueryWrapper<AssetReference>()
                        .in(AssetReference::getShotId, shotIds));
            }
        } catch (Exception e) {
            log.warn("[project] 清理分镜存储对象失败（忽略）err={}", e.toString());
        }
    }

    /** [v120c] 静默删除单个存储对象：失败忽略；非本存储域 URL 由 storage 白名单跳过 */
    private void deleteStorageQuiet(String url) {
        if (url == null || url.isBlank()) {
            return;
        }
        try {
            storage.delete(url);
        } catch (Exception e) {
            log.warn("[project] 删除存储对象失败（忽略）url={} err={}", url, e.toString());
        }
    }

    /** projectToDto 前置查询（scripts/assets/storyboards）
     *  [v162-2] 追加「已生成幕数」：一次 join 查询拿全，避免 N+1。
     *  用途：前端「自动生成资产」弹窗默认选中**有剧本**的项目（原先固定选最新创建的
     *  项目，而新建项目常常 0 幕 → 候选列表为空，用户误判「自动生成坏了」）。 */
    private Dtos.ProjectDto detailDto(Project p) {
        Script script = scriptMapper.selectById(p.getId());
        List<Asset> assets = assetMapper.selectList(new LambdaQueryWrapper<Asset>()
                .eq(Asset::getProjectId, p.getId())
                .orderByAsc(Asset::getCreatedAt));
        Storyboard sb = storyboardMapper.selectById(p.getId());
        return Mappers.toProjectDto(p, script, assets, sb, countScenes(p.getId()), countProgress(p.getId()));
    }

    /**
     * [v181][bugfix] 项目分镜总数（供列表卡片「当前进度」的「分镜」节点判定）。
     *
     * <p>为什么必须后端算：列表接口返回的 {@code storyboards} 是旧的单行 JSON 表（**恒为空**），
     * 真实分镜存在 {@code shots} 表，前端据此推不出该节点完成态，
     * 只能读 {@code current_node} —— 而该字段是死字段（建项目时写死 'script'，之后再无更新），
     * 导致每张卡片都显示「剧本 1/8」（用户报的 bug）。
     */
    private Mappers.ProjectProgress countProgress(String projectId) {
        Long n = shotMapper.selectCount(new LambdaQueryWrapper<Shot>()
                .eq(Shot::getProjectId, projectId));
        return new Mappers.ProjectProgress(n == null ? 0 : n.intValue());
    }

    /** [v162-2] 项目已生成幕数（episodes -> scenes 两级 COUNT）。
     *  ⚠️ scenes 没有 project_id 列，只能经 episodes 关联，不能直接 eq 项目。 */
    private int countScenes(String projectId) {
        List<Episode> eps = episodeMapper.selectList(new LambdaQueryWrapper<Episode>()
                .eq(Episode::getProjectId, projectId));
        if (eps.isEmpty()) {
            return 0;
        }
        List<String> epIds = new ArrayList<>();
        for (Episode e : eps) {
            epIds.add(e.getId());
        }
        Long n = sceneMapper.selectCount(new LambdaQueryWrapper<Scene>()
                .in(Scene::getEpisodeId, epIds));
        return n == null ? 0 : n.intValue();
    }

    /**
     * 保存 script 内容（前端整存整取）。
     *
     * <p>🔴 [v185 修复] 必须**保留服务端管理的字段**，不能整体替换。
     * 踩过的坑：前端多处保存 script 时只回传它自己认识的字段
     * （{@code title`/`logline`/`scenes`/`characterDescriptions`}，见 ScriptEditPage.saveCharacterDescriptions），
     * 整体替换会把五阶段工作流写进去的 {@code outline} / {@code brainstorm} / {@code beatSheet}
     * **静默抹掉** —— 表现是「生成完剧本，随便点一下保存，AI 走向和故事大纲就不见了」。
     *
     * <p>做法：以**库里已有内容为底**，用前端传来的字段覆盖同名键；前端没传的键一律保留。
     * 这样前端无需知道服务端有哪些字段，也不会再有字段被误删。
     */
    private void upsertScript(String projectId, String contentJson) {
        Script script = scriptMapper.selectById(projectId);
        Date now = new Date();
        String merged = contentJson;
        if (script != null && script.getContent() != null && !script.getContent().isBlank()) {
            try {
                com.fasterxml.jackson.databind.JsonNode incoming = om.readTree(contentJson);
                com.fasterxml.jackson.databind.JsonNode existing = om.readTree(script.getContent());
                if (incoming != null && incoming.isObject() && existing != null && existing.isObject()) {
                    com.fasterxml.jackson.databind.node.ObjectNode base =
                            (com.fasterxml.jackson.databind.node.ObjectNode) existing.deepCopy();
                    java.util.Iterator<String> names = incoming.fieldNames();
                    while (names.hasNext()) {
                        String k = names.next();
                        base.set(k, incoming.get(k));
                    }
                    merged = base.toString();
                }
            } catch (Exception e) {
                /* 解析失败则退回原样覆盖（保持旧行为，不因合并逻辑把保存整个搞挂） */
                log.warn("[v185] script 合并失败，按整体覆盖处理 projectId={} err={}", projectId, e.getMessage());
            }
        }
        if (script == null) {
            script = new Script();
            script.setProjectId(projectId);
            script.setContent(merged);
            script.setUpdatedAt(now);
            scriptMapper.insert(script);
        } else {
            script.setContent(merged);
            script.setUpdatedAt(now);
            scriptMapper.updateById(script);
        }
    }

    /** [v181] 总集数由用户自己定，不再限死上限（原 CRUD 钳 1..10 / 生成钳 1..99），仅保底 ≥1 */
    private int clampEpisodes(Integer v) {
        int n = v == null ? 3 : v;
        return Math.max(1, n);
    }

    /** [v162] 截断到指定字符数，避免超出 projects.logline/background 列宽被 MySQL 截断报错 */
    private static String cut(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max);
    }
}
