package com.yingju.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

/**
 * [v274] 系列剧分组（V39）。一个系列 = 若干部同世界观/同角色的剧（如「第一季/第二季」）。
 *
 * <p>刻意做得很轻：**只是分组，不参与权限判定**。系列下的项目能不能看，
 * 仍然逐个项目走 {@code TeamAccessService}（否则一个系列就能绕开团队权限看到别人的项目）。
 * 系列的唯一用途是「复用资产时按系列筛源项目 + 一键拷角色造型」。
 */
@Data
@TableName("series")
public class Series {

    @TableId(type = IdType.INPUT)
    private String id;

    private String tenantId;
    private String name;
    private String description;
    private String createdBy;
    private Date createdAt;
}
