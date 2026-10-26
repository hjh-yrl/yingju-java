package com.yingju.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.math.BigDecimal;
import java.util.Date;

/** 镜头视频生成历史 shot_video_history（v66）：每次视频任务终态（done/failed）留一条，
 *  支持工作台查看该镜头所有历史生成结果，避免新生成覆盖旧视频后无法回溯 */
@Data
@TableName("shot_video_history")
public class ShotVideoHistory {

    @TableId(type = IdType.INPUT)
    private String id;

    /** 分镜 id */
    private String shotId;
    /** 项目 id */
    private String projectId;
    /** 触发用户 */
    private String userId;
    /** 本次生成的视频地址 */
    private String videoUrl;
    /** [v114] 视频首帧封面图 URL（生成完成时 ffmpeg 抽取，历史列表缩略图优先用它，不再显示角色主造型） */
    private String coverUrl;
    /** done / failed */
    private String videoStatus;
    /** 视频模型 */
    private String modelCode;
    /** 宽高比（9:16 / 16:9 / ...） */
    private String aspectRatio;
    /** 分辨率（720P / 480P / ...） */
    private String resolution;
    /** 生成时长（秒） */
    private BigDecimal durationSec;
    /** 本次使用的视频提示词 */
    private String prompt;
    /** 失败原因 */
    private String error;
    /** 生成完成时间 */
    private Date createdAt;
    /** [v81] 审核状态：candidate / approved / rejected（参考资产生成记录审核流），默认空字符串表示未审核 */
    private String reviewStatus;
}
