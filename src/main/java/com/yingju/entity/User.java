package com.yingju.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

/** 用户表 users（密码哈希 salt$sha256(salt+pwd)，不存明文） */
@Data
@TableName("users")
public class User {

    @TableId(type = IdType.INPUT)
    private String id;

    private String username;
    private String passwordHash;
    private String nickname;
    private String phone;
    private String tenantId;
    /** user / tenant_admin / admin */
    private String role;
    private Integer credits;
    private String memberLevel;
    /** active / disabled */
    private String status;
    private Date createdAt;
}
