package com.yingju.service;

import com.yingju.common.ApiException;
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
            File out = tmpDir.resolve("muted.mp4").toFile();
            /* -an：🔴 核心动作，剥掉音轨（这是本需求的「重点」）
               -t：裁切到目标秒数
               -c:v libx264 -pix_fmt yuv420p：上游兼容性最好的组合
               -movflags +faststart：moov 前置，上游拉流做渐进式解析更稳 */
            FfmpegRunner.Result r = FfmpegRunner.run(ffmpegBin, List.of(
                    "-y", "-i", videoUrl,
                    "-t", String.valueOf(cut),
                    "-an",
                    "-c:v", "libx264", "-preset", "veryfast", "-crf", "23",
                    "-pix_fmt", "yuv420p",
                    "-movflags", "+faststart",
                    out.getAbsolutePath()), 300);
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
