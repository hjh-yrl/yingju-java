package com.yingju.service.reverse;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * [v281] 抖音免 Cookie 详情接口客户端 —— 替代 {@code chrome --dump-dom} 的快速路径。
 *
 * <p><b>为什么加这个类（2026-11-02 实测数据）：</b>
 * 原实现靠 Chrome 打开 {@code www.douyin.com/video/{id}} 渲染后正则抠 {@code <source src>}，
 * 云端 2 核实测单次要 53s+（venv=6000 时），是「解析冷启动 ≈40s」的根因。
 * 换成移动端详情接口后同一条链接端到端 <b>0.82s</b>（短链 302 0.39s + 详情 0.43s），
 * 连续请求平均 0.29s，且不再需要镜像里有 Chrome、不再有僵尸渲染进程。
 *
 * <p><b>接口性质（读源码前必须知道）：</b>
 * <ul>
 *   <li>{@code api.amemv.com/aweme/v1/aweme/detail/} 是抖音 <b>App 端私有接口</b>，
 *       当前<b>不要 Cookie、不要签名</b>，只需移动端 UA + 5 个固定 query 参数。</li>
 *   <li>返回完整 {@code aweme_detail}：视频（{@code bit_rate[]} 多档）、图集（{@code images[]}）、
 *       实况（{@code images[].video}）、封面、作者、背景音乐、时长、互动数据。</li>
 *   <li>⚠️ 抖音随时可能给这个接口加 {@code a_bogus} 签名 → 云 {@link DouyinLinkResolver}
 *       必须保留 chrome 降级路径，<b>不要把旧代码删掉</b>。</li>
 * </ul>
 *
 * <p><b>与 DouyinLinkResolver 的依赖方向：</b>本类只返回中立的 {@link Detail}，
 * 由 resolver 转成它自己的 {@code Resolved}。这样两个 bean 之间<b>没有循环引用</b>
 * （Spring Boot 2.6+ 默认禁止循环依赖，直接互引会启动失败）。
 */
@Component
public class DouyinDetailClient {

    private static final Logger log = LoggerFactory.getLogger(DouyinDetailClient.class);

    /** 详情接口：返回 aweme_detail（免 Cookie / 免签名） */
    private static final String DETAIL_ENDPOINT = "https://api.amemv.com/aweme/v1/aweme/detail/";
    /** 原画播放接口：传入 vid，302 落到原画直链 */
    private static final String ORIGINAL_PLAY_ENDPOINT = "https://aweme.snssdk.com/aweme/v1/play/";

    /**
     * 移动端 UA —— 详情接口按移动端 UA 下发完整 detail。
     * <p>与 {@code DouyinLinkResolver#MOBILE_UA} 保持一致，两处都要改时别忘了另一处。
     */
    private static final String MOBILE_UA =
            "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) AppleWebKit/605.1.15 "
                    + "(KHTML, like Gecko) Version/17.0 Mobile/15E148 Safari/604.1";
    /** 原画 302 跟随用桌面 UA（与解析器一致） */
    private static final String DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/123.0.0.0 Safari/537.36";

    /**
     * 作品 ID 合法性：19 位数字。合集 id（mix_id）不是这个形态，
     * 传错会拿到「作品不存在」，所以先在本地挡掉。
     */
    private static final Pattern RE_AWEME_ID = Pattern.compile("^[1-9][0-9]{15,19}$");

    /** 备选直链最多保留几条（首个 + 若干，够切换即可，别把 60 个 URL 全塞进内存） */
    private static final int MAX_BACKUP = 4;

    private final ObjectMapper om = new ObjectMapper();

