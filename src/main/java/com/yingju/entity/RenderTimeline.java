package com.yingju.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

/** 成片剪辑时间线 render_timelines（v59）：每（项目,集）一条，clips 为 JSON 数组 */
@Data
@TableName("render_timelines")
public class RenderTimeline {

    @TableId(type = IdType.INPUT)
    private String id;

    private String projectId;
    private Integer episodeNo;
    /** JSON: [{shotId, in, out, muted}]（秒；in/out 为片段在源视频中的裁剪区间） */
    private String clips;
    /** 合成时是否混入配音音轨 */
    private Integer withVoice;
    /** [v59i] 合成时是否烧录对白字幕 */
    private Integer burnSubtitle;
    private Date updatedAt;
}
