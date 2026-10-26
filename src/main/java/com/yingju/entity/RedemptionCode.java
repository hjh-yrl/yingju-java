package com.yingju.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

/** 兑换码表 redemption_codes（0未使用/1已使用/2作废） */
@Data
@TableName("redemption_codes")
public class RedemptionCode {

    @TableId(type = IdType.INPUT)
    private String id;

    private String code;
    private String tenantId;
    private Integer credits;
    /** 0/1/2 */
    private Integer status;
    private String usedBy;
    private Date usedAt;
    private Date expireAt;
    private String createdBy;
    private String remark;
    private Date createdAt;
}
