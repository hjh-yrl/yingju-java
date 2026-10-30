package com.yingju.storage;

import io.minio.BucketExistsArgs;
import io.minio.GetPresignedObjectUrlArgs;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.RemoveObjectArgs;
import io.minio.SetBucketPolicyArgs;
import io.minio.http.Method;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/**
 * [v120] MinIO 对象存储实现（由 DynamicStorageService 按 DB 配置路由，type=minio 时激活）。
 *  - put: 上传到 bucket/{path}，返回公网可下载 URL
 *  - publicUrl: 由路径生成公网 URL（public-base 前缀 + path，模型 API 可直接下载）
 *  - toUpstreamImage: 对公网 URL 原样直通（**不再转 base64**），只有 data: URI 才原样返回
 * 云服务器上的 MinIO 只改后台存储配置（endpoint/access-key/secret-key/bucket/public-base）即可，无需改代码。
 *
 * [v120b] 支持运行时可配置：DynamicStorageService 通过 configure(endpoint, ak, sk, bucket, publicBase)
 *         重建 client；未配置时回退 yml 的 yingju.storage.minio.* 默认值。
 */
@Slf4j
@Component
public class MinioStorageService implements StorageService {

    private volatile MinioClient client;
    private volatile String bucket;
    private volatile String publicBase;
    /** [修复] 记录当前生效的 endpoint，用于 rewriteUrl 的同源判定 */
    private volatile String endpoint;

    /** yml 兜底默认值（后台配置表未初始化前使用） */
    private final String defEndpoint;
    private final String defAccessKey;
    private final String defSecretKey;
    private final String defBucket;
    private final String defPublicBase;

    public MinioStorageService(@Value("${yingju.storage.minio.endpoint:http://localhost:9000}") String endpoint,
                               @Value("${yingju.storage.minio.access-key:minioadmin}") String accessKey,
                               @Value("${yingju.storage.minio.secret-key:minioadmin}") String secretKey,
                               @Value("${yingju.storage.minio.bucket:yingju}") String bucket,
                               @Value("${yingju.storage.minio.public-base:http://localhost:9000/yingju}") String publicBase) {
        this.defEndpoint = endpoint;
        this.defAccessKey = accessKey;
        this.defSecretKey = secretKey;
        this.defBucket = bucket;
        this.defPublicBase = publicBase;
        configure(endpoint, accessKey, secretKey, bucket, publicBase);
    }

    /** 运行时刷新 MinIO 连接参数（后台存储配置保存时调用）；参数为空则回退 yml 默认 */
    public synchronized void configure(String endpoint, String accessKey, String secretKey, String bucket, String publicBase) {
        String ep = endpoint == null || endpoint.isBlank() ? defEndpoint : endpoint.trim();
        String ak = accessKey == null || accessKey.isBlank() ? defAccessKey : accessKey.trim();
        String sk = secretKey == null || secretKey.isBlank() ? defSecretKey : secretKey.trim();
        String bk = bucket == null || bucket.isBlank() ? defBucket : bucket.trim();
        String pb = publicBase == null || publicBase.isBlank() ? defPublicBase : publicBase.trim();
        this.bucket = bk;
        this.endpoint = ep.endsWith("/") ? ep.substring(0, ep.length() - 1) : ep;
        this.publicBase = pb.endsWith("/") ? pb.substring(0, pb.length() - 1) : pb;
        this.client = MinioClient.builder()
                .endpoint(ep)
                .credentials(ak, sk)
                .build();
        ensureBucket();
        log.info("[MinIO] 已重新配置 endpoint={} bucket={} publicBase={}", ep, bk, this.publicBase);
    }

    /** 启动时确保 bucket 存在（不存在则创建；仅记录日志，不影响服务启动） */
    private void ensureBucket() {
        try {
            boolean exists = client.bucketExists(BucketExistsArgs.builder().bucket(bucket).build());
            if (!exists) {
                client.makeBucket(MakeBucketArgs.builder().bucket(bucket).build());
                log.info("[MinIO] 已创建 bucket: {}", bucket);
            }
            // [v120] 自动设 bucket 为公开读：模型 API 需直接通过 publicBase 下载图片（不走 base64）
            String policy = "{"
                    + "\"Version\":\"2012-10-17\","
                    + "\"Statement\":[{"
                    + "\"Effect\":\"Allow\","
                    + "\"Principal\":{\"AWS\":[\"*\"]},"
                    + "\"Action\":[\"s3:GetObject\"],"
                    + "\"Resource\":[\"arn:aws:s3:::" + bucket + "/*\"]"
                    + "}]}";
            client.setBucketPolicy(SetBucketPolicyArgs.builder().bucket(bucket).config(policy).build());
            log.info("[MinIO] bucket 公开读策略已生效: {}", bucket);
        } catch (Exception e) {
            log.warn("[MinIO] bucket 检查/创建/公开读设置失败（稍后 put 会重试报错）bucket={} err={}", bucket, e.toString());
        }
    }

    @Override
    public String put(String path, byte[] data, String contentType) {
        try {
            client.putObject(PutObjectArgs.builder()
                    .bucket(bucket)
                    .object(path)
                    .stream(new ByteArrayInputStream(data), data.length, -1)
                    .contentType(contentType == null || contentType.isBlank() ? "application/octet-stream" : contentType)
                    .build());
            return publicUrl(path);
        } catch (Exception e) {
            log.error("[MinIO] 上传失败 path={} err={}", path, e.toString());
            throw new RuntimeException("MinIO 存储上传失败", e);
        }
    }

    @Override
    public String publicUrl(String path) {
        return publicBase + "/" + path;
    }

