package com.yingju.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

/** [v247] assistant_conversations */
@Data
@TableName("assistant_conversations")
public class AssistantConversation {
    @TableId(type = IdType.INPUT)
    private String id;
    private String userId;
    private String tenantId;
    private String projectId;
    private String pageContext;
    private String title;
    private Date createdAt;
    private Date updatedAt;
}
