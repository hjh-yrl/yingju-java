package com.yingju.service.reverse;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yingju.util.Secure;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * [B6] 抖音链接解析：分享文本/短链 → awemeId → 无水印视频直链 + 元数据。
 *
 * <p><b>实现路线（2026-10-10 实测定型，别再退回 Playwright/Puppeteer）：</b>
 * <ol>
 *   <li>短链 {@code v.douyin.com/xxx} → **纯 HTTP 302** 拿 Location（无需浏览器），从中正则抠 awemeId。</li>
 *   <li>用 {@code chrome --headless=new --dump-dom} 打开 {@code www.douyin.com/video/{id}}，
 *       从渲染后的 DOM 里取 {@code <source src="...douyinvod.com...">} 直链 + {@code <title>} + description meta。
 *       <br>⚠️ 关键实测：**必须走桌面页 www.douyin.com**。移动页 iesdouyin 的 SSR（{@code _ROUTER_DATA}）
 *       对无 cookie 请求返回**空 videoInfoRes**，拿不到任何数据。
 *       <br>⚠️ 只有真浏览器能过抖音的 JS 挑战；纯 HTTP 请求（伪造 cookie）一律 403。
 *   <li>下载直链：带 {@code Referer: https://www.douyin.com/}，直链**带签名会过期**，拿到后须立即下载。</li>
 * </ol>
 *
 * <p><b>为什么用 chrome CLI 而不是 Playwright：</b>生产镜像是 {@code eclipse-temurin:17-jre}（无 Node）。
 * Playwright 方案会让镜像 +800MB 且需要 Node 运行时；chrome CLI 只多一个 Chrome 二进制，
 * 且本机开发环境与容器可用同一套代码（仅 chrome 路径不同）。
 */
@Component
public class DouyinLinkResolver {

    private static final Logger log = LoggerFactory.getLogger(DouyinLinkResolver.class);

    /** 分享文本里抠链接（去掉尾部中文标点） */
    private static final Pattern RE_URL = Pattern.compile("https?://[^\\s，,、）)]+");
    /**
     * [B6-fix2] 无协议前缀的抖音链接兜底。
     * <p>抖音 App 的「复制口令」文案里链接有时不带 {@code https://}（如 {@code v.douyin.com/xxxx/}），
     * 或只给 {@code douyin.com/discover?modal_id=xxx} 形态，需要单独兜一层。
     */
    private static final Pattern RE_BARE = Pattern.compile(
            "v\\.douyin\\.com/[A-Za-z0-9_~-]{5,}|(?:www\\.)?douyin\\.com/(?:video|discover)\\?[^\\s，,、）)]*");
    private static final Pattern RE_AWEME = Pattern.compile("/video/(\\d{10,})");
    private static final Pattern RE_MODAL = Pattern.compile("modal_id=(\\d{10,})");
    /** 短链解析失败时的特征：只跳到首页，拿不到任何作品 ID */
    private static final String HOME_URL = "https://www.douyin.com";
    /** 渲染后 DOM 里的视频源（douyinvod 是抖音 CDN） */
    private static final Pattern RE_SOURCE = Pattern.compile("<source[^>]*src=\"([^\"]+douyinvod[^\"]+)\"");
    private static final Pattern RE_TITLE = Pattern.compile("<title[^>]*>(.*?)</title>", Pattern.DOTALL);
    private static final Pattern RE_DESC_META =
            Pattern.compile("<meta\\s+name=\"description\"\\s+content=\"([^\"]*)\"", Pattern.DOTALL);

    private static final String DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";
    /**
     * [B6-fix2] 移动端 UA —— 短链 302 大多按移动端 UA 下发
     * {@code www.iesdouyin.com/share/video/{id}/}，用桌面 UA 更容易被丢回首页。
     */
    private static final String MOBILE_UA =
            "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) AppleWebKit/605.1.15 "
                    + "(KHTML, like Gecko) Version/17.0 Mobile/15E148 Safari/604.1";
    /** 短链最多跟几跳 302 */
    private static final int MAX_HOPS = 5;

    private final ObjectMapper om = new ObjectMapper();

    /** Chrome 可执行路径（本地 Windows / 容器 Linux 由配置覆盖） */
    private final String chromeBin;
    /** dump-dom 等待上限（毫秒），虚拟时间预算 */
    private final long virtualTimeBudgetMs;
    /**
     * [v246] 进程等待上限（毫秒），与 {@link #virtualTimeBudgetMs} 解耦。
     *
     * <p>原先写作 {@code waitMs = virtualTimeBudgetMs + 30_000}，配置 20000 时只等 50s；
     * 而云端（2 核）实测 vtb=20000 需 103s+、vtb=6000 需 53s → 每次必然超时。
     * 等待上限必须独立配置，不能跟着 vtb 一起缩。
     */
    private final long waitTimeoutMs;
    /** 临时工作目录根 */
    private final Path workDir;

    public DouyinLinkResolver(
            @Value("${yingju.reverse.chrome-bin:}") String chromeBin,
            @Value("${yingju.reverse.virtual-time-budget-ms:20000}") long virtualTimeBudgetMs,
            @Value("${yingju.reverse.wait-timeout-ms:150000}") long waitTimeoutMs,
            @Value("${yingju.reverse.work-dir:}") String workDir) {
        this.chromeBin = chromeBin == null || chromeBin.isBlank() ? autoDetectChrome() : chromeBin;
        this.virtualTimeBudgetMs = virtualTimeBudgetMs;
        this.waitTimeoutMs = waitTimeoutMs;
        this.workDir = (workDir == null || workDir.isBlank())
                ? Path.of(System.getProperty("java.io.tmpdir"), "yingju-reverse")
                : Path.of(workDir);
        log.info("[B6] DouyinLinkResolver chrome={} workDir={}", this.chromeBin, this.workDir);
    }

    /** 常见安装位置兜底（本地 Windows 优先，其次容器/Linux 的通用名） */
    private static String autoDetectChrome() {
        String[] candidates = {
                "C:/Program Files/Google/Chrome/Application/chrome.exe",
                "C:/Program Files (x86)/Google/Chrome/Application/chrome.exe",
                "C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe",
                "C:/Program Files/Microsoft/Edge/Application/msedge.exe",
                "/usr/bin/google-chrome",
                "/usr/bin/chromium",
                "/usr/bin/chromium-browser",
        };
        for (String c : candidates) {
            if (Files.isRegularFile(Path.of(c))) {
                return c;
            }
        }
        return "";
    }

    /** 解析产物：直链 + 元数据 + awemeId */
    public record Resolved(String awemeId, String title, String author, Long durationMs,
                           String videoUrl, String coverUrl, String rawDomHint) {
    }

    public boolean available() {
        return !chromeBin.isBlank() && Files.isRegularFile(Path.of(chromeBin));
    }

    /**
     * 分享文本/链接 → 直链 + 元数据。
     *
     * @param input 用户粘贴的原始分享文本（可含中文描述与短链）或直接是链接
     */
    public Resolved resolve(String input) throws IOException, InterruptedException {
        if (!available()) {
            throw new IllegalStateException("未找到可用的 Chrome/Edge（用于解析抖音页面），"
                    + "请在后端配置 yingju.reverse.chrome-bin");
        }
        String url = extractUrl(input);
        String awemeId = null;
        // ① 短链 → 302 Location → awemeId（纯 HTTP，不起浏览器）
        if (url.contains("v.douyin.com") || url.contains("douyin.com") && !url.contains("/video/")) {
            String loc = followRedirect(url);
            log.info("[B6] 短链 302 落点={}", abbreviate(loc, 140));
            awemeId = matchId(loc);
        }
        // ② 直链 / modal_id 兜底
        if (awemeId == null) {
            awemeId = matchId(url);
        }
        if (awemeId == null) {
            // [B6-fix2] 区分「链接本身不合法」与「短链被风控/已失效」，避免用户看到笼统错误。
            // 实测：失效短链的 302 目标就是首页（https://www.douyin.com），不带任何作品 ID。
            boolean shortLink = url.contains("v.douyin.com");
            throw new IllegalArgumentException(shortLink
                    ? "该抖音短链已失效或被平台风控（短链只跳回抖音首页，未带作品信息）。"
                            + "请在抖音 App 里重新分享复制一条新链接；"
                            + "或直接在浏览器打开该视频，粘贴 www.douyin.com/video/… 完整地址。"
                    : "未能从链接中识别抖音作品 ID（请确认是抖音分享链接）");
        }

        // ② 桌面页 dump-dom → 直链 + 标题 + 作者
        String pageUrl = "https://www.douyin.com/video/" + awemeId;
        String dom = dumpDom(pageUrl);
        List<String> srcs = new ArrayList<>();
        Matcher ms = RE_SOURCE.matcher(dom);
        while (ms.find()) {
            srcs.add(ms.group(1).replace("&amp;", "&"));
        }
        if (srcs.isEmpty()) {
            throw new IllegalStateException("页面未能返回视频直链（可能作品已删除/私密，或触发了风控验证）");
        }
        String title = firstGroup(RE_TITLE, dom);
        if (title != null) {
            title = title.replace(" - 抖音", "").trim();
        }
        String descMeta = firstGroup(RE_DESC_META, dom);
        String author = null;
        if (descMeta != null) {
            // 形如「<标题> - <作者>于20261007发布在抖音，已经收获了1.2万个喜欢…」
            Matcher am = Pattern.compile("-\\s*([^-]{1,32}?)于\\d{8}发布").matcher(descMeta);
            if (am.find()) {
                author = am.group(1).trim();
            }
        }
        Long durationMs = null;
        Matcher dm = Pattern.compile("duration[\"\\s:]+(\\d{4,7})").matcher(dom);
        if (dm.find()) {
            durationMs = Long.parseLong(dm.group(1));
        }
        log.info("[B6] 抖音解析成功 input={} awemeId={} title={} srcCount={}",
                abbreviate(url, 80), awemeId, title, srcs.size());
        return new Resolved(awemeId, title, author, durationMs, srcs.get(0), null, null);
    }

    /** 日志用：截断长 URL，避免刷屏（抖音短链/分享文案常超 200 字） */
    private static String abbreviate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max) + "…(len=" + s.length() + ")";
    }

    /**
     * 下载视频到本地临时文件。直链带签名会过期 → 调用方须在解析后立即下载。
     *
     * @return 落地的本地文件路径（位于 workDir 下，调用方负责删除）
     */
    public Path download(Resolved r, int maxMb) throws IOException, InterruptedException {
        Files.createDirectories(workDir);
        Path dest = workDir.resolve("dy_" + r.awemeId() + "_" + System.currentTimeMillis() + ".mp4");
        HttpClient http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(15))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
        HttpRequest req = HttpRequest.newBuilder(URI.create(r.videoUrl()))
                .timeout(Duration.ofMinutes(5))
                .header("User-Agent", DESKTOP_UA)
                .header("Referer", "https://www.douyin.com/")
                .GET()
                .build();
        HttpResponse<Path> res = http.send(req, HttpResponse.BodyHandlers.ofFile(dest));
        if (res.statusCode() < 200 || res.statusCode() >= 300) {
            Files.deleteIfExists(dest);
            throw new IOException("视频下载失败 HTTP " + res.statusCode());
        }
        long size = Files.size(dest);
        if (size == 0) {
            Files.deleteIfExists(dest);
            throw new IOException("视频下载为空");
        }
        if (size > (long) maxMb * 1024 * 1024) {
            Files.deleteIfExists(dest);
            throw new IOException("视频大小 " + (size / 1048576) + "MB 超过上限 " + maxMb + "MB");
        }
        log.info("[B6] 视频下载完成 {} ({} bytes)", dest, size);
        return dest;
    }

    /* ---------------- 内部工具 ---------------- */

    private String extractUrl(String input) {
        String s = input == null ? "" : input;
        Matcher m = RE_URL.matcher(s);
        if (m.find()) {
            return m.group(0).replaceAll("[，,。、）)]+$", "");
        }
        // [B6-fix2] 口令文案里链接可能不带协议头，兜一层
        Matcher b = RE_BARE.matcher(s);
        if (b.find()) {
            return "https://" + b.group(0).replaceAll("[，,。、）)]+$", "");
        }
        throw new IllegalArgumentException("没找到链接（请粘贴抖音分享文本或链接）");
    }

    /**
     * 手动跟 302（最多 {@value #MAX_HOPS} 跳），取最终 Location。
     * <p>抖音短链的跳转链实测可能是 {@code v.douyin.com → www.iesdouyin.com/share/video/{id}/}，
     * 也可能多夹一跳；自己遍历比 {@code HttpClient.Redirect} 更容易看到真实落点，
     * 也便于在「只跳回首页」时判定短链已失效。
     */
    private String followRedirect(String url) throws IOException, InterruptedException {
        HttpClient http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        String cur = url;
        String last = null;
        for (int hop = 0; hop < MAX_HOPS; hop++) {
            HttpRequest req = HttpRequest.newBuilder(URI.create(cur))
                    .timeout(Duration.ofSeconds(20))
                    .header("User-Agent", MOBILE_UA)
                    .GET()
                    .build();
            HttpResponse<Void> res = http.send(req, HttpResponse.BodyHandlers.discarding());
            String loc = res.headers().firstValue("location").orElse(null);
            if (loc == null || loc.isBlank()) {
                return last;
            }
            // 相对 Location 补全
            if (loc.startsWith("/")) {
                URI base = URI.create(cur);
                loc = base.getScheme() + "://" + base.getHost() + loc;
            }
            last = loc;
            // 已拿到作品 ID 就没必要继续跟
            if (RE_AWEME.matcher(loc).find() || RE_MODAL.matcher(loc).find()) {
                return loc;
            }
            // 只跳回首页 → 短链失效/被风控，立刻停下
            if (loc.replaceAll("/+$", "").equals(HOME_URL) || loc.contains("/error")) {
                return loc;
            }
            cur = loc;
        }
        return last;
    }

    /**
     * chrome --headless=new --dump-dom：渲染后拿 DOM（过 JS 挑战的关键）。
     *
     * <p><b>[B6-fix2 v2] 持久 profile + 锁文件清理，改动前必读：</b>
     * <ol>
     *   <li><b>持久 profile</b>：使用固定目录（非随机 UUID），这样 Chrome 的 cookie/缓存可以跨次复用。
     *       实测：冷 profile 首访抖音 ≈ 43s，热 profile（有 cookie）≈ 11s。cookie 是质的差别。
     *   <li><b>启动前删锁文件</b>：Chrome 崩溃/被强杀后会留下 {@code SingletonLock / SingletonCookie /
     *       lockfile}，下次启动时会卡在「唤醒已有实例」逻辑里永不返回。必须在 {@code ProcessBuilder.start()}
     *       之前删掉这些锁文件。
     *   <li><b>超时要杀进程树</b>：Chrome 是 multiprocess，{@code destroyForcibly()} 只杀父进程。
     *       渲染/GPU 子进程变孤儿常驻，通过 {@code ProcessHandle.descendants()} 全收掉。
     *   <li><b>重试一次</b>：锁清理后首次启动偶发仍卡住，重试（换一个新临时目录）通常能过。
     * </ol>
     */
    private String dumpDom(String pageUrl) throws IOException, InterruptedException {
        IOException lastErr = null;
        for (int attempt = 1; attempt <= 2; attempt++) {
            try {
                Path profile = (attempt == 1)
                        ? persistentProfile()
                        : workDir.resolve("chrome-profile-fallback");
                return dumpDomOnce(pageUrl, profile);
            } catch (IOException e) {
                lastErr = e;
                log.warn("[B6] dump-dom 第 {} 次失败：{}", attempt, e.getMessage());
            }
        }
        throw lastErr == null ? new IOException("解析页面失败") : lastErr;
    }

    private Path persistentProfile() {
        return workDir.resolve("chrome-profile");
    }

    private String dumpDomOnce(String pageUrl, Path profile) throws IOException, InterruptedException {
        Files.createDirectories(workDir);
        // [B6-fix2] 启动前删除锁文件，避免 Chrome 误判为「已有实例正在使用该 profile」
        deleteLockFiles(profile);
        List<String> cmd = List.of(
                chromeBin,
                "--headless=new",
                "--disable-gpu",
                "--no-sandbox",
                "--no-first-run",
                "--no-default-browser-check",
                "--disable-extensions",
                "--disable-background-networking",
                "--disable-sync",
                "--disable-dev-shm-usage",
                "--disable-blink-features=AutomationControlled",
                "--user-data-dir=" + profile.toAbsolutePath(),
                "--virtual-time-budget=" + virtualTimeBudgetMs,
                "--dump-dom",
                pageUrl);
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(false);
        Process p = pb.start();
        // 与 ffmpeg 同理：stdin 立即关，stdout/stderr 后台读空防缓冲阻塞
        try {
            p.getOutputStream().close();
        } catch (IOException ignored) {
        }
        StringBuilder out = new StringBuilder();
        Thread reader = new Thread(() -> {
            try (var in = p.getInputStream()) {
                out.append(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            } catch (IOException ignored) {
            }
        }, "chrome-dom-reader");
        reader.setDaemon(true);
        reader.start();
        Thread errDrain = new Thread(() -> {
            try (var in = p.getErrorStream()) {
                byte[] buf = new byte[4096];
                while (in.read(buf) != -1) { /* discard */ }
            } catch (IOException ignored) {
            }
        }, "chrome-err-drain");
        errDrain.setDaemon(true);
        errDrain.start();

        // [v246] 改用独立配置的等待上限，不再跟随 vtb 缩放（原 vtb+30000 在云端每次必超时）
        long waitMs = waitTimeoutMs;
        boolean done = p.waitFor(waitMs, TimeUnit.MILLISECONDS);
        if (!done) {
            killTree(p);
            // [v246] killTree 只发信号不回收 → 不 waitFor 会留下 <defunct> 僵尸（云端曾积到 79 个）
            p.waitFor(5, TimeUnit.SECONDS);
            throw new IOException("解析超时（" + waitMs + "ms）：抖音页面未在预期时间内渲染完成");
        }
        reader.join(5000);
        String dom = out.toString();
        if (dom.isBlank()) {
            throw new IOException("页面未返回内容（Chrome 退出码 " + p.exitValue() + "）");
        }
        return dom;
    }

    /**
     * [B6-fix2] 杀进程树。{@code destroyForcibly()} 只作用于直接子进程，
     * Chrome 的渲染/GPU 子进程会残留，必须连子孙一起收掉。
     */
    private static void killTree(Process p) {
        try {
            p.descendants().forEach(ProcessHandle::destroyForcibly);
        } catch (Exception ignored) {
        }
        try {
            p.destroyForcibly();
        } catch (Exception ignored) {
        }
    }

    /** 递归删除临时 profile（Chrome 退出后可能仍有个别文件被短暂占用，失败忽略） */
    private static void deleteQuietly(Path dir) {
        if (dir == null || !Files.exists(dir)) {
            return;
        }
        try (var walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(pth -> {
                try {
                    Files.deleteIfExists(pth);
                } catch (IOException ignored) {
                }
            });
        } catch (IOException ignored) {
        }
    }

    /**
     * [B6-fix2 v2] 启动 Chrome 前删除 profile 中的锁文件，
     * 避免上一次被强杀后残留的锁导致 Chrome 卡在「唤醒已有实例」。
     * 保留其他文件（cookie、cache）以复用加速后续请求。
     */
    private static void deleteLockFiles(Path profile) {
        String[] locks = {"SingletonLock", "SingletonCookie", "SingletonSocket", "lockfile"};
        for (String name : locks) {
            try {
                Files.deleteIfExists(profile.resolve(name));
            } catch (IOException ignored) {
            }
        }
    }

    private static String firstGroup(Pattern p, String text) {
        Matcher m = p.matcher(text);
        return m.find() ? m.group(1) : null;
    }

    /**
     * [B6-fix2] 从 URL 里抠作品 ID：先试 {@code /video/{id}}（短链 302 落点是
     * {@code www.iesdouyin.com/share/video/{id}/}），再试 {@code modal_id={id}}。
     *
     * <p>⚠️ 此方法是一次性求值，调用方**不要再对同一个 Matcher 二次 {@code find()}**
     * —— {@code find()} 是有状态的，第二次会从上次匹配位置之后继续找，
     * 导致 {@code m==null || !m.find()} 这种写法把已经找到的匹配白白丢掉。
     */
    private static String matchId(String text) {
        if (text == null) {
            return null;
        }
        Matcher m = RE_AWEME.matcher(text);
        if (m.find()) {
            return m.group(1);
        }
        Matcher mm = RE_MODAL.matcher(text);
        return mm.find() ? mm.group(1) : null;
    }

    /** 仅供测试/调试：把 DOM 落盘 */
    public void dumpForDebug(String dom, Path target) throws IOException {
        Files.writeString(target, dom, StandardCharsets.UTF_8);
    }

    /** 判断一个 JSON 串是否含 aweme_detail（旧 Playwright 路线留下的兼容位） */
    public static JsonNode tryParse(ObjectMapper om, String text) {
        try {
            return om.readTree(text);
        } catch (Exception e) {
            return null;
        }
    }
}
