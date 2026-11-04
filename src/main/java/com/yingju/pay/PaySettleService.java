package com.yingju.pay;

import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.yingju.entity.Package;
import com.yingju.entity.PointsTransaction;
import com.yingju.entity.RechargeOrder;
import com.yingju.entity.Tenant;
import com.yingju.entity.User;
import com.yingju.mapper.PackageMapper;
import com.yingju.mapper.PointsTransactionMapper;
import com.yingju.mapper.RechargeOrderMapper;
import com.yingju.mapper.TenantMapper;
import com.yingju.mapper.UserMapper;
import com.yingju.util.Secure;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.Date;

/**
 * [v293] 支付落账（改单 + 加积分 + 写流水），全项目<b>唯一</b>允许把订单变成 paid 的地方。
 *
 * <p>为什么单独成一个 Bean 而不是 PayService 里的方法：
 * {@code @Transactional} 靠 Spring 代理生效，<b>类内自调用不走代理</b>，
 * 写在 PayService 里被自己调用等于没有事务。与 {@code SmsAttemptRecorder}、
 * {@code VerifyAttemptRecorder} 同一处理方式。
 *
 * <p>🔴 幂等靠 SQL 条件更新，不靠 Java 判断：
 * <pre>
 *   UPDATE recharge_orders SET status='paid', ... WHERE id=? AND status='pending'
 * </pre>
 * 影响行数 == 1 才加积分。支付平台的回调会重复推送同一笔单（5 秒 / 15 秒 / 30 分 / 60 分 / 5 小时），
 * 写成「先 select 判断 pending 再 update」在并发下两个线程会同时判定为 pending，加两次积分。
 *
 * <p>🔴 加积分必须和改状态在<b>同一个事务</b>里：
 * 只改状态成功、加积分失败（比如连接断了）→ 用户付了钱永远拿不到积分，
 * 而且后续回调都因 status 已是 paid 而直接返回 success，再也不会重试。
 * 同一事务保证两者要么都成、要么都回滚成 pending 等下一轮。
 */
@Slf4j
@Service
public class PaySettleService {

    private final RechargeOrderMapper orderMapper;
    private final UserMapper userMapper;
    private final TenantMapper tenantMapper;
    private final PointsTransactionMapper txMapper;
    private final PackageMapper packageMapper;

    public PaySettleService(RechargeOrderMapper orderMapper, UserMapper userMapper,
                            TenantMapper tenantMapper, PointsTransactionMapper txMapper,
                            PackageMapper packageMapper) {
        this.orderMapper = orderMapper;
        this.userMapper = userMapper;
        this.tenantMapper = tenantMapper;
        this.txMapper = txMapper;
        this.packageMapper = packageMapper;
    }

    /**
     * 确认收款并加积分。
     *
     * @param orderId     充值订单 id
     * @param tradeNo     支付平台订单号（trade_no）
     * @param apiTradeNo  第三方单号（api_trade_no），可为空
     * @param payload     原始报文（回调 query string 或查单 JSON），排障用
     * @param paidAt      支付完成时间，取平台给的 endtime；没有就传当前时间
     * @return true = 本次真的加了积分；false = 已被处理过（重复回调 / 并发请求）
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean settle(String orderId, String tradeNo, String apiTradeNo, String payload, Date paidAt) {
        int n = orderMapper.update(null, new LambdaUpdateWrapper<RechargeOrder>()
                .set(RechargeOrder::getStatus, "paid")
                .set(RechargeOrder::getTransactionId, tradeNo)
                .set(RechargeOrder::getApiTradeNo, apiTradeNo)
                .set(RechargeOrder::getPaidAt, paidAt == null ? new Date() : paidAt)
                .set(RechargeOrder::getNotifyPayload, payload)
                .eq(RechargeOrder::getId, orderId)
                .eq(RechargeOrder::getStatus, "pending"));

        if (n != 1) {
            log.info("[PAY] 订单 {} 非 pending（影响行数={}），判定为重复回调，跳过加积分", orderId, n);
            return false;
        }

        RechargeOrder order = orderMapper.selectById(orderId);
        if (order == null) {
            throw new IllegalStateException("订单在结算时消失：" + orderId);
        }

        int base = order.getCredits() == null ? 0 : order.getCredits();
        int bonus = order.getBonusCredits() == null ? 0 : order.getBonusCredits();
        int credits = base + bonus;

        // 加积分：原子自增 + 回读。整值写回在并发下会静默丢更新（[v187] 已踩过一次）
        userMapper.update(null, new LambdaUpdateWrapper<User>()
                .setSql("credits = credits + " + credits)
                .eq(User::getId, order.getUserId()));
        User after = userMapper.selectById(order.getUserId());
        int newBalance = after == null || after.getCredits() == null ? credits : after.getCredits();

        String label = packageLabel(order.getPackageId());
        PointsTransaction tx = new PointsTransaction();
        tx.setId(Secure.uuid());
        tx.setUserId(order.getUserId());
        tx.setType("recharge");
        tx.setCredits(BigDecimal.valueOf(credits));
        tx.setProjectId("-");
        tx.setNodeName(label);
        tx.setModelName("-");
        tx.setTokens(0);
        tx.setBalanceAfter(BigDecimal.valueOf(newBalance));
        tx.setStatus("success");
        tx.setCreatedAt(new Date());
        txMapper.insert(tx);

        bumpTenantQuota(order.getUserId(), credits);
        bumpPackageSales(order.getPackageId());

        log.info("[PAY] 落账成功 order={} user={} credits={} balance={} tradeNo={}",
                orderId, order.getUserId(), credits, newBalance, tradeNo);
        return true;
    }

    private String packageLabel(String packageId) {
        if (packageId == null || packageId.isBlank() || "-".equals(packageId)) {
            return "充值·自定义金额";
        }
        try {
            Package pkg = packageMapper.selectById(packageId);
            return pkg == null || pkg.getName() == null ? "充值·套餐" : "充值·" + pkg.getName();
        } catch (Exception e) {
            return "充值·套餐";
        }
    }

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

    private void bumpPackageSales(String packageId) {
        if (packageId == null || packageId.isBlank() || "-".equals(packageId)) {
            return;
        }
        try {
            Package pkg = packageMapper.selectById(packageId);
            if (pkg == null) {
                return;
            }
            int sales = pkg.getSalesCount() == null ? 0 : pkg.getSalesCount();
            packageMapper.update(null, new LambdaUpdateWrapper<Package>()
                    .set(Package::getSalesCount, sales + 1)
                    .eq(Package::getId, packageId));
        } catch (Exception e) {
            log.warn("[PAY] 更新套餐销量失败（不影响到账）：{}", e.toString());
        }
    }
}
