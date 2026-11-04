package com.yingju.service;

import com.yingju.common.ApiException;
import com.yingju.common.MediaFetch;
import com.yingju.util.MediaBin;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/**
 * [v222] 参考视频工作台后端能力：时间轴抽帧雪碧图 + 片段裁剪。
 *
 * 设计取舍：
 * · 源视频**直接交给 ffmpeg 当输入**（ffmpeg 原生支持 http/https），不再自己下载到临时文件 ——
 *   少一次全量 IO，且 -ss 前置可以让 ffmpeg 自己做 http seek，长视频也很快。
 * · 裁剪走**重编码**而不是 `-c copy`：copy 只能切在关键帧上，用户拖动到 7.3s 会实际切成 5.0s 或 9.8s，
 *   边界对不上（而参考视频对时长有 [2,15]s 硬约束，误差可能直接把合法的选区做成非法）。
 * · 复用成片渲染同一套二进制（本机 ./ffmpeg/bin，镜像 /usr/bin/ffmpeg），不新增依赖。
 */
@Slf4j
@Service
public class VideoEditService {

    /* 与 RenderService / AssetService 共用同一组配置键，避免两处各配一份导致「一个能用一个不能」 */
    @Value("${yingju.render.ffmpeg-bin:./ffmpeg/bin/ffmpeg.exe}")
    private String ffmpegBin;
    @Value("${yingju.render.ffprobe-bin:./ffmpeg/bin/ffprobe.exe}")
    private String ffprobeBin;

    /**
     * [v287] 启动时校正可执行文件路径（配置指向的文件存在则原样保留，见 {@link MediaBin}）。
     * <p>本类是**字段注入**，改不到构造器里，所以在 {@code @PostConstruct} 收口一次：
     * 后面 {@link #probeDurationSec}、缩略图、裁剪三处都直接拿字段拼命令，一处校正全覆盖。
     */
    @jakarta.annotation.PostConstruct
    void normalizeMediaBin() {
        ffmpegBin = MediaBin.resolve(ffmpegBin);
        ffprobeBin = MediaBin.resolve(ffprobeBin);
    }

    private static final int PROBE_TIMEOUT_SEC = 25;
    private static final int SPRITE_TIMEOUT_SEC = 120;
    private static final int TRIM_TIMEOUT_SEC = 240;
    /** 雪碧图每格高度（px）：时间轴条只有 ~56px 高，96 足够清晰且图不至于太大 */
    private static final int SPRITE_TILE_H = 96;
    /** 上限 32 格：前端按「轴条宽度 / 单格等比宽度」算格数（竖屏 9:16 约 32 格才能不被拉伸） */
    private static final int SPRITE_MAX_COUNT = 32;

    /** 时间轴数据：总时长 + 雪碧图 PNG 字节 */
    public record Timeline(double duration, int count, byte[] sprite) {}

    /** 裁剪结果：mp4 字节 + 实际时长 */
    public record Trim(byte[] mp4, double duration) {}

    /**
     * 仅取时长（秒）。
     *
     * <p>[v270] <b>先下载再探测</b>：ffmpeg/ffprobe 直接吃 http URL 会被云端 MinIO 返 403
     * （同一条 URL curl/JDK HttpClient 下载正常），表现为「点击裁剪按钮左下角提示探测视频时长失败」。
     * 统一走 {@link MediaFetch} 下到本地，再探本地文件。
     */
    public double probeDurationSec(String url) {
        java.nio.file.Path tmpDir = null;
        try {
            tmpDir = Files.createTempDirectory("yingju-probe-");
            File src = MediaFetch.fetchToLocal(url, tmpDir, "src" + MediaFetch.safeExt(url), "时长探测");
            return probeDurationSec(src);
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            log.warn("[v270] 探测视频时长失败 url={}: {}", url, e.getMessage());
            throw new ApiException(500, "探测视频时长失败：" + e.getMessage());
        } finally {
            deleteQuietly(tmpDir);
        }
    }

    /**
     * 探**已下载到本地**的视频时长；失败按 0 返回，由调用方决定是否报错。
     *
     * <p>[v286] 由 private 放开为 public：{@code NarrationController} 的 5 分钟硬规则要在
     * 「解析结果没给 durationMs」时用它对下载物兜底复核 —— 规则不能因为拿不到时长就失效。
     * 复用同一份 ffprobe 调用，不要再写第二份（本项目栽过「同一个判断写两份」的坑）。
     */
    public double probeDurationSec(File src) {
        String out = runCapture(List.of(ffprobeBin, "-v", "error", "-show_entries", "format=duration",
                "-of", "default=nw=1:nk=1", src.getAbsolutePath()), PROBE_TIMEOUT_SEC, "探测视频时长失败");
        for (String line : out.split("\\R")) {
            String t = line.trim();
            if (t.isEmpty()) continue;
            try {
                double d = Double.parseDouble(t);
                if (d > 0.01) return d;
            } catch (NumberFormatException ignore) {
                /* 非数字行（如 ffprobe 的 warning）继续看下一行 */
            }
        }
        return 0;
    }

