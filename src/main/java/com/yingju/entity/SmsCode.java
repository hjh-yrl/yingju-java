package com.yingju.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

/** 短信验证码表 sms_codes（60s 冷却 / 5min 有效 / 一次性核销） */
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
}