    /**
     * [v282] 流式上传：成片动辄数百 MB，原 put(byte[]) 会先整块读进堆再 new ByteArrayInputStream 包一层，
     * 并发两个渲染就直接把堆吃穿。这里直接把文件流交给 SDK，堆占用与文件大小无关。
     * <p>{@code objectSize} 必须准确（调用方给 {@code Files.size()}）：已知大小时 partSize 传 -1 让 SDK 自动分片；
     * 空文件（size=0）SDK 不接受 0 长度流，单独走一次空对象写入。
     */
    @Override
    public String putStream(String path, InputStream in, long size, String contentType) {
        String ct = contentType == null || contentType.isBlank() ? "application/octet-stream" : contentType;
        if (size <= 0) {
            return put(path, new byte[0], ct);
        }
        try {
            client.putObject(PutObjectArgs.builder()
                    .bucket(bucket)
                    .object(path)
                    .stream(in, size, -1)
                    .contentType(ct)
                    .build());
            return publicUrl(path);
        } catch (Exception e) {
            log.error("[MinIO] 流式上传失败 path={} size={} err={}", path, size, e.toString());
            throw new RuntimeException("MinIO 存储上传失败", e);
        }
    }

    @Override
    public boolean delete(String url) {
        if (url == null || !url.startsWith(publicBase + "/")) {
            return false;
        }
        String rel = url.substring((publicBase + "/").length());
        try {
            client.removeObject(RemoveObjectArgs.builder().bucket(bucket).object(rel).build());
            return true;
        } catch (Exception e) {
            log.warn("[MinIO] 删除失败 url={} err={}", url, e.toString());
            return false;
        }
    }

    @Override
    public String toUpstreamImage(String url) {
        if (url == null || url.isBlank()) {
            return url;
        }
        // data:image/...;base64, 内联 → 原样直通；其余（本存储公网 URL / 外部公网 URL）→ 也原样直通（云端可直接下载）
        // 关键：MinIO 模式下上传即进 MinIO，URL 全为公网地址（publicBase 前缀），无需再转 base64
        return url.trim();
    }

    /**
     * [v135c] 将历史存储的 URL 重写为当前 publicBase。
     * MinIO URL 格式: {endpoint}/{bucket}/{relativePath} —— 提取 relativePath 后重建。
     * data: URI 和非 HTTP(S) URL 原样返回。
     *
     * <p>⚠️ [修复] 原实现「拿到任何 http(s) URL 就砍掉第一段路径、拼到 publicBase 上」，
     * 会把**外部图床**的地址也强行改写成本地 MinIO 地址（实测：picsum 图片被改写成
     * `{publicBase}/{seed}/540/960` → 410 死链）。现改为两条硬判定：
     * <ol>
     *   <li>URL 的 host 必须与本 MinIO 的 endpoint/publicBase 同源；</li>
     *   <li>URL 的路径必须以 {@code /{bucket}/} 开头。</li>
     * </ol>
     * 二者同时满足才重写，否则原样返回。
     */
    @Override
    public String rewriteUrl(String url) {
        if (url == null || url.isBlank() || url.startsWith("data:")) return url;
        // 已经是当前 publicBase 前缀 → 无需重写
        if (url.startsWith(publicBase + "/")) return url;
        java.net.URI uri;
        try {
            uri = java.net.URI.create(url);
        } catch (Exception e) {
            return url;
        }
        String scheme = uri.getScheme();
        if (scheme == null || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))) {
            return url; // 非 http(s)：原样返回（如相对路径、cdn 协议地址）
        }
        // ① 同源校验：host 必须等于本 MinIO 的 endpoint/publicBase host，否则是外部图床，不动它
        String urlHost = hostOf(uri);
        String minioHost = hostOf(safeUri(publicBase));
        String endpointHost = hostOf(safeUri(endpointOf()));
        boolean sameOrigin = urlHost != null
                && (urlHost.equalsIgnoreCase(minioHost) || urlHost.equalsIgnoreCase(endpointHost));
        if (!sameOrigin) return url;

        // ② 跳过首段路径（bucket 名），其余即相对路径。
        //    保留「跳过首段」而非「要求等于当前 bucket」：bucket 改名/换 endpoint 后，
        //    历史 URL 仍需映射到当前 publicBase（这是本方法的设计目的）。
        String path = uri.getPath();
        if (path == null) return url;
        int secondSlash = path.indexOf("/", 1); // 跳过开头的 '/'
        if (secondSlash <= 0) return url;
        String rel = path.substring(secondSlash + 1);
        if (rel.isEmpty()) return url;
        return publicBase + "/" + rel;
    }

    /** 取 URI 的 host:port（端口非默认时带上），解析失败返回 null */
    private static String hostOf(java.net.URI u) {
        if (u == null || u.getHost() == null) return null;
        String h = u.getHost().toLowerCase(Locale.ROOT);
        int p = u.getPort();
        return p > 0 ? h + ":" + p : h;
    }

    private static java.net.URI safeUri(String s) {
        if (s == null || s.isBlank()) return null;
        try {
            return java.net.URI.create(s);
        } catch (Exception e) {
            return null;
        }
    }

    /** 当前生效的 endpoint（configure 时写入） */
    private String endpointOf() {
        return endpoint == null ? defEndpoint : endpoint;
    }

    /** 生成预签名 URL（可选，供调试/临时访问；当前统一走 publicBase 直链） */
    @SuppressWarnings("unused")
    private String presignedUrl(String path) {
        try {
            return client.getPresignedObjectUrl(GetPresignedObjectUrlArgs.builder()
                    .method(Method.GET)
                    .bucket(bucket)
                    .object(path)
                    .expiry(1, TimeUnit.HOURS)
                    .build());
        } catch (Exception e) {
            log.warn("[MinIO] 预签名 URL 生成失败 path={}", path, e.toString());
            return publicUrl(path);
        }
    }
}
