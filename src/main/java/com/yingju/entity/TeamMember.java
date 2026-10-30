package com.yingju.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

/**
 * [v274] 团队成员（V37）。一条记录 = 某人已加入某租户的团队。
 *
 * <p>没有记录的用户行为完全不变（只能看到自己创建的项目）—— 共享必须由人显式建立，
 * 不能因为碰巧挂在同一个 tenant_id 下就互相可见。
 */
@Data
@TableName("team_members")
public class TeamMember {

    @TableId(type = IdType.INPUT)
    private String id;

    private String tenantId;
    private String userId;
    /** owner / writer / reviewer / viewer，语义见 V37 迁移注释 */
    private String role;
    /** active / removed。移除用软删除，保留「谁在什么时候被谁拉进来」的痕迹 */
    private String status;
    private String invitedBy;
    private Date createdAt;
    private Date updatedAt;
}
