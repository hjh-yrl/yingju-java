package com.yingju.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yingju.common.ApiException;
import com.yingju.dto.Dtos;
import com.yingju.dto.Mappers;
import com.yingju.entity.Asset;
import com.yingju.entity.AssetGenerationTask;
import com.yingju.entity.AssetGenerationTaskItem;
import com.yingju.entity.AssetImage;
import com.yingju.entity.AssetReference;
import com.yingju.entity.Episode;
import com.yingju.entity.ModelCatalog;
import com.yingju.entity.ModelChannel;
import com.yingju.entity.ModelProvider;
import com.yingju.entity.Project;
import com.yingju.entity.Scene;
import com.yingju.entity.Script;
import com.yingju.entity.Shot;
import com.yingju.entity.User;
import com.yingju.entity.VoicePreset;
import com.yingju.mapper.AssetGenerationTaskItemMapper;
import com.yingju.mapper.AssetGenerationTaskMapper;
import com.yingju.mapper.AssetImageMapper;
import com.yingju.mapper.AssetMapper;
import com.yingju.mapper.AssetReferenceMapper;
import com.yingju.mapper.EpisodeMapper;
import com.yingju.mapper.ModelCatalogMapper;
import com.yingju.mapper.ModelChannelMapper;
import com.yingju.mapper.ModelProviderMapper;
import com.yingju.mapper.ProjectMapper;
import com.yingju.mapper.SceneMapper;
import com.yingju.mapper.ScriptMapper;
import com.yingju.mapper.ShotMapper;
import com.yingju.mapper.UserMapper;
import com.yingju.security.LoginUser;
import com.yingju.storage.StorageService;
import com.yingju.util.AssetImages;
/* [v236c] 音色音频的格式/时长/截断校验（与后台音色库上传共用一份实现） */
import com.yingju.util.AudioNormalizer;
import com.yingju.storage.StorageUrlRewriter;
import com.yingju.util.Secure;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.File;
/* [v227] 资产组合拼图：Java 原生 2D 拼接，不引外部图像库、也不依赖 ffmpeg */
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import javax.imageio.ImageIO;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet; // [v162] 批量审核去重用
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * 资产模块（B2 批，语义对齐线上 /assets*）：
 *  - GET/POST /assets：个人/公共资产库 + 新建（未传 model 或演示渠道走旧逻辑/占位图；
 *    真实 key 的图像直连生成属 B3 图像网关批次，此处明确报错避免假生成）；
 *  - PATCH/PUT/DELETE /assets/{id}：本人资产稀疏编辑/删除（被引用禁删）；
 *  - POST /assets/{id}/apply-public|cancel-public、/assets/{id}/references GET、/assets/reference POST；
 *  - GET /assets/auto-candidates：从剧本 scenes 提取人物/场地/道具候选（含已存在标注）；
 *  - GET /assets/generation-task/{id}、GET /assets/generation-tasks、POST /assets/generation-tasks/{id}/cancel：
 *    任务进度/列表/取消（30min 僵尸收口；续跑激活 loop 属 B3，与图像网关一并落地）。
 */
@Slf4j
@Service
public class AssetService {

    private static final long ZOMBIE_MS = 30L * 60 * 1000;

    /* [v217] 音色参考音频：用 ffprobe 量时长（不足 2 秒拒收）、ffmpeg 截到前 5 秒。
       路径与成片合成共用同一套二进制（yingju.render.*），本机缺 ffmpeg 时降级为「原样存」不阻断上传。 */
    @Value("${yingju.render.ffprobe-bin:./ffmpeg/bin/ffprobe.exe}")
    private String ffprobeBin;
    @Value("${yingju.render.ffmpeg-bin:./ffmpeg/bin/ffmpeg.exe}")
    private String ffmpegBin;
    private static final double VOICE_MIN_SECONDS = 2.0;
    private static final double VOICE_MAX_SECONDS = 5.0;

    private final AssetMapper assetMapper;
    private final AssetReferenceMapper refMapper;
    private final AssetGenerationTaskMapper taskMapper;
    private final AssetGenerationTaskItemMapper itemMapper;
    private final ProjectMapper projectMapper;
    private final EpisodeMapper episodeMapper;
    private final SceneMapper sceneMapper;
    private final ShotMapper shotMapper;
    private final UserMapper userMapper;
    private final ModelCatalogMapper catalogMapper;
    private final ModelChannelMapper channelMapper;
    private final ModelProviderMapper providerMapper;
    private final ProjectService projectService;
    private final AssetGenService assetGenService;
    private final ScriptMapper scriptMapper;
    /* [v73] 资产图片历史（多图 + 逐张审核） */
    private final AssetImageMapper imageMapper;
    /* [v73b] 资产图片上传替换用 */
    private final StorageService storage;
    private final ObjectMapper om;
    /** [v77] 视觉风格：生成时把项目所选风格的「风格定义」追加进提示词 */
    private final VisualStyleService visualStyleService;
    /** [v78] 任务提示词模板：单张资产生成按 admin 模板渲染（无启用模板回退 withVisualStyle 旧拼接） */
    private final PromptTemplateService promptTemplateService;
    /** [B6-需求3] 火山虚拟人像库同步 */
    private final VolcAssetService volcAssetService;
    /** [v236c] 系统音色库：资产年龄段可以「选系统音色」而不是只能自己上传 */
    private final VoicePresetService voicePresetService;

    public AssetService(AssetMapper assetMapper, AssetReferenceMapper refMapper,
                        AssetGenerationTaskMapper taskMapper, AssetGenerationTaskItemMapper itemMapper,
                        ProjectMapper projectMapper, EpisodeMapper episodeMapper, SceneMapper sceneMapper,
                        ShotMapper shotMapper,
                        UserMapper userMapper, ModelCatalogMapper catalogMapper, ModelChannelMapper channelMapper,
                        ModelProviderMapper providerMapper, ProjectService projectService,
                        AssetGenService assetGenService, ScriptMapper scriptMapper,
                        AssetImageMapper imageMapper, StorageService storage, ObjectMapper om,
                        VisualStyleService visualStyleService,
                        PromptTemplateService promptTemplateService,
                        VolcAssetService volcAssetService,
                        VoicePresetService voicePresetService) {
        this.assetMapper = assetMapper;
        this.refMapper = refMapper;
        this.taskMapper = taskMapper;
        this.itemMapper = itemMapper;
        this.projectMapper = projectMapper;
        this.episodeMapper = episodeMapper;
        this.sceneMapper = sceneMapper;
        this.shotMapper = shotMapper;
        this.userMapper = userMapper;
        this.catalogMapper = catalogMapper;
        this.channelMapper = channelMapper;
        this.providerMapper = providerMapper;
        this.projectService = projectService;
        this.assetGenService = assetGenService;
        this.scriptMapper = scriptMapper;
        this.imageMapper = imageMapper;
        this.storage = storage;
        this.om = om;
        this.visualStyleService = visualStyleService;
        this.promptTemplateService = promptTemplateService;
        this.volcAssetService = volcAssetService;
        this.voicePresetService = voicePresetService;
    }

    /* ---------------- GET /assets ---------------- */

    public Dtos.AssetsResp list(LoginUser user, String scope, String kind, String projectId, String roleId) {
        String sc = scope == null || scope.isBlank() ? "my" : scope;
        QueryWrapper<Asset> qw = new QueryWrapper<>();
        if ("my".equals(sc)) {
            qw.eq("user_id", user.id());
        } else if ("public".equals(sc)) {
            // 已审核通过公共资产 + 自己审核中的资产
            qw.and(w -> w.eq("visibility", "public").eq("public_status", "approved")
                    .or(n -> n.eq("user_id", user.id()).eq("public_status", "pending")));
        } else {
            // 我的 + 公共已审核
            qw.and(w -> w.eq("user_id", user.id())
                    .or(n -> n.eq("visibility", "public").eq("public_status", "approved")));
        }
        if (kind != null && !kind.isBlank()) {
            qw.eq("kind", kind);
        }
        // [v68] 按项目筛选
        // [v127] 改为「本项目 + 未归属项目」：未归属（project_id IS NULL）资产语义上是「我的全局素材」，
        //   理应在本项目可用。修复链路：资产库页「生成/上传资产」原先不传 project_id → 落 NULL →
        //   视频制作的资产选择器按项目严格 eq 匹配 → 用户自己刚建的资产选不出来。
        //   ⚠️ 未归属分支会连带把「年龄/造型子资产」（role_id 非空、project_id 为 NULL）一起带进来，
        //      所以未显式按 roleId 查询时一律排除子资产，避免选择器里冒出重复的角色变体。
        if (projectId != null && !projectId.isBlank()) {
            qw.and(w -> w.eq("project_id", projectId).or().isNull("project_id"));
        }
        // [v76g] 角色资产的年龄变体：按父角色 id 过滤（role_id 传 null 字符串或空 = 不过滤）
        /* [v204c] 🔴 子资产排除必须**无条件**生效（原实现只在传了 projectId 时才 isNull(role_id)）：
           不传项目筛选时，年龄/造型子资产也进结果集，再被下面的 limit 截断 ——
           实测该用户 415 个根资产只查出 189 条（名额被 184 个子资产 + 门限吃掉），
           导致资产库里较老的资产整批消失。现在：未指定 roleId = 只查根资产。 */
        boolean byRoleId = roleId != null && !roleId.isBlank() && !"null".equalsIgnoreCase(roleId);
        if (byRoleId) {
            qw.eq("role_id", roleId);
        } else {
            qw.isNull("role_id");
        }
        /* [v204c] limit 200 → 1000：排除子资产后根资产会明显变多（当前 415），
           200 会把老资产截掉。真到上千再改分页。 */
        qw.orderByDesc("created_at").last("limit 1000");
        List<Asset> rows = assetMapper.selectList(qw);
        List<Dtos.AssetDto> out = new ArrayList<>();
        for (Asset a : rows) {
            out.add(toAssetDto(a));
        }
        return new Dtos.AssetsResp(out);
    }

    /* [v219] GET /assets/person-tree?project_id=xxx
       视频制作「添加人物造型」全屏选择器：一次给出 角色 → 年龄段 → 造型 三级树。
       背景：原选择器走 /assets（无 roleId 时**只返回根资产**，见 v204c），
       所以每个角色只有一个封面可选 —— 用户报「人物造型只能选一个」。
       口径：
       - 本用户 + kind='人物' + 项目（本项目 或 未归属），与 list() 的项目口径一致；
       - **图只取已批准那张**（asset_images.review_status='approved' 最新一张）；
         老数据/上传图没有 approved 记录时回落资产封面（assets.image_url，批准时会同步成封面）；
         仍为空则该造型不下发 —— 选了也没图可用；
       - 没有年龄段的角色（手工建的角色）把它自己当成唯一造型，否则它会整个消失。 */
    public Dtos.PersonTreeResp personTree(LoginUser user, String projectId) {
        QueryWrapper<Asset> qw = new QueryWrapper<>();
        qw.eq("user_id", user.id()).eq("kind", "人物");
        if (projectId != null && !projectId.isBlank()) {
            qw.and(w -> w.eq("project_id", projectId).or().isNull("project_id"));
        }
        qw.orderByAsc("created_at").last("limit 2000");
        List<Asset> all = assetMapper.selectList(qw);
        if (all.isEmpty()) {
            return new Dtos.PersonTreeResp(List.of());
        }
        Map<String, List<Asset>> children = new LinkedHashMap<>();
        List<String> ids = new ArrayList<>();
        for (Asset a : all) {
            ids.add(a.getId());
            if (a.getRoleId() != null && !a.getRoleId().isBlank()) {
                children.computeIfAbsent(a.getRoleId(), k -> new ArrayList<>()).add(a);
            }
        }
        /* [v230c] 批准图索引收口到 AssetImages.approvedMap —— 与「造型反推」取图必须是**同一个口径**，
           否则会出现「弹窗里显示批准图、请求体发出去封面草稿图」（用户 2026-10-21 实测指出）。
           分批 in 500 的逻辑也搬进该类，避免两处各写一套。 */
        Map<String, String> approvedImg = AssetImages.approvedMap(imageMapper, ids);
        List<Dtos.PersonRole> roles = new ArrayList<>();
        for (Asset root : all) {
            if (root.getRoleId() != null && !root.getRoleId().isBlank()) {
                continue;   /* 只从根角色起建树 */
            }
            List<Asset> ages = children.getOrDefault(root.getId(), List.of());
            List<Dtos.PersonAge> ageDtos = new ArrayList<>();
            if (ages.isEmpty()) {
                Dtos.PersonLook only = personLook(root, approvedImg);
                if (only != null) {
                    ageDtos.add(new Dtos.PersonAge(root.getId(), "默认", List.of(only)));
                }
            } else {
                for (Asset age : ages) {
                    List<Asset> looks = children.getOrDefault(age.getId(), List.of());
                    List<Dtos.PersonLook> lookDtos = new ArrayList<>();
                    if (looks.isEmpty()) {
                        /* 年龄段自己还没建造型：把自己当唯一造型（照旧可选，不制造空组） */
                        Dtos.PersonLook only = personLook(age, approvedImg);
                        if (only != null) {
                            lookDtos.add(only);
                        }
                    } else {
                        for (Asset look : looks) {
                            Dtos.PersonLook d = personLook(look, approvedImg);
                            if (d != null) {
                                lookDtos.add(d);
                            }
                        }
                    }
                    if (!lookDtos.isEmpty()) {
                        String label = nz(age.getAgeName()).isBlank() ? nz(age.getName()) : age.getAgeName();
                        ageDtos.add(new Dtos.PersonAge(age.getId(), label, lookDtos));
                    }
                }
            }
            if (ageDtos.isEmpty()) {
                continue;
            }
            String avatar = approvedImg.getOrDefault(root.getId(), nz(root.getImageUrl()));
            roles.add(new Dtos.PersonRole(root.getId(), nz(root.getName()), avatar, ageDtos));
        }
        return new Dtos.PersonTreeResp(roles);
    }

    /** [v219] 造型 → 选择器里的一项：图优先 approved 图，没有再回落封面；都没图返回 null（不下发） */
    private Dtos.PersonLook personLook(Asset a, Map<String, String> approvedImg) {
        String img = nz(approvedImg.get(a.getId()));
        if (img.isBlank()) {
            img = nz(a.getImageUrl());
        }
        if (img.isBlank()) {
            return null;
        }
        String name = nz(a.getName()).isBlank() ? nz(a.getDescription()).split("，")[0] : a.getName();
        /* [v227] 带回该造型自己的参考图配置（人物/服饰/发型/鞋子），供工作台「造型反推」直接取用 */
        return new Dtos.PersonLook(a.getId(), name, img, Mappers.parseNode(a.getRefImages()));
    }

    /* [v153b] GET /assets/ref-index?project_id=xxx
       把「项目内全部资产图 url（含封面 + 变体图）」映射到「资产名 + 资产类型」。
       供视频制作面板回显已保存参考图时精确分组（此前靠 idx%3 轮转兜底会分错组）。
       范围与 list 的项目口径一致：project_id 命中 或 project_id 为空（全局素材）。 */
    public Dtos.AssetRefIndexResp refIndex(LoginUser user, String projectId) {
        QueryWrapper<Asset> qw = new QueryWrapper<>();
        qw.eq("user_id", user.id());
        if (projectId != null && !projectId.isBlank()) {
            qw.and(w -> w.eq("project_id", projectId).or().isNull("project_id"));
        }
        qw.orderByDesc("created_at").last("limit 500");
        List<Asset> rows = assetMapper.selectList(qw);
        List<Dtos.AssetRefIndexItem> items = new ArrayList<>();
        /* 同一 url 可能既是资产封面又是 asset_images 变体 → 按 url 去重（封面优先，名称/类型取资产本体） */
        Set<String> seenUrls = new LinkedHashSet<>();
        Map<String, Asset> byId = new HashMap<>();
        for (Asset a : rows) {
            byId.put(a.getId(), a);
            if (a.getImageUrl() != null && !a.getImageUrl().isBlank() && seenUrls.add(a.getImageUrl())) {
                items.add(new Dtos.AssetRefIndexItem(a.getImageUrl(), a.getId(), a.getName(), a.getKind()));
            }
        }
        if (!rows.isEmpty()) {
            List<String> ids = new ArrayList<>(byId.keySet());
            List<AssetImage> imgs = imageMapper.selectList(
                    new QueryWrapper<AssetImage>().in("asset_id", ids));
            for (AssetImage im : imgs) {
                if (im.getImageUrl() == null || im.getImageUrl().isBlank()) continue;
                if (!seenUrls.add(im.getImageUrl())) continue;
                Asset owner = byId.get(im.getAssetId());
                items.add(new Dtos.AssetRefIndexItem(im.getImageUrl(), im.getAssetId(),
                        owner == null ? "" : owner.getName(),
                        owner == null ? "" : owner.getKind()));
            }
        }
        return new Dtos.AssetRefIndexResp(items);
    }

    /* ---------------- POST /assets ---------------- */

