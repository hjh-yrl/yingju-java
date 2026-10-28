package com.yingju.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

/**
 * [v271] 项目级 skill 绑定 project_skills。
 *
 * <p>🔴 为什么绑在项目上而不是聊天框里选：同一部剧的分镜必须在同一套 skill 口径下产出。
 * 如果做成「每次生成时选一个」，用户第一次用 clipshot-manju、第二次忘了选，
 * 同一集里就会出现两套景别词库和两套时长口径，画面风格直接漂。
 *
 * <p>复合主键 (project_id, skill_id)，无独立 id。MyBatis-Plus 的 BaseMapper 不支持复合主键回写，
 * 所以这张表只用查询与删除，插入走自定义 SQL。
 */
@Data
@TableName("project_skills")
public class ProjectSkill {

    private String projectId;

    private String skillId;

    private Date createdAt;
}
