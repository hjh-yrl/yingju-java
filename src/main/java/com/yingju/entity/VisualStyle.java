package com.yingju.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

/** [v77] 视觉风格表 visual_styles
 *  scope=system 为系统预设（user_id 为空，所有用户可见）；
 *  scope=user 为用户自建（user_id 归属人，仅本人可见）。 */
@Data
@TableName("visual_styles")
public class VisualStyle {

    @TableId(type = IdType.INPUT)
    private String id;

    private String userId;
    /** system | user */
    private String scope;
    private String name;
    /** 风格定义：确认风格后拼进资产生成提示词 */
    private String definition;
    private String imageUrl;
    private Integer sortNo;
    private Date createdAt;
    private Date updatedAt;
}