    public Dtos.AssetCreateResp create(LoginUser user, Dtos.AssetCreateReq req) {
        String name = req.name() == null ? "" : req.name().trim();
        if (name.isEmpty()) {
            throw ApiException.badRequest("资产名称不能为空");
        }
        String vis = "public".equals(req.visibility()) ? "public" : "private";
        /* [v127] 归属项目校验：传了就必须是自己名下的项目；不传/传空 = 未归属（全局我的素材），允许 */
        if (req.projectId() != null && !req.projectId().isBlank()) {
            projectService.requireOwned(req.projectId(), user);
        }
        String id = Secure.uuid();
        String finalImage = req.imageUrl() == null ? "" : req.imageUrl();
        boolean generated = false;
        boolean simulated = false;
        String warning = "";
        String modelCode = req.model() == null ? "" : req.model().trim();
        if (!modelCode.isEmpty()) {
            GenOut g = genImageFor(user, id, req.projectId(), req.kind(), name, req.description(), modelCode, "9:16", null, null);
            generated = true;
            simulated = g.simulated();
            finalImage = g.imageUrl();
            warning = g.warning();
        }
        Asset asset = new Asset();
        asset.setId(id);
        asset.setUserId(user.id());
        asset.setProjectId(req.projectId() == null || req.projectId().isBlank() ? null : req.projectId());
        asset.setKind(req.kind() == null || req.kind().isBlank() ? "道具" : req.kind());
        asset.setName(name);
        /* [v79] 资产英文名（模板 {enName} 用；空则留待提取时生成） */
        asset.setNameEn(blankToNull(req.nameEn()));
        asset.setDescription(nz(req.description()));
        asset.setImageUrl(finalImage);
        asset.setStatus("done");
        asset.setTags(stringifyTags(req.tags()));
        asset.setVisibility(vis);
        asset.setPublicStatus("public".equals(vis) ? "pending" : "private");
        asset.setRejectReason("");
        /* [v73] 资产默认草稿状态（待用户在多图查看器里批准/拒绝） */
        asset.setReviewStatus("draft");
        /* [v76g] 角色年龄变体归属（root 角色 roleId 为空；子资产带父角色 id + 年龄代码/名称） */
        asset.setRoleId(blankToNull(req.roleId()));
        asset.setAgeCode(blankToNull(req.ageCode()));
        asset.setAgeName(blankToNull(req.ageName()));
        asset.setCreatedAt(new Date());
        assetMapper.insert(asset);
        /* [v73] 有图则写入图片历史（草稿） */
        recordImage(user.id(), id, finalImage, modelCode, req.description(), "generate");
        return new Dtos.AssetCreateResp(toAssetDto(assetMapper.selectById(id)), generated, simulated, warning);
    }

    /* ---------------- POST /assets/{id}/regenerate（资产重生成，B6 后加） ---------------- */

    /** [v68] 用图像模型重生成某资产图片并更新原资产（model 空 -> 挑默认 image 模型；无可用渠道 -> 演示占位）
     *  description 非空时先更新资产描述（AI 提示词）；aspectRatio 控制生成比例（默认 9:16）
     *  [v73d] imageUrls：参考图（人物 / 服饰 / 发型 / 鞋子等），非空时按多参考图生图
     *  [v74] resolution：图片分辨率 1K/2K/4K（默认 1K），与 aspectRatio 组合决定最终尺寸 */
    public Dtos.AssetRegenResp regenerate(LoginUser user, String assetId, String modelCode,
                                          String descriptionOrNull, String aspectRatioOrNull,
                                          List<String> imageUrls, String resolutionOrNull) {
        Asset a = requireOwnedAsset(assetId, user.id());
        String ratio = aspectRatioOrNull == null || aspectRatioOrNull.isBlank() ? "9:16" : aspectRatioOrNull.trim();
        String res = resolutionOrNull == null || resolutionOrNull.isBlank() ? "1K" : resolutionOrNull.trim();
        String code = modelCode == null ? "" : modelCode.trim();
        if (code.isEmpty()) {
            // 默认：取第一个 enabled 的 image 类型目录模型
            ModelCatalog m = catalogMapper.selectOne(new LambdaQueryWrapper<ModelCatalog>()
                    .eq(ModelCatalog::getModelType, "image")
                    .eq(ModelCatalog::getStatus, "enabled")
                    .orderByAsc(ModelCatalog::getCreatedAt)
                    .last("limit 1"));
            if (m != null) {
                code = m.getModelCode();
            }
        }
        // [v68] 先更新资产描述（用户可在此修改 AI 提示词后重生成）
        if (descriptionOrNull != null) {
            assetMapper.update(null, new LambdaUpdateWrapper<Asset>()
                    .eq(Asset::getId, assetId)
                    .set(Asset::getDescription, descriptionOrNull));
            a.setDescription(descriptionOrNull);
        }
        /* [v77] 生成用提示词 = 资产描述 + 项目所选视觉风格的风格定义（资产 description 仍保持用户原文） */
        String genPrompt = withVisualStyle(user, a);
        /* [v76t] 提交即落任务记录（status=running）→ 右侧任务列表「一点提交就出现」；生成结束再更新为终态 */
        String taskId = insertTaskRecord(user.id(), a.getProjectId(), code, a.getKind(), 0, 0, "running", "");
        GenOut g;
        try {
            if (code.isEmpty()) {
                // 无可用图像模型：占位图（0 计费）[v74] 按分辨率+比例取尺寸
                int[] wh = ratioSize(ratio, res);
                g = new GenOut("https://picsum.photos/seed/"
                        + URLEncoder.encode(nz(a.getName()), StandardCharsets.UTF_8).replace("+", "%20")
                        + "/" + wh[0] + "/" + wh[1],
                        true, "未找到可用的图像模型，已生成占位图");
            } else {
                g = genImageFor(user, assetId, a.getProjectId(), a.getKind(), a.getName(), genPrompt, code, ratio, imageUrls, res);
            }
        } catch (RuntimeException ex) {
            /* [v76l] 生成失败也必须落终态（status=failed + 上游原始报错），
               否则用户"点了任务提交，任务列表毫无反应、刷新也没有新任务" */
            updateTaskRecord(taskId, "failed", 0, 1, errText(ex));
            throw ex;
        }
        assetMapper.update(null, new LambdaUpdateWrapper<Asset>()
                .eq(Asset::getId, assetId)
                .set(Asset::getImageUrl, g.imageUrl())
                /* [v73] 重生成产生新图 -> 资产回到草稿待审核 */
                .set(Asset::getReviewStatus, "draft")
                .set(Asset::getStatus, "done"));
        /* [v73] 重生成留一条图片历史（[v77] prompt 存实际发出去的提示词，含视觉风格，便于回查） */
        recordImage(user.id(), assetId, g.imageUrl(), code, genPrompt, "regenerate");
        /* [v76t] 生成成功 → 把提交时那条 running 任务更新为 done（任务记录已在提交时落库） */
        updateTaskRecord(taskId, "done", 1, 0, "");
        return new Dtos.AssetRegenResp(toAssetDto(assetMapper.selectById(assetId)), g.simulated(), g.warning());
    }

    /** [v76l] 统一写「资产生成」任务记录（成功/失败都写，供右侧任务列表按时间倒序展示）
     *  [v76t] 改为返回任务 id：提交时先插一条 `running`，生成结束后再 update 成 done/failed */
    private String insertTaskRecord(String userId, String projectId, String modelCode, String kind,
                                    int done, int failed, String status, String error) {
        try {
            AssetGenerationTask task = new AssetGenerationTask();
            task.setId(Secure.uuid());
            task.setUserId(userId);
            task.setProjectId(projectId);
            task.setModelCode(modelCode == null ? "" : modelCode);
            task.setModelName(modelCode == null ? "" : modelCode);
            task.setAssetTypes(kind == null ? "single" : kind);
            task.setTotal(1);
            task.setDone(done);
            task.setFailed(failed);
            task.setStatus(status);
            task.setError(error == null ? "" : error);
            task.setCreditsTotal(0);
            task.setResumeAttempts(0);
            Date now = new Date();
            task.setNextResumeAt(now);
            task.setCreatedAt(now);
            task.setUpdatedAt(now);
            taskMapper.insert(task);
            return task.getId();
        } catch (Exception e) {
            log.warn("[asset] 写任务记录失败 status={} err={}", status, e.toString());
        }
        return null;
    }

    /** [v76t] 生成结束后把提交时插入的 `running` 任务更新为 done/failed（前端轮询即可看到终态） */
    private void updateTaskRecord(String taskId, String status, int done, int failed, String error) {
        if (taskId == null) {
            return;
        }
        try {
            taskMapper.update(null, new LambdaUpdateWrapper<AssetGenerationTask>()
                    .eq(AssetGenerationTask::getId, taskId)
                    .set(AssetGenerationTask::getStatus, status)
                    .set(AssetGenerationTask::getDone, done)
                    .set(AssetGenerationTask::getFailed, failed)
                    .set(AssetGenerationTask::getError, error == null ? "" : error)
                    .set(AssetGenerationTask::getUpdatedAt, new Date()));
        } catch (Exception e) {
            log.warn("[asset] 更新任务记录失败 taskId={} err={}", taskId, e.toString());
        }
    }

    /** [v76l] 截断上游错误文本（常见为一大段 JSON），供任务列表「失败详情」弹窗展示 */
    private static String errText(Throwable ex) {
        String m = (ex == null || ex.getMessage() == null) ? "生成失败" : ex.getMessage();
        return m.length() > 800 ? m.substring(0, 800) : m;
    }

    /* ================= [v73] 资产图片历史 + 逐张审核 ================= */

    /** 写入一条资产图片历史（imageUrl 为空则跳过；异常只告警，不影响主流程） */
    public void recordImage(String userId, String assetId, String imageUrl, String modelCode,
                            String prompt, String source) {
        if (imageUrl == null || imageUrl.isBlank()) {
            return;
        }
        try {
            AssetImage img = new AssetImage();
            img.setId(Secure.uuid());
            img.setAssetId(assetId);
            img.setUserId(userId);
            img.setImageUrl(imageUrl);
            img.setReviewStatus("draft");
            img.setModelCode(modelCode == null ? "" : modelCode);
            img.setPrompt(prompt);
            img.setSource(source == null || source.isBlank() ? "generate" : source);
            img.setCreatedAt(new Date());
            imageMapper.insert(img);
        } catch (Exception e) {
            log.warn("[asset] 写图片历史失败 assetId={} err={}", assetId, e.toString());
        }
    }

    /** GET /assets/{id}/images：该资产全部图片（新 -> 旧） */
    public Dtos.AssetImagesResp listImages(LoginUser user, String assetId) {
        requireOwnedAsset(assetId, user.id());
        List<AssetImage> rows = imageMapper.selectList(new LambdaQueryWrapper<AssetImage>()
                .eq(AssetImage::getAssetId, assetId)
                .orderByDesc(AssetImage::getCreatedAt));
        List<Dtos.AssetImageDto> list = new ArrayList<>();
        for (AssetImage r : rows) {
            list.add(toImageDto(r));
        }
        return new Dtos.AssetImagesResp(list);
    }

    /** [v76r] 卡片「全屏查看」用：返回该角色树（自身 + 所有子级「年龄」+ 孙级「造型」）中**已批准**的图片
     *  （即各年龄段的主造型），按时间倒序。用户口径：「只显示已批准的主造型」。 */
    public Dtos.AssetImagesResp approvedImagesInTree(LoginUser user, String assetId) {
        requireOwnedAsset(assetId, user.id());
        List<String> ids = new ArrayList<>();
        collectAssetTreeIds(assetId, ids);
        List<AssetImage> rows = imageMapper.selectList(new LambdaQueryWrapper<AssetImage>()
                .in(AssetImage::getAssetId, ids)
                .eq(AssetImage::getReviewStatus, "approved")
                .orderByDesc(AssetImage::getCreatedAt));
        List<Dtos.AssetImageDto> list = new ArrayList<>();
        for (AssetImage r : rows) {
            list.add(toImageDto(r));
        }
        return new Dtos.AssetImagesResp(list);
    }

    /** [v76s] 资产树内的**全部**图片（自身 + 子级「年龄」+ 孙级「造型」），按时间倒序。
     *  工作台左侧「生成记录」用：图片常挂在「造型」上、年龄自身为空 → 选到年龄时不点任何东西也能看到记录。 */
    public Dtos.AssetImagesResp imagesInTree(LoginUser user, String assetId) {
        requireOwnedAsset(assetId, user.id());
        List<String> ids = new ArrayList<>();
        collectAssetTreeIds(assetId, ids);
        List<AssetImage> rows = imageMapper.selectList(new LambdaQueryWrapper<AssetImage>()
                .in(AssetImage::getAssetId, ids)
                .orderByDesc(AssetImage::getCreatedAt));
        List<Dtos.AssetImageDto> list = new ArrayList<>();
        for (AssetImage r : rows) {
            list.add(toImageDto(r));
        }
        return new Dtos.AssetImagesResp(list);
    }

    /** [v76r] 递归收集资产树 id（自身 + 子级 + 孙级…），用于跨层级取图 */
    private void collectAssetTreeIds(String id, List<String> out) {
        out.add(id);
        List<Asset> kids = assetMapper.selectList(new LambdaQueryWrapper<Asset>().eq(Asset::getRoleId, id));
        for (Asset k : kids) {
            collectAssetTreeIds(k.getId(), out);
        }
    }

    /** POST /assets/{id}/images/{imageId}/review：批准/拒绝某张图。
     *  批准 -> 该图 approved + 设为资产封面（主造型）+ 资产 approved；
     *          其余图全部置为 candidate（候选），只有当前这张是最终定稿；
     *  拒绝 -> 该图 rejected（若它正是当前封面，资产置 rejected）。
     *  [v75] 状态机：draft(草稿) -> candidate(候选) -> approved(定稿/主造型)；rejected 为淘汰。 */
    public Dtos.AssetImageDto reviewImage(LoginUser user, String assetId, String imageId, String status) {
        Asset a = requireOwnedAsset(assetId, user.id());
        String st = status == null ? "" : status.trim();
        if (!"approved".equals(st) && !"rejected".equals(st)) {
            throw ApiException.badRequest("审核状态只能是 approved 或 rejected");
        }
        AssetImage img = imageMapper.selectOne(new LambdaQueryWrapper<AssetImage>()
                .eq(AssetImage::getId, imageId)
                .eq(AssetImage::getAssetId, assetId)
                .last("limit 1"));
        if (img == null) {
            throw ApiException.notFound("图片不存在");
        }
        imageMapper.update(null, new LambdaUpdateWrapper<AssetImage>()
                .eq(AssetImage::getId, imageId)
                .set(AssetImage::getReviewStatus, st));
        if ("approved".equals(st)) {
            /* [v75] 批准当前图 -> 其余图全部置为候选（只有一张是主造型/定稿） */
            imageMapper.update(null, new LambdaUpdateWrapper<AssetImage>()
                    .eq(AssetImage::getAssetId, assetId)
                    .ne(AssetImage::getId, imageId)
                    .set(AssetImage::getReviewStatus, "candidate"));
            assetMapper.update(null, new LambdaUpdateWrapper<Asset>()
                    .eq(Asset::getId, assetId)
                    .set(Asset::getImageUrl, img.getImageUrl())
                    .set(Asset::getReviewStatus, "approved"));
            /* [v76o] 主造型封面向上传播：在「造型」上批准后，把该图同时设为祖先「年龄」与「根角色」的封面，
               这样外部资产卡片默认显示的就是该资产的主造型（已批准图片），而不是旧封面。 */
            propagateCoverUpward(a.getRoleId(), img.getImageUrl());
            /* [v229] 反向补漏：如果这次批准的是**根角色**，还要把封面补到「年龄段 → 主造型」。
               角色树里图片统一挂在造型上，自动链路出图落在根角色时，不补就会「卡片有图、
               点制作进去造型列表里没图」。方法内部自校验（非人物/非根角色/多年龄段都会直接返回）。 */
            assetGenService.syncCoverDownwardToMainLook(assetId, img.getImageUrl());
            /* [B6-需求3 补漏] 审核批准 = 该资产首次拥有正式封面，此时才真正「可入库」。
               此前同步只在「图片生成落库」时触发，而生成完的资产往往还没有封面（等人工审核），
               导致批准出来的资产永远同步不到火山（实测「狐耳少女」就是这种情况）。
               [v234] 统一改走 mirrorPortrait（在方法末尾调用一次，两种审核结果都覆盖），
               判定在线程池内做，对「库里已有同一张」幂等跳过，不会每点一次批准就重传一次。 */
        } else if (img.getImageUrl() != null && img.getImageUrl().equals(a.getImageUrl())) {
            /* [v80] 拒绝当前封面：资产封面清空（前端显示「无图片」灰提示），不再残留旧图；
               同时沿 role_id 反向清理祖先封面（此前 propagateCoverUpward 写上去的封面不会自己消失）。 */
            assetMapper.update(null, new LambdaUpdateWrapper<Asset>()
                    .eq(Asset::getId, assetId)
                    .set(Asset::getImageUrl, "")
                    .set(Asset::getReviewStatus, "rejected"));
            clearCoverUpward(a.getRoleId());
        }
        img.setReviewStatus(st);
        /* [v234] 两种审核结果都要镜像火山人像库：批准 → 入库；拒绝掉的是封面 → 撤下。
           （拒绝的不是封面时，mirrorPortrait 内部判定为「库里已是这张」直接跳过，零开销） */
        volcAssetService.mirrorPortrait(assetId);
        log.info("[asset] 图片审核 assetId={} imageId={} status={}", assetId, imageId, st);
        return toImageDto(img);
    }

