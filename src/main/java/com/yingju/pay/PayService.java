package com.yingju.pay;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.yingju.common.ApiException;
import com.yingju.dto.Dtos;
import com.yingju.entity.MemberLevel;
import com.yingju.entity.Package;
import com.yingju.entity.PayConfig;
import com.yingju.entity.RechargeOrder;
import com.yingju.entity.User;
import com.yingju.mapper.MemberLevelMapper;
import com.yingju.mapper.PackageMapper;
import com.yingju.mapper.RechargeOrderMapper;
import com.yingju.mapper.UserMapper;
import com.yingju.security.LoginUser;
import com.yingju.util.Secure;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

/**
 * [v293] 真实支付编排：建单 → 唤起支付 → 确认到账。
 *
 * <p>🔴 全局唯一原则：<b>只有 {@link PaySettleService#settle} 能把订单变成 paid 并加积分。</b>
 * 任何其它地方直接给 users.credits 加数，都等于重开了那个白送积分的后门。
 *
 * <p>🔴 确认到账以<b>主动查单</b>为准，不以回调为准：
 * <ol>
 *   <li>epay 的回调重试只有 5 次（5 秒 / 15 秒 / 30 分 / 60 分 / 5 小时），
 *       5 次全失败就永久停发，服务正好在那几个时间点重启就丢单；</li>
 *   <li>回调密钥是 MD5 时代的设计，V2 虽改用 RSA，但用户侧暂无平台公钥可验 ——
 *       无法验证的回调不能作为「加积分」的依据；</li>
 *   <li>查单走服务器到平台的 HTTPS 直连，返回 {@code status=1} 才是钱真的到了。</li>
 * </ol>
 * 因此回调只当「有动静了」的通知，收到后立刻查单；伪造回调最多触发一次无效查单，拿不到积分。
 */
@Slf4j
@Service
public class PayService {

    /** 支付方式白名单：只放这两个，其它值平台会返错 */
    private static final List<String> ALLOW_TYPES = List.of("alipay", "wxpay");

    /** 订单有效期：30 分钟。超过这个时间用户再付钱，平台侧一般也会拒绝 */
    private static final int EXPIRE_MINUTES = 30;

    /** 单笔金额上限：防手滑输成 100000 */
    private static final BigDecimal MAX_AMOUNT = BigDecimal.valueOf(50000);

    /** 同一订单两次主动查单的最小间隔，防止前端高频轮询把平台打爆 */
    private static final long QUERY_THROTTLE_MS = 2000L;

    private final RechargeOrderMapper orderMapper;
    private final PackageMapper packageMapper;
    private final MemberLevelMapper memberLevelMapper;
    private final UserMapper userMapper;
    private final PayConfigService configService;
    private final PaySettleService settleService;
    private final EpayClient client;
    /** [v296] V1（MD5）客户端，与 V2（RSA）并存，按 provider / 订单 pay_channel 分派 */
    private final EpayV1Client v1Client;

    /** orderId → 上次查单时间戳 */
    private final ConcurrentHashMap<String, Long> lastQueryAt = new ConcurrentHashMap<>();

    public PayService(RechargeOrderMapper orderMapper, PackageMapper packageMapper,
                      MemberLevelMapper memberLevelMapper, UserMapper userMapper,
                      PayConfigService configService, PaySettleService settleService,
                      EpayClient client, EpayV1Client v1Client) {
        this.orderMapper = orderMapper;
        this.packageMapper = packageMapper;
        this.memberLevelMapper = memberLevelMapper;
        this.userMapper = userMapper;
        this.configService = configService;
        this.settleService = settleService;
        this.client = client;
        this.v1Client = v1Client;
    }

    /* ================= 建单 ================= */

    /**
     * [v299] 充值页要用的公开配置（不含任何密钥）。
     *
     * <p>前端不再把「最低 1 元」「1 元 = 50 积分」写死：那套数字与后台配置脱节后，
     * 管理员把最低金额改成 0.1 也不生效，用户输 0.1 点支付会静默无反应。
     */
    public Dtos.PayPublicConfigResp publicConfig() {
        PayConfig cfg = configService.current();
        return new Dtos.PayPublicConfigResp(
                configService.ready(cfg),
                cfg.getMinAmount() == null ? BigDecimal.ONE : cfg.getMinAmount(),
                cfg.getCreditRate() == null ? BigDecimal.valueOf(50) : cfg.getCreditRate(),
                MAX_AMOUNT);
    }

