package com.yingju.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.math.BigDecimal;
import java.util.Date;

/** 调用日志表 api_call_logs（含渠道命中与故障转移扩展） */
@Data
@TableName("api_call_logs")
public class ApiCallLog {

    @TableId(type = IdType.INPUT)
    private String id;

    private String userId;
    private String nodeId;
    private String nodeName;
    private String providerName;
    private String modelName;
    /** success / failed / anomaly */
    private String status;
    private Integer duration;
    private Integer tokens;
    private BigDecimal credits;
    private Integer retryCount;
    private String error;
    private String providerId;
    private String channelId;
    /** json 数组：尝试过的渠道 */
    private String attemptedChannels;
    /** tinyint 0/1：是否发生故障转移 */
    private Integer failover;
    private Date createdAt;
}