    /** [v162] POST /assets/review-batch：资产「一键审核」。
     *
     *  背景（用户反馈）：资产一键生成后，画面上几十张草稿图要一张张点审核，
     *  在资产管理页逐个资产进工作台→选图→批准，操作量不可接受。
     *
     *  语义：对每个 assetId 取「该资产当前应被审核的那张图」并批量置为 approved/rejected。
     *    - imageId 显式给出 → 就审这一张；
     *    - imageId 为空 → 按「approved > candidate > draft」优先级取该资产**最新**一张未拒绝的图
     *      （批准时避免反复覆盖已定稿；若已是 approved 则跳过，幂等）。
     *
     *  ⚠️ 逐条复用 reviewImage，不另写一套状态机 —— 否则封面向上传播(propagateCoverUpward)、
     *  火山肖像库同步、封面清空(clearCoverUpward) 三处副作用会被漏掉。
     *  ⚠️ 单条失败不中断整批（记入 failed 返回），否则一条脏数据会让整页「一键审核」全废。 */
    public Dtos.ReviewBatchResp reviewBatch(LoginUser user, Dtos.ReviewBatchReq req) {
        String st = req == null || req.status() == null ? "" : req.status().trim();
        if (!"approved".equals(st) && !"rejected".equals(st)) {
            throw ApiException.badRequest("审核状态只能是 approved 或 rejected");
        }
        List<Dtos.ReviewBatchItem> items = req.items() == null ? List.of() : req.items();
        if (items.isEmpty()) {
            throw ApiException.badRequest("没有待审核的资产");
        }
        int done = 0;
        int skipped = 0;
        List<String> failed = new ArrayList<>();
        /* 同一资产在一批里可能出现多条（前端按图去重的兜底：重复的只审一次） */
        Set<String> touchedAssets = new HashSet<>();
        for (Dtos.ReviewBatchItem it : items) {
            String assetId = it == null || it.assetId() == null ? "" : it.assetId().trim();
            if (assetId.isEmpty()) {
                skipped += 1;
                continue;
            }
            try {
                String imageId = it.imageId() == null ? "" : it.imageId().trim();
                if (imageId.isEmpty()) {
                    imageId = pickReviewTargetImage(assetId, st);
                    if (imageId == null) {
                        skipped += 1;
                        continue;
                    }
                } else if (!touchedAssets.add(assetId)) {
                    /* 同一资产本批已处理过 -> 跳过，避免把刚设好的封面又改掉 */
                    skipped += 1;
                    continue;
                }
                reviewImage(user, assetId, imageId, st);
                done += 1;
            } catch (Exception e) {
                /* 单条失败不中断：把 assetId 收进 failed 让前端提示「N 条未成功」 */
                failed.add(assetId);
                log.warn("[asset] 批量审核单条失败 assetId={} status={} err={}", assetId, st, e.toString());
            }
        }
        log.info("[asset] 批量审核 status={} total={} done={} skipped={} failed={}",
                st, items.size(), done, skipped, failed.size());
        return new Dtos.ReviewBatchResp(true, items.size(), done, skipped, failed);
    }

    /** [v162] 挑选某资产「该被一键审核」的那张图：
     *  优先 approved（幂等，已定稿的直接再审一次不改语义）→ candidate → draft，
     *  同级取最新（created_at desc）。都没有则返回 null（前端计入 skipped）。 */
    private String pickReviewTargetImage(String assetId, String status) {
        List<AssetImage> imgs = imageMapper.selectList(new LambdaQueryWrapper<AssetImage>()
                .eq(AssetImage::getAssetId, assetId)
                .orderByDesc(AssetImage::getCreatedAt)
                .last("limit 20"));
        if (imgs == null || imgs.isEmpty()) {
            return null;
        }
        /* 批准：优先已定稿 → 候选 → 草稿（rejected 的图不参与，避免把淘汰图又扶正）；
           拒绝：优先草稿 → 候选（已定稿的不该被一键拒绝掉） */
        String[] order = "approved".equals(status)
                ? new String[] { "approved", "candidate", "draft" }
                : new String[] { "draft", "candidate" };
        for (String want : order) {
            for (AssetImage im : imgs) {
                if (want.equals(im.getReviewStatus())) {
                    return im.getId();
                }
            }
        }
        return null;
    }

    /** [v77] 生成用提示词 = 资产描述 + **项目所选视觉风格**的风格定义（未选风格则原样返回）。
     *  只在生成时拼，资产自身 description 仍是用户原文，避免风格文案被反复写进描述。
     *  [v78] 叠加任务提示词模板：image 节点启用模板时按模板渲染（{kind}{name}{content}{style}），
     *  style 变量带「，画面风格：」前缀；无启用模板则维持 withVisualStyle 旧拼接。
     *  [v79] 节点按资产类型拆分（asset_character/asset_location/asset_prop）+ 英文名 {enName} 占位。 */
    private String withVisualStyle(LoginUser user, Asset a) {
        String desc = a.getDescription() == null ? "" : a.getDescription();
        /* [v146] 描述里已含「画面风格：」时（前端提示词框已把风格拼进完整提示词并保存），
         *  直接返回原文，避免后端再拼一遍造成双风格。兼容旧客户端（描述未含风格仍走下方拼接）。 */
        if (desc.contains("画面风格：") || desc.contains("画面风格:")) {
            return desc;
        }
        /* [v80i] 子资产（年龄层/造型）project_id 为空时沿 roleId 链向上取根角色 projectId：
         *  否则 definitionForProject 按「user_id + ''」命中用户全局默认风格（如昏黄复古），
         *  而不是资产所属项目选的风格（如仿真人）——用户要求「资产属于哪个项目就用哪个风格」。 */
        String projectId = a.getProjectId();
        if (projectId == null || projectId.isBlank()) {
            Asset cur = a;
            int guard = 0;
            while (cur != null && cur.getRoleId() != null && !cur.getRoleId().isBlank() && guard++ < 5) {
                cur = assetMapper.selectById(cur.getRoleId());
                if (cur != null && cur.getProjectId() != null && !cur.getProjectId().isBlank()) {
                    projectId = cur.getProjectId();
                    break;
                }
            }
        }
        String def = visualStyleService.definitionForProject(user.id(), projectId);
        String styleSuffix = (def == null || def.isBlank()) ? "" : "，画面风格：" + def;
        String node = PromptTemplateService.kindToNode(a.getKind());
        /* [v202] 图片左上角名称文字用**根角色名**（子资产名如「主造型」不能画到图上）。
           见 AssetGenService#resolveRoleDisplayName 的说明。 */
        String displayName = assetGenService.resolveRoleDisplayName(a);
        if (displayName.isBlank()) {
            displayName = nz(a.getName());
        }
        String rendered = promptTemplateService.render(node,
                new PromptTemplateService.Vars(kindLabel(a.getKind()), displayName, enNameOf(a), desc, styleSuffix));
        if (rendered != null && !rendered.isBlank()) {
            return rendered;
        }
        /* [v174] 已下线旧 `image` 节点（用户要求删除「资产生图(旧)」）：
           asset_character/location/prop 没有启用模板时，直接走内置拼接。 */
        return styleSuffix.isEmpty() ? desc : (desc.isBlank() ? "画面风格：" + def : desc + styleSuffix);
    }

    /** [v135f] 资产英文名：显式值优先；**无英文名时返回空串**。
     *  历史行为是回退中文名，导致模板里 {enName} 被中文填充 →
     *  生成图左上角「第二行英文」实际渲染成中文（用户实测反馈）。
     *  现在留空，交由提示词模板 instruct 图像模型自行翻译标准英文名。 */
    private static String enNameOf(Asset a) {
        String en = a.getNameEn();
        return en != null && !en.isBlank() ? en.trim() : "";
    }

    /** [v78] 资产类型中文标签（模板 {kind} 占位符用） */
    private static String kindLabel(String kind) {
        if (kind == null || kind.isBlank()) {
            return "道具";
        }
        return switch (kind) {
            case "character", "人物" -> "人物";
            case "location", "场地" -> "场地";
            default -> "道具";
        };
    }

    /** [v76o] 已批准封面沿 `role_id` 向上传播到祖先资产（造型 → 年龄 → 根角色），最多 5 层防环。
     *  [v80] 同时把祖先 review_status 同步为 approved——否则外部卡片永远显示旧的 rejected/draft，
     *        而封面却已是新图（用户实测：工作台批准造型后，外面卡片还是「已拒绝」）。 */
    private void propagateCoverUpward(String parentId, String imageUrl) {
        if (imageUrl == null || imageUrl.isBlank()) {
            return;
        }
        int guard = 0;
        String cur = parentId;
        while (cur != null && !cur.isBlank() && guard++ < 5) {
            Asset parent = assetMapper.selectById(cur);
            if (parent == null) {
                break;
            }
            assetMapper.update(null, new LambdaUpdateWrapper<Asset>()
                    .eq(Asset::getId, cur)
                    .set(Asset::getImageUrl, imageUrl)
                    .set(Asset::getReviewStatus, "approved"));
            cur = parent.getRoleId();
        }
    }

    /** [v80] 封面被拒绝/删除时，沿 `role_id` 向上**清空**祖先封面（propagateCoverUpward 的逆向）：
     *  此前「造型」批准的封面会写到祖先，子级图片全删后祖先仍残留旧图 URL；
     *  这里把祖先封面一并清空，让外部资产卡片显示「无图片」灰提示而不是已删除的旧图。 */
    private void clearCoverUpward(String parentId) {
        int guard = 0;
        String cur = parentId;
        while (cur != null && !cur.isBlank() && guard++ < 5) {
            Asset parent = assetMapper.selectById(cur);
            if (parent == null) {
                break;
            }
            assetMapper.update(null, new LambdaUpdateWrapper<Asset>()
                    .eq(Asset::getId, cur)
                    .set(Asset::getImageUrl, ""));
            cur = parent.getRoleId();
        }
    }

    /** [v73m][v75] 把某张图设为资产封面（「候选」按钮）：
     *  该图置为 candidate（候选）状态 + 设为资产封面（主造型预览）；
     *  候选是中间态：可继续被批准（定稿）或换其他候选，不会把其余图降级。 */
    public Dtos.AssetDto setCover(LoginUser user, String assetId, String imageId) {
        requireOwnedAsset(assetId, user.id());
        AssetImage img = imageMapper.selectOne(new LambdaQueryWrapper<AssetImage>()
                .eq(AssetImage::getId, imageId)
                .eq(AssetImage::getAssetId, assetId)
                .last("limit 1"));
        if (img == null || img.getImageUrl() == null || img.getImageUrl().isBlank()) {
            throw ApiException.notFound("图片不存在");
        }
        /* [v75] 候选：把该图标记为 candidate，资产主图切到它 */
        imageMapper.update(null, new LambdaUpdateWrapper<AssetImage>()
                .eq(AssetImage::getId, imageId)
                .set(AssetImage::getReviewStatus, "candidate"));
        assetMapper.update(null, new LambdaUpdateWrapper<Asset>()
                .eq(Asset::getId, assetId)
                .set(Asset::getImageUrl, img.getImageUrl()));
        log.info("[asset] 设为候选封面 assetId={} imageId={}", assetId, imageId);
        /* [v234] 「候选」= 当前封面这张还没被批准 → 实时把该造型从火山人像库撤下
           （用户要求：批准 / 候选 / 删除 都要实时新增和删除；等点了批准再自动入库）。 */
        volcAssetService.mirrorPortrait(assetId);
        return toAssetDto(assetMapper.selectById(assetId));
    }

    /** [v73m] 删除某张图片记录（「拒绝」按钮 = 直接删除）；若被删的是当前封面，主图回落到其余最新一张（或清空） */
    public Dtos.AssetImagesResp deleteImage(LoginUser user, String assetId, String imageId) {
        Asset a = requireOwnedAsset(assetId, user.id());
        AssetImage img = imageMapper.selectOne(new LambdaQueryWrapper<AssetImage>()
                .eq(AssetImage::getId, imageId)
                .eq(AssetImage::getAssetId, assetId)
                .last("limit 1"));
        if (img == null) {
            throw ApiException.notFound("图片不存在");
        }
        /* [v120c] 同步删除存储对象（MinIO/本地）：仅删本存储域 URL，外部 URL 跳过不误删 */
        try {
            storage.delete(img.getImageUrl());
        } catch (Exception e) {
            log.warn("[asset] 删除存储对象失败（忽略，继续删记录）url={} err={}", img.getImageUrl(), e.toString());
        }
        imageMapper.deleteById(imageId);
        boolean wasCover = img.getImageUrl() != null && img.getImageUrl().equals(a.getImageUrl());
        if (wasCover) {
            /* [v80] 封面被删：回落到剩余最新一张（无则清空），资产状态回草稿；
               同时沿 role_id 反向清理祖先封面（此前 propagateCoverUpward 写上去的封面不会自己消失）。 */
            AssetImage next = imageMapper.selectOne(new LambdaQueryWrapper<AssetImage>()
                    .eq(AssetImage::getAssetId, assetId)
                    .orderByDesc(AssetImage::getCreatedAt)
                    .last("limit 1"));
            String fallback = next == null ? "" : next.getImageUrl();
            assetMapper.update(null, new LambdaUpdateWrapper<Asset>()
                    .eq(Asset::getId, assetId)
                    .set(Asset::getImageUrl, fallback)
                    .set(Asset::getReviewStatus, "draft"));
            if (next == null) {
                /* 全部图片都删完了：祖先封面同步清空（不能残留指向已删除图片的封面） */
                clearCoverUpward(a.getRoleId());
            }
        }
        /* [v234] 删图后实时镜像火山人像库：删掉的是封面（或删的正是库里那条素材对应的已批准图）
           → 逐级回落后的新封面若已批准则重新入库，否则撤下。判定在线程池内做。 */
        volcAssetService.mirrorPortrait(assetId);
        List<AssetImage> rows = imageMapper.selectList(new LambdaQueryWrapper<AssetImage>()
                .eq(AssetImage::getAssetId, assetId)
                .orderByDesc(AssetImage::getCreatedAt));
        List<Dtos.AssetImageDto> list = new ArrayList<>();
        for (AssetImage r : rows) {
            list.add(toImageDto(r));
        }
        return new Dtos.AssetImagesResp(list);
    }

    /** [v73b] 上传图片替换资产主图：存 Storage -> 更新 image_url -> 留一条 upload 历史 -> 回落草稿 */
    public Dtos.AssetDto uploadImage(LoginUser user, String assetId, MultipartFile file) {
        requireOwnedAsset(assetId, user.id());
        if (file == null || file.isEmpty()) {
            throw ApiException.badRequest("请选择要上传的图片");
        }
        String fname = (file.getOriginalFilename() == null ? "" : file.getOriginalFilename()).toLowerCase(Locale.ROOT);
        if (!fname.matches(".*\\.(jpe?g|png|webp)$")) {
            throw ApiException.badRequest("仅支持 jpg / png / webp 格式");
        }
        if (file.getSize() > 10L * 1024 * 1024) {
            throw ApiException.badRequest("文件大小超过 10MB 限制");
        }
        String url;
        try {
            String path = "assets/" + assetId + "_" + Secure.uuid() + ".png";
            url = storage.put(path, file.getBytes(), file.getContentType());
        } catch (Exception e) {
            log.error("[asset] 上传资产图片失败 assetId={}", assetId, e);
            throw ApiException.badRequest("图片上传失败，请重试");
        }
        assetMapper.update(null, new LambdaUpdateWrapper<Asset>()
                .eq(Asset::getId, assetId)
                .set(Asset::getImageUrl, url)
                .set(Asset::getReviewStatus, "draft")
                .set(Asset::getStatus, "done"));
        recordImage(user.id(), assetId, url, "", "用户上传", "upload");
        log.info("[asset] 上传替换资产图片 assetId={} url={}", assetId, url);
        return toAssetDto(assetMapper.selectById(assetId));
    }

    /* ================== [v217] 年龄段音色 ================== */

    /**
     * 上传音色参考音频（挂在年龄段资产上）：mp3/wav/m4a/aac/ogg，至少 2 秒，超过 5 秒自动截前 5 秒。
     *
     * <p>[v236c] 格式/体积/时长的校验已收敛到 {@link AudioNormalizer}，
     * 与后台「音色库」上传共用同一份逻辑 —— 否则两条入口对同一段音频的处理不一致，
     * 同一个音色在资产里和在系统库里表现会不同，极难排查。
     */
    public Dtos.AssetDto uploadVoice(LoginUser user, String assetId, MultipartFile file) {
        requireOwnedAsset(assetId, user.id());
        AudioNormalizer.Normalized n = AudioNormalizer.normalize(file, ffprobeBin, ffmpegBin);
        String url;
        try {
            url = storage.put("assets/voice/" + assetId + "_" + Secure.uuid() + "." + n.ext(),
                    n.bytes(), n.contentType());
        } catch (Exception e) {
            log.error("[asset] 音色上传失败 assetId={}", assetId, e);
            throw ApiException.badRequest("音色上传失败，请重试");
        }
        assetMapper.update(null, new LambdaUpdateWrapper<Asset>()
                .eq(Asset::getId, assetId)
                .set(Asset::getVoiceUrl, url)
                .set(Asset::getVoiceEnabled, true));
        log.info("[asset] 上传音色 assetId={} url={} 原始时长={}s 截断={}",
                assetId, url, AudioNormalizer.secondsText(n.originalSeconds()), n.trimmed());
        return toAssetDto(assetMapper.selectById(assetId));
    }

    /** 删除音色：只清 URL（激活开关保留原值） */
    public Dtos.AssetDto clearVoice(LoginUser user, String assetId) {
        requireOwnedAsset(assetId, user.id());
        assetMapper.update(null, new LambdaUpdateWrapper<Asset>()
                .eq(Asset::getId, assetId)
                .set(Asset::getVoiceUrl, null));
        log.info("[asset] 删除音色 assetId={}", assetId);
        return toAssetDto(assetMapper.selectById(assetId));
    }

