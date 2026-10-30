package com.yingju.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yingju.common.ApiException;
import com.yingju.dto.Dtos;
import com.yingju.entity.Asset;
import com.yingju.entity.AssetImage;
import com.yingju.entity.Project;
import com.yingju.mapper.AssetImageMapper;
import com.yingju.mapper.AssetMapper;
import com.yingju.mapper.ProjectMapper;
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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * [v274] 资产跨项目复用（系列剧共享同一套角色造型）。
 *
 * <p>做法是**拷行、共用图片 URL**，不是「引用另一行」。理由：引用需要全链路
 * （生成/审核/删除/统计）都认得「这行是代理」，漏一处就写成两条真相；
 * 而共用一个 MinIO 对象既省空间又保证造型一模一样。代价是删文件必须经过
 * {@link StorageGc} 的「还有别人用吗」判断 —— 否则删一部剧会把另一部剧的图删掉。
 *
 * <p>去重：目标项目里已有「同类型 + 同名」的根资产就跳过（返回 skippedNames），
 * 所以「点两次复用」不会变成两套角色。
 */
@Service
public class AssetReuseService {

    private static final Logger log = LoggerFactory.getLogger(AssetReuseService.class);

    private final AssetMapper assetMapper;
    private final AssetImageMapper imageMapper;
    private final ProjectMapper projectMapper;
    private final ProjectService projectService;

    public AssetReuseService(AssetMapper assetMapper, AssetImageMapper imageMapper,
                             ProjectMapper projectMapper, ProjectService projectService) {
        this.assetMapper = assetMapper;
        this.imageMapper = imageMapper;
        this.projectMapper = projectMapper;
        this.projectService = projectService;
    }

    /* ---------------- 列可复用的源资产 ---------------- */

    public Dtos.ReusableAssetsResp listReusable(String sourceProjectId, LoginUser user) {
        Project src = projectMapper.selectById(sourceProjectId);
        if (src == null) {
            throw ApiException.notFound("项目不存在");
        }
        /* 只是「看」，VIEW 就够：只读成员也能把造型复用到自己有编辑权的项目里 */
        projectService.requireAccessPublic(sourceProjectId, user, ProjectPerm.VIEW);

        List<Asset> all = assetMapper.selectList(new LambdaQueryWrapper<Asset>()
                .eq(Asset::getProjectId, sourceProjectId));
        /* 一次拿全该项目的图片行，按 assetId 计数 —— 不要在每个子资产上单独 count（N+1） */
        Map<String, Integer> imgCount = new HashMap<>();
        List<String> allIds = new ArrayList<>();
        for (Asset a : all) {
            allIds.add(a.getId());
        }
        if (!allIds.isEmpty()) {
            for (AssetImage im : imageMapper.selectList(new LambdaQueryWrapper<AssetImage>()
                    .in(AssetImage::getAssetId, allIds))) {
                imgCount.merge(im.getAssetId(), 1, Integer::sum);
            }
        }
        Map<String, List<Asset>> childrenOf = new HashMap<>();
        for (Asset a : all) {
            if (!isBlank(a.getRoleId())) {
                childrenOf.computeIfAbsent(a.getRoleId(), k -> new ArrayList<>()).add(a);
            }
        }

        List<Dtos.ReusableAssetDto> out = new ArrayList<>();
        for (Asset a : all) {
            /* 只列根资产；年龄段/造型挂在子树上，跟着根资产一起拷 */
            if (!isBlank(a.getRoleId())) {
                continue;
            }
            int[] acc = new int[]{0, 0};   /* [子资产数, 子树图片数] */
            walk(a.getId(), childrenOf, imgCount, acc);
            out.add(new Dtos.ReusableAssetDto(a.getId(), a.getKind(), a.getName(),
                    nz(a.getImageUrl(), ""), nz(a.getDescription(), ""),
                    acc[0], acc[1], nz(a.getReviewStatus(), "draft"), nz(src.getName(), "项目")));
        }
        return new Dtos.ReusableAssetsResp(src.getId(), nz(src.getName(), "项目"), out);
    }

    /** 递归统计子树：子资产数 + 图片数（根资产自己的图片数由前端用根行的封面表示，这里只算子树） */
    private void walk(String parentId, Map<String, List<Asset>> childrenOf,
                      Map<String, Integer> imgCount, int[] acc) {
        List<Asset> kids = childrenOf.get(parentId);
        if (kids == null) {
            return;
        }
        for (Asset k : kids) {
            acc[0]++;
            acc[1] += imgCount.getOrDefault(k.getId(), 0);
            walk(k.getId(), childrenOf, imgCount, acc);
        }
    }

    /* ---------------- 复用（深拷贝） ---------------- */

