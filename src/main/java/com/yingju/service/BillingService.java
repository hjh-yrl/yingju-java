package com.yingju.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yingju.common.ApiException;
import com.yingju.dto.Dtos;
import com.yingju.entity.Anomaly;
import com.yingju.entity.ApiCallLog;
import com.yingju.entity.BillingConfig;
import com.yingju.entity.ModelCatalog;
import com.yingju.entity.PointsTransaction;
import com.yingju.entity.RedemptionCode;
import com.yingju.entity.Tenant;
import com.yingju.entity.User;
import com.yingju.mapper.AnomalyMapper;
import com.yingju.mapper.ApiCallLogMapper;
import com.yingju.mapper.BillingConfigMapper;
import com.yingju.mapper.ModelCatalogMapper;
import com.yingju.mapper.PointsTransactionMapper;
import com.yingju.mapper.RedemptionCodeMapper;
import com.yingju.mapper.TenantMapper;
import com.yingju.mapper.UserMapper;
import com.yingju.security.LoginUser;
import com.yingju.util.Secure;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 用户中心积分/兑换码（B1 批，语义对齐线上 /points*、/credits*）：
 *  - GET /points 余额 + 最近 200 条流水；
 *  - POST /points/recharge 直充（同写 tenants.used_quota）；
 *  - POST /points/consume 按节点计费规则计价 -> 真实渠道引擎故障转移调用 -> 成功扣费/失败记日志不扣费；
 *    扣费用乐观锁（eq credits）；超节点告警阈值写 anomalies。失败注入仅当显式 simulateFail=true
 *    （线上带 6% 随机失败为演示行为，迁移改为确定性，避免真实调用随机扣费失败）。
 *  - POST /credits/redeem 兑换码核销（status 0->1 乐观锁）；GET /credits/redeem-history 我的核销记录。
 */
@Service
public class BillingService {

    private static final Logger log = LoggerFactory.getLogger(BillingService.class);

    private final UserMapper userMapper;
    private final TenantMapper tenantMapper;
    private final PointsTransactionMapper txMapper;
    private final RedemptionCodeMapper codeMapper;
    private final BillingConfigMapper billingConfigMapper;
    private final ModelCatalogMapper modelCatalogMapper;
    private final ApiCallLogMapper apiCallLogMapper;
    private final AnomalyMapper anomalyMapper;
    private final ModelGatewayService gateway;
    private final ObjectMapper om;

    public BillingService(UserMapper userMapper, TenantMapper tenantMapper, PointsTransactionMapper txMapper,
                          RedemptionCodeMapper codeMapper, BillingConfigMapper billingConfigMapper,
                          ModelCatalogMapper modelCatalogMapper, ApiCallLogMapper apiCallLogMapper,
                          AnomalyMapper anomalyMapper, ModelGatewayService gateway, ObjectMapper om) {
        this.userMapper = userMapper;
        this.tenantMapper = tenantMapper;
        this.txMapper = txMapper;
        this.codeMapper = codeMapper;
        this.billingConfigMapper = billingConfigMapper;
        this.modelCatalogMapper = modelCatalogMapper;
        this.apiCallLogMapper = apiCallLogMapper;
        this.anomalyMapper = anomalyMapper;
        this.gateway = gateway;
        this.om = om;
    }

    /* ---------------- GET /points ---------------- */

    public Dtos.PointsResp listPoints(String userId) {
        User user = userMapper.selectById(userId);
        int balance = user == null || user.getCredits() == null ? 0 : user.getCredits();
        List<PointsTransaction> rows = txMapper.selectList(new LambdaQueryWrapper<PointsTransaction>()
                .eq(PointsTransaction::getUserId, userId)
                .orderByDesc(PointsTransaction::getCreatedAt)
                .last("limit 200"));
        List<Dtos.TxDto> list = new ArrayList<>();
        for (PointsTransaction t : rows) {
            list.add(new Dtos.TxDto(t.getId(), Secure.fmtCn(t.getCreatedAt()), t.getProjectId(),
                    t.getNodeName(), t.getModelName(), t.getTokens(),
                    t.getCredits(), t.getBalanceAfter(), t.getType(), t.getStatus()));
        }
        return new Dtos.PointsResp(balance, list,
                /* [v134] 累计口径走服务端聚合：明细被 limit 200 截断，前端求和会算错 */
                txMapper.sumCreditsByType(userId, "recharge"),
                txMapper.sumCreditsByType(userId, "consume"),
                txMapper.sumCreditsByType(userId, "refund"));
    }