    public Dtos.PayCreateResp create(LoginUser user, Dtos.PayCreateReq req, String clientIp) {
        PayConfig cfg = configService.current();
        if (!configService.ready(cfg)) {
            throw ApiException.badRequest("支付通道尚未开通。请联系管理员，或使用兑换码充值。");
        }
        String notifyUrl = notifyUrl(cfg, "notify");
        if (notifyUrl == null) {
            throw ApiException.badRequest("支付未配置回调地址（后台「系统设置 → 支付服务」的 notify_base），无法发起支付");
        }

        BigDecimal amount;
        Integer baseCredits;
        Integer bonusCredits = 0;
        BigDecimal originalPrice;
        String packageId = null;
        String goodsName;

        if (req != null && notBlank(req.packageId())) {
            Package pkg = packageMapper.selectById(req.packageId());
            if (pkg == null) {
                throw ApiException.notFound("套餐不存在");
            }
            if (pkg.getStatus() == null || !"enabled".equals(pkg.getStatus())) {
                throw ApiException.badRequest("套餐已下架，请选择其他套餐");
            }
            originalPrice = pkg.getPrice() == null ? BigDecimal.ZERO : pkg.getPrice();
            amount = actualPrice(originalPrice, pkg, user);
            baseCredits = pkg.getCredits() == null ? 0 : pkg.getCredits();
            bonusCredits = pkg.getBonusCredits() == null ? 0 : pkg.getBonusCredits();
            packageId = pkg.getId();
            goodsName = "积分套餐·" + nz(pkg.getName());
        } else if (req != null && req.money() != null) {
            amount = req.money().setScale(2, RoundingMode.HALF_UP);
            BigDecimal min = cfg.getMinAmount() == null ? BigDecimal.ONE : cfg.getMinAmount();
            if (amount.compareTo(min) < 0) {
                throw ApiException.badRequest("最低支付金额 " + min.toPlainString() + " 元");
            }
            if (amount.compareTo(MAX_AMOUNT) > 0) {
                throw ApiException.badRequest("单笔金额不能超过 " + MAX_AMOUNT.toPlainString() + " 元，如需大额请联系客服");
            }
            baseCredits = configService.creditsForMoney(cfg, amount);
            if (baseCredits <= 0) {
                throw ApiException.badRequest("金额太小，折算后不足 1 积分");
            }
            originalPrice = amount;
            goodsName = "积分充值 " + baseCredits + " 积分";
        } else {
            throw ApiException.badRequest("请选择套餐或填写充值金额");
        }

        if (amount.compareTo(BigDecimal.ZERO) <= 0) {
            throw ApiException.badRequest("订单金额必须大于 0");
        }

        String type = notBlank(req.type()) && ALLOW_TYPES.contains(req.type().trim())
                ? req.type().trim()
                : "alipay";
        String device = "mobile".equalsIgnoreCase(nz(req.device())) ? "mobile" : "pc";

        String outTradeNo = genOutTradeNo();
        Date now = new Date();
        RechargeOrder order = new RechargeOrder();
        order.setId(Secure.uuid());
        order.setOutTradeNo(outTradeNo);
        order.setUserId(user.id());
        order.setPackageId(packageId);
        order.setOriginalPrice(originalPrice);
        order.setActualPrice(amount);
        order.setCredits(baseCredits);
        order.setBonusCredits(bonusCredits);
        order.setStatus("pending");
        // [v296] 记下实际走的协议：补单/查单时按它选客户端（V2 的 epay 和 V1 的 epay_v1 返回结构不同）
        order.setPayChannel(PayConfigService.isV1(cfg) ? "epay_v1" : "epay");
        order.setExpiredAt(new Date(now.getTime() + EXPIRE_MINUTES * 60_000L));
        order.setCreatedAt(now);
        orderMapper.insert(order);

        Map<String, String> p = new LinkedHashMap<>();
        String payType;
        String payInfo;
        String tradeNo;

        if (PayConfigService.isV1(cfg)) {
            /* ---------- V1（MD5 / mapi.php） ---------- */
            // 文档 [API接口支付]：pid/type/out_trade_no/notify_url/name/money/clientip 是必填，
            // return_url/device/param 可选。签名与 sign_type=MD5 由 EpayV1Client 统一补。
            p.put("type", type);
            p.put("out_trade_no", outTradeNo);
            p.put("notify_url", notifyUrl);
            String returnUrl = notifyUrl(cfg, "return");
            if (returnUrl != null) {
                p.put("return_url", returnUrl);
            }
            p.put("name", truncateUtf8(goodsName, 120));
            p.put("money", amount.toPlainString());
            // clientip 在 mapi.php 里是必填项，取不到真实 IP 时给回环地址，别让整单失败
            p.put("clientip", notBlank(clientIp) ? clientIp.trim() : "127.0.0.1");
            p.put("device", device);

            JsonNode r;
            try {
                r = v1Client.create(cfg, p);
            } catch (Exception e) {
                closeOrder(order.getId(), "发起支付异常：" + e.getMessage());
                throw new ApiException(502, "发起支付失败：" + e.getMessage());
            }
            // 🔴 V1 的成功码是 1（V2 才是 0），照 V2 写会把每笔成功单判成失败
            if (r.path("code").asInt(-1) != 1) {
                String msg = nz(r.path("msg").asText(""));
                closeOrder(order.getId(), msg);
                throw new ApiException(502, "发起支付失败：" + (msg.isEmpty() ? "平台返回业务错误" : msg));
            }
            // payurl / qrcode / urlscheme 只会返回其中一个（文档原话）
            String qrcode = nz(r.path("qrcode").asText(""));
            String payurl = nz(r.path("payurl").asText(""));
            String urlscheme = nz(r.path("urlscheme").asText(""));
            tradeNo = nz(r.path("trade_no").asText(""));
            if (!qrcode.isEmpty()) {
                payType = "qrcode";
                payInfo = qrcode;
            } else if (!payurl.isEmpty()) {
                payType = "jump";
                payInfo = payurl;
            } else {
                payType = "jump";
                payInfo = urlscheme;
            }
            if (payInfo.isEmpty()) {
                closeOrder(order.getId(), "平台未返回支付地址： " + r);
                throw new ApiException(502, "发起支付失败：平台未返回支付地址（payurl/qrcode 都为空）");
            }
        } else {
            /* ---------- V2（RSA / /api/pay/create） ---------- */
            p.put("method", "web");
            p.put("type", type);
            p.put("device", device);
            p.put("out_trade_no", outTradeNo);
            p.put("notify_url", notifyUrl);
            String returnUrl = notifyUrl(cfg, "return");
            if (returnUrl != null) {
                p.put("return_url", returnUrl);
            }
            p.put("name", truncateUtf8(goodsName, 120));
            p.put("money", amount.toPlainString());
            if (notBlank(clientIp)) {
                p.put("clientip", clientIp.trim());
            }

            JsonNode r;
            try {
                r = client.create(cfg, p);
            } catch (Exception e) {
                closeOrder(order.getId(), "发起支付异常：" + e.getMessage());
                throw new ApiException(502, "发起支付失败：" + e.getMessage());
            }

            if (r.path("code").asInt(-1) != 0) {
                String msg = nz(r.path("msg").asText(""));
                closeOrder(order.getId(), msg);
                throw new ApiException(502, "发起支付失败：" + (msg.isEmpty() ? "平台返回业务错误" : msg));
            }

            payType = nz(r.path("pay_type").asText(""));
            payInfo = nz(r.path("pay_info").asText(""));
            tradeNo = nz(r.path("trade_no").asText(""));
        }

        orderMapper.update(null, new LambdaUpdateWrapper<RechargeOrder>()
                .set(RechargeOrder::getTransactionId, tradeNo)
                .set(RechargeOrder::getPayType, payType)
                .eq(RechargeOrder::getId, order.getId()));

        log.info("[PAY] 建单 outTradeNo={} user={} amount={} credits={} payType={} tradeNo={}",
                outTradeNo, user.id(), amount.toPlainString(),
                baseCredits + bonusCredits, payType, tradeNo);

        return new Dtos.PayCreateResp(outTradeNo, payType, payInfo, amount,
                baseCredits + bonusCredits, Secure.fmtCn(order.getExpiredAt()));
    }

