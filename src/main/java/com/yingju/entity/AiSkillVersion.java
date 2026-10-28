package com.yingju.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

/**
 * [v271] skill 版本历史 ai_skill_versions。
 *
 * <p>为什么必须有这张表：skill 是**直接决定出片质量**的资产，改坏一次（比如把景别枚举改窄）
 * 会让之后所有分镜都不对。没有历史就只能重写。同时历史分镜要能追溯「当时用的是哪一版」。
 *
 * <p>{@code code} 冗余存一份：skill 主记录被删掉之后，历史仍然可读、可恢复。
 */
@Data
@TableName("ai_skill_versions")
public class AiSkillVersion {

    @TableId(type = IdType.INPUT)
    private String id;

    private String skillId;

    /** 冗余：skill 被删后历史仍可读 */
    private String code;

    private String version;

    private String name;

    private String node;

    private String body;

    /** 本次改动备注 */
    private String note;

    private Date createdAt;
}
