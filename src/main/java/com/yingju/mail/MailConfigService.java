package com.yingju.mail;

import com.yingju.entity.MailConfig;
import com.yingju.mapper.MailConfigMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * [v292] 邮件配置读取与保存（对应后台「系统设置 → 邮件服务」）。
 *
 * <p>沿用 {@code sys_storage_config}（[v120]）的模式：单行表 id=1，后台改完调 {@link #refresh()} 即时生效。
 *
 * <p>为什么带 60 秒 TTL 而不是纯内存常驻：将来要是起第二个实例，后台在 A 机改完配置，
 * B 机不会收到通知 —— 有 TTL 最多 60 秒后自己跟上，不至于「改了配置只有一半请求生效」。
 * 单实例时这个 TTL 也保证了 「配置被手工改库」的情况不会一直用旧值。
 */
@Slf4j
@Service
public class MailConfigService {

    private static final long CACHE_TTL_MS = 60_000L;

    private final MailConfigMapper mapper;

    private volatile MailConfig cache;
    private volatile long cachedAt;

    public MailConfigService(MailConfigMapper mapper) {
        this.mapper = mapper;
    }

    /** 当前生效配置；表里没有行时回落到 log 模式（绝不让缺配置把注册流程卡死） */
    public MailConfig current() {
        long now = System.currentTimeMillis();
        MailConfig c = cache;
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
     * 是否具备真实发信条件。
     *
     * <p>四个条件缺一不可：provider=smtp、总开关打开、host 非空、账号密码非空。
     * 任何一项不满足都静默回落为 log —— 后台填到一半就点保存，不能让注册接口直接 500。
     */
    public boolean realChannel(MailConfig c) {
        return c != null
                && "smtp".equalsIgnoreCase(c.getProvider())
                && c.getEnabled() != null && c.getEnabled() == 1
                && notBlank(c.getHost())
                && notBlank(c.getUsername())
                && notBlank(c.getPassword());
    }

    private MailConfig loadOrDefault() {
        MailConfig c = null;
        try {
            c = mapper.selectById(1L);
        } catch (Exception e) {
            log.warn("[MAIL] 读取邮件配置失败，回落为 log 模式：{}", e.toString());
        }
        if (c == null) {
            c = defaultLogConfig();
        }
        return c;
    }

    private static MailConfig defaultLogConfig() {
        MailConfig c = new MailConfig();
        c.setId(1L);
        c.setProvider("log");
        c.setHost("");
        c.setPort(465);
        c.setUsername("");
        c.setPassword("");
        c.setFromName("映剧AI");
        c.setSslEnabled(1);
        c.setEnabled(1);
        return c;
    }

    private static boolean notBlank(String s) {
        return s != null && !s.isBlank();
    }
}
