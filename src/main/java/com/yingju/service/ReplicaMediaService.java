package com.yingju.service;

import com.yingju.common.ApiException;
import com.yingju.common.MediaFetch;
import com.yingju.storage.StorageService;
import com.yingju.util.FfmpegRunner;
import com.yingju.util.Secure;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

/**
 * [v236] 视频复刻：参考视频预处理（**去原声** + 裁时长 + 转码）。
 *
 * <p><b>用户诉求（原话）：</b>
 * <ul>
 *   <li>「要把参考视频也要会传上去，而且要几分钟的视频，中间怎么处理，你看着办」</li>
 *   <li>「自动消除参考视频的原声这个我要求，这个是重点」</li>
 *   <li>「参考视频的音频去掉，理解了吗，这个是重点」</li>
 *   <li>「可以识别参考视频的文案，但是参考视频的声音就不要了」</li>
 * </ul>
 *
 * <p><b>为什么必须去原声（这条是全部需求里最关键的一环）：</b>
 * 火山 Seedance 官方明确：多模态参考生视频的素材权重序为
 * {@code video clips > audio clips > image set}，且「模型优先匹配参考视频的原声内容，
 * 覆盖用户音频生成需求」。也就是说 —— <b>只要参考视频带着原音轨，
 * 用户挂在资产上的音色参考（reference_audio）就会被原声压制</b>，
 * 表现为「我在提示词框换了音色，生成出来还是原来的声音」。
 *
 * <p>这个现象在本项目里已被完整取证（DB 查配音资产 → 后端日志确认音色已注入 →
 * 查实际 Ark 报文 → ffprobe 确认参考视频带 aac 音轨），所以：
 * <b>去原声不是优化项，而是让音色功能生效的前提。</b>
 *
 * <p><b>处理策略：</b>
 * <ol>
 *   <li>裁到 ≤{@value #MAX_REF_SEC} 秒（官方单段上限 [2,15]s）；超长只取前 15s；
 *       时长不足 2s 直接拒绝（上游会报错，不如早失败给明确提示）；</li>
 *   <li>{@code -an} 剥掉音轨 —— 本类的核心动作；</li>
 *   <li>转 h264 + yuv420p（上游兼容性最好的组合，且体积可控）；</li>
 *   <li>转存到对象存储，返回新的公网 URL。</li>
 * </ol>
 *
 * <p><b>为什么要转存而不是原地改：</b>参考视频的原始 URL 在用户侧还有用（播放预览、
 * 提取台词）。去原声版本是「送给上游的副本」，不能污染原文件。
 */
@Slf4j
@Service
public class ReplicaMediaService {

    /** 官方单段参考视频上限（秒）。 */
    public static final int MAX_REF_SEC = 15;
    /** 官方单段参考视频下限（秒）。 */
    public static final int MIN_REF_SEC = 2;

    private final StorageService storage;

    /**
     * [v269-修] 取远端视频用的 HTTP 栈。
     *
     * <p><b>为什么不让 ffmpeg 自己去下载</b>（这是本轮事故的进一步修复）：
     * 2026-10-27 连续两次真实生成里，ffmpeg 对云端 MinIO 的 GET 都收到
     * {@code 403 Forbidden (access denied)}，而**同一时刻、同一条 URL**：
     * <ul>
     *   <li>用 curl 拉 → 200，3.29MB 全下完；</li>
     *   <li>用 JDK HttpClient（后端自己的栈，上传走的就是它）→ 200，3.29MB；</li>
     *   <li>几分钟后再用 ffmpeg 拉同一条 URL → 也 200。</li>
     * </ul>
     * 既然我们的 HTTP 栈是确定可用的，就不该把「能不能下载」这件事交给 ffmpeg 的 HTTP 客户端：
     * 先自己下到本地临时文件，再让 ffmpeg 处理本地文件。
     *
     * <p>[v270] 下载逻辑已抽到 {@link com.yingju.common.MediaFetch}（VideoEditService 的时间轴/裁剪
     * 也要用同一套），这里不再各留一份实现。
     */

    @Value("${yingju.render.ffmpeg-bin:./ffmpeg/bin/ffmpeg.exe}")
    private String ffmpegBin;

    /**
     * 去原声结果缓存：原 URL → 处理后的 URL。
     *
     * <p>为什么要缓存：用户点一次生成后可能重试、或同一分镜反复生成，
     * 每次都重新下载 + 转码 12MB 视频纯属浪费。键用「原 URL + 裁切时长」，
     * 因为同一原视频在 15s / 6s 两种裁切下产物不同。
     */
    private final ConcurrentHashMap<String, String> mutedCache = new ConcurrentHashMap<>();

