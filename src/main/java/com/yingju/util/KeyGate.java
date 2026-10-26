package com.yingju.util;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * key 维度并发门闩（对齐线上 withKeyGate）：
 *  - 同一 key（上游账号/provider.api_key）限制并发数，防上游 429 雪崩；
 *  - 同 key 相邻请求最小间隔（可配，0 = 不限速）；
 *  - 等待而非拒绝；不同 key 完全并行。
 * 线程安全性：计数挂在 ConcurrentHashMap 上，等待时释放线程，不占连接。
 *
 * <p>[v162e-4] 🔴 重大修正：原实现**硬编码「同 key 并发 ≤1」**（用 CompletableFuture 链把同 key
 * 请求强制排成一队），这是「资产生成看起来是串行」的真凶。实测证据（task 870a2c2f，4 张图）：
 * <pre>
 *   图 1 白色酒壶   start=14:22:15.491  dur=39.7s
 *   图 2 猫耳少女   start=14:22:15.491  dur=69.7s   → 真实上游耗时 = 69.7-39.7 = 30.0s
 *   图 3 飞剑月夜   start=14:22:15.494  dur=124.8s  → 真实上游耗时 = 124.8-69.7 = 55.1s
 *   图 4 粉色飞剑   start=14:24:26.940  dur=27.1s   （第二批量）
 * </pre>
 * 前三张**同一时刻起跑**（14:22:15.49x），耗时却呈 **39.7 → 69.7 → 124.8 的累加**，
 * 说明请求并行提交、但在 KeyGate 处被排成一队逐个出网——上游真实合计只需 ~125s，
 * 用户却等了 125s 才看到第三张，观感就是「一张一张慢慢刷」。
 * ⚠️ 所以「把 imageExecutor 线程池从 3 调到 20」**不解决问题**：线程池只是提交侧，
 * 真正卡住并发的闸门在本类。两处必须同时放开。
 *
 * <p>并发数由后台配置驱动（sys_configs: provider.key.concurrency / provider.key.minGapMs），
 * 见 {@link #configure(int, long)}；未配置时用下面的默认值。
 */
public final class KeyGate {

    /** [v162e-4] 同 key 最小间隔默认值。原为 200ms 硬编码；现默认 0（不限速）——
     *  限速的初衷是防同 key 并发风暴，但放开并发后限速反而成了新的串行瓶颈。
     *  若上游出现 429，管理员可在后台把它调回 200~500。 */
    private static final long DEFAULT_MIN_GAP_MS = 0;
    /** [v162e-4] 同 key 并发上限默认值（≤0 表示不限并发）。原为 1（硬串行）。 */
    private static final int DEFAULT_MAX_CONCURRENT = 10;

    private static volatile int maxConcurrent = DEFAULT_MAX_CONCURRENT;
    private static volatile long minGapMs = DEFAULT_MIN_GAP_MS;

    /** key -> 并发许可。maxConcurrent 变更时整表重建（旧信号量在释放后被回收）。 */
    private static final Map<String, Semaphore> SEMS = new ConcurrentHashMap<>();
    private static final Map<String, AtomicLong> LAST_AT = new ConcurrentHashMap<>();

    private KeyGate() {
    }

    /** [v162e-4] 后台运行时调整并发策略。concurrent ≤ 0 = 不限并发；gapMs ≤ 0 = 不限速。 */
    public static void configure(int concurrent, long gapMs) {
        maxConcurrent = concurrent;
        minGapMs = gapMs;
        SEMS.clear();
    }

    /** 当前生效的同 key 并发上限（供诊断接口/日志展示）。 */
    public static int currentMaxConcurrent() {
        return maxConcurrent;
    }

    /** 当前生效的同 key 最小间隔毫秒。 */
    public static long currentMinGapMs() {
        return minGapMs;
    }

    public static <T> T run(String key, Supplier<T> fn) {
        String k = (key == null || key.isBlank()) ? "anonymous" : key;
        int limit = maxConcurrent;
        Semaphore sem = limit <= 0 ? null : SEMS.computeIfAbsent(k, x -> new Semaphore(limit));
        if (sem != null) {
            sem.acquireUninterruptibly();
        }
        try {
            long gap = minGapMs;
            if (gap > 0) {
                AtomicLong last = LAST_AT.computeIfAbsent(k, x -> new AtomicLong(0));
                long wait = gap - (System.currentTimeMillis() - last.get());
                if (wait > 0) {
                    try {
                        Thread.sleep(wait);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                last.set(System.currentTimeMillis());
            }
            return fn.get();
        } finally {
            if (sem != null) {
                sem.release();
            }
        }
    }
}
