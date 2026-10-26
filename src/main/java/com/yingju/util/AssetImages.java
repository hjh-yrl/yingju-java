package com.yingju.util;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yingju.entity.Asset;
import com.yingju.entity.AssetImage;
import com.yingju.mapper.AssetImageMapper;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * [v230c] 资产「可对外的图」的**唯一口径**：**已批准的最新一张 → 回落资产封面（`assets.image_url`）**。
 *
 * <p>为什么必须收成一处（用户 2026-10-21 实测指出）：
 * 选择器（{@code AssetService.personTree}）展示的是 approved 图，而「造型反推」
 * （{@code AssetGenService.reverseRefsFor}）取的是 {@code assets.image_url}；
 * 偏偏 {@code regenerate} 会把**未批准**的新图直接写成封面 → 用户在弹窗里看到的是
 * 批准图 A，请求体发出去的却是封面上那张草稿图 B。用户原话：
 * 「我造型反推里面是选择已批准的图片，为什么请求体还是别的」。
 *
 * <p>语义澄清（两个概念别混）：
 * <ul>
 *   <li>{@code assets.image_url} = **最新那张图**（工作台要立刻看到刚生成的候选，所以会被草稿覆盖）；</li>
 *   <li>{@code asset_images.review_status='approved'} = **用户认可的那张**（批准时也会同步成封面，但之后
 *       再重生成就不再同步）。</li>
 * </ul>
 * 凡「要发给模型当参考」或「展示给用户挑选」，都取 approved；只有「看最新结果」才用封面。
 */
public final class AssetImages {

    private AssetImages() {}

    /** 单个资产：approved 最新一张 → 回落封面；都没有返回空串 */
    public static String best(AssetImageMapper imageMapper, Asset a) {
        if (a == null) return "";
        String approved = approvedLatest(imageMapper, a.getId());
        if (!approved.isBlank()) return approved;
        return trim(a.getImageUrl());
    }

    /** approved 最新一张（无则空串）；异常一律当「没有」——取图失败不该让主流程崩 */
    public static String approvedLatest(AssetImageMapper imageMapper, String assetId) {
        if (assetId == null || assetId.isBlank() || imageMapper == null) return "";
        try {
            List<AssetImage> rows = imageMapper.selectList(new LambdaQueryWrapper<AssetImage>()
                    .eq(AssetImage::getAssetId, assetId)
                    .eq(AssetImage::getReviewStatus, "approved")
                    .orderByDesc(AssetImage::getCreatedAt)
                    .last("limit 1"));
            for (AssetImage r : rows) {
                String u = trim(r.getImageUrl());
                if (!u.isBlank()) return u;
            }
        } catch (Exception ignore) {
            /* 取不到就当没有，交给调用方回落封面 */
        }
        return "";
    }

    /**
     * 批量 approved 索引（assetId → 最新 approved 图 URL）。
     * 分批 {@code in 500}：角色+年龄+造型一次可能上千个 id，单条超长 SQL 会踩 max_allowed_packet。
     */
    public static Map<String, String> approvedMap(AssetImageMapper imageMapper, List<String> assetIds) {
        Map<String, String> out = new HashMap<>();
        if (imageMapper == null || assetIds == null || assetIds.isEmpty()) return out;
        List<String> ids = new ArrayList<>();
        for (String id : assetIds) {
            if (id != null && !id.isBlank()) ids.add(id);
        }
        for (int i = 0; i < ids.size(); i += 500) {
            List<String> chunk = ids.subList(i, Math.min(ids.size(), i + 500));
            List<AssetImage> rows = imageMapper.selectList(new LambdaQueryWrapper<AssetImage>()
                    .in(AssetImage::getAssetId, chunk)
                    .eq(AssetImage::getReviewStatus, "approved")
                    .orderByDesc(AssetImage::getCreatedAt));
            for (AssetImage im : rows) {
                String u = trim(im.getImageUrl());
                if (!u.isBlank()) out.putIfAbsent(im.getAssetId(), u);
            }
        }
        return out;
    }

    /**
     * 这个 URL 是否属于该资产（approved 行 / 任意历史行 / 封面）。
     * 给「前端把用户看到的那张图一起传上来」这类场景做校验用 —— 不接受来路不明的地址。
     */
    public static boolean belongsTo(AssetImageMapper imageMapper, Asset a, String url) {
        String target = trim(url);
        if (a == null || target.isBlank()) return false;
        if (target.equals(trim(a.getImageUrl()))) return true;
        if (imageMapper == null) return false;
        try {
            Long n = imageMapper.selectCount(new LambdaQueryWrapper<AssetImage>()
                    .eq(AssetImage::getAssetId, a.getId())
                    .eq(AssetImage::getImageUrl, target));
            return n != null && n > 0;
        } catch (Exception ignore) {
            return false;
        }
    }

    private static String trim(String s) {
        return s == null ? "" : s.trim();
    }
}
