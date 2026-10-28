package com.yingju.common;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

/**
 * [v270] ffmpeg / ffprobe **只吃本地文件**，不要再把 http(s) URL 直接塞给它们。
 *
 * <p><b>为什么</b>（2026-10-27 同一天踩两次的坑）：
 * ffmpeg 自带的 HTTP 客户端对云端 MinIO 的 GET 会收到 {@code 403 Forbidden (access denied)}，
 * 而同一时刻、同一条 URL 用 curl 或 JDK HttpClient 下载都是 200 全量。
 * 「能不能下载」这件事不该交给 ffmpeg —— 先用自己的栈下到本地，再 {@code -i 本地路径}：
 * <ul>
 *   <li>下载失败能拿到**状态码 + 响应体**（MinIO 的 XML 会写明 AccessDenied / NoSuchKey / SlowDown），
 *       而不是只有一句 {@code 403 Forbidden}；</li>
 *   <li>ffmpeg 只处理本地文件，网络层玄学再也不会伪装成「转码失败 / 探测视频时长失败」。</li>
 * </ul>
 *
 * <p>最早只修了 {@code ReplicaMediaService}（去原声 / 音轨分离 / 回合成），
 * {@code VideoEditService}（时间轴 + 裁剪）漏了 —— 表现为「点击裁剪按钮左下角提示探测视频时长失败」。
 */
public final class MediaFetch {

    /** 与 ReplicaMediaService 同一套 HTTP 栈：自家上传/下载一直可用的那条 */
    private static final java.net.http.HttpClient HTTP = java.net.http.HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(java.net.http.HttpClient.Redirect.NORMAL)
            .build();

    private MediaFetch() {}

    /**
     * 下载到本地临时文件；本地路径原样返回（不再复制）。
     *
     * @param url   http(s) URL 或本地路径
     * @param dir   临时目录（调用方负责清理）
     * @param name  本地文件名
     * @param what  日志/异常里的用途名（时长探测 / 时间轴 / 裁剪 …）
     */
    public static File fetchToLocal(String url, Path dir, String name, String what) throws Exception {
        String u = url == null ? "" : url.trim();
        if (!(u.startsWith("http://") || u.startsWith("https://"))) {
            return new File(u);
        }
        File out = dir.resolve(name).toFile();
        Exception last = null;
        for (int attempt = 1; attempt <= 2; attempt++) {
            try {
                java.net.http.HttpResponse<byte[]> r = HTTP.send(
                        java.net.http.HttpRequest.newBuilder(java.net.URI.create(u))
                                .GET()
                                .timeout(Duration.ofSeconds(180))
                                .build(),
                        java.net.http.HttpResponse.BodyHandlers.ofByteArray());
                if (r.statusCode() / 100 == 2 && r.body() != null && r.body().length > 0) {
                    Files.write(out.toPath(), r.body());
                    return out;
                }
                String body = r.body() == null ? "" : new String(r.body(), StandardCharsets.UTF_8);
                body = body.replaceAll("\\s+", " ").trim();
                if (body.length() > 300) {
                    body = body.substring(0, 300);
                }
                last = new ApiException(502, "下载视频失败（" + what + "）：HTTP " + r.statusCode()
                        + (body.isEmpty() ? "" : " body=" + body));
            } catch (Exception e) {
                last = e;
            }
            if (attempt == 1) {
                try {
                    Thread.sleep(300);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        throw last != null ? last : new ApiException(502, "下载视频失败（" + what + "）");
    }

    /** 按 URL 猜个扩展名（ffmpeg 对本地文件的格式嗅探依赖扩展名） */
    public static String safeExt(String url) {
        String u = url == null ? "" : url;
        int q = u.indexOf('?');
        if (q > 0) {
            u = u.substring(0, q);
        }
        int dot = u.lastIndexOf('.');
        String ext = dot > 0 && u.length() - dot <= 6 ? u.substring(dot) : ".bin";
        return ext.matches("\\.[A-Za-z0-9]+") ? ext : ".bin";
    }
}
