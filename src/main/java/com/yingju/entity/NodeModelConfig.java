package com.yingju.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

/** 节点模型配置表 node_model_configs（每用户每节点一行，绑定供应商/模型/key；网关调用 key 覆盖源） */
@Data
@TableName("node_model_configs")
public class NodeModelConfig {

    @TableId(type = IdType.INPUT)
    private String id;

    private String userId;
    /** 业务节点 script/assets/storyboard/... */
    private String nodeId;
    private String providerId;
    /** 目录模型 id 或 code（用户自选） */
    private String modelId;
    /** 用户级 key 覆盖（自有中转/网关 Token），非空时优先于 provider.api_key */
    private String apiKey;
    private Integer timeout;
    private Integer retries;
}
