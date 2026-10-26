package com.yingju.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

/** 集表 episodes（四层结构第二层） */
@Data
@TableName("episodes")
public class Episode {

    @TableId(type = IdType.INPUT)
    private String id;

    private String projectId;
    private Integer episodeNo;
    private String title;
    private String logline;
    private String coreConflict;
    private String positioning;
    private Date createdAt;
    private Date updatedAt;
}
