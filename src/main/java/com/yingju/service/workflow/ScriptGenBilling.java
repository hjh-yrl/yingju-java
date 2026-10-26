package com.yingju.service.workflow;

import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.yingju.common.ApiException;
import com.yingju.entity.ApiCallLog;
import com.yingju.entity.BillingConfig;
import com.yingju.entity.PointsTransaction;
import com.yingju.entity.Tenant;
import com.yingju.entity.User;
import com.yingju.mapper.ApiCallLogMapper;
import com.yingju.mapper.BillingConfigMapper;
import com.yingju.mapper.PointsTransactionMapper;
import com.yingju.mapper.TenantMapper;
import com.yingju.mapper.UserMapper;
import com.yingju.util.Secure;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Date;

/**
 * [v184-剧本五阶段工作流] 计费与流水。
 *
 * <p>从 {@code ScriptGenService} 里独立出来，只服务五阶段路径，避免把 1651 行的老文件改乱
 * （老路径与五阶段路径共用同一个 billing_configs.node_id='script' 与同一个 <b>node_name</b>
 * 语义，但账目要能分开认，所以流水 node_name 记「剧本（五阶段）」）。
 *
 * <p>计费口径（与老路径一致，用户已确认「按 token 实收」）：
 * <ul>
 *   <li>倍率/汇率取自 {@code billing_configs.id='script'}（1.2x、0.001 积分/token）；</li>
 *   <li>提交时按估算 token 预扣（乐观锁，防并发覆盖）；</li>
 *   <li>五阶段各自真实 token 累加后**一次结算**，多退少补 —— 「翻倍」不是人为乘 2，
 *       而是五步串行天然产生约 2 倍的 token 量（实测老路径 10 集约 2.6 万 tokens）。</li>
 * </ul>
 */
@Service
public class ScriptGenBilling {

    private static final Logger log = LoggerFactory.getLogger(ScriptGenBilling.class);

    /** 流水/日志里的节点口径：既能与老路径区分（五阶段），又不脱离 script 计费池 */
    public static final String TX_NODE_NAME = "剧本（五阶段）";

    private final BillingConfigMapper billingConfigMapper;
    private final UserMapper userMapper;
    private final PointsTransactionMapper pointsTransactionMapper;
    private final ApiCallLogMapper apiCallLogMapper;
    private final TenantMapper tenantMapper;

    public ScriptGenBilling(BillingConfigMapper billingConfigMapper, UserMapper userMapper,
                            PointsTransactionMapper pointsTransactionMapper,
                            ApiCallLogMapper apiCallLogMapper, TenantMapper tenantMapper) {
        this.billingConfigMapper = billingConfigMapper;
        this.userMapper = userMapper;
        this.pointsTransactionMapper = pointsTransactionMapper;
        this.apiCallLogMapper = apiCallLogMapper;
        this.tenantMapper = tenantMapper;
    }

    /** 预扣结果（结算时用 estCost 做多退少补） */
    public record Bank(int estTokens, int estCost) {
    }

    /** 读取 script 节点的倍率与汇率（缺配置时用默认值，与老路径同口径） */
    private BigDecimal[] rule() {
        BillingConfig rule = billingConfigMapper.selectById("script");
        BigDecimal mul = rule == null || rule.getTokenMultiplier() == null
                ? new BigDecimal("1.2") : rule.getTokenMultiplier();
        BigDecimal t2c = rule == null || rule.getTokenToCredit() == null
                ? new BigDecimal("0.001") : rule.getTokenToCredit();
        return new BigDecimal[]{mul, t2c};
    }

    /** 预算估算：每集 token 预算。
     *
     * <p>🔴 [v184-P0 修复] 原来是 8000/集（10 集预扣 96000 tokens → 96 积分），
     * 而实测 10 集真实消耗 **342611 tokens ≈ 411 积分** —— 低估 4.3 倍，
     * 导致预扣严重不足：真到结算时走的是 {@code refundDelta}（**补扣**）路径，
     * 那条路径**没有余额校验**（`credits + 负数`），余额不足会被扣成**负数**；
     * 且用户提交时看到「预扣 96」，结算却扣 411，账单不可预期。
     *
     * <p>新口径按实测反推并留余量：Step3 初稿 + Step4 精修按集各约 2.5 万 token/集量级，
     * 加上 Step0/1/2 的固定开销（约 1.5 万），取 36000 token/集。
     * 例：10 集 → 36000*10 + 最小基线 = 376000 tokens ≈ 452 积分（略高于实测 411，安全）。
     * ⚠️ 预扣过高会让「余额刚好够跑一次」的用户被挡在门外，所以不能一味加大；
     * 这个值贴着实测（+10% 余量）而不是拍脑袋翻倍。
     */
    private static final int TOKEN_BUDGET_PER_EPISODE = 36000;

