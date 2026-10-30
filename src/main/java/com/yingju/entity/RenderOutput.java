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
    /** pending / rendering / done / failed */
    private String status;
    private Integer progress;
    private String error;
    private Date createdAt;
    private Date updatedAt;

    /* [v283] 调度权字段：任务不再由进程内 Set 管，改由 DB 认领 + 心跳判定存活 */
    /** 认领实例（hostname:pid:rand），进程重启后必然变化 → 旧 owner 的行天然是孤儿 */
    private String owner;
    /** 最后一次心跳，超过阈值未更新即判定进程已死 */
    private Date heartbeatAt;
    /** 本次认领开始时间 */
    private Date startedAt;
    /** 被回收后重新认领的次数，超上限置 failed，避免反复重启导致无限重试 */
    private Integer retryCount;
    /** 是否烧录字幕：恢复任务时按原参数重跑，否则结果与用户当初提交的不一致 */
    private Integer burnSubtitle;
}
