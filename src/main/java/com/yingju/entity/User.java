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
    /** [v292] 邮箱（注册/登录用，唯一；历史用户为 null） */
    private String email;
    /** [v292] 1=经验证码验证过；0=历史数据或个人中心直接改（用户要求改绑不验证） */
    private Integer emailVerified;
    private String tenantId;
    /** user / tenant_admin / admin */
    private String role;
    private Integer credits;
    private String memberLevel;
    /** active / disabled */
    private String status;
    private Date createdAt;
}
