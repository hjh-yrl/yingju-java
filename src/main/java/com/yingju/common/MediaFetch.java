package com.yingju.common;

import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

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
 *
 * <p>[v292] <b>改为流式落盘</b>（2026-11-02 生产 OOM 事故）：
 * 原来用 {@code BodyHandlers.ofByteArray()}，整段视频先全部读进 JVM 堆，再 {@code Files.write} 落盘。
 * 抖音解析出来的源视频常有 60~90MB，{@code ByteArrayOutputStream} 扩容峰值可达 180~270MB；
 * 生产机器总内存只有 1.87GB、mysql 独吞 538MB，JVM 又挂着
 * {@code -XX:MaxRAMPercentage=60 -XX:+ExitOnOutOfMemoryError}，于是：
 * <pre>
 *   点「裁剪」→ 下 90MB 到堆 → java.lang.OutOfMemoryError: Java heap space
 *   → 进程主动退出（不落 core、ExitCode=0，容易被误判成「正常重启」）
 *   → 前端 fetch 悬空，时间轴永远转圈 → 用户看到「服务挂了」
 *   → docker restart:always 两秒后拉起，症状消失，问题被掩盖
 * </pre>
 * 现在改用 {@code ofInputStream} + 64KB 缓冲逐块写盘，堆只占一个缓冲区的大小。
 * 与源视频多大彻底解耦 —— 时间轴 / 裁剪 / 探时长三处调用点全部受益，无需各自改。
 */
public final class MediaFetch {

    /** 与 ReplicaMediaService 同一套 HTTP 栈：自家上传/下载一直可用的那条 */
    private static final java.net.http.HttpClient HTTP = java.net.http.HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(java.net.http.HttpClient.Redirect.NORMAL)
            .build();

    /** 落盘缓冲区：64KB 是吞吐与内存的常规折中，与源文件大小无关 */
    private static final int COPY_BUF = 64 * 1024;

    /**
     * 单次下载总时限（秒）。
     *
     * <p>[v292] 以前靠 {@code HttpRequest.timeout(180s)} 兜底，但换成 {@code ofInputStream} 后
     * 那个 timeout 只覆盖到「响应头到手」，body 是后续读的，管不到 —— 必须自己掐表，
     * 否则对端半死不活时下载线程会一直挂着占住 Tomcat 工作线程。
     */
    private static final int DOWNLOAD_DEADLINE_SEC = 180;

    /** 建立连接 / 拿到响应头的时限（秒）：真正的传输进度由 DOWNLOAD_DEADLINE_SEC 管 */
    private static final int HEADERS_TIMEOUT_SEC = 30;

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
                /* [v292] ofInputStream（流式）而不是 ofByteArray（全量进堆），原因见类注释 */
                java.net.http.HttpResponse<InputStream> r = HTTP.send(
                        java.net.http.HttpRequest.newBuilder(java.net.URI.create(u))
                                .GET()
                                .timeout(Duration.ofSeconds(HEADERS_TIMEOUT_SEC))
                                .build(),
                        java.net.http.HttpResponse.BodyHandlers.ofInputStream());
                try (InputStream in = r.body()) {
                    if (r.statusCode() / 100 == 2) {
                        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(DOWNLOAD_DEADLINE_SEC);
                        long bytes = copyWithDeadline(in, out.toPath(), deadline);
                        if (bytes > 0) {
                            return out;
                        }
                        last = new ApiException(502, "下载视频失败（" + what + "）：响应体为空");
                    } else {
                        /* 失败时只读前 300 字节做诊断（保留 v270 的「能看见 MinIO 的 XML 报错」能力） */
                        String body = new String(in.readNBytes(300), StandardCharsets.UTF_8)
                                .replaceAll("\\s+", " ").trim();
                        last = new ApiException(502, "下载视频失败（" + what + "）：HTTP " + r.statusCode()
                                + (body.isEmpty() ? "" : " body=" + body));
                    }
                }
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

    /**
     * [v292] 逐块写盘并在块间掐表；返回写入字节数。
     *
     * <p>覆盖写（{@code newOutputStream} 默认 CREATE+TRUNCATE_EXISTING）：
     * 第一次尝试写到一半失败时，第二次会从头覆盖，不会残留下半截错位数据。
     *
     * <p>注意：{@code in.read} 自身阻塞期间无法响应 deadline（JDK HttpClient 没有独立的读超时），
     * 但对端在「响应头已返回」之后突然零速挂死的概率极低，块间检查足以防住慢速抽干。
     */
    private static long copyWithDeadline(InputStream in, Path target, long deadlineNanos) throws Exception {
        long total = 0;
        byte[] buf = new byte[COPY_BUF];
        try (OutputStream os = Files.newOutputStream(target)) {
            int n;
            while ((n = in.read(buf)) != -1) {
                if (System.nanoTime() > deadlineNanos) {
                    throw new ApiException(504, "下载视频超时（超过 " + DOWNLOAD_DEADLINE_SEC + " 秒）");
                }
                os.write(buf, 0, n);
                total += n;
            }
        }
        return total;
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
