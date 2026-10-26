package com.yingju.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

/** [v247] assistant_tool_calls */
@Data
@TableName("assistant_tool_calls")
public class AssistantToolCall {
    @TableId(type = IdType.INPUT)
    private String id;
    private String conversationId;
    private String userId;
    private String toolName;
    private String argsJson;
    private String appliedJson;
    private String ignoredKeys;
    private String diffJson;
    private String resultJson;
    private String status;
    private Integer chargeCredits;
    private Date createdAt;
    private Date finishedAt;
}
