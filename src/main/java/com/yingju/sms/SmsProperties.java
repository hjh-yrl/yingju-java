package com.yingju.sms;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * [v281] 短信通道配置（yingju.sms.*）。
 * provider=log：只把验证码写日志、零成本，用于本地联调/自测；
 * provider=aliyun：真实调用阿里云短信，签名与模板必须在控制台报备通过后填入。
 */
@Data
@Component
@ConfigurationProperties(prefix = "yingju.sms")
public class SmsProperties {

    /** log=只写日志（默认）/ aliyun=真实发送 */
    private String provider = "log";

    private String accessKeyId = "";
    private String accessKeySecret = "";
    private String endpoint = "https://dysmsapi.aliyuncs.com";
    private String regionId = "cn-hangzhou";

    /** 短信签名，控制台报备通过后填（必须与报备内容完全一致，否则报 isv.SMS_SIGNATURE_ILLEGAL） */
    private String signName = "";
    /** 验证码模板 CODE，形如 SMS_123456789 */
    private String templateCode = "";

    /** 同一手机号发送冷却（秒） */
    private int cooldownSeconds = 60;
    /** 同一手机号每日发送上限，防单号轰炸 */
    private int dailyLimitPerPhone = 10;
    /** 同一 IP 每日发送上限，防刷短信费（被刷一条 0.045 元，10 万条就是 4500 元） */
    private int dailyLimitPerIp = 50;
    /** 单个验证码允许校验失败次数，达到即作废，防 6 位码爆破 */
    private int maxVerifyAttempts = 5;
    /** 验证码有效期（秒） */
    private int codeTtlSeconds = 300;

    /**
     * 是否信任 X-Forwarded-For / X-Real-IP。
     * 后端没在反向代理后面时必须保持 false——XFF 客户端可随意伪造，信任它等于 IP 限流失效。
     */
    private boolean trustProxy = false;

    /** 真实通道是否配置完整（缺任何一项都不允许发，避免静默失败） */
    public boolean aliyunReady() {
        return notBlank(accessKeyId) && notBlank(accessKeySecret) && notBlank(signName) && notBlank(templateCode);
    }

    private static boolean notBlank(String s) {
        return s != null && !s.isBlank();
    }
}
