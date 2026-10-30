package com.yingju.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.yingju.entity.RenderOutput;
import com.yingju.mapper.RenderOutputMapper;
import com.yingju.util.Secure;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.net.InetAddress;
import java.util.Date;
import java.util.List;

/**
 * [v283] 渲染任务的调度权：从「进程内 Set」搬到数据库。
 *
 * <p>为什么必须搬：
 * <ul>
 *   <li>原 {@code renderInFlight} 是进程内 Set，服务重启即清空 →
 *       {@code render_outputs} 里 {@code status='rendering'} 的行再也没人碰，永久卡死；</li>
 *   <li>多实例时每个实例各有一份 Set，A 不知道 B 在跑同一集，会并行渲染同一个项目；</li>
 *   <li>进程被 kill 时无法区分「真的在跑」和「已经死了」。</li>
 * </ul>
 *
 * <p>现在的状态机：{@code pending} --CAS 认领--> {@code rendering}（带 owner + 心跳）--> {@code done/failed}。
 * 心跳超过 {@link #HEARTBEAT_TIMEOUT_SECONDS} 未更新即视为孤儿，重置回 pending 重新执行；
 * 被回收超过 {@link #MAX_RETRY} 次则置 failed，避免服务反复重启导致无限重试。
 *
 * <p>⚠️ 刻意**不做**「启动时把自己名下的 rendering 全清」：
 * 实例标识含 PID 与随机串，每次启动都不同，本来就不可能有自己名下的历史行；
 * 而按 owner 无差别清库会误伤多实例中另一台正在跑的任务。
 * 恢复完全交给心跳超时判定——「存疑即当它不是孤儿」。
 */
@Slf4j
@Service
public class RenderTaskClaimer {

    /** 心跳周期 10s，超时阈值给 6 个周期余量，避免 GC/系统卡顿误判 */
    public static final int HEARTBEAT_TIMEOUT_SECONDS = 60;
    /** 被回收后最多重跑几次 */
    public static final int MAX_RETRY = 3;

    /** 实例标识：主机名 + PID + 随机串，进程重启必然变化 → 旧 owner 的行天然是孤儿 */
    private static final String INSTANCE = buildInstanceId();

    private final RenderOutputMapper outputMapper;

    public RenderTaskClaimer(RenderOutputMapper outputMapper) {
        this.outputMapper = outputMapper;
        log.info("[render-claim] 实例标识={}", INSTANCE);
    }

    public static String instance() {
        return INSTANCE;
    }

    private static String buildInstanceId() {
        String host;
        try {
            host = InetAddress.getLocalHost().getHostName();
        } catch (Exception e) {
            host = "unknown";
        }
        long pid;
        try {
            pid = ProcessHandle.current().pid();
        } catch (Exception e) {
            pid = 0L;
        }
        String rand = Secure.uuid() == null ? "0000" : Secure.uuid().substring(0, 8);
        return host + ":" + pid + ":" + rand;
    }

    /**
     * 提交占位：同项目同集已有 pending/rendering 时返回 null（前端提示「正在合成中」）。
     * <p>查重与插入必须在同一事务里，并用 FOR UPDATE 锁住命中区间——
     * 否则两个并发请求各自「查不到」然后各插一行，最后还是并行渲染。
     */
    @Transactional
    public String reserveAndCreate(RenderOutput proto) {
        List<RenderOutput> running = outputMapper.selectList(new LambdaQueryWrapper<RenderOutput>()
                .eq(RenderOutput::getProjectId, proto.getProjectId())
                .eq(RenderOutput::getEpisodeNo, proto.getEpisodeNo())
                .in(RenderOutput::getStatus, "pending", "rendering")
                .last("FOR UPDATE"));
        if (!running.isEmpty()) {
            return null;
        }
        outputMapper.insert(proto);
        return proto.getId();
    }

    /**
     * CAS 认领：{@code UPDATE ... WHERE id=? AND status='pending'}，affected==1 才算抢到。
     * <p>🔴 不能写成「先 select 读 status 再判断」——两个并发方都会读到 pending 然后都执行。
     * <p>时间一律用 DB 的 {@code NOW(3)}：多实例时钟有偏差时，用 JVM 时间判定心跳会让快的机器
     * 误判慢的机器「已死」，把别人正在跑的任务抢走。
     */
    public boolean claim(String outputId) {
        int affected = outputMapper.update(null, new LambdaUpdateWrapper<RenderOutput>()
                .set(RenderOutput::getStatus, "rendering")
                .set(RenderOutput::getOwner, INSTANCE)
                .setSql("heartbeat_at = NOW(3), started_at = NOW(3)")
                .set(RenderOutput::getUpdatedAt, new Date())
                .eq(RenderOutput::getId, outputId)
                .eq(RenderOutput::getStatus, "pending"));
        return affected == 1;
    }

    /** 心跳：只续自己名下正在跑的任务，绝不碰别人的 */
    public int heartbeat() {
        return outputMapper.update(null, new LambdaUpdateWrapper<RenderOutput>()
                .setSql("heartbeat_at = NOW(3)")
                .eq(RenderOutput::getOwner, INSTANCE)
                .eq(RenderOutput::getStatus, "rendering"));
    }

    /**
     * 回收孤儿：心跳超时的 rendering 任务重置为 pending（或超重试上限置 failed）。
     * <p>阈值比较用 DB 时钟，避免实例间时钟偏差导致的误回收。
     *
     * @return 本次处理的条数
     */
    public int reclaimOrphans() {
        List<RenderOutput> orphans = outputMapper.selectList(new LambdaQueryWrapper<RenderOutput>()
                .eq(RenderOutput::getStatus, "rendering")
                .apply("(heartbeat_at IS NULL OR heartbeat_at < DATE_SUB(NOW(3), INTERVAL {0} SECOND))",
                        HEARTBEAT_TIMEOUT_SECONDS)
                .last("limit 20"));
        int handled = 0;
        for (RenderOutput o : orphans) {
            int retry = (o.getRetryCount() == null ? 0 : o.getRetryCount()) + 1;
            boolean giveUp = retry > MAX_RETRY;
            int affected = outputMapper.update(null, new LambdaUpdateWrapper<RenderOutput>()
                    .set(RenderOutput::getStatus, giveUp ? "failed" : "pending")
                    .set(RenderOutput::getOwner, null)
                    .set(RenderOutput::getHeartbeatAt, null)
                    .set(RenderOutput::getRetryCount, retry)
                    .set(RenderOutput::getUpdatedAt, new Date())
                    .set(giveUp, RenderOutput::getError, "任务多次中断（服务反复重启），已停止自动重试，请手动重新合成")
                    // 只有仍处于 rendering 的行才改：期间任务可能刚好跑完变 done，别把成功改成失败
                    .eq(RenderOutput::getId, o.getId())
                    .eq(RenderOutput::getStatus, "rendering")
                    .eq(o.getOwner() != null, RenderOutput::getOwner, o.getOwner())
                    .isNull(o.getOwner() == null, RenderOutput::getOwner));
            if (affected == 1) {
                handled++;
                log.warn("[render-claim] 回收孤儿任务 output={} owner={} retry={} -> {}",
                        o.getId(), o.getOwner(), retry, giveUp ? "failed" : "pending");
            }
        }
        return handled;
    }

    /** 捞待执行任务（定时推进用） */
    public List<RenderOutput> listPending(int limit) {
        return outputMapper.selectList(new LambdaQueryWrapper<RenderOutput>()
                .eq(RenderOutput::getStatus, "pending")
                .orderByAsc(RenderOutput::getCreatedAt)
                .last("limit " + limit));
    }
}