    /** [v268] 音轨分离缓存：原视频 URL → 音轨 URL（`""` = 该视频确实没有音轨，别反复试） */
    private final ConcurrentHashMap<String, String> audioCache = new ConcurrentHashMap<>();
    /** [v268] 音轨回合成缓存：`成片URL#音轨URL` → 带声音的成片 URL（重试/重复轮询不重复转码） */
    private final ConcurrentHashMap<String, String> muxCache = new ConcurrentHashMap<>();

    public ReplicaMediaService(StorageService storage) {
        this.storage = storage;
    }

    /**
     * 生成「去掉原声」的参考视频副本。
     *
     * @param videoUrl    原始参考视频公网 URL
     * @param targetSec   目标时长（秒）；&lt;=0 或超过上限时按上限裁切
     * @param durationSec 原视频时长（秒），用于下限校验；未知传 0 表示跳过校验
     * @return 去原声后的公网 URL
     */
    public String muteReferenceVideo(String videoUrl, double targetSec, double durationSec) {
        if (videoUrl == null || videoUrl.isBlank()) {
            throw ApiException.badRequest("缺少参考视频地址");
        }
        /* 时长下限校验：官方要求单段 ≥2s，太短的直接拒（上游会报参数错，早失败更友好） */
        if (durationSec > 0 && durationSec < MIN_REF_SEC) {
            throw ApiException.badRequest("参考视频时长不足 " + MIN_REF_SEC + " 秒，无法用于视频复刻");
        }

        /* 裁切时长：用户填的优先，但不得超过官方上限 */
        double cut = targetSec > 0 ? Math.min(targetSec, MAX_REF_SEC) : MAX_REF_SEC;
        String cacheKey = videoUrl.trim() + "#" + cut;
        String cached = mutedCache.get(cacheKey);
        if (cached != null) {
            log.info("[v236-replica] 命中去原声缓存 cut={}s → {}", cut, cached);
            return cached;
        }

        Path tmpDir = null;
        try {
            tmpDir = Files.createTempDirectory("yingju-replica-");
            /* [v269-修] 先自己下载到本地（见 fetchToLocal 注释），再让 ffmpeg 处理本地文件 */
            File src = MediaFetch.fetchToLocal(videoUrl, tmpDir, "src" + MediaFetch.safeExt(videoUrl), "参考视频去原声");
            File out = tmpDir.resolve("muted.mp4").toFile();
            /* -an：🔴 核心动作，剥掉音轨（这是本需求的「重点」）
               -t：裁切到目标秒数
               -c:v libx264 -pix_fmt yuv420p：上游兼容性最好的组合（顺带把浏览器的 webm/VP8 转成 mp4）
               -movflags +faststart：moov 前置，上游拉流做渐进式解析更稳 */
            FfmpegRunner.Result r = runWithRetry(List.of(
                    "-y", "-i", src.getAbsolutePath(),
                    "-t", String.valueOf(cut),
                    "-an",
                    "-c:v", "libx264", "-preset", "veryfast", "-crf", "23",
                    "-pix_fmt", "yuv420p",
                    "-movflags", "+faststart",
                    out.getAbsolutePath()), 300, "参考视频去原声/转 mp4");
            if (!r.ok() || !out.exists() || out.length() == 0) {
                throw new ApiException(500, "参考视频去原声失败："
                        + trim(r.output()) + "（ffmpeg 退出码 " + r.exitCode() + "）");
            }

            String path = "videos/replica/" + Secure.uuid() + "_muted.mp4";
            String url = storage.put(path, Files.readAllBytes(out.toPath()), "video/mp4");
            mutedCache.put(cacheKey, url);
            log.info("[v236-replica] 参考视频已去原声并转存：cut={}s {}KB → {}",
                    cut, out.length() / 1024, url);
            return url;
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            throw new ApiException(500, "参考视频去原声失败：" + e.getMessage());
        } finally {
            deleteQuietly(tmpDir);
        }
    }

    private static String trim(String s) {
        if (s == null || s.isBlank()) {
            return "无 ffmpeg 输出";
        }
        String t = s.trim();
        return t.length() <= 300 ? t : t.substring(t.length() - 300);
    }