    /**
     * [v236c] 套用系统音色库里的某个音色：把该音色的音频地址写成本资产的 voice_url 并启用。
     *
     * <p><b>直接引用，不复制文件</b> —— 音色库里的音频是稳定的存储对象，资产只指向它。
     * 管理员之后删掉这条音色记录也不影响已套用的资产（它们已各自持有 URL）。
     *
     * <p>只接受「启用且有音频」的音色（{@link VoicePresetService#findUsable}）：
     * 后台刚停用的音色不该还能被前台套上去。
     */
    public Dtos.AssetDto applyVoicePreset(LoginUser user, String assetId, String presetId) {
        requireOwnedAsset(assetId, user.id());
        VoicePreset preset = voicePresetService.findUsable(presetId);
        if (preset == null) {
            throw ApiException.badRequest("该音色不可用（可能已停用或没有音频），请刷新后重试");
        }
        assetMapper.update(null, new LambdaUpdateWrapper<Asset>()
                .eq(Asset::getId, assetId)
                .set(Asset::getVoiceUrl, preset.getAudioUrl())
                .set(Asset::getVoiceEnabled, true));
        log.info("[v236c] 套用系统音色 assetId={} presetId={} name={} url={}",
                assetId, preset.getId(), preset.getName(), preset.getAudioUrl());
        return toAssetDto(assetMapper.selectById(assetId));
    }

    /* [v236c] probeAudioSeconds / trimAudioTo5s / quietDelete 已抽到 com.yingju.util.AudioNormalizer，
       与后台「音色库」上传共用同一份校验与截断逻辑。 */

    /** [v73d] 上传参考图（人物 / 服饰 / 发型 / 鞋子等）：只存 Storage 返回地址，不改资产主图、不写历史 */
    public Dtos.UrlResp uploadRefImage(LoginUser user, String assetId, MultipartFile file) {
        requireOwnedAsset(assetId, user.id());
        if (file == null || file.isEmpty()) {
            throw ApiException.badRequest("请选择要上传的参考图");
        }
        String fname = (file.getOriginalFilename() == null ? "" : file.getOriginalFilename()).toLowerCase(Locale.ROOT);
        if (!fname.matches(".*\\.(jpe?g|png|webp)$")) {
            throw ApiException.badRequest("仅支持 jpg / png / webp 格式");
        }
        if (file.getSize() > 10L * 1024 * 1024) {
            throw ApiException.badRequest("文件大小超过 10MB 限制");
        }
        try {
            String path = "assets/ref/" + assetId + "_" + Secure.uuid() + ".png";
            return new Dtos.UrlResp(storage.put(path, file.getBytes(), file.getContentType()));
        } catch (Exception e) {
            log.error("[asset] 上传参考图失败 assetId={}", assetId, e);
            throw ApiException.badRequest("参考图上传失败，请重试");
        }
    }

    /** [v68] 比例 -> [宽,高]（与 normalizeImageSize 简写一致，picsum 占位用）
     *  [v74] 新增 resolution（1K/2K/4K，默认 1K）：与比例组合决定最终像素尺寸——
     *  1K=1080 档、2K=1440 档、4K=2160 档（对应 ModelGatewayService.imageSizeFor 同款基准）
     *  [v74c] 宽高对齐 16 的倍数（8api 上游要求 divisible by 16，与 imageSizeFor 口径一致） */
    private static int[] ratioSize(String ratio, String resolution) {
        /* [v76l] 直接委托 ModelGatewayService.imageSizeFor（同包静态），保证「真实生成尺寸」与
           「演示占位尺寸」完全一致，并自动带上最小像素预算下限（≤1MP 会被上游拒）。 */
        String[] parts = ModelGatewayService.imageSizeFor(ratio, resolution).split("x");
        return new int[]{Integer.parseInt(parts[0]), Integer.parseInt(parts[1])};
    }

    /** 图像生成统一封装（真实 key -> 网关单张生成 + 本地转存；否则演示占位）
     *  [v73d] 新增 refs：人物 / 服饰 / 发型 / 鞋子等参考图（本地地址会转 base64 供上游读取）
     *  [v74] 新增 resolution：1K/2K/4K，默认 1K（传入网关后与 aspectRatio 组合出最终尺寸） */
    private GenOut genImageFor(LoginUser user, String assetId, String projectId, String kind,
                               String name, String description, String modelCode, String aspectRatio,
                               List<String> refs, String resolution) {
        ModelCatalog modelRow = catalogMapper.selectOne(new LambdaQueryWrapper<ModelCatalog>()
                .eq(ModelCatalog::getModelCode, modelCode)
                .eq(ModelCatalog::getStatus, "enabled")
                .last("limit 1"));
        if (modelRow == null) {
            throw ApiException.badRequest("所选模型不可用，请选择其他模型");
        }
        if (!"image".equals(modelRow.getModelType())) {
            throw ApiException.badRequest("请选择图像类型模型生成资产");
        }
        if (hasRealKeyChannel(modelRow.getId(), modelRow.getProviderId())) {
            /* [v73d] 参考图：本地 /files 地址上游读不到，转 base64 内联 */
            List<String> upstreamRefs = new ArrayList<>();
            if (refs != null) {
                for (String r : refs) {
                    if (r != null && !r.isBlank()) {
                        upstreamRefs.add(storage.toUpstreamImage(r.trim()));
                    }
                }
            }
            // 真实 key -> 走图像网关单张生成（预扣 -> 生成 -> 计费；失败自动退款）
            /* [v202] 图片左上角名称文字用**根角色名**（造型子资产名「主造型」不能画到图上）：
               这里 assetId 是实际生成目标（可能是造型/年龄子资产），沿 roleId 上溯取根角色名。 */
            String displayName = assetGenService.resolveRoleDisplayNameById(assetId);
            if (displayName.isBlank()) {
                displayName = name;
            }
            AssetGenService.SingleGenResult g = assetGenService.generateOne(user.id(),
                    projectId == null || projectId.isBlank() ? null : projectId,
                    kind == null || kind.isBlank() ? "道具" : kind,
                    name, displayName, description, modelCode, aspectRatio, upstreamRefs, resolution);
            if (!g.simulated()) {
                // 转存本地 Storage（URL/裸 base64 -> 永久 URL）
                /* [v73o] 用 UUID 代替固定 "single" 作为 taskId：避免每次 regenerate 覆盖同一路径
                   assets/{assetId}_single.png，导致浏览器缓存/历史记录里全是同一张图 */
                String taskId = Secure.uuid();
                return new GenOut(assetGenService.persistImageLocal(assetId, taskId, g.imageUrl()),
                        false, "");
            }
            return new GenOut(g.imageUrl(), true, "当前模型为演示渠道（未配置 API Key），已生成占位图");
        }
        // 演示渠道：占位图（picsum 确定性种子），0 计费；[v68] 按比例尺寸 [v74] 按比例+分辨率
        int[] wh = ratioSize(aspectRatio, resolution);
        return new GenOut("https://picsum.photos/seed/"
                + URLEncoder.encode(name, StandardCharsets.UTF_8).replace("+", "%20") + "/" + wh[0] + "/" + wh[1],
                true, "当前模型为演示渠道（未配置 API Key），已生成占位图");
    }

    /** 生成输出（URL + 是否模拟 + 提示） */
    private record GenOut(String imageUrl, boolean simulated, String warning) {
    }

    /* ---------------- PATCH/PUT /assets/{id} ---------------- */

    public Dtos.AssetDto update(LoginUser user, String assetId, Dtos.AssetPatchReq req) {
        Asset a = requireOwnedAsset(assetId, user.id());
        LambdaUpdateWrapper<Asset> uw = new LambdaUpdateWrapper<Asset>().eq(Asset::getId, assetId);
        if (req.name() != null) {
            uw.set(Asset::getName, req.name().trim());
        }
        /* [v79] 资产英文名稀疏更新 */
        if (req.nameEn() != null) {
            uw.set(Asset::getNameEn, req.nameEn().trim());
        }
        if (req.description() != null) {
            uw.set(Asset::getDescription, req.description());
        }
        if (req.kind() != null) {
            uw.set(Asset::getKind, req.kind());
        }
        if (req.imageUrl() != null) {
            uw.set(Asset::getImageUrl, req.imageUrl());
        }
        if (req.tags() != null) {
            uw.set(Asset::getTags, stringifyTags(req.tags()));
        }
        /* [v210] 参考图配置整份覆盖（前端每次改动都整体提交） */
        if (req.refImages() != null) {
            uw.set(Asset::getRefImages, stringifyAny(req.refImages()));
        }
        /* [v217] 音色稀疏更新：voiceUrl 传空串 = 删除音色（落 NULL）；voiceEnabled 只切开关 */
        if (req.voiceUrl() != null) {
            uw.set(Asset::getVoiceUrl, blankToNull(req.voiceUrl()));
        }
        if (req.voiceEnabled() != null) {
            uw.set(Asset::getVoiceEnabled, req.voiceEnabled());
        }
        /* [v219c] 音色特征描述稀疏更新：传空串 = 清空（落 NULL） */
        if (req.voiceDesc() != null) {
            uw.set(Asset::getVoiceDesc, blankToNull(req.voiceDesc()));
        }
        /* [v76g] 年龄变体归属稀疏更新 */
        if (req.roleId() != null) {
            uw.set(Asset::getRoleId, blankToNull(req.roleId()));
        }
        if (req.ageCode() != null) {
            uw.set(Asset::getAgeCode, blankToNull(req.ageCode()));
        }
        if (req.ageName() != null) {
            uw.set(Asset::getAgeName, blankToNull(req.ageName()));
        }
        /* [v127] 归属项目稀疏更新：空串 = 取消归属（落 NULL → 变成「全局我的素材」，所有项目都能选到）；
           非空则校验项目归属，防止把资产挂到别人的项目上。 */
        if (req.projectId() != null) {
            String pid = blankToNull(req.projectId());
            if (pid != null) {
                projectService.requireOwned(pid, user);
            }
            uw.set(Asset::getProjectId, pid);
        }
        assetMapper.update(null, uw);
        return toAssetDto(assetMapper.selectById(assetId));
    }

    /* ---------------- DELETE /assets/{id} ---------------- */

    public Dtos.OkResp delete(LoginUser user, String assetId) {
        requireOwnedAsset(assetId, user.id());
        /* [v120d] 引用校验只统计「仍然有效」的引用：
           此前删项目漏删 asset_references，留下孤儿引用把资产永久锁死（用户反馈"项目都删完了还被引用"）。
           现在孤儿引用（项目/幕/分镜均已不存在）不再拦截删除，并顺手清理掉。 */
        List<AssetReference> refs = refMapper.selectList(new LambdaQueryWrapper<AssetReference>()
                .eq(AssetReference::getAssetId, assetId));
        List<String> staleRefIds = new ArrayList<>();
        boolean live = false;
        for (AssetReference r : refs) {
            if (isLiveReference(r)) {
                live = true;
            } else {
                staleRefIds.add(r.getId());
            }
        }
        if (!staleRefIds.isEmpty()) {
            refMapper.deleteBatchIds(staleRefIds);
            log.info("[asset] 清理孤儿引用 {} 条 assetId={}", staleRefIds.size(), assetId);
        }
        if (live) {
            throw ApiException.badRequest("该资产已被项目引用，无法删除");
        }
        /* [v76k] 级联删除子资产：删「年龄」时连带删该年龄下所有「造型」；删「造型」不影响「年龄」。
           放在引用校验之后，避免校验失败时子资产已被误删。 */
        deleteChildAssets(assetId);
        /* [v73f] 连帯删除图片历史，避免留下孤儿记录（历史版本遗漏，删资产后 asset_images 仍残留） */
        List<AssetImage> imgs = imageMapper.selectList(new LambdaQueryWrapper<AssetImage>()
                .eq(AssetImage::getAssetId, assetId));
        /* [v120c] 同步删除存储对象（MinIO/本地）：逐个删图片 + 资产封面；仅删本存储域 URL */
        for (AssetImage im : imgs) {
            try {
                storage.delete(im.getImageUrl());
            } catch (Exception e) {
                log.warn("[asset] 删除存储对象失败（忽略）url={} err={}", im.getImageUrl(), e.toString());
            }
        }
        Asset a = assetMapper.selectById(assetId);
        if (a != null) {
            try {
                storage.delete(a.getImageUrl());
            } catch (Exception e) {
                log.warn("[asset] 删除资产封面存储对象失败（忽略）url={} err={}", a.getImageUrl(), e.toString());
            }
        }
        imageMapper.delete(new LambdaQueryWrapper<AssetImage>().eq(AssetImage::getAssetId, assetId));
        /* [v120d] 资产本身的引用记录一并清理（此时已确认无有效引用） */
        refMapper.delete(new LambdaQueryWrapper<AssetReference>().eq(AssetReference::getAssetId, assetId));
        // [B6-需求3] 同步删除火山虚拟人像库中的素材（先删远端，再删本地，失败不阻断）
        if (a != null) volcAssetService.deleteFromVolc(a.getVolcAssetId());
        assetMapper.deleteById(assetId);
        return new Dtos.OkResp(true);
    }

    /** [v120d] 引用是否仍然有效：其归属项目/幕/分镜仍存在才算有效；全空视为失效孤儿引用 */
    /**
     * 引用是否「仍然有效」—— 决定资产能不能删。
     *
     * <p>🔴 <b>[v167] 原实现是 bug（用户反馈「删了参考图还是提示正在引用、删不掉资产」）</b>：
     * 判据按 {@code project → scene → shot} <b>从粗到细</b>返回，而一条引用记录
     * <b>同时带三个 ID</b>（见 {@link #recordRefQuietly}：projectId/sceneId/shotId 全写），
     * 于是<b>永远命中第一个 project 分支</b>，实际只判了「项目是否还存在」。
     * 只要项目没被删，用户把分镜里的参考图全删光，这条引用依然算「有效」→ 资产永久锁死。
     *
     * <p><b>修正口径</b>：引用关系天然产生于<b>最细粒度</b>（分镜），所以判定也要<b>从细到粗</b>，
     * 且每一级都做<b>实质校验</b>（不是「节点存在」这种弱条件）：
     * <ol>
     *   <li>shotId 非空 → 分镜必须存在，<b>且</b>该分镜确实还引用着这个资产
     *       （{@code linked_assets} 含资产 id，或 {@code ref_images} 里有该资产的图 URL）；</li>
     *   <li>sceneId 非空 → 幕必须存在，且幕的 {@code characters/props/title} 命中该资产名；</li>
     *   <li>projectId 非空 → 项目必须存在，且项目下任一幕命中该资产名。</li>
     * </ol>
     * <b>刻意偏宽松</b>：任一级查不出「确实还引用」就判 stale（可删）。
     * 因为用户的痛点是「删不掉」，误判 stale 的代价只是引用计数少算一条，
     * 而误判 live 的代价是资产<b>永久锁死</b>——两者不对称，必须往宽的方向容错。
     */
    private boolean isLiveReference(AssetReference r) {
        String shid = r.getShotId() == null ? "" : r.getShotId().trim();
        if (!shid.isEmpty()) {
            Shot shot = shotMapper.selectById(shid);
            if (shot == null) {
                return false;   /* 分镜已删 → 引用失效 */
            }
            return shotStillReferences(shot, r.getAssetId());
        }
        Asset asset = assetMapper.selectById(r.getAssetId());
        String scid = r.getSceneId() == null ? "" : r.getSceneId().trim();
        if (!scid.isEmpty()) {
            Scene sc = sceneMapper.selectById(scid);
            if (sc == null) {
                return false;
            }
            return asset == null || sceneMentions(sc, asset.getName());
        }
        String pid = r.getProjectId() == null ? "" : r.getProjectId().trim();
        if (!pid.isEmpty()) {
            if (projectMapper.selectById(pid) == null) {
                return false;
            }
            return asset == null || projectMentions(pid, asset.getName());
        }
        return false;
    }

    /** [v167] 该分镜是否仍引用某资产：`linked_assets` 显式 @引用 优先，再看 `ref_images` / 首尾帧的图 URL。 */
    private boolean shotStillReferences(Shot shot, String assetId) {
        if (assetId == null || assetId.isBlank()) {
            return false;
        }
        List<String> linked = Mappers.parseStringArray(shot.getLinkedAssets());
        if (linked.contains(assetId)) {
            return true;   /* 显式 @引用 —— 最权威 */
        }
        /* ref_images / first_frame / last_frame 存的都是**图片 URL**（不存 assetId），
           而资产图的命名规则是 `{assetId}_{taskId8}.png` → 用 id 子串归因即可。
           匹配不到就判「不再引用」（宽松方向，见方法注释）。 */
        for (String u : Mappers.parseStringArray(shot.getRefImages())) {
            if (u != null && u.contains(assetId)) {
                return true;
            }
        }
        return (shot.getFirstFrameUrl() != null && shot.getFirstFrameUrl().contains(assetId))
                || (shot.getLastFrameUrl() != null && shot.getLastFrameUrl().contains(assetId));
    }

    /** [v167] 幕的 characters/props/title 是否提到该资产名（幕级引用的实质校验）。 */
    private boolean sceneMentions(Scene sc, String assetName) {
        if (assetName == null || assetName.isBlank()) {
            return false;
        }
        String n = assetName.trim();
        for (String c : Mappers.parseStringArray(sc.getCharacters())) {
            if (n.equals(c == null ? "" : c.trim())) {
                return true;
            }
        }
        for (String p : Mappers.parseStringArray(sc.getProps())) {
            if (n.equals(p == null ? "" : p.trim())) {
                return true;
            }
        }
        return n.equals(sc.getTitle() == null ? "" : sc.getTitle().trim());
    }

