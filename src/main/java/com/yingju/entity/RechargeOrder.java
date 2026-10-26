package com.yingju.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.math.BigDecimal;
import java.util.Date;

/** 充值订单表 recharge_orders */
@Data
@TableName("recharge_orders")
public class RechargeOrder {

    @TableId(type = IdType.INPUT)
    private String id;

    private String userId;
    private String packageId;
    private BigDecimal originalPrice;
    private BigDecimal actualPrice;
    private Integer credits;
    private Integer bonusCredits;
    /** paid */
    private String status;
    private Date createdAt;
}
