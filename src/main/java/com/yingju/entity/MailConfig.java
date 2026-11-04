package com.yingju.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

/**
 * [v292] 邮件服务配置表 sys_mail_config（后台「系统设置 → 邮件服务」可改）。
 *
 * <p>单行生效：id 固定为 1。与 {@code sys_storage_config}（[v120]）同一套模式 ——
 * 参数不写死在 application.yml，管理员改完即刷新发送器，不用重启服务。
 *
 * <p>provider=log 时验证码只写后端日志（本地自测/未配邮局时不让注册链路断掉）；
 * provider=smtp 时走真实 SMTP 发信。
 */
@Data
@TableName("sys_mail_config")
public class MailConfig {

    @TableId(type = IdType.INPUT)
    private Long id;

    /** log=只写日志 / smtp=真实发信 */
    private String provider;

    /** SMTP 服务器，如 smtp.qq.com */
    private String host;

    /** 465=SSL / 587=STARTTLS / 25=明文 */
    private Integer port;

    /** SMTP 登录账号，通常等于发件邮箱 */
    private String username;

    /** 授权码（QQ/163 是 16 位授权码，不是登录密码） */
    private String password;

    /** 收件人看到的发件人名称 */
    private String fromName;

    /** 1=SSL(465) / 0=STARTTLS(587) */
    private Integer sslEnabled;

    /** 总开关；关掉后回落为 log，不会卡住注册 */
    private Integer enabled;

    private Date updatedAt;
    private String updatedBy;
}