    /** [v167] 项目下任意一幕提到该资产名（项目级引用的实质校验）。 */
    private boolean projectMentions(String projectId, String assetName) {
        if (assetName == null || assetName.isBlank()) {
            return false;
        }
        List<Episode> eps = episodeMapper.selectList(new LambdaQueryWrapper<Episode>()
                .eq(Episode::getProjectId, projectId));
        if (eps == null || eps.isEmpty()) {
            return false;
        }
        List<String> epIds = new ArrayList<>();
        for (Episode e : eps) {
            epIds.add(e.getId());
        }
        List<Scene> scs = sceneMapper.selectList(new LambdaQueryWrapper<Scene>()
                .in(Scene::getEpisodeId, epIds));
        if (scs == null) {
            return false;
        }
        for (Scene sc : scs) {
            if (sceneMentions(sc, assetName)) {
                return true;
            }
        }
        return false;
    }

    /* [v76k] 递归删除某资产的子资产（role_id = 父 id）—— 角色→年龄→造型，递归可覆盖更深层级 */
    private void deleteChildAssets(String parentId) {
        List<Asset> children = assetMapper.selectList(
                new LambdaQueryWrapper<Asset>().eq(Asset::getRoleId, parentId));
        if (children == null || children.isEmpty()) {
            return;
        }
        for (Asset child : children) {
            deleteChildAssets(child.getId());
            /* [v120c] 子资产图片存储对象同步删除（MinIO/本地） */
            List<AssetImage> cimgs = imageMapper.selectList(new LambdaQueryWrapper<AssetImage>()
                    .eq(AssetImage::getAssetId, child.getId()));
            for (AssetImage ci : cimgs) {
                try {
                    storage.delete(ci.getImageUrl());
                } catch (Exception e) {
                    log.warn("[asset] 删除子资产存储对象失败（忽略）url={} err={}", ci.getImageUrl(), e.toString());
                }
            }
            try {
                storage.delete(child.getImageUrl());
            } catch (Exception e) {
                log.warn("[asset] 删除子资产封面存储对象失败（忽略）url={} err={}", child.getImageUrl(), e.toString());
            }
            imageMapper.delete(new LambdaQueryWrapper<AssetImage>().eq(AssetImage::getAssetId, child.getId()));
            /* [v120d] 子资产引用一并清理，避免留下孤儿引用 */
            refMapper.delete(new LambdaQueryWrapper<AssetReference>().eq(AssetReference::getAssetId, child.getId()));
            // [B6-需求3] 子资产若已同步到火山人像库，同步删除远端素材（失败不阻断本地删除）
            volcAssetService.deleteFromVolc(child.getVolcAssetId());
            assetMapper.deleteById(child.getId());
        }
    }

    /* ---------------- apply-public / cancel-public ---------------- */

    public Dtos.AssetDto applyPublic(LoginUser user, String assetId) {
        Asset a = requireOwnedAsset(assetId, user.id());
        if ("pending".equals(a.getPublicStatus())) {
            throw ApiException.badRequest("该资产已在审核中，请耐心等待");
        }
        assetMapper.update(null, new LambdaUpdateWrapper<Asset>()
                .set(Asset::getVisibility, "public")
                .set(Asset::getPublicStatus, "pending")
                .set(Asset::getRejectReason, "")
                .eq(Asset::getId, assetId));
        return toAssetDto(assetMapper.selectById(assetId));
    }

    public Dtos.AssetDto cancelPublic(LoginUser user, String assetId) {
        requireOwnedAsset(assetId, user.id());
        assetMapper.update(null, new LambdaUpdateWrapper<Asset>()
                .set(Asset::getVisibility, "private")
                .set(Asset::getPublicStatus, "private")
                .set(Asset::getRejectReason, "")
                .eq(Asset::getId, assetId));
        return toAssetDto(assetMapper.selectById(assetId));
    }

    /* ---------------- references ---------------- */

    public Dtos.AssetRefsResp references(LoginUser user, String assetId) {
        requireOwnedAsset(assetId, user.id());
        List<AssetReference> refs = refMapper.selectList(new LambdaQueryWrapper<AssetReference>()
                .eq(AssetReference::getAssetId, assetId)
                .orderByDesc(AssetReference::getCreatedAt)
                .last("limit 100"));
        Map<String, String> projMap = new HashMap<>();
        Set<String> pids = new LinkedHashSet<>();
        for (AssetReference r : refs) {
            if (r.getProjectId() != null && !r.getProjectId().isBlank()) {
                pids.add(r.getProjectId());
            }
        }
        if (!pids.isEmpty()) {
            for (Project p : projectMapper.selectBatchIds(new ArrayList<>(pids))) {
                projMap.put(p.getId(), p.getName());
            }
        }
        List<Dtos.AssetRefRec> out = new ArrayList<>();
        for (AssetReference r : refs) {
            out.add(new Dtos.AssetRefRec(r.getId(), r.getProjectId(),
                    projMap.getOrDefault(r.getProjectId(), "未知项目"), r.getShotId(), r.getSceneId(),
                    Secure.fmtCn(r.getCreatedAt())));
        }
        return new Dtos.AssetRefsResp(out.size(), out);
    }

    public Dtos.AssetRefResp addReference(LoginUser user, Dtos.AssetRefReq req) {
        if (req.assetId() == null || req.assetId().isBlank()) {
            throw ApiException.badRequest("缺少 assetId");
        }
        Asset a = assetMapper.selectById(req.assetId());
        if (a == null) {
            throw ApiException.notFound("资产不存在");
        }
        boolean own = user.id().equals(a.getUserId());
        boolean approvedPublic = "public".equals(a.getVisibility()) && "approved".equals(a.getPublicStatus());
        if (!own && !approvedPublic) {
            throw ApiException.forbidden("仅可引用自己的或已公开的资产");
        }
        AssetReference dup;
        if (req.shotId() != null && !req.shotId().isBlank()) {
            dup = refMapper.selectOne(new LambdaQueryWrapper<AssetReference>()
                    .eq(AssetReference::getAssetId, req.assetId())
                    .eq(AssetReference::getUserId, user.id())
                    .eq(AssetReference::getShotId, req.shotId())
                    .last("limit 1"));
        } else {
            dup = refMapper.selectOne(new LambdaQueryWrapper<AssetReference>()
                    .eq(AssetReference::getAssetId, req.assetId())
                    .eq(AssetReference::getUserId, user.id())
                    .eq(AssetReference::getProjectId, req.projectId() == null ? "" : req.projectId())
                    .last("limit 1"));
        }
        if (dup != null) {
            return new Dtos.AssetRefResp(true, true);
        }
        AssetReference ref = new AssetReference();
        ref.setId(Secure.uuid());
        ref.setAssetId(req.assetId());
        ref.setUserId(user.id());
        ref.setProjectId(blankToNull(req.projectId()));
        ref.setSceneId(blankToNull(req.sceneId()));
        ref.setShotId(blankToNull(req.shotId()));
        ref.setCreatedAt(new Date());
        refMapper.insert(ref);
        return new Dtos.AssetRefResp(true, false);
    }

    /* ---------------- GET /assets/auto-candidates ---------------- */

    public Dtos.AutoCandidatesResp autoCandidates(LoginUser user, String projectId, String typesRaw) {
        if (projectId == null || projectId.isBlank()) {
            throw ApiException.badRequest("缺少 project_id");
        }
        projectService.requireOwned(projectId, user);
        Map<String, String> typeMap = Map.of("character", "人物", "location", "场地", "prop", "道具");
        List<String> raw = new ArrayList<>();
        if (typesRaw != null && !typesRaw.isBlank()) {
            for (String s : typesRaw.split(",")) {
                s = s.trim();
                if (typeMap.containsKey(s)) {
                    raw.add(s);
                }
            }
        }
        List<String> types = raw.isEmpty() ? List.of("character", "location", "prop") : raw;
        List<Dtos.CandidateDto> jobs = extractCandidates(projectId, types);
        List<Asset> exist = assetMapper.selectList(new LambdaQueryWrapper<Asset>()
                .eq(Asset::getProjectId, projectId));
        Set<String> existSet = new LinkedHashSet<>();
        for (Asset a : exist) {
            existSet.add(a.getKind() + "::" + (a.getName() == null ? "" : a.getName().trim()));
        }
        List<Dtos.CandidateDto> out = new ArrayList<>();
        for (Dtos.CandidateDto j : jobs) {
            out.add(new Dtos.CandidateDto(j.kind(), j.name(), j.desc(),
                    existSet.contains(j.kind() + "::" + j.name())));
        }
        return new Dtos.AutoCandidatesResp(out);
    }

    /* ---------------- GET /shots/{id}/suggest-assets（v58 图生视频自动匹配资产） ---------------- */

    /**
     * 按「当前分镜」从资产库自动挑出最合适的参考图资产（图生视频多资产参考用）。
     * 打分规则（高→低）：
     *  ① 已在分镜 @引用资产（linkedAssets）命中 → +1000，reason「已@引用」；
     *  ② 资产名出现在**本分镜文本**（标题/画面/动作/提示词/对白/旁白）→ +300 + 名称长度，reason「本镜画面命中」；
     *  ③ 资产名出现在**所属幕文本**（标题/概要/人物/道具/内容）→ +150 + 名称长度，reason「同幕出现」；
     *  ④ 类型权重：人物 +30 > 场地 +20 > 道具 +10（人物是图生视频最需要锁定的）；
     *  ⑤ 同项目资产优先于公共库补位；仅返回有图资产。
     */
    public Dtos.SuggestAssetsResp suggestForShot(LoginUser user, String shotId, Integer limit) {
        if (shotId == null || shotId.isBlank()) {
            throw ApiException.badRequest("缺少分镜 ID");
        }
        Shot shot = shotMapper.selectById(shotId);
        if (shot == null) {
            throw ApiException.badRequest("分镜不存在");
        }
        projectService.requireOwned(shot.getProjectId(), user);
        int lim = limit == null || limit <= 0 ? 4 : Math.min(limit, 8);

        /* 上下文文本：分镜自身文本（精确命中）+ 所属幕文本（弱命中） */
        StringBuilder sb = new StringBuilder();
        sb.append(nvl(shot.getTitle())).append(' ').append(nvl(shot.getShotSize())).append(' ')
          .append(nvl(shot.getVisualDescription())).append(' ').append(nvl(shot.getMotionDescription()))
          .append(' ').append(nvl(shot.getCameraMovementDescription())).append(' ')
          .append(nvl(shot.getCharacterAction())).append(' ').append(nvl(shot.getPromptVideo()))
          .append(' ').append(nvl(shot.getPromptImage())).append(' ').append(nvl(shot.getDialogue()))
          .append(' ').append(nvl(shot.getNarration())).append(' ').append(nvl(shot.getOriginalDialogue()));
        String shotText = sb.toString();
        Scene sc = shot.getSceneId() == null ? null : sceneMapper.selectById(shot.getSceneId());
        StringBuilder scb = new StringBuilder();
        if (sc != null) {
            scb.append(nvl(sc.getTitle())).append(' ').append(nvl(sc.getSummary()))
               .append(' ').append(nvl(sc.getCharacters())).append(' ').append(nvl(sc.getProps()))
               .append(' ').append(nvl(sc.getContent()));
        }
        String sceneText = scb.toString();

        /* 候选：本项目有图资产 + 公共已审核有图资产补位 */
        List<Asset> cand = new ArrayList<>(assetMapper.selectList(new LambdaQueryWrapper<Asset>()
                .eq(Asset::getProjectId, shot.getProjectId())
                .isNotNull(Asset::getImageUrl)
                .ne(Asset::getImageUrl, "")));
        if (cand.size() < lim) {
            List<Asset> pub = assetMapper.selectList(new LambdaQueryWrapper<Asset>()
                    .eq(Asset::getVisibility, "public").eq(Asset::getPublicStatus, "approved")
                    .eq(Asset::getKind, "人物")
                    .isNotNull(Asset::getImageUrl).ne(Asset::getImageUrl, "")
                    .orderByDesc(Asset::getCreatedAt).last("limit " + lim));
            for (Asset a : pub) {
                if (cand.stream().noneMatch(x -> x.getId().equals(a.getId()))) {
                    cand.add(a);
                }
            }
        }
        List<String> linked = Mappers.parseStringArray(shot.getLinkedAssets());

        List<Dtos.SuggestedAssetDto> scored = new ArrayList<>();
        List<int[]> order = new ArrayList<>();
        for (int i = 0; i < cand.size(); i++) {
            Asset a = cand.get(i);
            String name = nvl(a.getName()).trim();
            int score = 0;
            String reason;
            if (linked.contains(a.getId())) {
                score += 1000;
                reason = "已@引用";
            } else if (!name.isEmpty() && shotText.contains(name)) {
                score += 300 + name.length();
                reason = "本镜画面命中";
            } else if (!name.isEmpty() && sceneText.contains(name)) {
                score += 150 + name.length();
                reason = "同幕出现";
            } else {
                reason = "";
            }
            if ("人物".equals(a.getKind())) {
                score += 30;
            } else if ("场地".equals(a.getKind())) {
                score += 20;
            } else {
                score += 10;
            }
            if (reason.isEmpty()) {
                reason = "同项目" + nvl(a.getKind());
            }
            scored.add(new Dtos.SuggestedAssetDto(a.getId(), nvl(a.getKind()), name, StorageUrlRewriter.rewrite(nvl(a.getImageUrl())), reason));
            order.add(new int[]{score, i});
        }
        order.sort((x, y) -> y[0] != x[0] ? y[0] - x[0] : x[1] - y[1]);
        List<Dtos.SuggestedAssetDto> out = new ArrayList<>();
        List<Asset> outAssets = new ArrayList<>();
        for (int[] o : order) {
            if (out.size() >= lim) {
                break;
            }
            out.add(scored.get(o[1]));
            outAssets.add(cand.get(o[1]));
        }
        /* 服务端落「资产引用」关系（本人资产 / 已公开资产才记，规则同 POST /assets/reference）——
           避免前端 N 次请求带来的 403 噪音与部分失败 */
        for (Asset a : outAssets) {
            recordRefQuietly(a, user, shot);
        }
        return new Dtos.SuggestAssetsResp(out, out.size());
    }

    /** 静默落资产引用关系：仅本人资产或已公开已审核资产可引用，重复不插。
     *
     * <p>⚠️ [v167] 语义澄清：本表是<b>引用流水（audit log）</b>，记的是「这个资产曾被这个分镜
     * 推荐/使用过」，<b>不随用户取消引用而回滚</b>（这也解释了为什么删完参考图记录还在）。
     * 因此它<b>不能当作「当前是否仍被引用」的判据</b> —— 真正的判据是分镜当前状态
     * （{@code linked_assets} / {@code ref_images}），见 {@link #isLiveReference}。
     * 原先 {@code isLiveReference} 只判「项目/幕/分镜节点是否存在」，导致资产被永久锁死（已修）。 */
    private void recordRefQuietly(Asset a, LoginUser user, Shot shot) {
        boolean own = user.id().equals(a.getUserId());
        boolean approvedPublic = "public".equals(a.getVisibility()) && "approved".equals(a.getPublicStatus());
        if (!own && !approvedPublic) {
            return;
        }
        AssetReference dup = refMapper.selectOne(new LambdaQueryWrapper<AssetReference>()
                .eq(AssetReference::getAssetId, a.getId())
                .eq(AssetReference::getUserId, user.id())
                .eq(AssetReference::getShotId, shot.getId())
                .last("limit 1"));
        if (dup != null) {
            return;
        }
        AssetReference ref = new AssetReference();
        ref.setId(Secure.uuid());
        ref.setAssetId(a.getId());
        ref.setUserId(user.id());
        ref.setProjectId(shot.getProjectId());
        ref.setSceneId(shot.getSceneId());
        ref.setShotId(shot.getId());
        ref.setCreatedAt(new Date());
        refMapper.insert(ref);
    }

    /** [v69] 读剧本 script.content.characterDescriptions（{角色名: 描述}），无则返回空 Map */
    private Map<String, String> loadCharacterDescriptions(String projectId) {
        Map<String, String> out = new HashMap<>();
        Script script = scriptMapper.selectById(projectId);
        if (script == null || script.getContent() == null || script.getContent().isBlank()) {
            return out;
        }
        try {
            JsonNode node = Mappers.parseNode(script.getContent());
            JsonNode cd = node == null ? null : node.get("characterDescriptions");
            if (cd != null && cd.isObject()) {
                cd.fields().forEachRemaining(e -> out.put(e.getKey(),
                        e.getValue() == null ? "" : e.getValue().asText("")));
            }
        } catch (Exception e) {
            // 解析失败静默，走默认模板
        }
        return out;
    }

    private static String nvl(String v) {
        return v == null ? "" : v;
    }

