package com.yingju.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

/** [v77] 视觉风格选择表 visual_style_selections：**每个项目各自一份**
 *  project_id = ''（空串）表示「个人资产库」（资产未挂项目时用这一份）。
 *  唯一键 (user_id, project_id)：同一用户同一项目只有一条。 */
@Data
@TableName("visual_style_selections")
public class VisualStyleSelection {

    @TableId(type = IdType.INPUT)
    private String id;

    private String userId;
    /** '' = 个人资产库（无项目） */
    private String projectId;
    /** 当前选中的风格 id；空表示未选（不追加风格提示词） */
    private String styleId;
    private Date createdAt;
    private Date updatedAt;
}
