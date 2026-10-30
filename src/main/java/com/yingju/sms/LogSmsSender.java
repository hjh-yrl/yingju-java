package com.yingju.sms;

import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * [v281] 日志通道：不发真短信，只把验证码打到后端日志，供本地联调/自测零成本使用。
 * 默认实现（provider 缺失或 = log），生产环境必须显式切到 aliyun，否则用户永远收不到码。
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "yingju.sms.provider", havingValue = "log", matchIfMissing = true)
public class LogSmsSender implements SmsSender {

    @Override
    public void sendCode(String phone, String code, String scene) {
        log.info("[SMS-DEV] 未接真实通道，验证码仅写日志：phone={} scene={} code={}",
                phone, scene == null || scene.isBlank() ? "register" : scene, code);
    }

    @Override
    public boolean logOnly() {
        return true;
    }
}