    /* ---------------- POST /points/recharge ---------------- */

    public Dtos.RechargeResp recharge(String userId, Integer creditsReq) {
        int credits = creditsReq == null ? 0 : creditsReq;
        if (credits <= 0) {
            throw ApiException.badRequest("充值积分必须为正数");
        }
        /* [v187][bugfix-同族加固] 🔴 加积分必须**原子自增 + 回读**。
           原写法「读旧值 → 加 → 整值写回」（updateCredits(userId, oldBalance + credits, null)）
           在并发下**静默丢更新**：同一用户同时充值/兑换两个码时，两个请求读到同一个旧值，
           后写覆盖前写 → 用户**少拿到一份积分**（没有报错，最难发现）。
           ⚠️ 与「扣费」同一根因：运算必须下沉到 SQL，交给 InnoDB 行锁。 */
        userMapper.update(null, new LambdaUpdateWrapper<User>()
                .setSql("credits = credits + " + credits)
                .eq(User::getId, userId));
        User after = userMapper.selectById(userId);
        int newBalance = after == null || after.getCredits() == null ? credits : after.getCredits();
        addTx(userId, "recharge", credits, newBalance, "-", "充值", "-", 0, "success", null);
        bumpTenantQuota(userId, credits);
        return new Dtos.RechargeResp(newBalance);
    }

    /* ---------------- POST /points/consume ---------------- */

