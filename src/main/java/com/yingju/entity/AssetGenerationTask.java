package com.yingju.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

/** 资产生成任务表 asset_generation_tasks（v39 起带 resume 节流列） */
@Data
@TableName("asset_generation_tasks")
public class AssetGenerationTask {

    @TableId(type = IdType.INPUT)
    private String id;

    private String userId;
    private String projectId;
    private String modelCode;
    private String modelName;
    /** character,location,prop 逗号串 */
    private String assetTypes;
    private Integer total;
    private Integer done;
    private Integer failed;
    /** running / success / failed / canceled */
    private String status;
    private String error;
    private Integer creditsTotal;
    private Integer resumeAttempts;
    /** 续跑节流时间点（未到期不续跑） */
    private Date nextResumeAt;
    private Date createdAt;
    private Date updatedAt;
}
