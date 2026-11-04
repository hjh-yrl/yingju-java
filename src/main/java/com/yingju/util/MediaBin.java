package com.yingju.util;

import lombok.extern.slf4j.Slf4j;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * [v287] ffmpeg / ffprobe 可执行文件定位 —— 把「配置里写的路径」校正成「这台机器上真的能跑的文件」。
 *
 * <p><b>为什么需要这个类（2026-10-30 云端真实事故）</b>：
 * 云端容器里 {@code yingju.render.ffmpeg-bin} 配的是 {@code /usr/bin/ffmpeg}，但配置**没生效**，
 * 程序吃到了 {@code application.yml} 的 Windows 默认值 {@code ./ffmpeg/bin/ffmpeg.exe}，
 * 于是跳舞复刻点一次生成就报「参考视频转 mp4 失败（已自动重试）」，重试 6 次全同因 ——
 * 用户被引导去「再点一次」，而那颗雷其实是环境问题，重试永远失败。
 *
 * <p>配置为什么没生效（比本次故障更值钱的一条判定）：镜像 ENTRYPOINT 是
 * {@code sh -c "exec java ..."}，Ubuntu 的 {@code /bin/sh} 是 <b>dash</b>，
 * <b>dash 在 exec 子进程时只保留「合法标识符」的环境变量，带点号的键名（{@code yingju.xxx.yyy}）
 * 会被静默丢弃</b>。实测：容器 Config.Env 24 条 → java 进程 {@code /proc/1/environ} 只有 22 条，
 * 缺的正好是全部点号键。所以部署侧改用 {@code YINGJU_RENDER_FFMPEG_BIN} 这类大写下划线名。
 *
 * <p>但「配置漏传」这件事以后一定还会发生（换机器、换镜像、别人接手部署），
 * 所以再加一道兜底：<b>配置指向的文件不存在时，自动按候选列表找同名的可执行文件</b>，
 * 让功能先能用，并在日志里明确告警「你配的那个不存在，我临时用了这个」。
 *
 * <p><b>对本地开发必须零影响</b>：只要配置的路径真实存在（Windows 下 {@code ./ffmpeg/bin/ffmpeg.exe}
 * 就是这个情况），{@link #resolve(String)} 原样返回，不做任何替换、不探测、不额外起进程。
 */
@Slf4j
public final class MediaBin {

    private MediaBin() {
    }

    /** resolve 结果缓存：同一个配置值只探测一次（含「探测失败」的结论，避免每次调用都扫盘） */
    private static final Map<String, String> CACHE = new ConcurrentHashMap<>();

    /** 裸命令名补充查找目录（PATH 之外常见的位置） */
    private static final List<String> EXTRA_DIRS = List.of("/usr/bin", "/usr/local/bin", "/opt/homebrew/bin", "/bin");

    /**
     * 把配置值校正成可执行的路径/命令名。
     *
     * @param configured 配置值（如 {@code ./ffmpeg/bin/ffmpeg.exe}、{@code /usr/bin/ffmpeg}、{@code ffmpeg}）
     * @return 这台机器上可用的路径；找不到替代时**原样返回**（让报错信息保留原始配置，方便排查）
     */
    public static String resolve(String configured) {
        if (configured == null || configured.isBlank()) {
            return configured;
        }
        String key = configured.trim();
        return CACHE.computeIfAbsent(key, MediaBin::pick);
    }

    private static String pick(String configured) {
        if (isUsable(configured)) {
            return configured;
        }
        String name = baseName(configured);
        for (String cand : candidates(name)) {
            if (isUsable(cand)) {
                /* 告警但不阻断：让功能先跑起来，同时把「配置有问题」这件事说清楚 */
                log.warn("[v287] 配置的可执行文件不存在，自动改用 {}（原配置：{}）。"
                        + "请修正配置，否则部署到其它机器仍会失效。", cand, configured);
                return cand;
            }
        }
        log.error("[v287] 找不到可用的 {}（配置：{}）。依赖它的功能会报「启动失败 / No such file or directory」。",
                name, configured);
        return configured;
    }

    /** 探测可执行文件是否可用：绝对/相对路径看文件是否存在且可执行；裸命令名查 PATH 与常见目录 */
    static boolean isUsable(String bin) {
        if (bin == null || bin.isBlank()) {
            return false;
        }
        String b = bin.trim();
        if (b.indexOf('/') >= 0 || b.indexOf('\\') >= 0) {
            Path p = Paths.get(b);
            return Files.isRegularFile(p) && Files.isExecutable(p);
        }
        /* 裸命令名（Linux 常见写法，交给 ProcessBuilder 走 PATH 解析）*/
        for (String dir : pathDirs()) {
            for (String suffix : suffixes()) {
                Path p = Paths.get(dir, b + suffix);
                if (Files.isRegularFile(p) && Files.isExecutable(p)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * 启动自检用：真的执行一次 {@code -version}，返回首行版本号。
     * <p>只用于启动日志，不参与正常调用路径（正常调用不得因为自检多起一次进程）。
     *
     * @return 形如 {@code ffmpeg version 8.0.1 ...}；不可用时返回 {@code null}
     */
    public static String describe(String bin) {
        String resolved = resolve(bin);
        try {
            FfmpegRunner.Result r = FfmpegRunner.run(resolved, List.of("-version"), 10);
            if (!r.ok() || r.output() == null) {
                return null;
            }
            String first = r.output().split("\\R", 2)[0].trim();
            return first.isEmpty() ? null : first;
        } catch (Exception e) {
            return null;
        }
    }

    /** {@code ./ffmpeg/bin/ffmpeg.exe} → {@code ffmpeg}；{@code /usr/bin/ffprobe} → {@code ffprobe} */
    private static String baseName(String bin) {
        String s = bin.trim().replace('\\', '/');
        int slash = s.lastIndexOf('/');
        if (slash >= 0) {
            s = s.substring(slash + 1);
        }
        if (s.toLowerCase(java.util.Locale.ROOT).endsWith(".exe")) {
            s = s.substring(0, s.length() - 4);
        }
        return s.isEmpty() ? "ffmpeg" : s;
    }

    /** 候选路径：裸命令名（走 PATH）→ 常见目录 → 本机随包目录（与原配置同源的 Windows 布局） */
    private static List<String> candidates(String name) {
        List<String> out = new ArrayList<>();
        out.add(name);
        for (String dir : EXTRA_DIRS) {
            out.add(dir + "/" + name);
        }
        out.add("./ffmpeg/bin/" + name);
        out.add("./ffmpeg/bin/" + name + ".exe");
        return out;
    }

    private static List<String> pathDirs() {
        List<String> dirs = new ArrayList<>();
        String path = System.getenv("PATH");
        if (path != null && !path.isBlank()) {
            for (String d : path.split(File.pathSeparator)) {
                if (!d.isBlank()) {
                    dirs.add(d);
                }
            }
        }
        dirs.addAll(EXTRA_DIRS);
        return dirs;
    }

    /** Windows 下裸命令名需要试 .exe/.bat；其它平台只有原名 */
    private static List<String> suffixes() {
        String os = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT);
        return os.contains("win") ? List.of("", ".exe", ".cmd", ".bat") : List.of("");
    }
}
