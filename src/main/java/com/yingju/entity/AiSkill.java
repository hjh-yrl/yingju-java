package com.yingju.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

/**
 * [v271] skill 库 ai_skills。
 *
 * <p>与 {@link PromptTemplate} 的关系：**同一套渲染与回退语义**（enabled=0 时调用方回退内置文案），
 * 区别是 skill 多了「多版本 + 可绑定到项目 + 绑定节点]。不是平行的第二套提示词体系 ——
 * 后台两个管理页，但底层共用 {@code node} 概念，最终都是往 {@code PromptTemplateService} 那类渲染走。
 *
 * <p>🔴 {@code body} 存 SKILL.md 原文（含 frontmatter），渲染时才剥。这样做的好处是
 * 上传的文件可以原样落库、原样导出，不会因为「解析后重拼」丢格式。
 *
 * <p>🔴 {@code tenant_id} 用空串而不是 null：唯一键 (scope, tenant_id, code) 里 MySQL 认为
 * 两个 NULL 互不相等，用 null 会让同一 code 能重复插入，唯一约束形同虚设。
 */
@Data
@TableName("ai_skills")
public class AiSkill {

    @TableId(type = IdType.INPUT)
    private String id;

    /** 唯一标识，如 clipshot-manju（同一 scope 内唯一） */
    private String code;

    private String name;

    /** 给模型看的一行描述（来自 frontmatter 的 description） */
    private String description;

    /** SKILL.md 正文（含 frontmatter） */
    private String body;

    /** 绑定节点，取值见 PromptTemplateService.NODE_* */
    private String node;

    /** 当前版本号，如 v1.3 */
    private String version;

    /** builtin / upload */
    private String source;

    /** 0=停用 1=启用 */
    private Integer enabled;

    /** global / tenant */
    private String scope;

    /** scope=tenant 时必填；global 时为空串 */
    private String tenantId;

    /** 同节点多个 skill 的拼接顺序，小的在前 */
    private Integer priority;

    /** 正文长度（保存时算好，用于 token 预算校验，避免每次查询都算 length） */
    private Integer charCount;

    private Date createdAt;
    private Date updatedAt;
}
