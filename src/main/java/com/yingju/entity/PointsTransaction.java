package com.yingju.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.math.BigDecimal;
import java.util.Date;

/** 积分流水表 points_transactions */
@Data
@TableName("points_transactions")
public class PointsTransaction {

    @TableId(type = IdType.INPUT)
    private String id;

    private String userId;
    /** consume / recharge / refund / anomaly */
    private String type;
    private BigDecimal credits;
    private String projectId;
    private String nodeName;
    private String modelName;
    private Integer tokens;
    private BigDecimal balanceAfter;
    /** success / anomaly / ... */
    private String status;
    private Date createdAt;
}
