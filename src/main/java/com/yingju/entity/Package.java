package com.yingju.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.math.BigDecimal;
import java.util.Date;

/** 充值套餐表 packages */
@Data
@TableName("packages")
public class Package {

    @TableId(type = IdType.INPUT)
    private String id;

    private String name;
    private BigDecimal price;
    private Integer credits;
    private Integer bonusCredits;
    /** tinyint 0/1 */
    private Integer isLimited;
    private BigDecimal discount;
    /** enabled / disabled */
    private String status;
    private Integer salesCount;
    private Date createdAt;
}
