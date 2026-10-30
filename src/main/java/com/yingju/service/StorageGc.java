package com.yingju.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yingju.entity.Asset;
import com.yingju.entity.AssetImage;
import com.yingju.mapper.AssetImageMapper;
import com.yingju.mapper.AssetMapper;
import com.yingju.storage.StorageService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * [v274] 存储对象回收：删资产/删项目时，**同一个图片 URL 还被别的资产行用着就不能删文件**。
 *
 * <p>为什么必须有这一层：跨项目复用资产走的是「拷行 + 共用同一个图片 URL」（同一张图没必要
 * 存两份，MinIO 里就是同一个对象）。一旦允许共用 URL，原来的「删资产就删文件」立刻变成
 * <b>删 A 项目的资产 → B 项目里同一张图裂掉</b>，而且是静默的（DB 里 URL 还在，只是 404）。
 *
 * <p>调用约定：把「正在删除的行」通过 excludeAssetId / excludeProjectId 排掉，
 * 其余还剩引用就说明有别人在用 → 跳过删文件。这样不必调整「先删文件还是先删行」的顺序。
 */
@Component
public class StorageGc {

    private static final Logger log = LoggerFactory.getLogger(StorageGc.class);

    private final AssetMapper assetMapper;
    private final AssetImageMapper assetImageMapper;
    private final StorageService storage;

    public StorageGc(AssetMapper assetMapper, AssetImageMapper assetImageMapper, StorageService storage) {
        this.assetMapper = assetMapper;
        this.assetImageMapper = assetImageMapper;
        this.storage = storage;
    }

    /** 除「指定的资产」和「指定项目下的行」之外，还有没有人引用这个 URL */
    public boolean referencedBesides(String url, String excludeAssetId, String excludeProjectId) {
        if (url == null || url.isBlank()) {
            return false;
        }
        LambdaQueryWrapper<Asset> aq = new LambdaQueryWrapper<Asset>().eq(Asset::getImageUrl, url);
        if (excludeAssetId != null && !excludeAssetId.isBlank()) {
            aq.ne(Asset::getId, excludeAssetId);
        }
        if (excludeProjectId != null && !excludeProjectId.isBlank()) {
            String pid = excludeProjectId;
            aq.and(w -> w.isNull(Asset::getProjectId).or().ne(Asset::getProjectId, pid));
        }
        Long ac = assetMapper.selectCount(aq);
        if (ac != null && ac > 0) {
            return true;
        }

        LambdaQueryWrapper<AssetImage> iq = new LambdaQueryWrapper<AssetImage>().eq(AssetImage::getImageUrl, url);
        if (excludeAssetId != null && !excludeAssetId.isBlank()) {
            iq.ne(AssetImage::getAssetId, excludeAssetId);
        }
        Long ic = assetImageMapper.selectCount(iq);
        return ic != null && ic > 0;
    }

    /**
     * 删文件（仅当没人再用）。**永不抛异常** —— 回收失败不该让业务删除回滚。
     *
     * @param excludeProjectId 删整个项目时传项目 id；删单个资产时传 null
     */
    public void deleteIfOrphan(String url, String excludeAssetId, String excludeProjectId) {
        if (url == null || url.isBlank()) {
            return;
        }
        try {
            if (referencedBesides(url, excludeAssetId, excludeProjectId)) {
                log.info("[storage-gc] 保留 {}（仍有其它资产引用，跨项目复用共用同一对象）", url);
                return;
            }
            storage.delete(url);
        } catch (Exception e) {
            log.warn("[storage-gc] 删除存储对象失败（忽略）url={} err={}", url, e.toString());
        }
    }
}
