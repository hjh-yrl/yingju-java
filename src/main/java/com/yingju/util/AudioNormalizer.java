package com.yingju.util;

import com.yingju.common.ApiException;
import org.springframework.web.multipart.MultipartFile;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

/**
 * [v236c] 音色参考音频的校验 / 规整。
 *
 * <p><b>为什么抽成公共类：</b>「一段可用的音色音频」有两个硬约束，且**两处上传入口必须同口径**：
 * <ul>
 *   <li>资产上传（{@code AssetService#uploadVoice}）：用户给自己的年龄段传音色；</li>
 *   <li>音色库上传（{@code VoicePresetService#uploadAudio}）：管理员维护系统音色。</li>
 * </ul>
 * 若两边各写一份，管理员传的音频可能超 5 秒而用户传的会被截断，上游对
 * {@code reference_audio} 的时长敏感 → 同一个音色在两条路径下表现不一致，很难查。
 *
 * <p><b>约束来源：</b>Seedance {@code reference_audio} 只取音色/声线，音频太短听不出音色、
 * 太长纯属浪费上行带宽与额度 → 下限 {@value #MIN_SECONDS} 秒、上限 {@value #MAX_SECONDS} 秒
 * （超限截前 5 秒并统一转 mp3）。时长读不到时按「不校验」放行，不阻断上传。
 */
public final class AudioNormalizer {

    /** 低于该时长拒绝：太短的片段听不出音色 */
    public static final double MIN_SECONDS = 2.0;
    /** 高于该时长截断：只取前 5 秒 */
    public static final double MAX_SECONDS = 5.0;

    private static final long MAX_BYTES = 20L * 1024 * 1024;
    private static final String EXT_RE = ".*\\.(mp3|wav|m4a|aac|ogg)$";

    private AudioNormalizer() {
    }

    /**
     * 规整结果。
     *
     * @param bytes           待上传的音频字节（超长时已截断并转 mp3）
     * @param ext             扩展名（无点）
     * @param contentType     对应 MIME
     * @param originalSeconds 原始时长（秒）；ffprobe 读不到时为 null
     * @param trimmed         是否发生过截断
     */
    public record Normalized(byte[] bytes, String ext, String contentType,
                             Double originalSeconds, boolean trimmed) {
    }

    /**
     * 校验并规整一段上传的音色音频。
     *
     * @param file       上传文件
     * @param ffprobeBin ffprobe 绝对路径
     * @param ffmpegBin  ffmpeg 绝对路径
     * @throws ApiException 格式不支持、体积超限、时长不足
     */
    public static Normalized normalize(MultipartFile file, String ffprobeBin, String ffmpegBin) {
        if (file == null || file.isEmpty()) {
            throw ApiException.badRequest("请选择要上传的音色音频");
        }
        String fname = (file.getOriginalFilename() == null ? "" : file.getOriginalFilename()).toLowerCase(Locale.ROOT);
        if (!fname.matches(EXT_RE)) {
            throw ApiException.badRequest("仅支持 mp3 / wav / m4a / aac / ogg 格式");
        }
        if (file.getSize() > MAX_BYTES) {
            throw ApiException.badRequest("音频大小超过 20MB 限制");
        }
        String ext = fname.substring(fname.lastIndexOf('.') + 1);
        String contentType = file.getContentType() == null ? "audio/mpeg" : file.getContentType();

        Path tmpIn = null;
        Path tmpOut = null;
        try {
            byte[] raw = file.getBytes();
            tmpIn = Files.createTempFile("voice_in_", "." + ext);
            Files.write(tmpIn, raw);
            Double dur = probeSeconds(ffprobeBin, tmpIn.toFile());
            if (dur != null && dur < MIN_SECONDS) {
                throw ApiException.badRequest(
                        String.format(Locale.ROOT, "音频只有 %.1f 秒，至少需要 %.0f 秒", dur, MIN_SECONDS));
            }
            if (dur == null || dur <= MAX_SECONDS) {
                return new Normalized(raw, ext, contentType, dur, false);
            }
            tmpOut = Files.createTempFile("voice_out_", ".mp3");
            if (!trimTo(tmpIn.toFile(), tmpOut.toFile(), ffmpegBin)) {
                /* 截断失败就按原样上传：宁可长一点也不让用户白传 */
                return new Normalized(raw, ext, contentType, dur, false);
            }
            return new Normalized(Files.readAllBytes(tmpOut), "mp3", "audio/mpeg", dur, true);
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            throw ApiException.badRequest("音频处理失败，请重试");
        } finally {
            quietDelete(tmpIn);
            quietDelete(tmpOut);
        }
    }

    /** ffprobe 量时长（秒）；读不到返回 null —— 按「不校验」处理 */
    private static Double probeSeconds(String ffprobeBin, File f) {
        try {
            FfmpegRunner.Result r = FfmpegRunner.run(ffprobeBin, List.of("-v", "error",
                    "-show_entries", "format=duration", "-of", "default=nw=1:nk=1",
                    f.getAbsolutePath()), 15);
            String out = r.output() == null ? "" : r.output().trim();
            int nl = out.indexOf('\n');
            String first = (nl > 0 ? out.substring(0, nl) : out).trim();
            return first.isEmpty() ? null : Double.parseDouble(first);
        } catch (Exception e) {
            return null;
        }
    }

    /** 截取前 5 秒并转 mp3；失败返回 false */
    private static boolean trimTo(File in, File out, String ffmpegBin) {
        try {
            FfmpegRunner.Result r = FfmpegRunner.run(ffmpegBin, List.of("-y", "-i", in.getAbsolutePath(),
                    "-t", "5", "-vn", "-acodec", "libmp3lame", "-q:a", "4", out.getAbsolutePath()), 60);
            return r.ok() && out.length() > 0;
        } catch (Exception e) {
            return false;
        }
    }

    private static void quietDelete(Path p) {
        if (p == null) {
            return;
        }
        try {
            Files.deleteIfExists(p);
        } catch (Exception ignored) {
            /* 临时文件清理失败无影响 */
        }
    }

    /** 供调用方生成日志用的时长文本（null 安全） */
    public static String secondsText(Double d) {
        return d == null ? "?" : String.format(Locale.ROOT, "%.1f", d);
    }
}
