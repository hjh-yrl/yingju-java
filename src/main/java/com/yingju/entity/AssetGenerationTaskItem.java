package com.yingju.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

/** 资产生成任务明细表 asset_generation_task_items */
@Data
@TableName("asset_generation_task_items")
public class AssetGenerationTaskItem {

    @TableId(type = IdType.INPUT)
    private String id;

    private String taskId;
    private String assetId;
    private String kind;
    private String name;
    private String descHint;
    /** pending / running / success / failed / canceled */
    private String status;
    private String imageUrl;
    private String error;
    private Date createdAt;
    private Date updatedAt;
}
