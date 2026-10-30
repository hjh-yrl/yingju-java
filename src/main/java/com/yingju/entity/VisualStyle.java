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
    /**
     * [v280] 风格分类：真人 / 3D / 2D；空串 = 未分类。
     *
     * <p>为什么单开一列而不是从名称里猜：风格名是运营随手写的（「仿真人」「写实」「复古港风」），
     * 正则猜「真人」必然误判；分类必须是**显式数据**，后台才能可靠地按分类筛选。
     * 只允许这三个值 + 空串，归一化在 {@code AdminVisualStyleService.normCategory}。
     */
    private String styleCategory;
    private String name;
    /** 风格定义：确认风格后拼进资产生成提示词 */
    private String definition;
    private String imageUrl;
    private Integer sortNo;
    private Date createdAt;
    private Date updatedAt;
}