    /** 从剧本提取候选（保持出现顺序）
     *  [v162] 取消硬编码上限：原先人物≤6/场地≤4/道具≤4，超出直接丢弃，
     *  导致「导入剧本后资产数目跟剧本对不上」。现全量提取。 */
    private List<Dtos.CandidateDto> extractCandidates(String projectId, List<String> types) {
        List<Dtos.CandidateDto> out = new ArrayList<>();
        List<Episode> eps = episodeMapper.selectList(new LambdaQueryWrapper<Episode>()
                .eq(Episode::getProjectId, projectId)
                .orderByAsc(Episode::getEpisodeNo));
        if (eps.isEmpty()) {
            return out;
        }
        List<String> epIds = new ArrayList<>();
        for (Episode e : eps) {
            epIds.add(e.getId());
        }
        List<Scene> scenes = sceneMapper.selectList(new LambdaQueryWrapper<Scene>()
                .in(Scene::getEpisodeId, epIds)
                .orderByAsc(Scene::getSceneNo));
        if (scenes.isEmpty()) {
            return out;
        }
        /* [v69] 读取剧本中维护的角色描述（script.content.characterDescriptions: {角色名: 描述}），
           作为人物资产候选 desc 的优先来源，否则用默认模板 */
        Map<String, String> charDescs = loadCharacterDescriptions(projectId);
        Map<String, String> charSeen = new LinkedHashMap<>();
        for (Scene sc : scenes) {
            for (String c : Mappers.parseStringArray(sc.getCharacters())) {
                String name = c.trim();
                if (!name.isEmpty() && !charSeen.containsKey(name)) {
                    String desc = charDescs.get(name);
                    charSeen.put(name, desc != null && !desc.isBlank()
                            ? desc
                            : "");  /* [v135] 移除默认人物模板提示词，留空 */
                }
            }
        }
        /* [v166] 🔴 场地候选来源修正：优先「本项目已存在的场地资产名」，而不是幕标题。
           真因（用户实测反馈「为什么多一个飞剑酌月，还是单独一批，没跟 4/4 放一起」）：
             视频拆解落库走的是视觉模型的 `assets[]`，场地名 = **真实地点**（如「月夜云海」）；
             而本方法原先拿 **幕标题**（sc.getTitle()）当场地名 —— 幕标题是**叙事标题**
             （如「飞剑酌月」「月夜御剑饮酒」），两者天然对不上。错误链：
               ① 拆解已按 assets[] 落好「月夜云海」的资产行；
               ② 流水线资产阶段取候选，拿到的是「飞剑酌月」，与任何已有行都不同名 → existing=false；
               ③ 于是把这个**凭空的场地**当缺口提交一批 total=1 → 白扣一张图（实测 200 分）；
               ④ 用户在资产库看到「飞剑酌月」孤零零一批，跟正常的 4/4 不在一起。
           修法：本项目只要有 `kind=场地` 的资产行，就用这些**真实场地名**（来自权威来源：
           视觉模型 assets[]）；资产行为空时才回落到幕标题 ——
           ⚠️ 手工写剧本（script-edit，没有 assets[]）的老路径行为**完全不变**：
              未生成前无行 → 走幕标题；生成后行名就等于当时的幕标题 → 再取即 existing，同样跳过。 */
        Map<String, String> locSeen = new LinkedHashMap<>();
        List<Asset> existLocs = assetMapper.selectList(new LambdaQueryWrapper<Asset>()
                .eq(Asset::getProjectId, projectId)
                .eq(Asset::getKind, "场地"));
        if (existLocs != null && !existLocs.isEmpty()) {
            /* 已有场地行 → **只信行名**（权威来源：视频拆解落的是视觉模型 assets[] 里的真实地点名） */
            for (Asset a : existLocs) {
                String nm = a.getName() == null ? "" : a.getName().trim();
                if (!nm.isEmpty() && !locSeen.containsKey(nm)) {
                    locSeen.put(nm, "");   /* 与 assets[] 口径对齐，desc 留空 */
                }
            }
        } else {
            /* 一个场地行都没有（本项目从未生成过任何场地）→ 回落到剧本里的地名，
               保持「一次都没生成过」的老路径行为不变（否则手动生成资产时场地候选会空）。
               ⚠️ 这个回落只是兜底，不代表幕标题就是地名 —— 实测幕标题普遍是叙事标题
               （如「一碗面的良心价」的 6 个幕叫「面馆涨价风波/盒饭摊抢客/良心与生意」），
               所以**一旦有行就立刻切到行名**，不再混入幕标题（混入正是多出「飞剑酌月」的原因）。
               [v193-需求1] 回落优先级：`place`（剧本生成新写的真地名）> `title`（老项目）。 */
            for (Scene sc : scenes) {
                String loc = sc.getPlace() == null ? "" : sc.getPlace().trim();
                if (loc.isEmpty()) {
                    loc = sc.getTitle() == null ? "" : sc.getTitle().trim();
                }
                if (!loc.isEmpty() && !locSeen.containsKey(loc)) {
                    locSeen.put(loc, "");  /* [v135] 移除默认场地模板提示词，留空 */
                }
            }
        }
        Map<String, String> propSeen = new LinkedHashMap<>();
        for (Scene sc : scenes) {
            for (String p : Mappers.parseStringArray(sc.getProps())) {
                String name = p.trim();
                if (!name.isEmpty() && !propSeen.containsKey(name)) {
                    propSeen.put(name, "");  /* [v135] 移除默认道具模板提示词，留空 */
                }
            }
        }
        Map<String, Map<String, String>> seen = new LinkedHashMap<>();
        if (types.contains("character")) {
            seen.put("人物", charSeen);
        }
        if (types.contains("location")) {
            seen.put("场地", locSeen);
        }
        if (types.contains("prop")) {
            seen.put("道具", propSeen);
        }
        /* [v162] 去掉 limits 截断：全部候选都产出，数量与剧本严格对齐 */
        for (Map.Entry<String, Map<String, String>> e : seen.entrySet()) {
            String kind = e.getKey();
            for (Map.Entry<String, String> entry : e.getValue().entrySet()) {
                out.add(new Dtos.CandidateDto(kind, entry.getKey(), entry.getValue(), false));
            }
        }
        return out;
    }

    /* ---------------- 生成任务：单任务详情 ---------------- */

    public Dtos.GenTaskDetailResp generationTaskDetail(LoginUser user, String taskId) {
        AssetGenerationTask task = taskMapper.selectById(taskId);
        if (task == null) {
            throw ApiException.notFound("任务不存在");
        }
        if (!user.id().equals(task.getUserId()) && !user.isAdmin()) {
            throw ApiException.forbidden("无权查看该任务");
        }
        // v39(P0) 语义：running + pending -> 到期才续跑（DB 节流）；超 30 分钟无推进 -> 僵尸收口。
        /* [v174-需求7] 僵尸收口必须同时覆盖 `enriching`（提示词提取中）：
           schedule 先把任务置 enriching，富化线程跑完才 CAS 成 running。
           若进程在富化期间崩溃，任务会永久停在 enriching —— 没有这段兜底就再也推不动
           （既不出图、也不会失败，用户看到永久「提示词提取中」）。 */
        String detailStatus = task.getStatus();
        if ("running".equals(detailStatus) || "enriching".equals(detailStatus)) {
            Date anchor = task.getUpdatedAt() == null ? task.getCreatedAt() : task.getUpdatedAt();
            if (anchor != null && System.currentTimeMillis() - anchor.getTime() > ZOMBIE_MS) {
                task.setStatus("failed");
                task.setError("任务长时间未推进，已自动终止（可在资产库重新发起）");
                taskMapper.update(null, new LambdaUpdateWrapper<AssetGenerationTask>()
                        .set(AssetGenerationTask::getStatus, "failed")
                        .set(AssetGenerationTask::getError, "任务长时间未推进，已自动终止（可在资产库重新发起）")
                        .set(AssetGenerationTask::getUpdatedAt, new Date())
                        .eq(AssetGenerationTask::getId, taskId));
                /* [v162e] 同列表侧：结算（退款 + 收口 pending/running）委托给 AssetGenService，
                   本地不再直接置 failed（否则已扣费的钱会被吞掉、running 明细会变孤儿）。 */
                assetGenService.settleZombieTask(taskId);
                /* [v187][bugfix-问题2] 闸门从「还有 pending」放宽到「有 pending 或 有僵死 running」：
                   原先只认 pending，导致「一批明细全部占位成 running、其中几张出网超时」
                   这种最常见的卡死形态**永远拿不到一次推进机会**（僵死清理只在 advance 里跑）。
                   两种工作的语义都成立：pending 要出图，僵死 running 要收口退款。 */
            } else if ("running".equals(detailStatus) && isDue(task.getNextResumeAt())
                    && (hasPendingItems(taskId) || assetGenService.hasStaleRunningItems(taskId))) {
                // B3：到期且有 pending -> 以本次轮询为触发器推进 1 张（异步，不阻塞响应）
                // [v174] 续跑仍只认 running —— enriching 期间坚决不出图（需求7 的闸门）
                assetGenService.tryResume(taskId);
            }
        }
        List<AssetGenerationTaskItem> items = itemMapper.selectList(new LambdaQueryWrapper<AssetGenerationTaskItem>()
                .eq(AssetGenerationTaskItem::getTaskId, taskId)
                .orderByAsc(AssetGenerationTaskItem::getCreatedAt));
        User fresh = userMapper.selectById(user.id());
        List<Dtos.GenTaskItemDto> itemDtos = new ArrayList<>();
        for (AssetGenerationTaskItem it : items) {
            itemDtos.add(new Dtos.GenTaskItemDto(it.getAssetId() == null ? it.getId() : it.getAssetId(),
                    it.getKind(), it.getName(), it.getStatus(), it.getImageUrl() == null ? "" : it.getImageUrl(),
                    it.getError() == null ? "" : it.getError()));
        }
        Dtos.GenTaskDetailDto dto = new Dtos.GenTaskDetailDto(task.getId(), task.getStatus(),
                nvl(task.getTotal()), nvl(task.getDone()), nvl(task.getFailed()),
                task.getError() == null ? "" : task.getError(), nvl(task.getCreditsTotal()),
                fresh == null || fresh.getCredits() == null ? 0 : fresh.getCredits(), itemDtos);
        return new Dtos.GenTaskDetailResp(dto);
    }

    /* ---------------- GET /assets/generation-tasks ---------------- */

    public Dtos.GenTaskListResp generationTasks(LoginUser user, String projectId) {
        LambdaQueryWrapper<AssetGenerationTask> qw = new LambdaQueryWrapper<AssetGenerationTask>()
                .eq(AssetGenerationTask::getUserId, user.id())
                .orderByDesc(AssetGenerationTask::getCreatedAt)
                .last("limit 50");
        if (projectId != null && !projectId.isBlank()) {
            qw.eq(AssetGenerationTask::getProjectId, projectId);
        }
        List<AssetGenerationTask> rows = taskMapper.selectList(qw);
        // v39(P0)：续跑受控——仅到期任务、每请求最多 1 个；僵尸收口；实际续跑由 tryResume 异步执行
        int launched = 0;
        for (AssetGenerationTask t : rows) {
            String rowStatus = t.getStatus();
            /* [v174-需求7] 同详情侧：僵尸收口的范围包含 `enriching`，
               否则进程在提示词提取期间崩溃会让任务永久停在「提示词提取中」。 */
            if (!"running".equals(rowStatus) && !"enriching".equals(rowStatus)) {
                continue;
            }
            Date anchor = t.getUpdatedAt() == null ? t.getCreatedAt() : t.getUpdatedAt();
            if (anchor != null && System.currentTimeMillis() - anchor.getTime() > ZOMBIE_MS) {
                t.setStatus("failed");
                t.setError("任务长时间未推进，已自动终止");
                taskMapper.update(null, new LambdaUpdateWrapper<AssetGenerationTask>()
                        .set(AssetGenerationTask::getStatus, "failed")
                        .set(AssetGenerationTask::getError, "任务长时间未推进，已自动终止")
                        .set(AssetGenerationTask::getUpdatedAt, new Date())
                        .eq(AssetGenerationTask::getId, t.getId()));
                /* [v162e] 结算委托给 AssetGenService。原先在这里直接置 failed 有两个缺陷：
                   ① 已真扣费的明细不退钱（用户白花积分）；
                   ② 只清 pending、留下 running 孤儿明细（任务变 failed 后 advance() 提前 return，
                      僵死清理再也跑不到）。结算逻辑（含 PAID_MARK 判定与退款）只在 AssetGenService 有。 */
                assetGenService.settleZombieTask(t.getId());
                continue;
            }
            /* [v174] 续跑只认 running：enriching（提示词提取中）期间坚决不出图（需求7 的闸门）
               [v187][bugfix-问题2] 同详情侧：闸门放宽到「有 pending 或 有僵死 running」 */
            if (!"running".equals(rowStatus) || launched >= 1
                    || !isDue(t.getNextResumeAt())
                    || (!hasPendingItems(t.getId()) && !assetGenService.hasStaleRunningItems(t.getId()))) {
                continue;
            }
            assetGenService.tryResume(t.getId());
            launched += 1;
        }
        List<Dtos.GenTaskListDto> out = new ArrayList<>();
        /* [v162e-5] 树形展开用：一次把本页所有任务的子项查出来，按 taskId 分组。
           为什么不各自查：50 个任务 = 50 次 SQL（N+1）；一次 IN 查询几百行更便宜。
           子项按 createdAt 升序 —— 与 schedule() 写入时按候选顺序递增 1ms 一致，
           保证树的子项顺序 == 用户勾选顺序（不会随机乱序）。 */
        List<String> taskIds = new ArrayList<>();
        for (AssetGenerationTask t : rows) {
            taskIds.add(t.getId());
        }
        Map<String, List<Dtos.GenTaskChildDto>> childrenByTask = new LinkedHashMap<>();
        if (!taskIds.isEmpty()) {
            List<AssetGenerationTaskItem> allItems = itemMapper.selectList(
                    new LambdaQueryWrapper<AssetGenerationTaskItem>()
                            .in(AssetGenerationTaskItem::getTaskId, taskIds)
                            .orderByAsc(AssetGenerationTaskItem::getCreatedAt));
            for (AssetGenerationTaskItem it : allItems) {
                childrenByTask.computeIfAbsent(it.getTaskId(), k -> new ArrayList<>())
                        .add(new Dtos.GenTaskChildDto(it.getId(), nz(it.getKind()), nz(it.getName()),
                                nz(it.getStatus()), safeItemError(it.getError())));
            }
        }
        /* [v162e-5] 项目名：任务卡标题下显示「哪个项目」，不必点进去才知道。
           一次 IN 查出所有项目名，避免 N+1。 */
        Map<String, String> projectNames = new LinkedHashMap<>();
        Set<String> pids = new LinkedHashSet<>();
        for (AssetGenerationTask t : rows) {
            if (t.getProjectId() != null && !t.getProjectId().isBlank()) {
                pids.add(t.getProjectId());
            }
        }
        if (!pids.isEmpty()) {
            List<Project> projects = projectMapper.selectBatchIds(pids);
            for (Project p : projects) {
                projectNames.put(p.getId(), nz(p.getName()));
            }
        }
        for (AssetGenerationTask t : rows) {
            out.add(new Dtos.GenTaskListDto(t.getId(), t.getProjectId(), t.getStatus(), nvl(t.getTotal()),
                    nvl(t.getDone()), nvl(t.getFailed()), nvl(t.getCreditsTotal()),
                    nz(t.getModelCode()), nz(t.getModelName()), nz(t.getAssetTypes()), nz(t.getError()),
                    Secure.fmtCn(t.getCreatedAt()), Secure.fmtCn(t.getUpdatedAt()),
                    projectNames.getOrDefault(t.getProjectId(), ""),
                    childrenByTask.getOrDefault(t.getId(), new ArrayList<>())));
        }
        return new Dtos.GenTaskListResp(out);
    }

    /* ---------------- POST /assets/generation-tasks/{id}/cancel ---------------- */

    public Dtos.GenTaskCancelResp cancelTask(LoginUser user, String taskId) {
        AssetGenerationTask task = taskMapper.selectById(taskId);
        if (task == null) {
            throw ApiException.notFound("任务不存在");
        }
        if (!user.id().equals(task.getUserId()) && !user.isAdmin()) {
            throw ApiException.forbidden("无权操作该任务");
        }
        /* [v174-需求7] 允许取消「提示词提取中(enriching)」的任务 —— 该阶段同样是进行中，
           原先只认 running，导致富化期间点取消会误报「任务已结束，无法取消」。
           取消后富化线程的 CAS（enriching→running）会命中 0 行，不会把已取消的任务拉回来。 */
        String cancelStatus = task.getStatus();
        if (!"running".equals(cancelStatus) && !"enriching".equals(cancelStatus)) {
            throw ApiException.badRequest("任务已结束，无法取消");
        }
        Date now = new Date();
        taskMapper.update(null, new LambdaUpdateWrapper<AssetGenerationTask>()
                .set(AssetGenerationTask::getStatus, "canceled")
                .set(AssetGenerationTask::getError, "用户取消")
                .set(AssetGenerationTask::getUpdatedAt, now)
                .set(AssetGenerationTask::getNextResumeAt, now)
                .eq(AssetGenerationTask::getId, taskId));
        itemMapper.update(null, new LambdaUpdateWrapper<AssetGenerationTaskItem>()
                .set(AssetGenerationTaskItem::getStatus, "canceled")
                .set(AssetGenerationTaskItem::getError, "用户取消")
                .eq(AssetGenerationTaskItem::getTaskId, taskId)
                .eq(AssetGenerationTaskItem::getStatus, "pending"));
        /* [v187][bugfix-问题2] 🔴 上面只覆盖 pending，**running 的明细会变成永久孤儿**：
           任务已 canceled → advance 只认 running 的任务 → 再也没人碰它 →
           明细永远 running、已扣的积分永远不退（真机 task 16fed76a 的「亲戚甲」就是这样）。
           这里补一次收口：running → failed 并退款（PAID_MARK 才退），并重算任务级 failed 计数，
           让用户在任务卡上直接看到「取消后有 N 张被中断已退款」。 */
        assetGenService.settleCanceledTask(taskId);
        int canceledFail = Math.toIntExact(itemMapper.selectCount(new LambdaQueryWrapper<AssetGenerationTaskItem>()
                .eq(AssetGenerationTaskItem::getTaskId, taskId)
                .eq(AssetGenerationTaskItem::getStatus, "failed")));
        int canceledDone = Math.toIntExact(itemMapper.selectCount(new LambdaQueryWrapper<AssetGenerationTaskItem>()
                .eq(AssetGenerationTaskItem::getTaskId, taskId)
                .eq(AssetGenerationTaskItem::getStatus, "done")));
        taskMapper.update(null, new LambdaUpdateWrapper<AssetGenerationTask>()
                .set(AssetGenerationTask::getDone, canceledDone)
                .set(AssetGenerationTask::getFailed, canceledFail)
                .eq(AssetGenerationTask::getId, taskId));
        AssetGenerationTask fresh = taskMapper.selectById(taskId);
        return new Dtos.GenTaskCancelResp(true, new Dtos.GenTaskBrief(taskId, "canceled",
                nvl(fresh == null ? null : fresh.getDone()), nvl(fresh == null ? null : fresh.getFailed()),
                nvl(fresh == null ? null : fresh.getTotal())));
    }

