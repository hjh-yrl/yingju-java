package com.yingju.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

/** 租户表 tenants */
@Data
@TableName("tenants")
public class Tenant {

    @TableId(type = IdType.INPUT)
    private String id;

    private String name;
    private String status;
    private Integer quota;
    private Integer usedQuota;
    private Integer userCount;
    private Integer projectCount;
    /** json 数组字符串，如 ["短剧创作","漫剧创作"] */
    private String permissions;
    private Date createdAt;
}
