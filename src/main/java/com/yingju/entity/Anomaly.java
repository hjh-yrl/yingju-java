package com.yingju.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.math.BigDecimal;
import java.util.Date;

/** 异常扣费记录表 anomalies */
@Data
@TableName("anomalies")
public class Anomaly {

    @TableId(type = IdType.INPUT)
    private String id;

    private String userId;
    private String tenantName;
    private String username;
    private String nodeName;
    private String modelName;
    private BigDecimal credits;
    private String reason;
    /** tinyint 0/1 */
    private Integer resolved;
    private Date createdAt;
}