    /** 实付 = 套餐价 × 套餐折扣 × 会员折扣（与 PackagesService.order 同一口径，避免两处算出两个价） */
    private BigDecimal actualPrice(BigDecimal price, Package pkg, LoginUser user) {
        BigDecimal pkgDiscount = pkg.getDiscount() == null ? BigDecimal.ONE : pkg.getDiscount();
        BigDecimal levelDiscount = BigDecimal.ONE;
        if (user.memberLevel() != null) {
            MemberLevel lvl = memberLevelMapper.selectOne(new LambdaQueryWrapper<MemberLevel>()
                    .eq(MemberLevel::getLevel, user.memberLevel()).last("limit 1"));
            if (lvl != null && lvl.getDiscount() != null) {
                levelDiscount = lvl.getDiscount();
            }
        }
        return price.multiply(pkgDiscount).multiply(levelDiscount).setScale(2, RoundingMode.HALF_UP);
    }

    /* ================= 回调 ================= */

    /**
     * 处理平台异步通知（GET）。
     *
     * @return 给平台的纯文本响应：{@code success} 表示收到，其它会触发重试
     */
    public String notify(Map<String, String> params) {
        String outTradeNo = params.get("out_trade_no");
        String raw = params.toString();
        if (!notBlank(outTradeNo)) {
            log.warn("[PAY] 回调缺少 out_trade_no：{}", raw);
            return "fail";
        }
        RechargeOrder order = findByOutTradeNo(outTradeNo);
        if (order == null) {
            log.warn("[PAY] 回调订单不存在 outTradeNo={}", outTradeNo);
            return "fail";
        }
        if ("paid".equals(order.getStatus())) {
            return "success";
        }

        PayConfig cfg = configService.current();
        // [v296] 按订单实际走过的协议验签：V1 是 MD5(排序串+商户密钥)，V2 是平台公钥 RSA
        boolean v1Order = isV1Order(order);
        if (v1Order) {
            String mk = cfg.getMerchantKey();
            if (notBlank(mk)) {
                if (!EpayV1Client.verify(params, mk)) {
                    log.warn("[PAY] V1 回调验签失败，改为以查单结果为准 outTradeNo={} raw={}", outTradeNo, raw);
                }
                // V1 回调只有 TRADE_SUCCESS 才是成功；其它状态（如未支付）不用查单，直接回 fail 让平台别再重试
                String tradeStatus = params.get("trade_status");
                if (notBlank(tradeStatus) && !"TRADE_SUCCESS".equalsIgnoreCase(tradeStatus)) {
                    log.info("[PAY] V1 回调非成功状态 outTradeNo={} trade_status={}", outTradeNo, tradeStatus);
                    return "fail";
                }
            } else {
                log.info("[PAY] V1 未配置商户密钥，回调仅作通知、以查单为准 outTradeNo={}", outTradeNo);
            }
        } else {
            String pub = cfg.getPlatformPublicKey();
            if (notBlank(pub)) {
                if (!RsaSign.verify(params, pub)) {
                    log.warn("[PAY] 回调验签失败，改为以查单结果为准 outTradeNo={} raw={}", outTradeNo, raw);
                }
            } else {
                log.info("[PAY] 未配置平台公钥，回调仅作通知、以查单为准 outTradeNo={}", outTradeNo);
            }
        }

        return confirmByQuery(cfg, order, "notify", raw);
    }

