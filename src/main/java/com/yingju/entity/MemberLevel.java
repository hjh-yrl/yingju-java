package com.yingju.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.math.BigDecimal;

/** 会员等级表 member_levels（level 唯一：L1/L2/L3...） */
@Data
@TableName("member_levels")
public class MemberLevel {

    @TableId(type = IdType.INPUT)
    private String id;

    private String level;
    private String name;
    private BigDecimal discount;
    private String benefits;
    private String status;
}