    public Dtos.ConsumeResp consume(LoginUser user, Dtos.ConsumeReq req) {
        String userId = user.id();
        String nodeId = req.nodeId() == null ? "" : req.nodeId();
        String nodeName = req.nodeName() == null ? "" : req.nodeName();
        String modelCode = req.modelName() == null ? "" : req.modelName();
        String projectId = req.projectId() == null ? "-" : req.projectId();

        /* 计价：节点计费规则（模型类型倍率优先于节点倍率），tokens 缺省按 1000 计 */
        BillingConfig rule = nodeId.isEmpty() ? null : billingConfigMapper.selectById(nodeId);
        int tk = req.tokens() == null || req.tokens() <= 0 ? 1000 : req.tokens();
        double typeMultiplier = 1.0;
        if (!modelCode.isEmpty()) {
            BillingConfig scriptRule = billingConfigMapper.selectById("script");
            Map<String, Object> tmMap = parseJsonMap(scriptRule == null ? null : scriptRule.getTypeMultipliers());
            ModelCatalog cat = modelCatalogMapper.selectOne(new LambdaQueryWrapper<ModelCatalog>()
                    .eq(ModelCatalog::getModelCode, modelCode)
                    .orderByAsc(ModelCatalog::getCreatedAt)
                    .last("limit 1"));
            if (cat != null && cat.getModelType() != null) {
                Object v = tmMap.get(cat.getModelType());
                if (v instanceof Number n && n.doubleValue() > 0) {
                    typeMultiplier = n.doubleValue();
                }
            }
        }
        int cost;
        if (rule != null) {
            double mul = rule.getTokenMultiplier() == null ? 1 : rule.getTokenMultiplier().doubleValue();
            double t2c = rule.getTokenToCredit() == null ? 1 : rule.getTokenToCredit().doubleValue();
            cost = (int) Math.round(tk * mul * t2c * typeMultiplier);
        } else {
            cost = (int) Math.round(tk / 1000.0 * typeMultiplier);
        }
        boolean fail = Boolean.TRUE.equals(req.simulateFail());

        /* 渠道引擎：按目录模型条目做故障转移调用（chat），记录命中渠道/尝试序列 */
        int attemptedN = 0;
        boolean failover = false;
        int engineLatency = 0;
        String usedProvider = req.providerName() == null || req.providerName().isBlank() ? "-" : req.providerName();
        String engineProviderId = null;
        String engineChannelId = null;
        String engineReason = "";
        List<ModelGatewayService.Attempt> attempted = List.of();
        if (!fail && !modelCode.isEmpty()) {
            ModelCatalog row = modelCatalogMapper.selectOne(new LambdaQueryWrapper<ModelCatalog>()
                    .eq(ModelCatalog::getModelCode, modelCode)
                    .orderByAsc(ModelCatalog::getCreatedAt)
                    .last("limit 1"));
            if (row != null) {
                ModelGatewayService.ChatResult r = gateway.invokeChat(row,
                        req.prompt() == null ? "" : req.prompt(), userId,
                        nodeName.isEmpty() ? "积分消费" : nodeName, null);
                attempted = r.attempted();
                attemptedN = attempted.size();
                failover = attemptedN > 1;
                engineLatency = r.latencyMs();
                engineProviderId = r.provider() == null ? null : r.provider().getId();
                engineChannelId = r.channel() == null ? null : r.channel().getId();
                if (r.provider() != null && r.provider().getName() != null && !r.provider().getName().isBlank()) {
                    usedProvider = r.provider().getName();
                }
                if (!r.ok()) {
                    engineReason = r.reason() == null ? "" : r.reason();
                    insertApiLog(userId, nodeId, nodeName, attempted.isEmpty() ? usedProvider : attempted.get(0).providerName(),
                            modelCode, engineProviderId, engineChannelId, attempted, failover,
                            "failed", engineLatency > 0 ? engineLatency : 0, 0, BigDecimal.ZERO,
                            Math.max(0, attemptedN - 1), engineReason);
                    return new Dtos.ConsumeResp(false, 0, 0, null, false, attemptedN, usedProvider, engineReason);
                }
            }
        }
        if (fail) {
            String err = "请求超时，自动重试后失败";
            insertApiLog(userId, nodeId, nodeName, usedProvider, modelCode, null, null, attempted, failover,
                    "failed", 0, 0, BigDecimal.ZERO, 1, err);
            return new Dtos.ConsumeResp(false, 0, 0, null, false, 0, usedProvider, err);
        }

        /* 成功：先落调用日志，再原子扣费（乐观锁） */
        int dur = engineLatency > 0 ? engineLatency
                : (req.duration() != null && req.duration() > 0 ? req.duration() : 600);
        insertApiLog(userId, nodeId, nodeName, usedProvider, modelCode, engineProviderId, engineChannelId,
                attempted, failover, "success", dur, tk, BigDecimal.valueOf(cost),
                Math.max(0, attemptedN - 1), null);

        /* 预检（行为不变，保留原契约）：余额不足直接报错 */
        User fresh = userMapper.selectById(userId);
        if (fresh == null || fresh.getCredits() == null || fresh.getCredits() < cost) {
            throw ApiException.badRequest("积分不足（需 " + cost + "），请先充值");
        }
        /* [v187][bugfix-扣费乐观锁] 🔴 原子扣费 + 回读。
           原写法「读余额 → set(旧值-cost) → where credits=旧值」并发下第二个请求必然 0 行 →
           抛 409「积分扣费冲突，请重试」（用户看到的错跟真实原因无关）。
           现在 **0 行 = 余额确实不够** → 据实报「积分不足」；余额够则并发多笔各自扣各自的。

           ⚠️ 试过 `credits = greatest(0, credits - cost)`（尽量扣、不报错）——**不行**：
              两笔并发会**都返回成功、都落一条金额为 cost 的流水，但实际只扣到 1 份** →
              流水合计与实际扣减对不上，对账直接崩（实测 2 笔成功 / 2 条流水 / 余额只掉 1）。
              账目自洽优先于「不报错」。
           ⚠️ 本接口是「引擎调用完成后才扣费」（见上方 invokeChat），所以余额不足时报错意味着
              这一次调用没收到钱 —— 这是**既有设计**（预检同样在调用之后），不是本次引入；
              要彻底解决应改为「调用前预扣 + 结算多退少补」。 */
        int updated = userMapper.update(null, new LambdaUpdateWrapper<User>()
                .setSql("credits = credits - " + cost)
                .eq(User::getId, userId)
                .ge(User::getCredits, cost));
        if (updated == 0) {
            throw ApiException.badRequest("积分不足（需 " + cost + "），请先充值");
        }
        User afterPay = userMapper.selectById(userId);
        int newBalance = afterPay == null || afterPay.getCredits() == null ? 0 : afterPay.getCredits();
        addTx(userId, "consume", cost, newBalance, projectId,
                nodeName.isEmpty() ? "-" : nodeName, modelCode.isEmpty() ? "-" : modelCode, tk, "success", null);
        bumpTenantQuota(userId, cost);

        /* 超过节点告警阈值 -> 异常记录 */
        if (rule != null && rule.getAlertThreshold() != null && cost > rule.getAlertThreshold()) {
            Tenant tenant = user.tenantId() == null ? null : tenantMapper.selectById(user.tenantId());
            Anomaly a = new Anomaly();
            a.setId(Secure.uuid());
            a.setUserId(userId);
            a.setTenantName(tenant == null ? "" : nz(tenant.getName()));
            a.setUsername(nz(user.username()));
            a.setNodeName(nodeName.isEmpty() ? "-" : nodeName);
            a.setModelName(modelCode.isEmpty() ? "-" : modelCode);
            a.setCredits(BigDecimal.valueOf(cost));
            a.setReason("单次扣费 " + cost + " 积分超过节点告警阈值 " + rule.getAlertThreshold());
            a.setResolved(0);
            a.setCreatedAt(new Date());
            anomalyMapper.insert(a);
        }
        return new Dtos.ConsumeResp(true, cost, tk, newBalance, failover, attemptedN, usedProvider, null);
    }

