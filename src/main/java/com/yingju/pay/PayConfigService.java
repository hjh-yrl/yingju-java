package com.yingju.pay;

import com.yingju.entity.PayConfig;
import com.yingju.mapper.PayConfigMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;

/**
 * [v293] 支付配置读取与保存（对应后台「系统设置 → 支付服务」）。
 *
 * <p>沿用 {@code MailConfigService}（[v292]）的 60 秒 TTL 缓存模式：
 * 单实例下后台改完立即 refresh；将来起第二个实例时最多 60 秒后自动跟上，
 * 不会出现「改完配置只有一半请求生效」。
 */
@Slf4j
@Service
public class PayConfigService {

    private static final long CACHE_TTL_MS = 60_000L;

    private final PayConfigMapper mapper;

    private volatile PayConfig cache;
    private volatile long cachedAt;

    public PayConfigService(PayConfigMapper mapper) {
        this.mapper = mapper;
    }

    /** 当前生效配置；表里没有行时回落到 off（绝不让缺配置把充值页打挂） */
    public PayConfig current() {
        long now = System.currentTimeMillis();
        PayConfig c = cache;
        if (c != null && now - cachedAt < CACHE_TTL_MS) {
            return c;
        }
        synchronized (this) {
            if (cache == null || System.currentTimeMillis() - cachedAt >= CACHE_TTL_MS) {
                cache = loadOrDefault();
                cachedAt = System.currentTimeMillis();
            }
            return cache;
        }
    }

    /** 后台保存后调用：下一次读取立即拿到新值 */
    public void refresh() {
        cache = null;
    }

    /**
     * 是否具备真实收款条件。
     *
     * <p>按通道分别判定，两条协议的凭据完全不同：
     * <ul>
     *   <li><b>epay（V2 / RSA）</b>：gateway + pid + 商户私钥；平台公钥<b>不是</b>必需项
     *       （没有公钥时回调只当通知，以主动查单结果为准）；</li>
     *   <li><b>epay_v1（V1 / MD5）</b>：gateway + pid + 商户密钥；不需要私钥，也不需要平台公钥。</li>
     * </ul>
     * 总开关关闭时一律不算就绪。
     */
    public boolean ready(PayConfig c) {
        if (c == null || c.getEnabled() == null || c.getEnabled() != 1
                || !notBlank(c.getPid()) || !notBlank(c.getGateway())) {
            return false;
        }
        if (isV1(c)) {
            return notBlank(c.getMerchantKey());
        }
        return "epay".equalsIgnoreCase(c.getProvider()) && notBlank(c.getPrivateKey());
    }

    /** [v296] 是否走 V1（MD5）：provider=epay_v1。其它一律按 V2 处理 */
    public static boolean isV1(PayConfig c) {
        return c != null && "epay_v1".equalsIgnoreCase(c.getProvider());
    }

    /** [v296] 是否启用任一 epay 通道（用于补单等与协议无关的扫描） */
    public static boolean isEpay(PayConfig c) {
        if (c == null || c.getProvider() == null) {
            return false;
        }
        String p = c.getProvider().toLowerCase();
        return "epay".equals(p) || "epay_v1".equals(p);
    }

    /** 自定义金额 → 积分（按后台配置的汇率，向下取整，绝不多给） */
    public int creditsForMoney(PayConfig c, BigDecimal money) {
        BigDecimal rate = c == null || c.getCreditRate() == null ? BigDecimal.valueOf(50) : c.getCreditRate();
        return money.multiply(rate).setScale(0, java.math.RoundingMode.DOWN).intValue();
    }

    private PayConfig loadOrDefault() {
        PayConfig c = null;
        try {
            c = mapper.selectById(1L);
        } catch (Exception e) {
            log.warn("[PAY] 读取支付配置失败，回落为 off：{}", e.toString());
        }
        if (c == null) {
            c = defaultOffConfig();
        }
        return c;
    }

    private static PayConfig defaultOffConfig() {
        PayConfig c = new PayConfig();
        c.setId(1L);
        c.setProvider("off");
        c.setEnabled(0);
        c.setGateway("");
        c.setPid("");
        c.setMerchantKey("");
        c.setPrivateKey("");
        c.setPlatformPublicKey("");
        c.setNotifyBase("");
        c.setFrontBase("");
        c.setCreditRate(BigDecimal.valueOf(50));
        c.setMinAmount(BigDecimal.ONE);
        return c;
    }

    static boolean notBlank(String s) {
        return s != null && !s.isBlank();
    }
}
