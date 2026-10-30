package com.yingju.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

/** 短信验证码表 sms_codes（60s 冷却 / 5min 有效 / 一次性核销 / [v281] IP 日限 + 失败次数上限） */
@Data
@TableName("sms_codes")
public class SmsCode {

    @TableId(type = IdType.AUTO)
    private Long id;

    private String phone;
    private String code;
    private Date expireAt;
    /** 是否已使用 */
    private Boolean used;
    private Date createdAt;
    /** [v281] 请求来源 IP，用于 IP 级日限（防空刷短信费），历史行为 null */
    private String ip;
    /** [v281] 已校验失败次数，达到上限即作废（防 6 位码爆破） */
    private Integer attempts;
}