    /* ---------------- POST /points/consume ---------------- */

    /**
     * [v56] 服务端直扣 voice 积分（视频生成完成 -> 自动配音用，语义与前端 consume(node=voice) 一致）：
     *  - 按 billing_configs.voice 的 token_multiplier 计价（tokens=1000）；
     *  - 余额不足 / 扣费冲突返回 false（调用方跳过配音，不阻塞视频完成）；
     *  - 成功写流水 + 租户配额 + 调用日志，返回 true。
     */
    public boolean consumeVoice(LoginUser user, String projectId) {
        try {
            String userId = user == null ? null : user.id();
            if (userId == null || userId.isBlank()) {
                return false;
            }
            BillingConfig rule = billingConfigMapper.selectById("voice");
            int tk = 1000;
            double mul = rule == null || rule.getTokenMultiplier() == null ? 1.8 : rule.getTokenMultiplier().doubleValue();
            double t2c = rule == null || rule.getTokenToCredit() == null ? 1 : rule.getTokenToCredit().doubleValue();
            int cost = (int) Math.round(tk * mul * t2c);
            String nodeName = rule == null || rule.getNodeName() == null || rule.getNodeName().isBlank()
                    ? "配音生成" : rule.getNodeName();
            String modelCode = "tts-voice";

            /* [v187][bugfix-扣费乐观锁] 原子扣费；0 行 = **真·余额不足** → 跳过配音（语义不变）。
               原「乐观锁冲突返回 false」的分支消失了：并发下不再误判成「冲突」而白白跳过配音。 */
            int updated = userMapper.update(null, new LambdaUpdateWrapper<User>()
                    .setSql("credits = credits - " + cost)
                    .eq(User::getId, userId)
                    .ge(User::getCredits, cost));
            if (updated == 0) {
                return false; // 余额不足：静默跳过
            }
            User afterPay = userMapper.selectById(userId);
            int newBalance = afterPay == null || afterPay.getCredits() == null ? 0 : afterPay.getCredits();
            addTx(userId, "consume", cost, newBalance,
                    projectId == null || projectId.isBlank() ? "-" : projectId,
                    nodeName, modelCode, tk, "success", null);
            bumpTenantQuota(userId, cost);
            insertApiLog(userId, "voice", nodeName,
                    "-", modelCode, null, null, List.of(), false, "success", 600, tk,
                    BigDecimal.valueOf(cost), 0, null);
            return true;
        } catch (Exception e) {
            log.warn("[billing] consumeVoice 异常 userId={}: {}", user == null ? null : user.id(), e.getMessage());
            return false;
        }
    }

