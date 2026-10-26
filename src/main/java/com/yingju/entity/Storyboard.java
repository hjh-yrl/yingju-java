package com.yingju.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

/** 旧版整存整取分镜表 storyboards（兼容路径保留） */
@Data
@TableName("storyboards")
public class Storyboard {

    @TableId(value = "project_id", type = IdType.INPUT)
    private String projectId;

    /** json 数组 */
    private String content;
    private Date updatedAt;
}
