package com.yingju.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

/** 模型渠道表 model_channels（1 模型 : N 渠道，priority 分组 + weight 加权，故障转移） */
@Data
@TableName("model_channels")
public class ModelChannel {

    @TableId(type = IdType.INPUT)
    private String id;

    private String modelCatalogId;
    private String providerId;
    /** 越小越优先（连续 1..n） */
    private Integer priority;
    private Integer weight;
    /** tinyint 0/1 */
    private Integer enabled;
    /** unknown / ok / fail */
    private String lastStatus;
    private String lastError;
    private Integer timeout;
    private Integer retries;
    private String remark;
    private Date createdAt;
    private Date updatedAt;
}
