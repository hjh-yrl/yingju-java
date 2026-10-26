package com.yingju.storage;

import org.springframework.stereotype.Component;

/**
 * [v135c] 静态 URL 重写工具。
 * 因 {@code Mappers.toShotDto()}/{@code toProjectDto()} 是静态方法且调用点遍布多处，
 * 不适合逐一两改签名加 {@link StorageService} 参数。这里用 Spring-managed holder 模式，
 * 在 Bean 初始化时注入 {@link StorageService}，此后静态方法随处可调用。
 *
 * 后台切换 Public Base 后，所有历史资产/分镜 URL 会在返回前端前自动重写为新前缀。
 */
@Component
public class StorageUrlRewriter {

    private static volatile StorageService storage;

    public StorageUrlRewriter(StorageService storage) {
        StorageUrlRewriter.storage = storage;
    }

    /** 重写存储 URL 为当前 publicBase；非本存储 URL 或 data URI 原样返回 */
    public static String rewrite(String url) {
        StorageService s = storage;
        if (s == null || url == null || url.isBlank()) return url;
        return s.rewriteUrl(url);
    }
}