package com.yingju.util;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

/**
 * [v236] ffmpeg 子进程调用工具。
 *
 * <p><b>为什么单独抽出来：</b>本类存在的唯一理由是规避一个**必然踩、且症状极难猜**的死锁。
 *
 * <p>🔴 <b>死锁成因（实测踩过一次，务必读懂再改）：</b>
 * <ol>
 *   <li>调用方普遍会写 {@code pb.redirectErrorStream(true)}，把 ffmpeg 的 stderr 合并进 stdout；</li>
 *   <li>ffmpeg 处理视频时会持续往该流打进度信息，很容易超过操作系统管道缓冲区（约 4KB）；</li>
 *   <li>若此时**没有人读取**这个流，ffmpeg 就阻塞在 write，而调用方阻塞在 {@code waitFor}；
 *       双方互等 → 永远不退出，最终只能撞满超时。</li>
 * </ol>
 * 症状是「日志里只有一句 ffmpeg 超时，没有任何其他线索」，而同样的命令在命令行手工执行
 * 只要 1 秒 —— 极易被误判为「ffmpeg 慢」而查错方向。
 *
 * <p>本类强制「先并发排空输出流，再 waitFor」，从结构上杜绝该问题。
 */
public final class FfmpegRunner {

    private FfmpegRunner() {
    }

    /** ffmpeg 执行结果。{@code output} 为合并后的 stdout+stderr，仅供报错时取线索。 */
    public record Result(int exitCode, String output) {
        public boolean ok() {
            return exitCode == 0;
        }
    }

    /**
     * 执行 ffmpeg，返回退出码与合并输出。
     *
     * @param bin        可执行文件路径
     * @param args       参数列表（不含 bin 自身）
     * @param timeoutSec 超时秒数，超时即 kill
     * @return 执行结果
     * @throws FfmpegException 启动失败、超时或读流异常
     */
    public static Result run(String bin, List<String> args, long timeoutSec) {
        /* [v287] 统一在这里校正可执行文件路径（见 MediaBin 类注释：云端就是被 Windows 默认值坑的）。
           配置指向的文件真实存在时（本地开发恒成立）原样返回 → 对现有行为零影响。 */
        String exe = MediaBin.resolve(bin);
        ProcessBuilder pb = new ProcessBuilder(buildCommand(exe, args));
        pb.redirectErrorStream(true);
        Process p;
        try {
            p = pb.start();
        } catch (IOException e) {
            throw new FfmpegException("ffmpeg 启动失败（" + exe + "）：" + e.getMessage(), -1);
        }

        /* 🔴 关键：必须**并发**排空输出流，否则见类注释里的死锁说明 */
        CompletableFuture<byte[]> drain = CompletableFuture.supplyAsync(() -> {
            try {
                return p.getInputStream().readAllBytes();
            } catch (Exception e) {
                return new byte[0];
            }
        });

        boolean finished;
        try {
            finished = p.waitFor(timeoutSec, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            p.destroyForcibly();
            throw new FfmpegException("ffmpeg 执行被中断", -1);
        }
        if (!finished) {
            p.destroyForcibly();
            throw new FfmpegException("ffmpeg 超时（" + timeoutSec + "s）", -2);
        }

        byte[] out;
        try {
            out = drain.get(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            out = new byte[0];
        } catch (ExecutionException | java.util.concurrent.TimeoutException e) {
            out = new byte[0];
        }
        return new Result(p.exitValue(), new String(out, StandardCharsets.UTF_8));
    }

    /** 拼成 {@code List}，便于参数里含空格（如 Windows 绝对路径）时正确转义由 ProcessBuilder 处理。 */
    private static List<String> buildCommand(String bin, List<String> args) {
        List<String> cmd = new java.util.ArrayList<>(args.size() + 1);
        cmd.add(bin);
        cmd.addAll(args);
        return cmd;
    }

    /** ffmpeg 执行失败。{@code exitCode} 为 -1/-2 时表示未能正常拿到退出码。 */
    public static class FfmpegException extends RuntimeException {
        private final int exitCode;

        public FfmpegException(String message, int exitCode) {
            super(message);
            this.exitCode = exitCode;
        }

        public int exitCode() {
            return exitCode;
        }
    }
}
