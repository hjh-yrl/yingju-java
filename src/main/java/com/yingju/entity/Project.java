package com.yingju.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

/** 项目表 projects（四级结构顶层 + 视频参数化） */
@Data
@TableName("projects")
public class Project {

    @TableId(type = IdType.INPUT)
    private String id;

    private String name;
    /** [v162] 一句话概括（生成剧本的输入；原先与「项目背景」共用 script.logline 互相覆盖） */
    private String logline;
    /** [v162] 项目背景 / 世界观（生成剧本的输入） */
    private String background;
    /**
     * [v185] 用户**原始**一句话梗概 —— AI 永不写入这一列。
     *
     * <p>为什么必须单开一列：Step0 脑洞重构会回写 {@link #logline}（用户原话被 AI 结果覆盖，
     * 实测丢了原话）；而「按标记把 AI 段切出来还原」不可靠 —— 模型输出格式不稳定，
     * 按字符串切会误伤用户自己手写的内容。要「同时保留」，只能靠独立落点。
     */
    private String loglineOriginal;
    /**
     * [v185] 用户**原始**剧情背景 / 世界观 —— AI 永不写入这一列。
     *
     * <p>踩过的坑：原来 AI 结果直接往 {@link #background} 追加，且拼接时把「当前值」当
     * 「用户原始输入」再拼一遍 → 每生成一次累积一段（实测从 30 字滚到 1051 字，堆了 4 份重复）。
     */
    private String backgroundOriginal;
    /**
     * [v280] 剧本标签（json 字符串数组）。
     *
     * <p>写入方有三个：AI 生成剧本（root.tags）、导入剧本识别（识别结果的 tags）、用户在剧本信息里手改。
     * 统一清洗口径见 {@link com.yingju.util.ScriptTags}；实体层保持 String ——
     * JSON 列的读写都由该工具类转，不依赖 MyBatis 的 JSON TypeHandler（换驱动/老库都不会哑）。
     */
    private String tags;
    /** 短剧 / 漫剧 */
    private String type;
    /** draft / producing / completed */
    private String status;
    /** script / storyboard / image / video / voice / export */
    private String currentNode;
    private String tenantId;
    private String ownerId;
    /** [v274] 所属系列（V39）：null = 不属于任何系列。系列只用于资产复用分组，不参与权限判定 */
    private String seriesId;
    /** json（字幕） */
    private String subtitles;
    private Integer exportProgress;
    private String exportUrl;
    /** 计划总集数（CRUD 上限 10，生成上限 99） */
    private Integer totalEpisodes;
    private String aspectRatio;
    private String videoResolution;
    /** [v211] 是否需要剧本：true 需要（默认）/ false 跳过剧本环节（顶部不出现「剧本管理」） */
    private Boolean needScript;
    private Date createdAt;
    private Date updatedAt;
}
