package com.yingju.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * [v283] 渲染任务后台驱动：心跳 → 孤儿回收 → 捞待执行任务。
 *
 * <p>为什么需要它：原来任务的推进完全靠前端轮询顺带触发，「用户关掉页面任务就停」。
 * 这里让服务自己每 10s 推一轮，前端轮询退化成纯粹的展示刷新，周期可以放宽。
 *
 * <p>多实例安全：三段都自带隔离条件——心跳只续自己 owner 的行；孤儿回收只看心跳超时的行
 * （心跳用 DB 时钟，不受实例间时钟偏差影响）；推进靠 CAS 认领，抢不到就跳过。
 */
@Slf4j
@Component
public class RenderDispatchJob {

    /** 每轮最多认领几个：执行器固定 2 线程，捞多了只是排队占内存 */
    private static final int MAX_START_PER_TICK = 2;

    private final RenderTaskClaimer claimer;
    private final RenderService renderService;

    public RenderDispatchJob(RenderTaskClaimer claimer, RenderService renderService) {
        this.claimer = claimer;
        this.renderService = renderService;
    }

    @Scheduled(fixedDelay = 10_000L, initialDelay = 20_000L)
    public void tick() {
        /* 三段各自 try：任何一段出错都不能影响另外两段，更不能让定时任务本身抛异常终止 */
        try {
            claimer.heartbeat();
        } catch (Exception e) {
            log.warn("[render-job] 心跳续期失败: {}", e.getMessage());
        }

        try {
            int reclaimed = claimer.reclaimOrphans();
            if (reclaimed > 0) {
                log.warn("[render-job] 回收孤儿渲染任务 {} 条（心跳超时，可能是进程被杀或反复重启）", reclaimed);
            }
        } catch (Exception e) {
            log.warn("[render-job] 孤儿回收失败: {}", e.getMessage());
        }

        try {
            int started = renderService.drivePending(MAX_START_PER_TICK);
            if (started > 0) {
                log.info("[render-job] 本轮启动 {} 个待执行渲染任务", started);
            }
        } catch (Exception e) {
            log.warn("[render-job] 推进待执行任务失败: {}", e.getMessage());
        }
    }

    /**
     * 每天 04:30 清理超过 24 小时的渲染临时目录。
     * 成功路径会自己删，但失败、被杀、以及加了唯一后缀的工作目录没人收，磁盘只涨不降。
     */
    @Scheduled(cron = "0 30 4 * * *")
    public void cleanStaleWorkDirs() {
        try {
            int removed = renderService.cleanStaleWorkDirs(24);
            if (removed > 0) {
                log.info("[render-job] 清理过期渲染临时目录 {} 个", removed);
            }
        } catch (Exception e) {
            log.warn("[render-job] 清理渲染临时目录失败: {}", e.getMessage());
        }
    }
}