    /* ---------------- [v162] POST /assets/generation-tasks/{id}/retry ---------------- */

    /** [v162] 重试失败的资产生成任务（任务中心「重试」按钮）。
     *
     *  背景（用户反馈）：任务失败后列表里没有重试入口，用户只能把整个批次重新生成一遍，
     *  **已成功的图会被重复生成并重复扣费**，白花积分。
     *
     *  语义（只补跑失败项，不重复扣已成功项的费）：
     *    - 只把 status=failed 的 item 重置为 pending（done/canceled 的不动）；
     *    - 任务级 done/failed 计数**不清零**，failed 计数归零 —— 因为失败项已被 refund，
     *      重跑会重新扣费，所以「failed 归零」与退款-再扣费两侧对称；
     *    - 重置 resumeAttempts=0 / nextResumeAt=now，然后立即 tryResume 推一轮。
     *
     *  ⚠️ 不做「整个任务重跑」：那会让已出图的分镜重新生成，用户要的就是「别多花积分」。 */
    public Dtos.GenTaskCancelResp retryTask(LoginUser user, String taskId) {
        AssetGenerationTask task = taskMapper.selectById(taskId);
        if (task == null) {
            throw ApiException.notFound("任务不存在");
        }
        if (!user.id().equals(task.getUserId()) && !user.isAdmin()) {
            throw ApiException.forbidden("无权操作该任务");
        }
        if ("running".equals(task.getStatus()) && nvl(task.getFailed()) == 0) {
            throw ApiException.badRequest("任务正在进行中，无需重试");
        }
        Long failedItems = itemMapper.selectCount(new LambdaQueryWrapper<AssetGenerationTaskItem>()
                .eq(AssetGenerationTaskItem::getTaskId, taskId)
                .eq(AssetGenerationTaskItem::getStatus, "failed"));
        if (failedItems == null || failedItems == 0) {
            throw ApiException.badRequest("该任务没有可重试的失败项");
        }
        Date now = new Date();
        // 失败项 -> pending（失败图已在原流程里退款，重跑会重新扣费，两侧对称）
        itemMapper.update(null, new LambdaUpdateWrapper<AssetGenerationTaskItem>()
                .set(AssetGenerationTaskItem::getStatus, "pending")
                .set(AssetGenerationTaskItem::getError, "")
                .set(AssetGenerationTaskItem::getUpdatedAt, now)
                .eq(AssetGenerationTaskItem::getTaskId, taskId)
                .eq(AssetGenerationTaskItem::getStatus, "failed"));
        // 任务级：failed 归零、状态回 running、退避计数复位
        taskMapper.update(null, new LambdaUpdateWrapper<AssetGenerationTask>()
                .set(AssetGenerationTask::getStatus, "running")
                .set(AssetGenerationTask::getFailed, 0)
                .set(AssetGenerationTask::getError, "")
                .set(AssetGenerationTask::getResumeAttempts, 0)
                .set(AssetGenerationTask::getNextResumeAt, now)
                .set(AssetGenerationTask::getUpdatedAt, now)
                .eq(AssetGenerationTask::getId, taskId));
        log.info("[asset] 任务重试 taskId={} 待重跑 {} 张（已成功 {} 张不重复）",
                taskId, failedItems, nvl(task.getDone()));
        assetGenService.tryResume(taskId);
        AssetGenerationTask fresh = taskMapper.selectById(taskId);
        return new Dtos.GenTaskCancelResp(true, new Dtos.GenTaskBrief(taskId,
                fresh == null ? "running" : fresh.getStatus(),
                nvl(fresh == null ? null : fresh.getDone()), nvl(fresh == null ? null : fresh.getFailed()),
                nvl(fresh == null ? null : fresh.getTotal())));
    }

    /**
     * [v162e-6] 重试**单个**失败子项（任务树里每张图右侧的「重试」）。
     *
     * <p>为什么需要它：批量任务里失败往往只有一两张，但任务级状态可能是
     * {@code running}（别的图还在跑）→ 卡片级的「重试」根本不出现（它只认整任务 failed），
     * 用户只能等整批结束、或者把整批重跑一遍（多花钱）。用户原话：
     * 「批量生成任务的一些子任务失败了，然后我要针对这个任务的子任务进行重试」。
     *
     * <p>语义与任务级重试一致（只补跑这一张，已成功的不动、不重复扣费）：
     * <ul>
     *   <li>仅允许 {@code failed} 状态的子项 → 重置 pending，其余状态直接拒绝（防重复扣费）；</li>
     *   <li>任务级 failed 计数减 1（该失败项原本已退款，重跑会重新扣费，两侧对称）；
     *       若任务已终结（failed/done）则一并翻回 running，让轮询重新接管；</li>
     *   <li>nextResumeAt=now 后 tryResume 立刻推一轮。</li>
     * </ul>
     */
    public Dtos.GenTaskCancelResp retryItem(LoginUser user, String taskId, String itemId) {
        AssetGenerationTask task = taskMapper.selectById(taskId);
        if (task == null) {
            throw ApiException.notFound("任务不存在");
        }
        if (!user.id().equals(task.getUserId()) && !user.isAdmin()) {
            throw ApiException.forbidden("无权操作该任务");
        }
        AssetGenerationTaskItem item = itemMapper.selectById(itemId);
        if (item == null || !taskId.equals(item.getTaskId())) {
            throw ApiException.notFound("子任务不存在");
        }
        if (!"failed".equals(item.getStatus())) {
            /* 只允许重试失败项：pending/running 正在跑，重试会双扣费；done 无需重试。 */
            throw ApiException.badRequest("该子任务无需重试（当前状态：" + nz(item.getStatus()) + "）");
        }
        Date now = new Date();
        int rows = itemMapper.update(null, new LambdaUpdateWrapper<AssetGenerationTaskItem>()
                .set(AssetGenerationTaskItem::getStatus, "pending")
                .set(AssetGenerationTaskItem::getError, "")
                .set(AssetGenerationTaskItem::getUpdatedAt, now)
                .eq(AssetGenerationTaskItem::getId, itemId)
                .eq(AssetGenerationTaskItem::getStatus, "failed"));
        if (rows == 0) {
            /* 并发双击：另一次已经把状态改走了。不再重跑，避免双扣费。 */
            throw ApiException.badRequest("该子任务已有人重试，请稍后刷新");
        }
        /* 任务级：failed 减 1（下限 0）；终结态翻回 running，让查询侧轮询重新接管推进。 */
        int failedNow = Math.max(0, nvl(task.getFailed()) - 1);
        taskMapper.update(null, new LambdaUpdateWrapper<AssetGenerationTask>()
                .set(AssetGenerationTask::getStatus, "running")
                .set(AssetGenerationTask::getFailed, failedNow)
                .set(AssetGenerationTask::getError, "")
                .set(AssetGenerationTask::getResumeAttempts, 0)
                .set(AssetGenerationTask::getNextResumeAt, now)
                .set(AssetGenerationTask::getUpdatedAt, now)
                .eq(AssetGenerationTask::getId, taskId));
        log.info("[asset] 子项重试 taskId={} itemId={} name={}", taskId, itemId, nz(item.getName()));
        assetGenService.tryResume(taskId);
        AssetGenerationTask fresh = taskMapper.selectById(taskId);
        return new Dtos.GenTaskCancelResp(true, new Dtos.GenTaskBrief(taskId,
                fresh == null ? "running" : fresh.getStatus(),
                nvl(fresh == null ? null : fresh.getDone()), nvl(fresh == null ? null : fresh.getFailed()),
                nvl(fresh == null ? null : fresh.getTotal())));
    }

    /* ---------------- 内部 ---------------- */

    /** B3：POST /assets/generate-batch 批量自动生成（候选可选，前端勾选优先） */
    public Dtos.BatchGenResp scheduleBatch(LoginUser user, Dtos.BatchGenReq req) {
        if (req.projectId() == null || req.projectId().isBlank()) {
            throw ApiException.badRequest("缺少 projectId");
        }
        projectService.requireOwned(req.projectId(), user);
        AssetGenService.ScheduleResult r = assetGenService.schedule(user, req.projectId(), req.model(),
                req.assetTypes(), req.candidates());
        if (!r.started()) {
            throw ApiException.badRequest(r.warning() == null || r.warning().isBlank()
                    ? "无法启动自动生成" : r.warning());
        }
        return new Dtos.BatchGenResp(true, r.taskId(), r.total(), r.warning(), r.createdAt());
    }

    /* ---------------- POST /assets/extract-batch（v118 资产抽取：只建记录，不生成图片） ---------------- */

    /**
     * [v118] 从剧本抽取资产到资产库：只新增记录，不调用图像模型、不扣积分、不建任务。
     * 数据源与「自动生成」一致（extractCandidates：人物=幕 characters + 剧本角色描述、
     * 场地=幕标题、道具=幕 props），前端勾选后逐条落库。
     * 同项目 + 同 kind + 同名视为已存在 → 跳过（返回 duplicates）。
     */
    public Dtos.ExtractBatchResp extractBatch(LoginUser user, Dtos.ExtractBatchReq req) {
        if (req.projectId() == null || req.projectId().isBlank()) {
            throw ApiException.badRequest("缺少 projectId");
        }
        projectService.requireOwned(req.projectId(), user);
        if (req.candidates() == null || req.candidates().isEmpty()) {
            throw ApiException.badRequest("请至少勾选一个要抽取的资产");
        }
        /* 已存在集合（同项目 全部资产 kind::name） */
        List<Asset> exist = assetMapper.selectList(new LambdaQueryWrapper<Asset>()
                .eq(Asset::getProjectId, req.projectId()));
        Set<String> existSet = new LinkedHashSet<>();
        for (Asset a : exist) {
            existSet.add(a.getKind() + "::" + (a.getName() == null ? "" : a.getName().trim()));
        }
        Date now = new Date();
        List<String> created = new ArrayList<>();
        List<String> duplicates = new ArrayList<>();

        /* [v227] 两趟走：先把「真正要建」的候选筛净并去重，人物单独攒一批交给 LLM 一次性判年龄。
           原实现边筛边建，导致没法在落库前批量推断年龄（逐条调 LLM = N 次往返 + N 倍失败面）。 */
        List<Dtos.BatchCandidate> toCreate = new ArrayList<>();
        List<Dtos.BatchCandidate> persons = new ArrayList<>();
        for (Dtos.BatchCandidate c : req.candidates()) {
            String n = c.name() == null ? "" : c.name().trim();
            if (n.isEmpty()) {
                continue;
            }
            String kind = c.kind() == null || c.kind().isBlank() ? "道具" : c.kind().trim();
            if (!"人物".equals(kind) && !"场地".equals(kind) && !"道具".equals(kind)) {
                continue;
            }
            String key = kind + "::" + n;
            if (existSet.contains(key)) {
                duplicates.add(n);
                continue;
            }
            /* 同一请求里重名的候选也按重复处理（existSet 边筛边加） */
            existSet.add(key);
            Dtos.BatchCandidate item = new Dtos.BatchCandidate(kind, n, c.desc());
            toCreate.add(item);
            if ("人物".equals(kind)) {
                persons.add(item);
            }
        }

        /* [v227] 年龄段由大模型按角色描述判断；无 chat 模型 / 调用失败时内部回退「青年」，不阻断抽取 */
        Map<String, String> ageByName = persons.isEmpty() ? Map.of() : assetGenService.inferAges(user.id(), persons);

        for (Dtos.BatchCandidate c : toCreate) {
            String n = c.name();
            String kind = c.kind();
            Asset asset = new Asset();
            asset.setId(Secure.uuid());
            asset.setUserId(user.id());
            asset.setProjectId(req.projectId());
            asset.setKind(kind);
            asset.setName(n.length() > 40 ? n.substring(0, 40) : n);
            /* [v118] 描述 = 剧本候选 desc（人物=剧本角色描述；场地=幕标题+昼夜/室内外；道具=幕 props） */
            asset.setDescription(c.desc() == null || c.desc().isBlank() ? n : c.desc().trim());
            asset.setImageUrl("");
            asset.setStatus("done");
            asset.setTags("[\"剧本抽取\"]");
            asset.setVisibility("private");
            asset.setPublicStatus("private");
            asset.setRejectReason("");
            asset.setReviewStatus("draft");
            asset.setCreatedAt(now);
            assetMapper.insert(asset);
            created.add(n);
            /* [v227] 人物：补建「年龄段 + 主造型」（图片统一挂在造型上，缺了它工作台直接是空引导页） */
            if ("人物".equals(kind)) {
                assetGenService.ensureAgeAndMainLook(user.id(), asset, ageByName.get(n), asset.getDescription());
            }
        }
        return new Dtos.ExtractBatchResp(true, created.size(), duplicates.size(), created, duplicates);
    }

    /* ================== [v227] 资产组合：把选中资产图片拼成一张新图并落一条图片历史 ================== */

    /** 拼接单格边长 / 格间距 / 单次最多拼接张数（防止 20 张图拼出超大画布把内存撑爆） */
    private static final int COMPOSE_CELL = 512;
    private static final int COMPOSE_GAP = 12;
    private static final int COMPOSE_MAX = 12;

    /**
     * [v227] POST /assets/{id}/compose —— 资产组合「任务提交」。
     *
     * <p>与「参考生图」的区别：那条路把图**喂给模型**当参考、产出新画面（要扣积分、要等）；
     * 这条只做**纯拼接** —— 把选中资产的图排成网格贴一起，直接落成该资产的一条图片历史。
     * 不调模型、不扣积分、秒回。
     *
     * @param assetIds 选中的资产 id（取其封面图）
     * @param imageUrls 直接给图 url（与 assetIds 合并去重）
     */
    public Dtos.AssetComposeResp compose(LoginUser user, String assetId, Dtos.AssetComposeReq req) {
        Asset self = requireOwnedAsset(assetId, user.id());
        List<String> urls = new ArrayList<>();
        if (req != null && req.imageUrls() != null) {
            for (String u : req.imageUrls()) {
                if (u != null && !u.isBlank() && !urls.contains(u.trim())) {
                    urls.add(u.trim());
                }
            }
        }
        if (req != null && req.assetIds() != null) {
            for (String id : req.assetIds()) {
                if (id == null || id.isBlank()) {
                    continue;
                }
                Asset a = assetMapper.selectById(id.trim());
                /* 只能拼自己的资产：别人的资产图这个接口不该成为越权读取的入口 */
                if (a == null || !user.id().equals(a.getUserId())) {
                    continue;
                }
                String u = nz(a.getImageUrl());
                if (!u.isBlank() && !urls.contains(u)) {
                    urls.add(u);
                }
            }
        }
        if (urls.size() < 2) {
            throw ApiException.badRequest("请至少选择 2 个有图的资产再提交");
        }
        if (urls.size() > COMPOSE_MAX) {
            urls = new ArrayList<>(urls.subList(0, COMPOSE_MAX));
        }
        String prompt = "资产组合拼接（" + urls.size() + " 个资产）";
        byte[] png;
        try {
            png = stitchGrid(urls);
        } catch (Exception e) {
            log.warn("[asset][v227] 资产拼接失败 assetId={} err={}", assetId, e.toString());
            throw ApiException.badRequest("图片拼接失败，请确认所选资产都有可访问的图片");
        }
        String url;
        try {
            String path = "assets/" + assetId + "_compose_" + Secure.uuid() + ".png";
            url = storage.put(path, png, "image/png");
        } catch (Exception e) {
            log.error("[asset][v227] 拼接图上传失败 assetId={}", assetId, e);
            throw ApiException.badRequest("拼接图保存失败，请重试");
        }
        /* 直接插一行图片历史（不用 recordImage：这里要把新行 id 回给前端，省一次列表刷新） */
        AssetImage img = new AssetImage();
        img.setId(Secure.uuid());
        img.setAssetId(assetId);
        img.setUserId(user.id());
        img.setImageUrl(url);
        img.setReviewStatus("draft");
        img.setModelCode("");
        img.setPrompt(prompt);
        img.setSource("compose");
        img.setCreatedAt(new Date());
        imageMapper.insert(img);
        log.info("[asset][v227] 资产组合拼接完成 assetId={} kind={} count={} url={}",
                assetId, self.getKind(), urls.size(), url);

        Dtos.AssetImageDto dto = new Dtos.AssetImageDto(img.getId(), assetId, url, "draft", "",
                prompt, "compose", "");
        return new Dtos.AssetComposeResp(true, dto, urls.size(),
                "已把 " + urls.size() + " 张图拼成 1 张，并写入生成记录");
    }

    /* ================= [v228] POST /assets/{id}/reverse-look（造型反推：看图生成单品图） ================= */

