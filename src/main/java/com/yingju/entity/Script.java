package com.yingju.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

/** 剧本表 scripts（整存整取 JSON + 集数统计） */
@Data
@TableName("scripts")
public class Script {

    @TableId(value = "project_id", type = IdType.INPUT)
    private String projectId;

    /** json 整存 */
    private String content;
    private Integer totalEpisodes;
    private Integer actualEpisodes;
    private Date updatedAt;
}