    @Transactional
    public Dtos.AssetReuseResp reuse(LoginUser user, Dtos.AssetReuseReq req) {
        if (req == null || isBlank(req.targetProjectId()) || isBlank(req.sourceProjectId())) {
            throw ApiException.badRequest("缺少目标项目或来源项目");
        }
        if (req.targetProjectId().equals(req.sourceProjectId())) {
            throw ApiException.badRequest("来源项目不能是当前项目");
        }
        if (req.assetIds() == null || req.assetIds().isEmpty()) {
            throw ApiException.badRequest("请选择要复用的资产");
        }
        /* 目标要能编辑（往项目里写资产），来源要能看（读源项目的造型） */
        projectService.requireAccessPublic(req.targetProjectId(), user, ProjectPerm.EDIT);
        projectService.requireAccessPublic(req.sourceProjectId(), user, ProjectPerm.VIEW);

        Set<String> existing = new LinkedHashSet<>();
        for (Asset a : assetMapper.selectList(new LambdaQueryWrapper<Asset>()
                .eq(Asset::getProjectId, req.targetProjectId())
                .isNull(Asset::getRoleId))) {
            existing.add(key(a.getKind(), a.getName()));
        }

        int created = 0;
        int rootCount = 0;
        List<String> skipped = new ArrayList<>();
        Date now = new Date();
        for (Asset root : assetMapper.selectList(new LambdaQueryWrapper<Asset>()
                .in(Asset::getId, req.assetIds()))) {
            /* 越权护栏：只允许拷来源项目里的**根资产**。否则传一个任意 assetId，
               就能把别处（甚至别人项目）的资产搬进自己项目 —— 等于任意资产读取。 */
            if (!req.sourceProjectId().equals(root.getProjectId()) || !isBlank(root.getRoleId())) {
                continue;
            }
            if (existing.contains(key(root.getKind(), root.getName()))) {
                skipped.add(root.getName());
                continue;
            }
            rootCount++;
            created += copyRoot(root, req.targetProjectId(), user.id(), now);
            existing.add(key(root.getKind(), root.getName()));
        }
        log.info("[asset-reuse] {} 从 {} 复用 {} 个根资产（新建 {} 行，跳过 {}）",
                req.targetProjectId(), req.sourceProjectId(), rootCount, created, skipped.size());
        return new Dtos.AssetReuseResp(created, skipped.size(), rootCount, skipped);
    }

    /** 拷一个根资产整棵树（角色：根 → 年龄段 → 造型），返回新建行数 */
    private int copyRoot(Asset root, String targetProjectId, String userId, Date now) {
        Asset copy = newRow(root, targetProjectId, userId, now);
        copy.setRoleId(null);              /* 根资产的 role_id 必须为空，否则新项目里会被当成子资产藏起来 */
        assetMapper.insert(copy);
        copyImages(root.getId(), copy.getId(), userId, now);
        return 1 + copyChildren(root.getId(), copy.getId(), targetProjectId, userId, now);
    }

    /** 🔴 子资产的 role_id 必须改写成**新**父行 id，否则新项目里的角色树会挂到另一个项目的资产上 */
    private int copyChildren(String srcParentId, String newParentId, String targetProjectId,
                             String userId, Date now) {
        int n = 0;
        for (Asset kid : assetMapper.selectList(new LambdaQueryWrapper<Asset>()
                .eq(Asset::getRoleId, srcParentId))) {
            Asset c = newRow(kid, targetProjectId, userId, now);
            c.setRoleId(newParentId);
            assetMapper.insert(c);
            copyImages(kid.getId(), c.getId(), userId, now);
            n += 1 + copyChildren(kid.getId(), c.getId(), targetProjectId, userId, now);
        }
        return n;
    }

    /** 单行克隆（不插入）：新 id、换项目、记溯源 */
    private Asset newRow(Asset src, String targetProjectId, String userId, Date now) {
        Asset c = new Asset();
        c.setId(Secure.uuid());
        c.setProjectId(targetProjectId);
        c.setKind(src.getKind());
        c.setName(src.getName());
        c.setNameEn(src.getNameEn());
        c.setDescription(src.getDescription());
        c.setImageUrl(src.getImageUrl());
        /* 火山人像库素材沿用：同一张脸，没必要在新项目里重新注册一份（火山有 QPM 配额） */
        c.setVolcAssetId(src.getVolcAssetId());
        c.setVolcAssetUrl(src.getVolcAssetUrl());
        c.setStatus(nz(src.getStatus(), "done"));
        c.setUserId(userId);
        c.setTags(src.getTags());
        /* 可见性一律回落 private：源资产若正挂着「公开待审」，复制品不该白拿这个状态 */
        c.setVisibility("private");
        c.setPublicStatus("private");
        c.setRejectReason("");
        /* 审核态沿用：复用的是同一个人已经批准过的图，再让审一遍没有意义 */
        c.setReviewStatus(src.getReviewStatus());
        c.setAgeCode(src.getAgeCode());
        c.setAgeName(src.getAgeName());
        c.setRefImages(src.getRefImages());
        c.setVoiceUrl(src.getVoiceUrl());
        c.setVoiceEnabled(src.getVoiceEnabled());
        c.setVoiceDesc(src.getVoiceDesc());
        c.setSourceAssetId(src.getId());
        c.setSourceProjectId(src.getProjectId());
        c.setCreatedAt(now);
        return c;
    }

    /** 图片历史一起拷：造型的参考图/已批准图都在 asset_images 里，不拷等于「有造型没图」 */
    private void copyImages(String srcAssetId, String newAssetId, String userId, Date now) {
        for (AssetImage im : imageMapper.selectList(new LambdaQueryWrapper<AssetImage>()
                .eq(AssetImage::getAssetId, srcAssetId))) {
            AssetImage ic = new AssetImage();
            ic.setId(Secure.uuid());
            ic.setAssetId(newAssetId);
            ic.setUserId(userId);
            ic.setImageUrl(im.getImageUrl());
            ic.setReviewStatus(im.getReviewStatus());
            ic.setModelCode(im.getModelCode());
            ic.setPrompt(im.getPrompt());
            ic.setSource("reuse");
            ic.setCreatedAt(now);
            imageMapper.insert(ic);
        }
    }

    private static String key(String kind, String name) {
        return nz(kind, "") + "|" + nz(name, "").trim();
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    private static String nz(String s, String d) {
        return s == null || s.isBlank() ? d : s;
    }
}