    /** 预扣下限：Step0/1/2 是固定几次调用，与集数无关，估个 4 万 token 兜底（原样保留） */
    private static final int TOKEN_BUDGET_MIN = 40000;

    /** 单次生成的预扣 token 估算（集数越少越受下限约束） */
    public static int estimateTokens(int totalEpisodes) {
        return Math.max(TOKEN_BUDGET_MIN, totalEpisodes * TOKEN_BUDGET_PER_EPISODE);
    }

    /**
     * token → 积分（向上取整且最小 1，与老路径 roundCost 一致） */
    public int cost(int tokens) {
        BigDecimal[] r = rule();
        int v = BigDecimal.valueOf(Math.max(0, tokens)).multiply(r[0]).multiply(r[1])
                .setScale(0, RoundingMode.HALF_UP).intValue();
        return Math.max(1, v);
    }

    /**
     * 提交时预扣。
     *
     * <p>[v187][bugfix-扣费乐观锁] 🔴 必须用**原子扣费**：`credits = credits - estCost` + `ge(credits, estCost)`，
     * 把运算下沉到 SQL 交给 InnoDB 行锁。
     *
     * <p>原实现是「读旧值 + `eq(credits,旧值)`」—— 它确实避免了「无条件 set 互相覆盖」，
     * 但**并发下第二个请求必然 0 行** → 抛 409「积分扣费冲突，请重试」：用户看到的是跟余额无关的
     * 「冲突」，只能手点重试（批量提交时尤其难受）。
     *
     * <p>现在 <b>0 行 = 余额不足</b>（不再代表并发冲突）→ 据实报「积分不足」。
     * ⚠️ 不要退回「读一次再按值比较」，本项目铁律（见 MEMORY）。
     */
    public Bank preAuthorize(String userId, int estTokens) {
        int estCost = cost(estTokens);
        User fresh = userMapper.selectById(userId);
        if (fresh == null || fresh.getCredits() == null || fresh.getCredits() < estCost) {
            throw ApiException.badRequest("积分不足（五阶段需预扣 " + estCost + "），请先充值");
        }
        int updated = userMapper.update(null, new LambdaUpdateWrapper<User>()
                .setSql("credits = credits - " + estCost)
                .eq(User::getId, userId)
                .ge(User::getCredits, estCost));
        if (updated == 0) {
            throw ApiException.badRequest("积分不足（五阶段需预扣 " + estCost + "），请先充值");
        }
        return new Bank(estTokens, estCost);
    }

    /**
     * 结算：按实际消耗 tokens 多退少补，写 consume 流水 + 成功调用日志 + 租户配额。
     *
     * @param usedTokens 五阶段真实累加 token（&gt;0）
     * @return 结算后的余额
     */
    public int settle(String userId, String projectId, int estCost, int usedTokens, String tenantId,
                      String modelName, String providerName, long latencyMs, String detail) {
        int realCost = cost(usedTokens);
        int balance = refundDelta(userId, estCost - realCost);
        Date now = new Date();
        insertTx(userId, projectId, "consume", realCost, balance, modelName, usedTokens, now);
        insertLog(userId, "script", TX_NODE_NAME, providerName, modelName, "success",
                latencyMs, usedTokens, realCost, null, now);
        addTenantQuota(tenantId, realCost);
        log.info("[v184] 五阶段结算 project={} tokens={} estCost={} realCost={} balance={} {}",
                projectId, usedTokens, estCost, realCost, balance, detail);
        return balance;
    }

    /**
     * 全额退款（提交后一 token 都还没消耗就失败：不能按「最小 1 积分」收钱）。
     * 写 refund 流水 + failed 日志。
     */
    public String refundAll(String userId, String projectId, int estCost, String modelName, String reason) {
        int balance = refundDelta(userId, estCost);
        Date now = new Date();
        insertTx(userId, projectId, "refund", estCost, balance, modelName, 0, now);
        insertLog(userId, "script", TX_NODE_NAME, "", modelName, "failed", 0, 0, 0, reason, now);
        return reason;
    }

    /** 部分/全部失败但已有消耗：按真实消耗结算 + 追加一条 failed 日志（不重复计费） */
    public int settlePartialThenFail(String userId, String projectId, int estCost, int usedTokens,
                                     String tenantId, String modelName, String providerName,
                                     long latencyMs, String reason) {
        int realCost = cost(usedTokens);
        int balance = refundDelta(userId, estCost - realCost);
        Date now = new Date();
        insertTx(userId, projectId, "consume", realCost, balance, modelName + "（部分完成）", usedTokens, now);
        insertLog(userId, "script", TX_NODE_NAME, providerName, modelName, "failed",
                latencyMs, usedTokens, realCost, reason, now);
        addTenantQuota(tenantId, realCost);
        log.warn("[v184] 五阶段中途失败 project={} tokens={} 已结算={} reason={}",
                projectId, usedTokens, realCost, reason);
        return balance;
    }