    /* ---------------- POST /credits/redeem ---------------- */

    public Dtos.RedeemResp redeem(String userId, String codeRaw) {
        String code = codeRaw == null ? "" : codeRaw.trim().toUpperCase();
        if (code.isEmpty()) {
            throw ApiException.badRequest("请输入兑换码");
        }
        RedemptionCode rc = codeMapper.selectOne(new LambdaQueryWrapper<RedemptionCode>()
                .eq(RedemptionCode::getCode, code)
                .last("limit 1"));
        if (rc == null) {
            throw ApiException.badRequest("兑换码不存在");
        }
        if (rc.getStatus() != null && rc.getStatus() == 2) {
            throw ApiException.badRequest("兑换码已作废");
        }
        if (rc.getStatus() != null && rc.getStatus() == 1) {
            throw ApiException.badRequest("兑换码已被使用");
        }
        if (rc.getExpireAt() != null && rc.getExpireAt().getTime() < System.currentTimeMillis()) {
            throw ApiException.badRequest("兑换码已过期");
        }
        /* 原子核销：乐观锁 status 0 -> 1 */
        Date now = new Date();
        int updated = codeMapper.update(null, new LambdaUpdateWrapper<RedemptionCode>()
                .set(RedemptionCode::getStatus, 1)
                .set(RedemptionCode::getUsedBy, userId)
                .set(RedemptionCode::getUsedAt, now)
                .eq(RedemptionCode::getId, rc.getId())
                .eq(RedemptionCode::getStatus, 0));
        if (updated == 0) {
            throw new ApiException(409, "兑换码核销冲突，请重试");
        }
        int credits = rc.getCredits() == null ? 0 : rc.getCredits();
        /* [v187][bugfix-同族加固] 同上：加积分原子自增 + 回读（核销本身已用状态 CAS 保证一码一次，
           但「加积分」若读旧值写回，用户同时兑换两个码时仍会少拿一份）。 */
        userMapper.update(null, new LambdaUpdateWrapper<User>()
                .setSql("credits = credits + " + credits)
                .eq(User::getId, userId));
        User after = userMapper.selectById(userId);
        int newBalance = after == null || after.getCredits() == null ? credits : after.getCredits();
        addTx(userId, "recharge", credits, newBalance, "-", "兑换码核销", code, 0, "success", null);
        return new Dtos.RedeemResp(true, credits, newBalance);
    }

    /* ---------------- GET /credits/redeem-history ---------------- */

    public Dtos.RedeemHistoryResp redeemHistory(String userId) {
        List<RedemptionCode> rows = codeMapper.selectList(new LambdaQueryWrapper<RedemptionCode>()
                .eq(RedemptionCode::getUsedBy, userId)
                .orderByDesc(RedemptionCode::getUsedAt)
                .last("limit 100"));
        List<Dtos.RedeemRec> list = new ArrayList<>();
        for (RedemptionCode r : rows) {
            list.add(new Dtos.RedeemRec(r.getId(), r.getCode(), r.getCredits(), r.getStatus(),
                    Secure.fmtCn(r.getUsedAt()), Secure.fmtCn(r.getExpireAt()), r.getRemark()));
        }
        return new Dtos.RedeemHistoryResp(list);
    }

    /* ---------------- 内部 ---------------- */

