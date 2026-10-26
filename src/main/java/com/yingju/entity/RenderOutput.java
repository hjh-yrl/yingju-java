package com.yingju.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

/** 成片合成记录 render_outputs（v59）：每次「组装成片」留一条，支持多版本 */
@Data
@TableName("render_outputs")
public class RenderOutput {

    @TableId(type = IdType.INPUT)
    private String id;

    private String projectId;
    private Integer episodeNo;
    private String userId;
    private String url;
    private Integer durationMs;
    private Integer clipCount;
    private Integer withVoice;
    /** rendering / done / failed */
    private String status;
    private Integer progress;
    private String error;
    private Date createdAt;
    private Date updatedAt;
}
