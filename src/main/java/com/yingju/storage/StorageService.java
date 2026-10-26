package com.yingju.storage;

/**
 * 对象存储抽象：OSS 后置，本地实现先行（见 LocalStorageService）。
 * 语义对齐线上 Supabase Storage（persistImageToStorage / upload-image 的 bucket: assets）。
 */
public interface StorageService {

    /** 保存文件对象，返回可公网访问的完整 URL */
    String put(String path, byte[] data, String contentType);

    /** 由存储内路径生成公网 URL（不校验存在性） */
    String publicUrl(String path);

    /** [v114] 删除存储对象：把完整公网 URL（本存储域）解析回相对路径并删除文件。
     *  非本存储域（第三方 URL）或删除失败时返回 false（调用方自行决定是否忽略）。 */
    boolean delete(String url);

    /**
     * 将存储 URL 转为上游可直接消费的图片参数：
     *  - 本存储的本地 URL（如 http://localhost:8080/files/...）→ 读取文件转 base64 data URI
     *    （本地无公网地址时，云端模型无法下载 localhost，须内联图片数据）
     *  - 公网 http(s) URL / 已 base64 的 data URI → 原样返回（云端可自行下载）
     */
    String toUpstreamImage(String url);

    /**
     * [v135c] 将存储的 URL 重写为当前 publicBase 前缀。
     * 后台切换公网访问前缀后，已生成的历史图片 URL 不会自动更新——此方法从 URL 中提取相对路径，
     * 用当前 publicBase 重新拼接，使所有已存图片立即使用新前缀。
     * 非本存储域（data URI / 第三方 URL）原样返回。
     */
    String rewriteUrl(String url);
}