    /* [v187] 原 `updateCredits(userId, newBalance, expect)` 辅助方法已删除 ——
       它是「整值写回」模式（`set(credits, 算好的新值)` + 可选 `eq(旧值)`），v187 把所有调用点
       都改成了原子运算（加积分 `credits = credits + N`、扣积分 `credits = credits - N` + `ge`、
       后付费 `credits = greatest(0, credits - N)`），留着它只会诱导后人再用回旧写法。 */

    private void bumpTenantQuota(String userId, int delta) {
        User u = userMapper.selectById(userId);
        if (u == null || u.getTenantId() == null) {
            return;
        }
        Tenant t = tenantMapper.selectById(u.getTenantId());
        if (t != null && t.getUsedQuota() != null) {
            tenantMapper.update(null, new LambdaUpdateWrapper<Tenant>()
                    .set(Tenant::getUsedQuota, t.getUsedQuota() + delta)
                    .eq(Tenant::getId, t.getId()));
        }
    }

    private void addTx(String userId, String type, int credits, int newBalance, String projectId,
                       String nodeName, String modelName, int tokens, String status, Date createdAt) {
        PointsTransaction tx = new PointsTransaction();
        tx.setId(Secure.uuid());
        tx.setUserId(userId);
        tx.setType(type);
        tx.setCredits(BigDecimal.valueOf(credits));
        tx.setProjectId(projectId);
        tx.setNodeName(nodeName);
        tx.setModelName(modelName);
        tx.setTokens(tokens);
        tx.setBalanceAfter(BigDecimal.valueOf(newBalance));
        tx.setStatus(status);
        tx.setCreatedAt(createdAt == null ? new Date() : createdAt);
        txMapper.insert(tx);
    }

    private void insertApiLog(String userId, String nodeId, String nodeName, String providerName,
                              String modelName, String providerId, String channelId,
                              List<ModelGatewayService.Attempt> attempted, boolean failover,
                              String status, int duration, int tokens, BigDecimal credits,
                              int retryCount, String error) {
        ApiCallLog l = new ApiCallLog();
        l.setId(Secure.uuid());
        l.setUserId(userId);
        l.setNodeId(nodeId.isEmpty() ? null : nodeId);
        l.setNodeName(nodeName.isEmpty() ? "-" : nodeName);
        l.setProviderName(providerName == null || providerName.isBlank() ? "-" : providerName);
        l.setModelName(modelName.isEmpty() ? "-" : modelName);
        l.setProviderId(providerId);
        l.setChannelId(channelId);
        l.setAttemptedChannels(toAttemptedJson(attempted));
        l.setFailover(failover ? 1 : 0);
        l.setStatus(status);
        l.setDuration(duration);
        l.setTokens(tokens);
        l.setCredits(credits);
        l.setRetryCount(retryCount);
        l.setError(error);
        l.setCreatedAt(new Date());
        apiCallLogMapper.insert(l);
    }

    private String toAttemptedJson(List<ModelGatewayService.Attempt> attempted) {
        if (attempted == null || attempted.isEmpty()) {
            return "[]";
        }
        try {
            List<Map<String, Object>> arr = new ArrayList<>();
            for (ModelGatewayService.Attempt a : attempted) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("channelId", a.channelId());
                m.put("providerName", a.providerName());
                m.put("ok", a.ok());
                m.put("reason", a.reason());
                arr.add(m);
            }
            return om.writeValueAsString(arr);
        } catch (Exception e) {
            return "[]";
        }
    }

    private static Map<String, Object> parseJsonMap(String raw) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (raw == null || raw.isBlank()) {
            return out;
        }
        try {
            JsonNode node = new ObjectMapper().readTree(raw);
            if (node.isObject()) {
                node.fields().forEachRemaining(e -> out.put(e.getKey(),
                        e.getValue().isNumber() ? e.getValue().numberValue() : e.getValue().asText()));
            }
        } catch (Exception ignored) {
            // 非法 JSON 忽略
        }
        return out;
    }

    private static String nz(String v) {
        return v == null ? "" : v;
    }
}
