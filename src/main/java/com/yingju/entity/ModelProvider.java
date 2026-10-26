package com.yingju.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

/** 模型供应商表 model_providers（自有 Token 平台/中转网关能力；上游 API key 存于此，演示渠道可为空） */
@Data
@TableName("model_providers")
public class ModelProvider {

    @TableId(type = IdType.INPUT)
    private String id;

    private String name;
    /** llm / image / video / audio ... */
    private String type;
    private String apiUrl;
    /** json 数组：存量模型名 */
    private String models;
    /** active / inactive */
    private String status;
    private Integer latency;
    private String apiKey;
    /** bearer / api-key */
    private String authType;
    /** json 对象：自定义 header */
    private String customHeaders;
    /** openai 兼容协议等 */
    private String protocol;
    private String remark;
    /** untested / ok / fail */
    private String testStatus;
    private Integer timeout;
    private Integer retries;
    private Date createdAt;
}