    /** 正常请求用：跟随重定向（详情接口本身不重定向，留给未来兜底） */
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(8))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .version(HttpClient.Version.HTTP_1_1)
            .build();

    /**
     * 原画 302 用：<b>不</b>跟随重定向 —— 我们要的是 Location 本身（直链），
     * 跟到底反而会让 HttpClient 开始拉视频 body。
     */
    private final HttpClient noRedirect = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(8))
            .followRedirects(HttpClient.Redirect.NEVER)
            .version(HttpClient.Version.HTTP_1_1)
            .build();

    /** 单次请求超时（毫秒）。接口正常时 0.3s，给 15s 已经很宽松；太长会让降级迟迟不触发 */
    private final long timeoutMs;

    /** [v281] 是否额外解析原画直链（多一次 302；默认关，最高档 bit_rate 已够用） */
    private final boolean preferOriginal;

    public DouyinDetailClient(@Value("${yingju.reverse.detail-timeout-ms:15000}") long timeoutMs,
                              @Value("${yingju.reverse.prefer-original:false}") boolean preferOriginal) {
        this.timeoutMs = timeoutMs;
        this.preferOriginal = preferOriginal;
        log.info("[v281] DouyinDetailClient 就绪 timeoutMs={} preferOriginal={}", timeoutMs, preferOriginal);
    }

    /**
     * 解析产物（中立 DTO）。字段名与 {@link DouyinLinkResolver.Resolved} 不同名是为了
     * 让 resolver 明确做一次转换，避免两个 record 字段漂移后静默错位。
     */
    public record Detail(
            String awemeId,
            String title,
            String author,
            long durationMs,
            String videoUrl,
            List<String> backupUrls,
            String coverUrl,
            List<String> images,
            String musicUrl,
            String musicTitle,
            String type,
            /* [v281] vid 只有详情接口给得出（chrome 路径拿不到），原画解析依赖它 */
            String vid,
            String originalUrl) {

        /** 补上原画直链（record 不可变，只能重建） */
        Detail withOriginalUrl(String u) {
            return new Detail(awemeId, title, author, durationMs, videoUrl, backupUrls,
                    coverUrl, images, musicUrl, musicTitle, type, vid, u);
        }
    }

    /**
     * 尝试走详情接口解析。
     *
     * <p><b>返回值语义：</b>{@link Optional#empty()} 表示「接口这条路不可用，请调用方降级」，
     * 不代表作品一定不存在（抖音可能只是改了签名/风控）。所以调用方拿到 empty 就去跑 chrome，
     * 而不是直接报「视频不存在」。
     */
    public Optional<Detail> tryResolve(String awemeId) {
        if (awemeId == null || !RE_AWEME_ID.matcher(awemeId).matches()) {
            log.warn("[v281] awemeId 形态不合法，跳过详情接口：{}", awemeId);
            return Optional.empty();
        }
        long t0 = System.nanoTime();
        try {
            JsonNode root = getJson(detailUrl(awemeId));

            /* status_code 是上游业务码：0 = 成功。缺字段说明返回结构变了（可能被拦），一律当不可用 */
            JsonNode codeNode = root.path("status_code");
            if (!codeNode.isNumber() || codeNode.asInt(-1) != 0) {
                log.warn("[v281] 详情接口业务失败 awemeId={} status_code={}", awemeId, codeNode);
                return Optional.empty();
            }
            JsonNode detail = root.path("aweme_detail");
            if (!detail.isObject() || detail.isEmpty()) {
                log.warn("[v281] 详情接口无 aweme_detail awemeId={}（多半是风控，不能据此断言作品已删）", awemeId);
                return Optional.empty();
            }
            /* 上游偶尔会返回别的作品，这个校验不能省 —— 错了会拿错视频，比报错更难查 */
            String gotId = detail.path("aweme_id").asText("");
            if (!awemeId.equals(gotId)) {
                log.warn("[v281] 详情接口作品 ID 不匹配 期望={} 实得={}", awemeId, gotId);
                return Optional.empty();
            }

            Detail d = build(awemeId, detail);
            /* 原画只在明确开启且是视频时解析：图集/实况没有「原画」概念，多打一次接口纯浪费 */
            if (preferOriginal && "video".equals(d.type()) && d.vid() != null) {
                String orig = resolveOriginalUrl(d.vid());
                if (orig != null) {
                    d = d.withOriginalUrl(orig);
                }
            }
            if (d.videoUrl() == null && d.images().isEmpty()) {
                log.warn("[v281] 详情接口既无视频直链也无图集 awemeId={}", awemeId);
                return Optional.empty();
            }
            long ms = (System.nanoTime() - t0) / 1_000_000;
            log.info("[v281] 详情接口解析成功 awemeId={} type={} 耗时={}ms 标题={} 时长={}ms 候选直链={}",
                    awemeId, d.type(), ms, abbreviate(d.title(), 40), d.durationMs(), d.backupUrls().size() + 1);
            return Optional.of(d);
        } catch (InterruptedException e) {
            /* 保留中断标记，别吞掉 —— 上层线程池要靠它退出 */
            Thread.currentThread().interrupt();
            log.warn("[v281] 详情接口被中断 awemeId={}", awemeId);
            return Optional.empty();
        } catch (Exception e) {
            log.warn("[v281] 详情接口异常 awemeId={} err={}", awemeId, e.toString());
            return Optional.empty();
        }
    }

    /**
     * vid → 原画直链（302 跟随一跳）。
     *
     * <p>⚠️ 默认<b>不启用</b>（见 {@code yingju.reverse.prefer-original}）：最高档 {@code bit_rate}
     * 已是 1080p，原画多一次请求且体积不可控。需要时再打开。
     *
     * @return 原画直链；任何异常都回退到拼接地址（拼接地址本身也能 302，只是慢一点）
     */
    public String resolveOriginalUrl(String vid) {
        if (vid == null || vid.isBlank()) {
            return null;
        }
        String fallback = ORIGINAL_PLAY_ENDPOINT + "?video_id="
                + URLEncoder.encode(vid, StandardCharsets.UTF_8) + "&ratio=default&line=0";
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(fallback))
                    .timeout(Duration.ofMillis(Math.min(timeoutMs, 10_000)))
                    .header("User-Agent", DESKTOP_UA)
                    .GET()
                    .build();
            HttpResponse<Void> res = noRedirect.send(req, HttpResponse.BodyHandlers.discarding());
            String loc = res.headers().firstValue("location").orElse(null);
            if (loc != null && !loc.isBlank()) {
                return loc;
            }
            log.warn("[v281] 原画接口未返回 Location vid={} -> 用拼接地址兜底", vid);
            return fallback;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return fallback;
        } catch (Exception e) {
            log.warn("[v281] 原画接口异常 vid={} err={} -> 用拼接地址兜底", vid, e.toString());
            return fallback;
        }
    }

    /* ---------------- 内部实现 ---------------- */

    private static String detailUrl(String awemeId) {
        /* 这 5 个参数是固定值（aid=6383 是 web 端 app id）。少一个都会拿不到 detail */
        return DETAIL_ENDPOINT + "?aweme_id=" + awemeId
                + "&aid=6383&device_platform=web&version_code=190500&version_name=19.5.0";
    }

    private JsonNode getJson(String url) throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofMillis(timeoutMs))
                .header("User-Agent", MOBILE_UA)
                .header("Accept", "application/json, text/plain, */*")
                .GET()
                .build();
        HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (res.statusCode() < 200 || res.statusCode() >= 300) {
            throw new IOException("详情接口 HTTP " + res.statusCode());
        }
        return om.readTree(res.body());
    }

    /** aweme_detail → Detail（所有字段都按「取不到就降级为空」处理，不抛异常） */
    private static Detail build(String awemeId, JsonNode detail) {
        JsonNode video = detail.path("video");

        /* ---- 视频直链：bit_rate 按码率降序，取最高档 ---- */
        String videoUrl = null;
        List<String> backup = new ArrayList<>();
        List<JsonNode> rates = new ArrayList<>();
        JsonNode bitRateNode = video.path("bit_rate").isArray() ? video.path("bit_rate") : video.path("bitRateList");
        if (bitRateNode.isArray()) {
            bitRateNode.forEach(rates::add);
            /* 降序：实测同一条作品 21 档，从 2274920(1080p) 到 643795(540p)，差 3.5 倍 */
            rates.sort(Comparator.comparingLong(DouyinDetailClient::bitRate).reversed());
        }
        for (JsonNode rate : rates) {
            List<String> urls = urlListOf(rate.path("play_addr"));
            if (urls.isEmpty()) {
                continue;
            }
            if (videoUrl == null) {
                videoUrl = urls.get(0);
                for (int i = 1; i < urls.size() && backup.size() < MAX_BACKUP; i++) {
                    backup.add(urls.get(i));
                }
            } else if (backup.size() < MAX_BACKUP) {
                /* 第一档候选不够时，用下一档的首个 URL 补位 */
                backup.add(urls.get(0));
            }
            if (backup.size() >= MAX_BACKUP) {
                break;
            }
        }
        if (videoUrl == null) {
            /* 兜底：play_addr 主地址（没有 bit_rate 的作品会走这里） */
            List<String> urls = urlListOf(video.path("play_addr"));
            if (!urls.isEmpty()) {
                videoUrl = urls.get(0);
                for (int i = 1; i < urls.size() && backup.size() < MAX_BACKUP; i++) {
                    backup.add(urls.get(i));
                }
            }
        }

        /* ---- 图集 / 实况 ---- */
        List<String> images = imageUrls(detail);
        String type;
        if (images.isEmpty()) {
            type = "video";
        } else {
            type = hasLivePhoto(detail) ? "live" : "image";
        }

        /* ---- 元数据 ---- */
        String title = detail.path("desc").asText("").trim();
        String author = detail.path("author").path("nickname").asText("").trim();
        long durationMs = video.path("duration").asLong(0);

        String coverUrl = firstUrl(video.path("cover").path("url_list"));
        if (coverUrl == null) {
            coverUrl = firstUrl(video.path("origin_cover").path("url_list"));
        }

        JsonNode music = detail.path("music");
        String musicTitle = music.path("title").asText("").trim();
        String musicUrl = firstUrl(music.path("play_url").path("url_list"));

        /* vid：拼接原画地址用（play_addr.uri，形如 v1e00fgi0000dbfmoanog65l887bq7vg） */
        String vid = video.path("play_addr").path("uri").asText("");
        return new Detail(awemeId, title, author, durationMs, videoUrl,
                List.copyOf(backup), coverUrl, images,
                musicUrl, musicTitle.isEmpty() ? null : musicTitle, type,
                vid.isBlank() ? null : vid, null);
    }

    /** 码率字段在不同版本里叫 bit_rate / bitRate，两个都试 */
    private static long bitRate(JsonNode rate) {
        long v = rate.path("bit_rate").asLong(0);
        return v > 0 ? v : rate.path("bitRate").asLong(0);
    }

    private static List<String> urlListOf(JsonNode addr) {
        List<String> out = new ArrayList<>();
        JsonNode list = addr.path("url_list");
        if (!list.isArray()) {
            return out;
        }
        for (JsonNode n : list) {
            if (n.isTextual() && !n.asText().isBlank()) {
                out.add(toHttps(n.asText()));
            }
        }
        return out;
    }

    private static String firstUrl(JsonNode list) {
        if (list == null || !list.isArray()) {
            return null;
        }
        for (JsonNode n : list) {
            if (n.isTextual() && !n.asText().isBlank()) {
                return toHttps(n.asText());
            }
        }
        return null;
    }

    /**
     * 图集单图取原图：{@code urlList[0]} → {@code url_list[0]} → {@code url_list} 末位兜底。
     * <p>顺序不能改：{@code url_list[0]} 是带签名的原图，末位通常是压缩缩略图。
     */
    private static List<String> imageUrls(JsonNode detail) {
        List<String> out = new ArrayList<>();
        JsonNode imgs = detail.path("images");
        if (!imgs.isArray()) {
            return out;
        }
        for (JsonNode img : imgs) {
            String u = firstUrl(img.path("urlList"));
            if (u == null) {
                u = firstUrl(img.path("url_list"));
            }
            if (u != null) {
                out.add(u);
            }
        }
        return out;
    }

    /** 实况（Live Photo）：aweme_type=68 或 images[].video 有内容 */
    private static boolean hasLivePhoto(JsonNode detail) {
        if (detail.path("aweme_type").asInt(0) == 68) {
            return true;
        }
        JsonNode imgs = detail.path("images");
        if (!imgs.isArray()) {
            return false;
        }
        for (JsonNode img : imgs) {
            if (img.path("video").isObject() && !img.path("video").isEmpty()) {
                return true;
            }
        }
        return false;
    }

    /** 上游有时下发 http 直链，统一升级 https（避免被中间设备劫持/降级） */
    private static String toHttps(String url) {
        if (url == null) {
            return null;
        }
        return url.startsWith("http://") ? "https://" + url.substring(7) : url;
    }

    private static String abbreviate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }
}
