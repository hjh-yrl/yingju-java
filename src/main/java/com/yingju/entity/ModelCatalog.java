package com.yingju.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.math.BigDecimal;
import java.util.Date;

/** 模型目录表 model_catalog（供应商 -> 模型条目，类型细分 11 类） */
@Data
@TableName("model_catalog")
public class ModelCatalog {

    @TableId(type = IdType.INPUT)
    private String id;

    private String providerId;
    private String modelCode;
    private String modelName;
    /** chat / image / video / tts / ... */
    private String modelType;
    /** [v133] 视频子类型：null 非视频；text2video / image2video / reference2video */
    private String videoSubType;
    /** [v145] 视频最大时长上限（秒）：仅 model_type=video 时有值，null=按模型族回退（2.5→30，其余→15） */
    private Integer maxDuration;
    /** tinyint 0/1 */
    private Integer isDefault;
    /** enabled / disabled */
    private String status;
    /** 倍率（计费/积分） */
    private BigDecimal priceRate;
    /** 模型提交名（与目录解耦，优先于 modelCode 出网） */
    private String upstreamModel;
    private Date createdAt;
    private Date updatedAt;
}
