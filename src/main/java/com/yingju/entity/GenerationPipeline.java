package com.yingju.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

/**
 * 一键生成流程编排表 generation_pipelines（[V10] 用户 2026-10-10 需求）。
 *
 * <p>把「分镜生成 → 分镜镜头生成 → 自动匹配资产 → 提示词提取 → 逐个提交视频生成」
 * 串成一条可暂停/可恢复的后台长链路。各阶段的细粒度进度仍各自记录在 {@link ScriptTask}
 * （通过 pipelineId 归组），本表只负责「当前跑到哪个阶段」「阶段产物」与「暂停标志」，
 * 是暂停后断点续跑的依据。
 */
@Data
@TableName("generation_pipelines")
public class GenerationPipeline {

    @TableId(type = IdType.INPUT)
    private String id;

    private String userId;
    private String projectId;
    /** 目标剧集（一键默认当前选中剧集；为空则后端回退第一集，与 /shots/generate 语义一致） */
    private String episodeId;

    /** running / paused / done / failed / canceled */
    private String status;
    /** storyboard / lens / asset / prompt / video / done —— 当前阶段 */
    private String stage;
    /** [V11] 终点阶段（storyboard/lens/asset/prompt/video/compose）：跑到该阶段结束即收尾为 done，
     *  <p>与 {@link #stage} 的区别：stage 是运行态「现在跑到哪」，lastStage 是配置态「用户要求跑到哪为止」。
     *  例：只要分镜脚本 + 镜头 → lastStage=lens，跑完镜头阶段就直接 done，不进入选资产/提提示词/生成视频。 */
    private String lastStage;
    /** [V12-问题1] 起点阶段（storyboard/lens/asset/prompt/video）：从该阶段开始跑，前面的阶段全部跳过。
     *  <p>场景（用户需求）：「分镜和分镜镜头已经生成好了，只想一键自动匹配资产 + 提提示词 + 生成视频」。
     *  过去只能从 storyboard 从头跑，没法中途接手。取值为空/非法时按 storyboard（全跑，保持旧行为）。
     *  <p>⚠️ 与 {@link #shotIds} 的关系：起点晚于 storyboard 时，create 阶段会把已有的分镜 id 预填进
     *  shotIds（否则 run() 会因为「shotIds 为空」而误判成「分镜还没生成」而重跑阶段 1，白扣一次钱）。 */
    private String startStage;
    /** [V11-②] 视频全部出片后是否自动组装成片（1=组装；lastStage=compose 时为 1） */
    private Integer renderCompose;
    /** [V11-②] 组装成片是否混入配音音轨（一键流程默认 0=不混入，用户明确要求默认不勾选） */
    private Integer renderWithVoice;
    /** 阶段内进度（stage_total 为 0 表示该阶段无独立计数） */
    private Integer stageDone;
    private Integer stageTotal;

    /** 一键参数（JSON）：分镜生成参数 + 视频参数，恢复时原样复用，保证前后一致 */
    private String payload;
    /** 视频模型 code（默认 doubao-seedance-2-0-mini-260615 = seedance2.0-mini） */
    private String videoModel;
    /** 视频分辨率（默认 480P） */
    private String resolution;

    /** 本流程生成的分镜 id 列表（JSON 字符串数组）——恢复时据此判断「分镜阶段已完成」 */
    private String shotIds;
    /** 已提交过视频生成的分镜 id 列表（JSON 字符串数组）——避免恢复后重复提交导致重复扣费 */
    private String videoShotIds;

    private String error;
    private Date createdAt;
    private Date updatedAt;
}