    /** 订单是否走 V1（MD5）通道。以订单落库时的 pay_channel 为准，避免切换通道后老订单被误判 */
    private static boolean isV1Order(RechargeOrder order) {
        return order != null && "epay_v1".equalsIgnoreCase(order.getPayChannel());
    }

    /* ================= 前端轮询 ================= */

    public Dtos.PayStatusResp status(String userId, String outTradeNo) {
        if (!notBlank(outTradeNo)) {
            throw ApiException.badRequest("缺少订单号");
        }
        RechargeOrder order = findByOutTradeNo(outTradeNo);
        if (order == null || !order.getUserId().equals(userId)) {
            throw ApiException.notFound("订单不存在");
        }

        if ("pending".equals(order.getStatus()) && shouldQuery(order)) {
            PayConfig cfg = configService.current();
            if (configService.ready(cfg)) {
                confirmByQuery(cfg, order, "poll", "poll");
                RechargeOrder fresh = orderMapper.selectById(order.getId());
                if (fresh != null) {
                    order = fresh;
                }
            }
        }

        int credits = (order.getCredits() == null ? 0 : order.getCredits())
                + (order.getBonusCredits() == null ? 0 : order.getBonusCredits());
        User u = userMapper.selectById(userId);
        return new Dtos.PayStatusResp(order.getStatus(), credits,
                u == null || u.getCredits() == null ? 0 : u.getCredits());
    }

