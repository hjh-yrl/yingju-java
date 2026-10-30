package com.yingju.storage;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yingju.entity.StorageConfig;
import com.yingju.mapper.StorageConfigMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

import java.io.InputStream;

/**
 * [v120b] 动态存储分发：平台唯一 StorageService Bean（@Primary）。
 *  - 读取 sys_storage_config（后台可配置）决定 type=local|minio，路由到对应实现；
 *  - DB 配置表未初始化（缺表/无行）时回退 yml 的 yingju.storage.type（local 默认）；
 *  - 后台保存配置后调用 {@link #refresh()} 即时切换 local/minio（MinIO 参数变更会重建 client）。
 * 所有注入 StorageService 的调用方无需改动。
 */
@Slf4j
@Primary
@Component
public class DynamicStorageService implements StorageService {

    private final LocalStorageService local;
    private final MinioStorageService minio;
    private final StorageConfigMapper configMapper;
    private final String ymlDefaultType;

    private volatile StorageService active;

    public DynamicStorageService(LocalStorageService local,
                                 MinioStorageService minio,
                                 StorageConfigMapper configMapper,
                                 @Value("${yingju.storage.type:local}") String ymlDefaultType) {
        this.local = local;
        this.minio = minio;
        this.configMapper = configMapper;
        this.ymlDefaultType = ymlDefaultType == null ? "local" : ymlDefaultType;
        refresh();
    }

    /** 从 DB 配置刷新当前存储实现；配置异常时回退 yml 默认 */
    public synchronized void refresh() {
        String type = ymlDefaultType;
        StorageConfig cfg = loadDbConfig();
        if (cfg != null && cfg.getType() != null && !cfg.getType().isBlank()) {
            type = cfg.getType().trim().toLowerCase();
        }
        if ("minio".equalsIgnoreCase(type)) {
            if (cfg != null) {
                minio.configure(cfg.getEndpoint(), cfg.getAccessKey(), cfg.getSecretKey(), cfg.getBucket(), cfg.getPublicBase());
            }
            active = minio;
        } else {
            active = local;
        }
        log.info("[Storage] 当前存储类型={}（DB配置={}，yml默认={}）", type, cfg != null ? "有" : "无", ymlDefaultType);
    }

    private StorageConfig loadDbConfig() {
        try {
            return configMapper.selectOne(new LambdaQueryWrapper<StorageConfig>()
                    .eq(StorageConfig::getId, 1L)
                    .last("limit 1"));
        } catch (Exception e) {
            // 表不存在或未初始化：回退 yml 默认，不影响服务启动
            log.warn("[Storage] 读取存储配置失败，回退 yml 默认 type={} err={}", ymlDefaultType, e.toString());
            return null;
        }
    }

    /** 当前生效的存储类型（local / minio），供后台展示 */
    public String currentType() {
        return active instanceof MinioStorageService ? "minio" : "local";
    }

    /** 当前生效的存储配置（含 DB 行，供后台表单回填） */
    public StorageConfig dbConfig() {
        return loadDbConfig();
    }

    @Override
    public String put(String path, byte[] data, String contentType) {
        return active.put(path, data, contentType);
    }

    /** [v282] 流式上传转交当前生效实现（大文件不再整块进堆） */
    @Override
    public String putStream(String path, InputStream in, long size, String contentType) {
        return active.putStream(path, in, size, contentType);
    }

    @Override
    public String publicUrl(String path) {
        return active.publicUrl(path);
    }

    @Override
    public boolean delete(String url) {
        return active.delete(url);
    }

    @Override
    public String toUpstreamImage(String url) {
        return active.toUpstreamImage(url);
    }

    @Override
    public String rewriteUrl(String url) {
        return active.rewriteUrl(url);
    }
}
