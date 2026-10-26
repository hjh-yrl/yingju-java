package com.yingju.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

/** 会话表 sessions（登录 token，滑动续期） */
@Data
@TableName("sessions")
public class Session {

    /** 64 位 hex token（服务端生成） */
    @TableId(value = "token", type = IdType.INPUT)
    private String token;

    private String userId;
    private Date expiresAt;
    private Date createdAt;
}