    /** 刚下单的 3 秒内不查（用户还没来得及付），超时的单也不再查 */
    private boolean shouldQuery(RechargeOrder order) {
        if (order.getCreatedAt() == null) {
            return false;
        }
        long age = System.currentTimeMillis() - order.getCreatedAt().getTime();
        if (age < 3000L) {
            return false;
        }
        if (order.getExpiredAt() != null && System.currentTimeMillis() > order.getExpiredAt().getTime()) {
            return false;
        }
        Long last = lastQueryAt.get(order.getId());
        if (last != null && System.currentTimeMillis() - last < QUERY_THROTTLE_MS) {
            return false;
        }
        if (lastQueryAt.size() > 5000) {
            lastQueryAt.clear();
        }
        lastQueryAt.put(order.getId(), System.currentTimeMillis());
        return true;
    }

    /* ================= 定时补单 ================= */

    /**
     * 扫待支付订单主动补账：回调丢了的那部分靠这里兜住。
     *
     * @return 本次补成功的单数
     */
    public int reconcilePending() {
        PayConfig cfg = configService.current();
        if (!configService.ready(cfg)) {
            return 0;
        }
        Date from = new Date(System.currentTimeMillis() - 2 * 3600_000L);
        Date to = new Date(System.currentTimeMillis() - 60_000L);
        List<RechargeOrder> rows;
        try {
            rows = orderMapper.selectList(new LambdaQueryWrapper<RechargeOrder>()
                    .eq(RechargeOrder::getStatus, "pending")
                    // [v296] 两种真实通道都要扫：V2 记 epay、V1 记 epay_v1
                    .in(RechargeOrder::getPayChannel, "epay", "epay_v1")
                    .gt(RechargeOrder::getCreatedAt, from)
                    .lt(RechargeOrder::getCreatedAt, to)
                    .orderByAsc(RechargeOrder::getCreatedAt)
                    .last("limit 50"));
        } catch (Exception e) {
            log.warn("[PAY] 补单扫描失败：{}", e.toString());
            return 0;
        }
        int fixed = 0;
        for (RechargeOrder o : rows) {
            try {
                if ("success".equals(confirmByQuery(cfg, o, "reconcile", "cron"))) {
                    fixed++;
                }
            } catch (Exception e) {
                log.warn("[PAY] 补单失败 outTradeNo={}：{}", o.getOutTradeNo(), e.toString());
            }
        }
        // 超过 2 小时仍是 pending 的，关掉，避免永远躺在列表里
        orderMapper.update(null, new LambdaUpdateWrapper<RechargeOrder>()
                .set(RechargeOrder::getStatus, "closed")
                .eq(RechargeOrder::getStatus, "pending")
                .in(RechargeOrder::getPayChannel, "epay", "epay_v1")
                .lt(RechargeOrder::getCreatedAt, from));
        if (fixed > 0) {
            log.info("[PAY] 补单任务：本轮补账 {} 笔", fixed);
        }
        return fixed;
    }

    /* ================= 内部 ================= */

    /**
     * 主动查单并决定是否落账。
     *
     * <p>三道闸门：成功码 → {@code status=1} → 回调金额与订单金额一致。
     * 第三道防的是平台侧配错金额/订单串号：验签只能证明报文来源，证明不了金额对得上。
     *
     * <p>[v296] 成功码按协议分：V2 {@code code=0}、V1 {@code code=1}。status/money/trade_no/
     * api_trade_no/endtime 两条通道字段名一致，所以只有「调哪个客户端 + 成功码」两处分叉。
     */
    private String confirmByQuery(PayConfig cfg, RechargeOrder order, String source, String raw) {
        boolean v1Order = isV1Order(order);
        JsonNode r;
        try {
            r = v1Order ? v1Client.query(cfg, order.getOutTradeNo()) : client.query(cfg, order.getOutTradeNo());
        } catch (Exception e) {
            log.warn("[PAY] 查单失败({}) outTradeNo={}：{}", source, order.getOutTradeNo(), e.toString());
            return "fail";
        }

        int okCode = v1Order ? 1 : 0;
        if (r.path("code").asInt(-1) != okCode) {
            log.warn("[PAY] 查单返回业务错误({}) outTradeNo={} msg={}",
                    source, order.getOutTradeNo(), r.path("msg").asText(""));
            return "fail";
        }

        int st = r.path("status").asInt(-1);
        if (st != 1) {
            // 0=未支付 2=已退款 3=已冻结 4=预授权，都不该加积分
            log.info("[PAY] 订单未支付({}) outTradeNo={} status={}", source, order.getOutTradeNo(), st);
            return "fail";
        }

        BigDecimal paidMoney = parseMoney(r.path("money").asText(""));
        if (paidMoney == null || order.getActualPrice() == null
                || paidMoney.compareTo(order.getActualPrice()) != 0) {
            log.error("[PAY] 🔴 金额不符，拒绝落账({}) outTradeNo={} 回调={} 订单={}，需人工核对",
                    source, order.getOutTradeNo(), r.path("money").asText(""), order.getActualPrice());
            return "fail";
        }

        boolean credited = settleService.settle(
                order.getId(),
                r.path("trade_no").asText(order.getTransactionId()),
                r.path("api_trade_no").asText(null),
                raw + " | query=" + r,
                parseTime(r.path("endtime").asText("")));
        log.info("[PAY] 落账({}) outTradeNo={} 本次加积分={}", source, order.getOutTradeNo(), credited);
        return "success";
    }

