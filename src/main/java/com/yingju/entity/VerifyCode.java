package com.yingju.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

/**
 * [v292] 通用验证码表 verify_codes（邮箱/短信共用一套限流与核销）。
 *
 * <p>与 {@link SmsCode} 的关系：短信那条链路（找回密码）仍在用 sms_codes，原样不动；
 * 新链路（邮箱注册）写这张表。列名用中性的 {@code target} 而不是 phone，
 * 免得后面每处查询都要先想「这列到底存的是手机号还是邮箱」。
 */
@Data
@TableName("verify_codes")
public class VerifyCode {

    @TableId(type = IdType.AUTO)
    private Long id;

    /** email / sms */
    private String channel;

    /** 接收方：邮箱地址或手机号 */
    private String target;

    private String code;

    /** register / reset / bind */
    private String scene;

    private Date expireAt;
    private Boolean used;
    private String ip;
    /** 已校验失败次数，达上限即作废（防 6 位码爆破） */
    private Integer attempts;
    private Date createdAt;
}