    /**
     * [v269-修] 执行 ffmpeg，**偶发失败自动重试一次**。
     *
     * <p><b>为什么必须重试（实测证据）</b>：2026-10-27 16:49:40 一次真实生成里，
     * 抽取音轨和去原声两处 ffmpeg 同时报 {@code Server returned 403 Forbidden}，
     * 而 5 分钟后在命令行用**完全相同的 URL 和参数**执行却成功 ——
     * 云端 MinIO 会瞬时拒绝匿名 GET（并发/策略缓存抖动都可能有）。
     *
     * <p>不重试的代价极大：转码失败会让调用方走回落，而复刻模式的回落一旦处理不当
     * 就会把 webm 原样发给火山 Ark → {@code 400 content[2] video format ... not valid}，
     * 用户看到的是「生成失败」，真实原因却是几秒钟的网络抖动。
     *
     * <p>只对**看起来像瞬时的**错误重试（403/429/5xx/连接被重置/读取超时）；
     * 语法错、字体缺失这类确定性错误重试毫无意义，直接返回。
     */
    private FfmpegRunner.Result runWithRetry(List<String> args, long timeoutSec, String what) {
        FfmpegRunner.Result r = FfmpegRunner.run(ffmpegBin, args, timeoutSec);
        if (r.ok() || !looksTransient(r.output())) {
            return r;
        }
        log.warn("[v269] {} 偶发失败（退出码 {}），200ms 后重试一次：{}", what, r.exitCode(), trim(r.output()));
        try {
            Thread.sleep(200);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return r;
        }
        return FfmpegRunner.run(ffmpegBin, args, timeoutSec);
    }

    /** 判断 ffmpeg 失败是否可能由瞬时网络/服务端问题引起 */
    private static boolean looksTransient(String output) {        if (output == null || output.isBlank()) {
            return false;
        }
        String o = output.toLowerCase(java.util.Locale.ROOT);
        return o.contains("403") || o.contains("429") || o.contains("500") || o.contains("502")
                || o.contains("503") || o.contains("504")
                || o.contains("connection reset") || o.contains("connection refused")
                || o.contains("timed out") || o.contains("error opening input")
                || o.contains("error opening input file");
    }

    /* ==================== [v268] 音轨分离 / 回合成 ==================== */

    /**
     * [v268] 把参考视频的**音轨单独抽出来**存一份，供成片生成之后再合成回去。
     *
     * <p><b>为什么需要这一步（用户原话）：</b>「保留音乐这个开关，因为你渲染成深度动捕视频
     * 上传是没有声音，只能在上传视频的前期就把音轨分离，然后生成完视频之后再把音轨合成回去，
     * 这些操作都要在后台完成，不能让用户操作」。
     *
     * <p><b>不能用 {@link #muteReferenceVideo} 的产物取音频</b>：那条链路的产物是 {@code -an}
     * 之后的，音轨已经没了。所以必须在**下发给上游之前**、从**原始参考视频**上抽。
     *
     * <p>抽不出来不是错误路径而是常态之一（用户上传的视频本来就没声音）→ 返回 {@code ""}，
     * 由调用方按「没有可回合成的音轨」处理，绝不因此阻断生成。
     *
     * @param videoUrl 原始参考视频公网 URL
     * @return 音轨文件公网 URL；源视频无音轨 / 解析失败时返回空串
     */
    public String extractAudioTrack(String videoUrl) {
        if (videoUrl == null || videoUrl.isBlank()) {
            return "";
        }
        String cached = audioCache.get(videoUrl.trim());
        if (cached != null) {
            log.info("[v268] 命中音轨分离缓存 → {}", cached);
            return cached;
        }
        Path tmpDir = null;
        try {
            tmpDir = Files.createTempDirectory("yingju-audio-");
            /* [v269-修] 同上：先下载再抽，不让 ffmpeg 走网络 */
            File src = MediaFetch.fetchToLocal(videoUrl, tmpDir, "src" + MediaFetch.safeExt(videoUrl), "参考视频音轨分离");
            File out = tmpDir.resolve("track.m4a").toFile();
            /* -vn：只留音频；-c:a aac：统一重编码成 AAC（源可能是 mp3/opus，直接 copy 进 mp4 容器会失败）
               -b:a 128k：15 秒音轨体积可忽略，不必为省几百 KB 冒编码兼容风险 */
            FfmpegRunner.Result r = runWithRetry(List.of(
                    "-y", "-i", src.getAbsolutePath(),
                    "-vn",
                    "-c:a", "aac", "-b:a", "128k",
                    out.getAbsolutePath()), 180, "参考视频音轨分离");
            if (!r.ok() || !out.exists() || out.length() == 0) {
                log.info("[v268] 参考视频无音轨或抽取失败（按「无需回合成」处理）url={} : {}", videoUrl, trim(r.output()));
                audioCache.put(videoUrl.trim(), "");
                return "";
            }
            String path = "videos/replica/" + Secure.uuid() + "_audio.m4a";
            String url = storage.put(path, Files.readAllBytes(out.toPath()), "audio/mp4");
            audioCache.put(videoUrl.trim(), url);
            log.info("[v268] 参考视频音轨已分离：{}KB → {}", out.length() / 1024, url);
            return url;
        } catch (Exception e) {
            log.warn("[v268] 参考视频音轨分离异常（按「无需回合成」处理）url={}: {}", videoUrl, e.toString());
            return "";
        } finally {
            deleteQuietly(tmpDir);
        }
    }

