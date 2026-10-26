package com.yingju.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

/** [v247] assistant_usage_ledger */
@Data
@TableName("assistant_usage_ledger")
public class AssistantUsageLedger {
    @TableId(type = IdType.INPUT)
    private String id;
    private String userId;
    private String conversationId;
    private Integer tokensIn;
    private Integer tokensOut;
    private Integer reservedCredits;
    private Integer settledCredits;
    private String status;
    private Date createdAt;
    private Date settledAt;
}