    /**
     * [v228] 造型反推：把「选中的造型图」喂给图像模型，让它分别反推出这个造型的
     * **服饰 / 发型 / 鞋子**，各出一张**透明底单品图**，再写回当前资产的参考图配置。
     *
     * <p>与 v227 的「拷贝参考图」是两回事：那时是把源造型**已有**的三张参考图直接搬过来
     * （源造型没配过就什么都反推不出来）；现在是**看图重新生成** —— 只要源造型有一张全身图，
     * 三类单品都能反推出来。
     *
     * <p>🔴 [v228] 为什么必须**串行**：三类同时打过去时实测只有一类能出图、其余秒级 400。
     * 后来用真实探针逐条隔离，确认 400 与 prompt/尺寸/并发都无关 —— 该渠道会**偶发秒拒**
     * （同一支 prompt 时好时坏，失败都在 1.2s 内返回；两个调用方同时跑时失败率更高）。
     * 所以这里做成串行 + 单类最多 4 次（退避 3s / 8s / 20s），代价是总耗时可能到 5~8 分钟
     * （单张实测 26~147s，波动很大），故前端必须显示「反推中…」而不能让按钮看起来没反应。
     *
     * <p>为什么单类失败不影响其它类：真金白银按类目各扣一次（失败那类已在 runImageGen 里退款），
     * 返回 items 让前端逐类说明原因。不做「一荣俱荣」—— 免得发型失败把已经生成好的衣服一起丢掉。
     */
    /**
     * [v230] 造型反推（**异步任务化**）：校验 → 建任务（3 条子任务）→ 后台**并行**出图 → 毫秒级返回 taskId。
     *
     * <p>与 v228 的行为差异（都是用户 2026-10-21 明确要求）：
     * <ul>
     *   <li>①<b>进右侧任务列表 + 带子任务</b>：原先是同步接口，跑完 3 类才返回，任务中心里什么都看不到
     *       （用户原话「反推没有加到右侧的任务列表中，且要求有子任务」）。现在复用
     *       asset_generation_tasks/_items，任务卡可展开看「服饰 / 发型 / 鞋子」三条明细的进度；
     *       失败项可在任务卡上单独重试（不重复扣已成功的项）。</li>
     *   <li>②<b>并行</b>：原先是串行（三类排队，实测 3~5 分钟），用户原话「我要并行生成，
     *       服饰、发型、鞋子一起推，不要一张张来推」。现在三条明细一次性提交到生图池，
     *       总耗时 ≈ 最慢那一类；单类内部仍保留退避重试兜住渠道偶发 400。</li>
     * </ul>
     *
     * <p>校验仍留在本方法（同步、快速失败）：积分不足/源造型没图/模型不可用这类问题
     * 必须在**建任务之前**挡掉，否则会出现「任务建好了、一条都跑不了」的空转卡。
     */
    public Dtos.ReverseLookTaskResp reverseLook(LoginUser user, String assetId, Dtos.ReverseLookReq req) {
        Asset target = requireOwnedAsset(assetId, user.id());
        /* [v232] 源有两种，二选一：
           ① sourceImageUrl = 用户刚上传的一张图（前端先 POST /assets/{id}/reference-image 拿 URL）；
           ② sourceLookId = 资产库里挑的造型（原路径）。
           两个都给时**以上传图为准**（用户刚传的那张就是他此刻要反推的）。 */
        String sourceImageUrl = req == null || req.sourceImageUrl() == null ? "" : req.sourceImageUrl().trim();
        String sourceLookId = req == null || req.sourceLookId() == null ? "" : req.sourceLookId().trim();
        if (sourceImageUrl.isBlank() && sourceLookId.isBlank()) {
            throw ApiException.badRequest("请选择要反推的造型，或上传一张造型图");
        }
        if (!sourceImageUrl.isBlank()) {
            /* 只接受 http(s) 绝对地址：避免把 data: / file: / 相对路径喂给上游网关。
               URL 会原样进明细 desc_hint（varchar），长度也挡一下。 */
            if (!sourceImageUrl.matches("^https?://.+")) {
                throw ApiException.badRequest("上传图片地址无效，请重新上传");
            }
            if (sourceImageUrl.length() > 480) {
                throw ApiException.badRequest("上传图片地址过长");
            }
            sourceLookId = "";   // 上传图优先，忽略造型 id
        } else {
            Asset src = assetMapper.selectById(sourceLookId);
            if (src == null || !user.id().equals(src.getUserId())) {
                throw ApiException.badRequest("造型不存在或无权访问");
            }
            if (!"人物".equals(src.getKind())) {
                throw ApiException.badRequest("只有人物造型支持反推");
            }
            /* 没有图就没法「看图反推」——直接挡掉并说清原因，别让用户等半天拿到 3 条失败。
               [v230c] 「有图」按 AssetImages.best（approved 优先）判，与真正发出去的图同一口径，
               否则会出现「校验通过但取不到图」/「校验的图和发的图不是同一张」。 */
            if (AssetImages.best(imageMapper, src).isBlank()) {
                throw ApiException.badRequest("「" + nz(src.getName()) + "」还没有图片，无法反推");
            }
        }
        String modelCode = req.model() == null || req.model().isBlank()
                ? assetGenService.pickDefaultImageModelCode()
                : req.model().trim();
        if (modelCode.isBlank()) {
            throw ApiException.badRequest("没有可用的图像模型，请先在后台启用一个");
        }
        List<String> cats = new ArrayList<>();
        if (req.categories() != null) {
            for (String c : req.categories()) {
                String t = c == null ? "" : c.trim();
                if (AssetGenService.REVERSE_LOOK_CATEGORIES.contains(t) && !cats.contains(t)) {
                    cats.add(t);
                }
            }
        }
        if (cats.isEmpty()) {
            cats.addAll(AssetGenService.REVERSE_LOOK_CATEGORIES);
        }
        AssetGenService.ReverseScheduleResult r = assetGenService.scheduleReverseLook(
                user.id(), target.getProjectId(), assetId, sourceLookId, sourceImageUrl, modelCode, cats);
        User fresh = userMapper.selectById(user.id());
        int balance = fresh == null || fresh.getCredits() == null ? 0 : fresh.getCredits();
        String msg = r.ok()
                ? "已提交反推任务（" + String.join(" / ", cats) + " 并行生成），进度见右侧任务列表"
                : r.warning();
        return new Dtos.ReverseLookTaskResp(r.ok(), msg, r.taskId(), r.total(),
                assetGenService.imageCreditCost(), balance, r.children());
    }

    /* [v230] 原 jsonStrings / jsonArray（v228 同步反推用的）已随重构删除：
       ref_images 的读-改-写全部收口到 AssetGenService.mergeRefImage（那边有分片锁，
       三条子任务并行写同一行资产才不会互相覆盖）。留两套合并逻辑必然走岔。 */

    /** [v227] 网格拼接：n≤2 横排 / n≤4 两列 / 其余三列；每格等比居中（contain，不裁切不变形） */
    private byte[] stitchGrid(List<String> urls) throws Exception {
        List<BufferedImage> imgs = new ArrayList<>();
        for (String u : urls) {
            try {
                BufferedImage bi = ImageIO.read(new ByteArrayInputStream(readImageBytes(u)));
                if (bi != null) {
                    imgs.add(bi);
                }
            } catch (Exception e) {
                /* 单张读不出不整批失败：剩下能读的照样拼，最后再校验数量 */
                log.warn("[asset][v227] 拼接跳过读不出的图 url={} err={}", u, e.toString());
            }
        }
        if (imgs.size() < 2) {
            throw new IllegalStateException("可用图片不足 2 张");
        }
        int n = imgs.size();
        int cols = n <= 2 ? n : (n <= 4 ? 2 : 3);
        int rows = (n + cols - 1) / cols;
        int w = cols * COMPOSE_CELL + (cols + 1) * COMPOSE_GAP;
        int h = rows * COMPOSE_CELL + (rows + 1) * COMPOSE_GAP;
        BufferedImage canvas = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = canvas.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
            /* 白底：透明 PNG 与留白统一成白，避免拼出来一块块发黑 */
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, w, h);
            for (int i = 0; i < n; i++) {
                int x = COMPOSE_GAP + (i % cols) * (COMPOSE_CELL + COMPOSE_GAP);
                int y = COMPOSE_GAP + (i / cols) * (COMPOSE_CELL + COMPOSE_GAP);
                drawContain(g, imgs.get(i), x, y, COMPOSE_CELL, COMPOSE_CELL);
            }
        } finally {
            g.dispose();
        }
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        ImageIO.write(canvas, "png", bos);
        return bos.toByteArray();
    }

    /** [v227] 等比缩放居中贴进 cell（不裁切、不变形），空白由白底补齐 */
    private static void drawContain(Graphics2D g, BufferedImage src, int x, int y, int cw, int ch) {
        if (src == null || src.getWidth() <= 0 || src.getHeight() <= 0) {
            return;
        }
        double s = Math.min((double) cw / src.getWidth(), (double) ch / src.getHeight());
        int nw = Math.max(1, (int) Math.round(src.getWidth() * s));
        int nh = Math.max(1, (int) Math.round(src.getHeight() * s));
        g.drawImage(src, x + (cw - nw) / 2, y + (ch - nh) / 2, nw, nh, null);
    }

    /** [v227] 读图字节：走 HTTP GET（本存储 publicBase 对后端自身可达，MinIO / 本地文件实现都一样） */
    private byte[] readImageBytes(String url) throws Exception {
        java.net.http.HttpClient http = java.net.http.HttpClient.newBuilder()
                .connectTimeout(java.time.Duration.ofSeconds(8))
                .followRedirects(java.net.http.HttpClient.Redirect.NORMAL)
                .build();
        java.net.http.HttpRequest rq = java.net.http.HttpRequest.newBuilder(java.net.URI.create(url))
                .timeout(java.time.Duration.ofSeconds(20)).GET().build();
        var resp = http.send(rq, java.net.http.HttpResponse.BodyHandlers.ofByteArray());
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IllegalStateException("HTTP " + resp.statusCode());
        }
        return resp.body();
    }

    private boolean isDue(Date nextResumeAt) {
        return nextResumeAt == null || nextResumeAt.getTime() <= System.currentTimeMillis();
    }

    private boolean hasPendingItems(String taskId) {
        Long pending = itemMapper.selectCount(new LambdaQueryWrapper<AssetGenerationTaskItem>()
                .eq(AssetGenerationTaskItem::getTaskId, taskId)
                .eq(AssetGenerationTaskItem::getStatus, "pending"));
        return pending != null && pending > 0;
    }

    private Asset requireOwnedAsset(String assetId, String userId) {
        Asset a = assetMapper.selectById(assetId);
        if (a == null) {
            throw ApiException.notFound("资产不存在");
        }
        if (!userId.equals(a.getUserId())) {
            throw ApiException.forbidden("只能操作自己的资产");
        }
        return a;
    }

    /** 模型是否存在真实可用渠道（含直连供应商 key；掩码 key 视为未配置） */
    private boolean hasRealKeyChannel(String modelCatalogId, String providerId) {
        List<ModelChannel> chs = channelMapper.selectList(new LambdaQueryWrapper<ModelChannel>()
                .eq(ModelChannel::getModelCatalogId, modelCatalogId)
                .eq(ModelChannel::getEnabled, 1));
        if (!chs.isEmpty()) {
            for (ModelChannel c : chs) {
                if (c.getProviderId() != null) {
                    ModelProvider p = providerMapper.selectById(c.getProviderId());
                    if (p != null && hasRealKey(p.getApiKey())) {
                        return true;
                    }
                }
            }
            return false;
        }
        if (providerId != null) {
            ModelProvider p = providerMapper.selectById(providerId);
            return p != null && hasRealKey(p.getApiKey());
        }
        return false;
    }

    private static boolean hasRealKey(String key) {
        if (key == null) {
            return false;
        }
        String s = key.trim();
        return !s.isEmpty() && !s.contains("*");
    }

    private Dtos.AssetDto toAssetDto(Asset a) {
        if (a == null) {
            return null;
        }
        Object tags = Mappers.parseNode(a.getTags());
        return new Dtos.AssetDto(a.getId(), a.getKind() == null ? "道具" : a.getKind(),
                nz(a.getName()), /* [v79] 英文名 */ nz(a.getNameEn()),
                /* [v135c] imageUrl 重写为当前 publicBase */
                nz(a.getDescription()), StorageUrlRewriter.rewrite(nz(a.getImageUrl())),
                a.getStatus() == null ? "done" : a.getStatus(),
                tags == null ? List.of() : tags,
                a.getVisibility() == null ? "private" : a.getVisibility(),
                a.getPublicStatus() == null ? "private" : a.getPublicStatus(),
                nz(a.getRejectReason()), a.getProjectId(), a.getUserId(), Secure.fmtCn(a.getCreatedAt()),
                /* [v73] 审核状态（历史数据无该列时按草稿兜底） */
                a.getReviewStatus() == null || a.getReviewStatus().isBlank() ? "draft" : a.getReviewStatus(),
                /* [v76g] 年龄变体归属回传 */
                a.getRoleId(), a.getAgeCode(), a.getAgeName(),
                /* [v80h] 剧本角色信息描述：沿 roleId 链向上找根资产的项目，按资产名匹配 characterDescriptions */
                scriptDescriptionFor(a),
                /* [B6-需求3] 火山人像库同步标识 */
                nz(a.getVolcAssetId()),
                /* [v210] 参考图配置回传（未配置过 → null） */
                Mappers.parseNode(a.getRefImages()),
                /* [v217] 音色：URL 重写为当前 publicBase；voiceEnabled 历史数据（null）按激活兜底
                   [v219c] voiceDesc 一并回传（音色弹窗回显用） */
                a.getVoiceUrl() == null || a.getVoiceUrl().isBlank() ? null : StorageUrlRewriter.rewrite(a.getVoiceUrl()),
                a.getVoiceEnabled() == null || a.getVoiceEnabled(),
                nz(a.getVoiceDesc()).isBlank() ? null : a.getVoiceDesc());
    }

    /** [v80h] 资产 → 剧本角色信息描述（script.content.characterDescriptions[name]）。
     *  年龄层/造型等子资产 projectId 为空，沿 roleId 链向上取根角色的 projectId。
     *  [v80h2] 子资产名（如「主造型」）与剧本角色名不一致时，沿 roleId 链向上用祖先名再匹配（中年→老周）。 */
    private String scriptDescriptionFor(Asset a) {
        try {
            String projectId = a.getProjectId();
            if (projectId == null || projectId.isBlank()) {
                Asset cur = a;
                int guard = 0;
                while (cur != null && cur.getRoleId() != null && !cur.getRoleId().isBlank() && guard++ < 5) {
                    cur = assetMapper.selectById(cur.getRoleId());
                }
                if (cur != null) {
                    projectId = cur.getProjectId();
                }
            }
            if (projectId == null || projectId.isBlank()) {
                return "";
            }
            Map<String, String> descs = loadCharacterDescriptions(projectId);
            if (descs.isEmpty()) {
                return "";
            }
            /* 先按自身名字匹配（根资产「老周」直接命中） */
            String hit = descs.get(nz(a.getName()).trim());
            if (hit != null) {
                return hit;
            }
            /* 子资产（年龄层/造型）名字与剧本角色名不一致 → 沿 roleId 链向上用祖先名匹配 */
            Asset cur = a;
            int guard = 0;
            while (cur != null && cur.getRoleId() != null && !cur.getRoleId().isBlank() && guard++ < 5) {
                cur = assetMapper.selectById(cur.getRoleId());
                if (cur != null) {
                    hit = descs.get(nz(cur.getName()).trim());
                    if (hit != null) {
                        return hit;
                    }
                }
            }
            return "";
        } catch (Exception e) {
            return "";
        }
    }

    /** [v73] 图片历史 -> DTO */
    private Dtos.AssetImageDto toImageDto(AssetImage r) {
        return new Dtos.AssetImageDto(r.getId(), r.getAssetId(), nz(r.getImageUrl()),
                r.getReviewStatus() == null || r.getReviewStatus().isBlank() ? "draft" : r.getReviewStatus(),
                nz(r.getModelCode()), nz(r.getPrompt()), nz(r.getSource()), Secure.fmtCn(r.getCreatedAt()));
    }

    /** [v210] 任意对象 → JSON 字符串（参考图配置 {人物:[...],...}） */
    private String stringifyAny(Object v) {
        if (v == null) {
            return null;
        }
        try {
            return om.writeValueAsString(v);
        } catch (Exception e) {
            return null;
        }
    }

    private String stringifyTags(List<String> tags) {
        if (tags == null) {
            return "[]";
        }
        try {
            return om.writeValueAsString(tags);
        } catch (Exception e) {
            return "[]";
        }
    }

    private static String blankToNull(String v) {
        return v == null || v.isBlank() ? null : v;
    }

    private static Integer nvl(Integer v) {
        return v == null ? 0 : v;
    }

    private static String nz(String v) {
        return v == null ? "" : v;
    }

    /**
     * [v162e-7] 明细 error 对外输出前的过滤：剥掉内部哨兵 {@code \u0001paid}。
     * <p>为什么需要：该哨兵是 AssetGenService 用来标记「这张图已真实扣费」的内部约定
     * （僵尸清理据此决定是否退款）。它写在 {@code error} 列里（零 DDL 的代价），
     * 正常终态会被中文原因覆盖；但**成功路径**曾漏清（已修），历史遗留数据里仍有残留。
     * 前端 tooltip 会把 {@code \u0001} 渲染成乱码（用户实测看到 "sonpaid"）。
     * <p>这里做双保险：① 去掉 U+0001 及后续哨兵文本；② 去不掉的控制字符一律剔除，
     * 保证任何情况下前端拿到的都是可读文案。
     */
    private static String safeItemError(String v) {
        if (v == null || v.isEmpty()) {
            return "";
        }
        /* 哨兵形如 "\u0001paid"：命中即视为「无用户可见错误」，直接返回空串。 */
        if (v.startsWith("\u0001")) {
            return "";
        }
        /* 兜底：剔除其余控制字符（保留常规空白），避免任何乱码泄漏。 */
        return v.replaceAll("[\\u0000-\\u0008\\u000B\\u000C\\u000E-\\u001F]", "");
    }
}