    /**
     * 生成时间轴雪碧图：把整段均分成 count 格，横向拼成一张 PNG（前端直接 background-size:100% 铺满轴条）。
     * 抽帧用 fps=count/duration，一次进程搞定；不像逐格抽帧那样调 count 次 ffmpeg。
     */
    public Timeline buildTimeline(String url, int count) {
        int n = Math.max(4, Math.min(SPRITE_MAX_COUNT, count));
        java.nio.file.Path tmpDir = null;
        File out = null;
        try {
            /* [v270] 先下载再抽帧（原因同 probeDurationSec 顶部注释：ffmpeg 吃 URL 会 403） */
            tmpDir = Files.createTempDirectory("yingju-timeline-");
            File src = MediaFetch.fetchToLocal(url, tmpDir, "src" + MediaFetch.safeExt(url), "时间轴");
            double dur = probeDurationSec(src);
            if (dur <= 0.05) {
                throw ApiException.badRequest("无法读取该视频时长（源文件不可访问或格式不支持）");
            }
            out = Files.createTempFile("yingju-sprite-", ".png").toFile();
            String vf = String.format(Locale.ROOT,
                    "fps=%.6f,scale=-2:%d,tile=%dx1", n / dur, SPRITE_TILE_H, n);
            List<String> cmd = new ArrayList<>(List.of(ffmpegBin, "-y", "-i", src.getAbsolutePath(),
                    "-vf", vf, "-frames:v", "1", "-update", "1", out.getAbsolutePath()));
            runCapture(cmd, SPRITE_TIMEOUT_SEC, "生成时间轴缩略图失败");
            byte[] png = Files.readAllBytes(out.toPath());
            if (png.length == 0) throw new ApiException(500, "时间轴缩略图为空");
            return new Timeline(dur, n, png);
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            log.warn("[v270] 时间轴构建失败 url={}: {}", url, e.getMessage());
            throw new ApiException(500, "时间轴构建失败");
        } finally {
            if (out != null && out.exists()) //noinspection ResultOfMethodCallIgnored
                out.delete();
            deleteQuietly(tmpDir);
        }
    }

    /**
     * 裁剪 [start, end]（秒）→ 重编码后的 mp4。
     * 边界策略：end 越过源时长时**收敛到源时长**（不然该段输出 0 帧、上层拿到空文件）。
     */
    public Trim trim(String url, double start, double end) {
        java.nio.file.Path tmpDir = null;
        File out = null;
        try {
            /* [v270] 先下载再裁剪（原因同 probeDurationSec 顶部注释：ffmpeg 吃 URL 会 403） */
            tmpDir = Files.createTempDirectory("yingju-trim-");
            File src = MediaFetch.fetchToLocal(url, tmpDir, "src" + MediaFetch.safeExt(url), "裁剪");
            double dur = probeDurationSec(src);
            if (dur <= 0.05) {
                throw ApiException.badRequest("无法读取该视频时长（源文件不可访问或格式不支持）");
            }
            double s = Math.max(0, start);
            double e = Math.min(dur, end);
            if (s >= dur - 0.05) throw ApiException.badRequest("裁剪起点超出视频时长");
            if (e - s < 0.5) throw ApiException.badRequest("裁剪区间太短（不足 0.5 秒）");

            out = Files.createTempFile("yingju-trim-", ".mp4").toFile();
            List<String> cmd = new ArrayList<>(List.of(ffmpegBin, "-y",
                    "-ss", String.format(Locale.ROOT, "%.3f", s),
                    "-i", src.getAbsolutePath(),
                    "-t", String.format(Locale.ROOT, "%.3f", e - s),
                    /* 重编码：保证切点精确到帧（-c copy 只能切关键帧，误差可达数秒） */
                    "-c:v", "libx264", "-preset", "veryfast", "-crf", "20", "-pix_fmt", "yuv420p",
                    "-c:a", "aac", "-b:a", "128k",
                    "-movflags", "+faststart",
                    out.getAbsolutePath()));
            runCapture(cmd, TRIM_TIMEOUT_SEC, "裁剪视频失败");
            byte[] mp4 = Files.readAllBytes(out.toPath());
            if (mp4.length == 0) throw new ApiException(500, "裁剪结果为空");
            return new Trim(mp4, e - s);
        } catch (ApiException ex) {
            throw ex;
        } catch (Exception ex) {
            log.warn("[v270] 裁剪失败 url={} [{}~{}]: {}", url, start, end, ex.getMessage());
            throw new ApiException(500, "裁剪视频失败");
        } finally {
            if (out != null && out.exists()) //noinspection ResultOfMethodCallIgnored
                out.delete();
            deleteQuietly(tmpDir);
        }
    }

    /** 递归删掉「下载到本地的源文件」临时目录，失败不影响主流程 */
    private void deleteQuietly(java.nio.file.Path dir) {
        if (dir == null) return;
        try (var walk = Files.walk(dir)) {
            walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (Exception ignore) {
                    /* 清理失败不影响主流程 */
                }
            });
        } catch (Exception ignore) {
            /* 清理失败不影响主流程 */
        }
    }

    /** 跑一个 ffmpeg/ffprobe 命令，合并 stderr 一起返回（ffprobe 的时长走 stdout，ffmpeg 的报错走 stderr） */
    private String runCapture(List<String> cmd, int timeoutSec, String failMsg) {
        Process p = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            p = pb.start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (!p.waitFor(timeoutSec, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                log.warn("[v222] {} 超时 {}s：{}", failMsg, timeoutSec, String.join(" ", cmd));
                throw new ApiException(500, failMsg + "（处理超时）");
            }
            if (p.exitValue() != 0) {
                String tail = out.length() > 600 ? out.substring(out.length() - 600) : out;
                log.warn("[v222] {} exit={} cmd={} out={}", failMsg, p.exitValue(), String.join(" ", cmd), tail);
                throw new ApiException(500, failMsg);
            }
            return out;
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            log.warn("[v222] {} 调用异常：{}", failMsg, e.getMessage());
            throw new ApiException(500, failMsg);
        } finally {
            if (p != null && p.isAlive()) p.destroyForcibly();
        }
    }
}
