package com.yingju.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

/** 模型类型选项表 model_type_options（管理员可配置下拉，预置 11 类） */
@Data
@TableName("model_type_options")
public class ModelTypeOption {

    @TableId(type = IdType.INPUT)
    private String id;

    private String typeCode;
    private String typeName;
    private String icon;
    private Integer sortOrder;
    /** enabled / disabled */
    private String status;
    private Date createdAt;
    private Date updatedAt;
}
