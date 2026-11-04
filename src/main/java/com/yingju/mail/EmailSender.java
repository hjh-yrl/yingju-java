package com.yingju.mail;

/**
 * [v292] 邮件通道抽象。
 *
 * <p>与 {@code SmsSender} 同一套分工：实现方只负责「把这条信发出去」，
 * 限流、入库、核销一律在业务层做，换通道（SMTP / 阿里云 DirectMail）不影响业务逻辑。
 *
 * <p>与短信那套的区别：短信靠 {@code @ConditionalOnProperty} 在**启动时**选实现，
 * 邮局参数却存在 sys_mail_config 里、后台改完要**即时生效**，所以这里只有一个实现
 * （{@link SmtpEmailSender}），由它在每次发信前读当前配置决定「真发」还是「只写日志」。
 */
public interface EmailSender {

    /**
     * 发送验证码。失败必须抛异常，由调用方作废验证码记录 ——
     * 绝不能「发失败但库里留一条有效码」或「失败还占着 60s 冷却」。
     */
    void sendCode(String to, String code, String scene);

    /** 发一封配置自检邮件（后台「发送测试邮件」用），失败抛异常并把上游原因带出来 */
    void sendTest(String to);

    /** 当前是否走真实发信（false = 只写日志，此时接口可回传 devCode 便于本地自测） */
    boolean realChannel();
}