    /**
     * [v268] 把音轨合成回成片，产出**带声音的最终视频**。
     *
     * <p>口径：
     * <ul>
     *   <li>视频流 {@code copy}（不重编码，画质零损失、耗时只有几秒）；</li>
     *   <li>音轨转 AAC；{@code -shortest} 保证音轨比画面长时不会把成片拉长；</li>
     *   <li>合成失败**不能牺牲成片** → 原样返回视频 URL，只记 warn。
     *       用户拿到的宁可是一条没声音的片子，也不能因为回合成挂了而丢片。</li>
     * </ul>
     *
     * @param videoUrl 已落库的成片 URL（无音轨）
     * @param audioUrl {@link #extractAudioTrack} 返回的音轨 URL
     * @return 带声音的新成片 URL；失败时返回入参 {@code videoUrl}
     */
    public String muxAudioBack(String videoUrl, String audioUrl) {
        if (videoUrl == null || videoUrl.isBlank() || audioUrl == null || audioUrl.isBlank()) {
            return videoUrl;
        }
        String cacheKey = videoUrl.trim() + "#" + audioUrl.trim();
        String cached = muxCache.get(cacheKey);
        if (cached != null) {
            log.info("[v268] 命中音轨回合成缓存 → {}", cached);
            return cached;
        }
        Path tmpDir = null;
        try {
            tmpDir = Files.createTempDirectory("yingju-mux-");
            /* [v269-修] 两路都先落到本地：成片 + 音轨 */
            File srcVideo = MediaFetch.fetchToLocal(videoUrl, tmpDir, "video" + MediaFetch.safeExt(videoUrl), "成片音轨回合成(成片)");
            File srcAudio = MediaFetch.fetchToLocal(audioUrl, tmpDir, "audio.m4a", "成片音轨回合成(音轨)");
            File out = tmpDir.resolve("withaudio.mp4").toFile();
            FfmpegRunner.Result r = runWithRetry(List.of(
                    "-y",
                    "-i", srcVideo.getAbsolutePath(),
                    "-i", srcAudio.getAbsolutePath(),
                    "-map", "0:v:0",      /* 只取成片的视频流，避免把成片原有音轨重复带进去 */
                    "-map", "1:a:0",
                    "-c:v", "copy",
                    "-c:a", "aac", "-b:a", "128k",
                    "-shortest",
                    "-movflags", "+faststart",
                    out.getAbsolutePath()), 300, "成片音轨回合成");
            if (!r.ok() || !out.exists() || out.length() == 0) {
                log.warn("[v268] 音轨回合成失败，保留无声成片 url={} : {}", videoUrl, trim(r.output()));
                return videoUrl;
            }
            String path = "videos/replica/" + Secure.uuid() + "_withaudio.mp4";
            String url = storage.put(path, Files.readAllBytes(out.toPath()), "video/mp4");
            muxCache.put(cacheKey, url);
            log.info("[v268] 音轨已合成回成片：{}KB → {}", out.length() / 1024, url);
            return url;
        } catch (Exception e) {
            log.warn("[v268] 音轨回合成异常，保留无声成片 url={}: {}", videoUrl, e.toString());
            return videoUrl;
        } finally {
            deleteQuietly(tmpDir);
        }
    }

    private void deleteQuietly(Path dir) {
        if (dir == null) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (Exception ignored) {
                    /* 单个文件删不掉不阻断 */
                }
            });
        } catch (Exception e) {
            log.warn("[v236-replica] 清理临时目录失败 {}：{}", dir, e.toString());
        }
    }
}
