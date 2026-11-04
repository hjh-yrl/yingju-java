package com.yingju.pay;

import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * [v293] 支付补单任务：把「付了钱但没到账」的单捡回来。
 *
 * <p>为什么必须有这个任务，而不是只依赖平台回调：
 * epay 的异步通知按 <b>5 秒 / 15 秒 / 30 分 / 60 分 / 5 小时</b> 重试，共 5 次就永久停止。
 * 这 5 个时间点里只要服务恰好在重启、发版、或网络抖动，这笔钱就「收了但没给积分」，
 * 而且<b>平台不会再来通知</b>，只能靠人发现 —— 这是最容易积累客诉的地方。
 *
 * <p>节奏取 60 秒：一次 SELECT 最多 50 行，逐单查一次平台接口，成本可忽略；
 * 同时也不会因为过于频繁被平台限流。间隔可用 {@code yingju.pay.reconcile-interval-ms} 覆盖。
 */
@Slf4j
@Component
public class PayReconcileJob {

    private final PayService payService;

    public PayReconcileJob(PayService payService) {
        this.payService = payService;
    }

    @Scheduled(fixedDelayString = "${yingju.pay.reconcile-interval-ms:60000}",
               initialDelayString = "${yingju.pay.reconcile-initial-delay-ms:45000}")
    public void tick() {
        try {
            payService.reconcilePending();
        } catch (Exception e) {
            // 定时任务绝不能因为异常终止：抛出去 Spring 会取消后续调度
            log.warn("[pay-job] 补单任务异常：{}", e.toString());
        }
    }
}
