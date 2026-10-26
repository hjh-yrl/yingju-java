package com.yingju.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

/** [v247] assistant_messages */
@Data
@TableName("assistant_messages")
public class AssistantMessage {
    @TableId(type = IdType.INPUT)
    private String id;
    private String conversationId;
    private String role;
    private String content;
    private String reasoning;
    private String toolCalls;
    private String toolCallId;
    private Integer tokensIn;
    private Integer tokensOut;
    private String modelCode;
    private Date createdAt;
}
