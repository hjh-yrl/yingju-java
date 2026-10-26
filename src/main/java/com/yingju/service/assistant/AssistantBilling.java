package com.yingju.service.assistant;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.yingju.entity.AssistantUsageLedger;
import com.yingju.entity.PointsTransaction;
import com.yingju.entity.User;
import com.yingju.mapper.AssistantUsageLedgerMapper;
import com.yingju.mapper.PointsTransactionMapper;
import com.yingju.mapper.UserMapper;
import com.yingju.service.SysConfigService;
import com.yingju.util.Secure;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.Date;
import java.util.List;

/**
 * [v247] 助手对话计费（预扣 → 按实际 token 结算退差）。
 *
 * <p>🔴 为什么不能沿用 {@code /points/consume} 的做法（调用完再扣）：
 * 聊天是流式，token 事后才知道；若等流结束再扣，并发下用户可以把余额刷成负数。
 * 所以走「请求前按上限预扣 + 结束后按实际退差」。
 *
 * <p>🔴 为什么要有 {@link #recoverPending()}：用户中途关页面 / 进程被 kill 时，
 * 结算代码（即使在 finally 里）也跑不到 → 预扣的钱永远不退。用台账 status='reserved'
 * 兜底：启动时把超时未结算的全部退回。视频任务「进程被 kill 谁收尾」已经踩过一次。
 *
 * <p>默认 <b>不收费</b>（{@code assistant.charge.enabled=false}），只落台账记 token，
 * 与前端面板上的「免费」标签一致；定价定了把开关打开即可，代码不用改。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AssistantBilling {

    /** 是否对助手对话收费（常量集中在 {@link SysConfigService} 声明，避免两处字符串漂移） */
    public static final String KEY_ENABLED = SysConfigService.KEY_ASSISTANT_CHARGE_ENABLED;
    /** 每千 token 折多少积分 */
    public static final String KEY_PRICE = SysConfigService.KEY_ASSISTANT_PRICE;
    /** 每次对话预扣上限（防透支） */
    public static final String KEY_RESERVE = SysConfigService.KEY_ASSISTANT_RESERVE;

    private final UserMapper userMapper;
    private final PointsTransactionMapper txMapper;
    private final AssistantUsageLedgerMapper ledgerMapper;
    private final SysConfigService sysConfig;

    public boolean enabled() {
        return "true".equalsIgnoreCase(sysConfig.get(KEY_ENABLED));
    }

    public int pricePer1k() {
        try {
            return Integer.parseInt(String.valueOf(sysConfig.get(KEY_PRICE)).trim());
        } catch (Exception e) {
            return 0;
        }
    }

    public int reserveCap() {
        try {
            int v = Integer.parseInt(String.valueOf(sysConfig.get(KEY_RESERVE)).trim());
            return Math.max(0, v);
        } catch (Exception e) {
            return 0;
        }
    }

    /**
     * 请求前预扣。返回台账 id（结算时要带上）；不需要计费时也落一条 0 积分台账，便于统计 token。
     *
     * @throws com.yingju.common.ApiException 余额不足（仅收费模式）
     */
    public String reserve(String userId, String conversationId) {
        int cap = enabled() ? reserveCap() : 0;
        if (cap > 0) {
            /* 原子扣：0 行 = 余额确实不够（不要「读旧值再 eq」，并发必错） */
            int updated = userMapper.update(null, new LambdaUpdateWrapper<User>()
                    .setSql("credits = credits - " + cap)
                    .eq(User::getId, userId)
                    .ge(User::getCredits, cap));
            if (updated == 0) {
                throw com.yingju.common.ApiException.badRequest(
                        "积分不足：助手对话每次需预留 " + cap + " 积分");
            }
        }
        AssistantUsageLedger l = new AssistantUsageLedger();
        l.setId(Secure.uuid());
        l.setUserId(userId);
        l.setConversationId(conversationId);
        l.setTokensIn(0);
        l.setTokensOut(0);
        l.setReservedCredits(cap);
        l.setSettledCredits(0);
        l.setStatus("reserved");
        l.setCreatedAt(new Date());
        ledgerMapper.insert(l);
        return l.getId();
    }

    /** 流结束后按实际 token 结算：多退，少不补（超出预扣部分不再向用户追加扣费）。 */
    public int settle(String ledgerId, int tokensIn, int tokensOut, String modelCode) {
        if (ledgerId == null || ledgerId.isBlank()) {
            return 0;
        }
        AssistantUsageLedger l = ledgerMapper.selectById(ledgerId);
        if (l == null || !"reserved".equals(l.getStatus())) {
            return 0;
        }
        int reserved = l.getReservedCredits() == null ? 0 : l.getReservedCredits();
        int price = pricePer1k();
        int actual = price <= 0 ? 0
                : (int) Math.round((tokensIn + tokensOut) / 1000.0 * price);
        if (actual > reserved) {
            actual = reserved;
        }
        int refund = reserved - actual;
        int balanceAfter = 0;
        try {
            if (refund > 0) {
                userMapper.update(null, new LambdaUpdateWrapper<User>()
                        .setSql("credits = credits + " + refund)
                        .eq(User::getId, l.getUserId()));
            }
            User u = userMapper.selectById(l.getUserId());
            balanceAfter = u == null || u.getCredits() == null ? 0 : u.getCredits();
            if (actual > 0) {
                PointsTransaction tx = new PointsTransaction();
                tx.setId(Secure.uuid());
                tx.setUserId(l.getUserId());
                tx.setType("consume");
                tx.setCredits(BigDecimal.valueOf(actual));
                tx.setProjectId("-");
                tx.setNodeName("AI助手");
                tx.setModelName(modelCode == null || modelCode.isBlank() ? "-" : modelCode);
                tx.setTokens(tokensIn + tokensOut);
                tx.setBalanceAfter(BigDecimal.valueOf(balanceAfter));
                tx.setStatus("success");
                tx.setCreatedAt(new Date());
                txMapper.insert(tx);
            }
        } catch (Exception e) {
            log.warn("[assistant] 结算失败 ledger={}: {}", ledgerId, e.toString());
        }
        l.setTokensIn(tokensIn);
        l.setTokensOut(tokensOut);
        l.setSettledCredits(actual);
        l.setStatus("settled");
        l.setSettledAt(new Date());
        ledgerMapper.updateById(l);
        return actual;
    }

    /**
     * 兜底：把超过 10 分钟仍未结算的预扣全额退回。
     * 保守起见按「服务没成功」处理 —— 全额退款不会让用户吃亏，也不会产生假流水。
     */
    @EventListener(ApplicationReadyEvent.class)
    public void recoverPending() {
        try {
            Date before = new Date(System.currentTimeMillis() - 10 * 60_000L);
            List<AssistantUsageLedger> stale = ledgerMapper.selectList(
                    new LambdaQueryWrapper<AssistantUsageLedger>()
                            .eq(AssistantUsageLedger::getStatus, "reserved")
                            .lt(AssistantUsageLedger::getCreatedAt, before)
                            .last("limit 200"));
            int n = 0;
            for (AssistantUsageLedger l : stale) {
                int reserved = l.getReservedCredits() == null ? 0 : l.getReservedCredits();
                if (reserved > 0) {
                    userMapper.update(null, new LambdaUpdateWrapper<User>()
                            .setSql("credits = credits + " + reserved)
                            .eq(User::getId, l.getUserId()));
                }
                l.setSettledCredits(0);
                l.setStatus("settled");
                l.setSettledAt(new Date());
                ledgerMapper.updateById(l);
                n++;
            }
            if (n > 0) {
                log.info("[assistant] 兜底结算 {} 条超时预扣（已全额退回）", n);
            }
        } catch (Exception e) {
            log.warn("[assistant] 兜底结算异常: {}", e.toString());
        }
    }
}