    /** 只补写一条失败调用日志（余额已由 refundAll / settlePartialThenFail 处理过） */
    public void logFailure(String userId, String modelName, String reason, int tokens, long latencyMs) {
        insertLog(userId, "script", TX_NODE_NAME, "", modelName, "failed", latencyMs, tokens, 0, reason, new Date());
    }

    /**
     * 给用户余额加 delta（delta 可为负=补扣）；返回变更后余额。
     *
     * <p>🔴 [v184-P0 修复] 原来是无条件 `balance = credits + delta`，余额不足时会扣成负数
     * （用户余额 5 分、结算要补扣 300 分 → -295）。改为**原子自增 + 带条件**：
     * <ul>
     *   <li>退款（delta &gt; 0）：直接用 `credits = credits + delta`，原子且不丢并发更新；</li>
     *   <li>补扣（delta &lt; 0）：`credits = credits - n` 且加 `WHERE credits &gt;= n` 条件 ——
     *       余额不够时更新 0 行，此时**扣到 0**（不赊账、不让余额为负），并打 warn 留痕。
     *       产品口径：算力已真实消耗（钱已经花给上游了），只能尽量避免负余额，
     *       不可能因为用户余额不足就把已生成的产物回滚。</li>
     * </ul>
     * ⚠️ 不用「读旧值 + eq(credits,旧值)」：并发下会丢更新（本项目铁律，见 MEMORY）。
     */
    private int refundDelta(String userId, int delta) {
        User cur = userMapper.selectById(userId);
        if (cur == null || cur.getCredits() == null) {
            return 0;
        }
        if (delta >= 0) {
            userMapper.update(null, new LambdaUpdateWrapper<User>()
                    .setSql("credits = credits + " + delta)
                    .eq(User::getId, userId));
        } else {
            int need = -delta;
            int updated = userMapper.update(null, new LambdaUpdateWrapper<User>()
                    .setSql("credits = credits - " + need)
                    .eq(User::getId, userId)
                    .ge(User::getCredits, need));
            if (updated == 0) {
                /* 余额不足：扣到 0，绝不留负余额（原实现会写成负数） */
                userMapper.update(null, new LambdaUpdateWrapper<User>()
                        .set(User::getCredits, 0)
                        .eq(User::getId, userId));
                log.warn("[v184] 结算补扣余额不足，已扣至 0（不赊账）user={} need={} 原余额={}",
                        userId, need, cur.getCredits());
            }
        }
        User after = userMapper.selectById(userId);
        return after == null || after.getCredits() == null ? 0 : after.getCredits();
    }

    private void insertTx(String userId, String projectId, String type, int credits, int balance,
                          String modelName, int tokens, Date now) {
        PointsTransaction tx = new PointsTransaction();
        tx.setId(Secure.uuid());
        tx.setUserId(userId);
        tx.setType(type);
        tx.setCredits(BigDecimal.valueOf(credits));
        tx.setBalanceAfter(BigDecimal.valueOf(balance));
        tx.setProjectId(projectId);
        tx.setNodeName(TX_NODE_NAME);
        tx.setModelName(modelName);
        tx.setTokens(tokens);
        tx.setStatus("success");
        tx.setCreatedAt(now);
        pointsTransactionMapper.insert(tx);
    }

    private void insertLog(String userId, String nodeId, String nodeName, String providerName,
                           String modelName, String status, long duration, int tokens,
                           int credits, String error, Date now) {
        ApiCallLog l = new ApiCallLog();
        l.setId(Secure.uuid());
        l.setUserId(userId);
        l.setNodeId(nodeId);
        l.setNodeName(nodeName);
        l.setProviderName(providerName == null ? "" : providerName);
        l.setModelName(modelName == null ? "" : modelName);
        l.setStatus(status);
        l.setDuration((int) duration);
        l.setTokens(tokens);
        l.setCredits(BigDecimal.valueOf(credits));
        l.setRetryCount(0);
        l.setError(error);
        l.setCreatedAt(now);
        apiCallLogMapper.insert(l);
    }

    private void addTenantQuota(String tenantId, int cost) {
        if (tenantId == null || tenantId.isBlank() || cost <= 0) {
            return;
        }
        Tenant t = tenantMapper.selectById(tenantId);
        if (t != null && t.getUsedQuota() != null) {
            tenantMapper.update(null, new LambdaUpdateWrapper<Tenant>()
                    .set(Tenant::getUsedQuota, t.getUsedQuota() + cost)
                    .eq(Tenant::getId, t.getId()));
        }
    }
}
