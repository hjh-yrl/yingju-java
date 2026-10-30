package com.yingju.sms;

/**
 * [v281] 短信通道抽象。
 * 实现方只负责「把这条验证码发出去」，限流、入库、核销一律在 AuthService 里做，
 * 保证换通道（阿里云/腾讯云/日志）不影响业务逻辑。
 */
public interface SmsSender {

    /**
     * 发送验证码。失败必须抛异常，由调用方回滚验证码记录——
     * 绝不能「发失败但库里留一条有效码」或「失败还占着 60s 冷却」。
     */
    void sendCode(String phone, String code, String scene);

    /** 当前实现是否只写日志（true 时接口才会回传 devCode 便于本地自测） */
    boolean logOnly();
}
