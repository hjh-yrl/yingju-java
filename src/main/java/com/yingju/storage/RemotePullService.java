package com.yingju.storage;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;

/**
 * [v291] 「代拉」客户端：把「去抖音下载 + 写入对象存储」整体委托给广州那台机器执行。
 *
 * <h3>为什么需要它（先看数据）</h3>
 * 北京 ECS 出网只有 ~1Mbps（阿里云只限**出**方向，入方向不限）。一条 90MB 的抖音视频走老链路：
 * <pre>
 *   北京 下载抖音    8.4 秒   ← 入方向不限速，很快
 *   北京 上传广州  451.0 秒   ← 卡在这一跳（线上实测 204~423 KB/s）
 * </pre>
 * 让广州自己下载、直接写它本机的 MinIO（127.0.0.1，内网），同一条视频实测 <b>5.3 秒</b>。
 * <b>快 84 倍</b>，而且北京只发一条指令、一个字节都不搬。
 *
 * <h3>为什么放在 storage 包</h3>
 * 它产出的是存储 URL，与 {@link StorageService} 同一职责边界：调用方拿到 {@link Result#url()}
 * 后可以完全替代 {@code putStream} 的返回值。
 *
 * <h3>🔴 失败一律抛异常，由调用方回退老路径</h3>
 * 广州那台用的是 <b>7 天期 Let's Encrypt IP 证书</b>，续期失手时 HTTPS 直接握手失败。
 * 绝不能因为「加速服务挂了」就让解析功能不可用 —— 最坏退化回 451 秒，功能必须保住。
 * 调用方见 {@code NarrationController#resolveLink}。
 *
 * <h3>返回的 URL 为什么能直连广州</h3>
 * {@code MinioStorageService#rewriteUrl} 要求 host **完全相同**才重写：本服务返回
 * {@code https://8.134.196.145/dl/...}（host 无端口），而 endpoint 是 {@code 8.134.196.145:9000}、
 * publicBase 是 {@code powcloud.cn}，三者互不相等 → 原样保留。因此只有链接解析这一条链路走广州，
 * 其余历史资产完全不受影响。这一点是刻意验证过的，改动前请重新确认。
 */
@Slf4j
@Component
public class RemotePullService {

    /** 成功结果。{@code bytes} 是实际落盘字节数（用于体积校验与日志），{@code elapsedMs} 是那台机器的处理耗时 */
    public record Result(String url, long bytes, long elapsedMs) {
    }

    @Value("${yingju.storage.pull.enabled:false}")
    private boolean enabled;

    /** 形如 {@code https://8.134.196.145/pull/}（末尾斜杠必须有，nginx 按前缀转发） */
    @Value("${yingju.storage.pull.url:}")
    private String url;

    /** 与广州 /etc/yingju-pull.env 里的 PULL_TOKEN 一致；空则不带该头（服务端也会放行，仅限内网调试） */
    @Value("${yingju.storage.pull.token:}")
    private String token;

    /** 单次代拉超时。90MB 正常 5~15 秒，给足 5 分钟覆盖弱网/大文件 */
    @Value("${yingju.storage.pull.timeout-seconds:300}")
    private int timeoutSeconds;

    private final ObjectMapper mapper;

    /** 固定 redirect 策略 + 连接超时；HttpClient 是线程安全的，复用同一个实例 */
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    public RemotePullService(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    /** 是否启用。三项缺一即视为未配置 → 调用方走老路径，行为与 v290 完全一致 */
    public boolean isEnabled() {
        return enabled && url != null && !url.isBlank();
    }

    /**
     * 让广州那台把 {@code urls}（主链 + 备选，按顺序尝试）下载到 {@code path}。
     *
     * @param path    桶内相对路径，形如 {@code narration/src-<uuid>.mp4}
     * @param maxMb   体积上限，超过由对端中断（业务拒绝，不会换候选重试）
     * @throws IOException          网络失败 / 对端返回 ok=false / 返回结构异常
     * @throws InterruptedException 线程被中断（不吞，交给上层决定）
     */
    public Result pull(List<String> urls, String path, int maxMb) throws IOException, InterruptedException {
        if (urls == null || urls.isEmpty()) {
            throw new IOException("没有可下载的视频直链");
        }

        ObjectNode body = mapper.createObjectNode();
        ArrayNode arr = body.putArray("urls");
        urls.forEach(arr::add);
        body.put("path", path);
        body.put("maxMb", maxMb);

        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(timeoutSeconds))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)));
        if (token != null && !token.isBlank()) {
            builder.header("X-Pull-Token", token);
        }

        long t0 = System.currentTimeMillis();
        HttpResponse<String> res = http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        String respBody = res.body() == null ? "" : res.body();

        JsonNode node;
        try {
            node = mapper.readTree(respBody);
        } catch (Exception e) {
            throw new IOException("代拉服务返回的不是 JSON（HTTP " + res.statusCode() + "）："
                    + abbreviate(respBody), e);
        }

        if (res.statusCode() != 200 || !node.path("ok").asBoolean(false)) {
            String err = node.path("error").asText("");
            throw new IOException("代拉失败 HTTP " + res.statusCode()
                    + (err.isEmpty() ? "" : "：" + err));
        }

        String storedUrl = node.path("url").asText("");
        if (storedUrl.isEmpty() || !storedUrl.startsWith("http")) {
            throw new IOException("代拉服务未返回有效 url：" + abbreviate(respBody));
        }

        long bytes = node.path("bytes").asLong(0);
        long remoteMs = node.path("elapsedMs").asLong(0);
        log.info("[v291] 代拉成功 path={} size={}MB 对端耗时={}ms 往返={}ms → {}",
                path, bytes / 1048576.0, remoteMs, System.currentTimeMillis() - t0, storedUrl);
        return new Result(storedUrl, bytes, remoteMs);
    }

    private static String abbreviate(String s) {
        if (s == null) return "";
        return s.length() <= 300 ? s : s.substring(0, 300) + "...";
    }
}
