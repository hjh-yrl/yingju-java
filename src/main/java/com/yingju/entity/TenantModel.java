package com.yingju.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

/** 租户可用模型表 tenant_models（租户模型池，授权过滤） */
@Data
@TableName("tenant_models")
public class TenantModel {

    @TableId(type = IdType.INPUT)
    private String id;

    private String tenantId;
    private String modelId;
    private Date createdAt;
}