    private void closeOrder(String orderId, String reason) {
        try {
            orderMapper.update(null, new LambdaUpdateWrapper<RechargeOrder>()
                    .set(RechargeOrder::getStatus, "closed")
                    .set(RechargeOrder::getNotifyPayload, "建单失败：" + nz(reason))
                    .eq(RechargeOrder::getId, orderId)
                    .eq(RechargeOrder::getStatus, "pending"));
        } catch (Exception e) {
            log.warn("[PAY] 关闭订单失败 {}：{}", orderId, e.toString());
        }
    }

    private RechargeOrder findByOutTradeNo(String outTradeNo) {
        return orderMapper.selectOne(new LambdaQueryWrapper<RechargeOrder>()
                .eq(RechargeOrder::getOutTradeNo, outTradeNo).last("limit 1"));
    }

    /**
     * 拼回调/跳转地址。
     *
     * @param kind notify = 后端回调（notify_base 可能带 /api 反代前缀）；
     *             return = 支付完跳回前端（用 front_base，没配就退回用 notify_base 的 origin）
     */
    private String notifyUrl(PayConfig cfg, String kind) {
        String base = "notify".equals(kind) ? cfg.getNotifyBase() : cfg.getFrontBase();
        if (!notBlank(base)) {
            if ("notify".equals(kind)) {
                return null;
            }
            // 前端地址没单独配：退一步用回调地址的域名根
            String nb = cfg.getNotifyBase();
            if (!notBlank(nb)) {
                return null;
            }
            try {
                java.net.URI u = java.net.URI.create(nb.trim());
                base = u.getScheme() + "://" + u.getAuthority();
            } catch (Exception e) {
                return null;
            }
        }
        String b = base.trim();
        while (b.endsWith("/")) {
            b = b.substring(0, b.length() - 1);
        }
        return "notify".equals(kind) ? b + "/pay/notify" : b + "/credits";
    }

    /** YJ + 时间戳 + 6 位随机，22 位；对账时一眼能看出是哪天下的单 */
    private static String genOutTradeNo() {
        String ts = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMddHHmmss"));
        int rnd = ThreadLocalRandom.current().nextInt(0x100000);
        return "YJ" + ts + String.format("%06x", rnd);
    }

    private static BigDecimal parseMoney(String s) {
        try {
            return new BigDecimal(nz(s).trim()).setScale(2, RoundingMode.HALF_UP);
        } catch (Exception e) {
            return null;
        }
    }

    private static Date parseTime(String s) {
        if (!notBlank(s)) {
            return null;
        }
        try {
            return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").parse(s.trim());
        } catch (Exception e) {
            return null;
        }
    }

    /** 商品名按 UTF-8 字节截断：平台限制 127 字节，中文一个字 3 字节 */
    private static String truncateUtf8(String s, int maxBytes) {
        if (s == null) {
            return "";
        }
        byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
        if (bytes.length <= maxBytes) {
            return s;
        }
        int end = s.length();
        while (end > 0 && s.substring(0, end).getBytes(StandardCharsets.UTF_8).length > maxBytes) {
            end--;
        }
        return s.substring(0, end);
    }

    private static boolean notBlank(String s) {
        return s != null && !s.isBlank();
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }
}
