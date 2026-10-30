package com.yingju.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

/**
 * [v274] 内容版本快照（V38）。kind 区分剧本 / 分镜，一张表覆盖两类。
 *
 * <p>{@link #snapshot} 是完整正文 JSON，不要把 scripts.content 塞进来 ——
 * 那一列只有「集标题 + 幕数」，回滚会把正文全丢。
 */
@Data
@TableName("content_versions")
public class ContentVersion {

    @TableId(type = IdType.INPUT)
    private String id;

    private String projectId;
    /** script / storyboard */
    private String kind;
    private Integer versionNo;
    /** 完整快照 JSON（剧本：episodes+scenes；分镜：shots+lenses） */
    private String snapshot;
    /** 集数（剧本）或镜头数（分镜） */
    private Integer itemCount;
    /** 人话摘要，如「3 集 12 幕 64 条对白」 */
    private String summary;
    /** manual / generate / rewrite / import / rollback */
    private String source;
    private String createdBy;
    private Date createdAt;
}
