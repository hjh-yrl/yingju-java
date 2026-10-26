package com.yingju.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

/** 剧本生成任务表 script_tasks（v46：全局任务侧栏追踪剧本生成实时进度） */
@Data
@TableName("script_tasks")
public class ScriptTask {

    @TableId(type = IdType.INPUT)
    private String id;

    private String userId;
    private String projectId;
    /** [V9] 父任务 id：子任务（如「分镜镜头生成」）指向其「分镜生成」父任务；顶级任务为 null */
    private String parentId;
    /** [V10] 所属一键生成流程 id（generation_pipelines.id）：任务中心据此把各阶段任务折叠到一个流程下；非流程任务为 null */
    private String pipelineId;
    private String modelName;
    /** [v58c] 任务标题（剧本生成 / 分镜生成…）——任务中心展示用，避免与模型名混用 */
    private String taskLabel;
    private Integer total;
    private Integer done;
    private String currentStep;
    /** running / success / failed */
    private String status;
    private String error;
    /**
     * [v194] 本轮**失败集的集号**（JSON 数组，如 {@code [20]}）。
     *
     * <p>背景（用户报障 2026-10-16 17:59:57）：20 集跑到 Step4 第 20 集时上游输出被截断
     * → 解析失败 → 一集失败即整单 failed，用户只能把 20 集全部重跑（已成功的 19 集白花钱）。
     *
     * <p>本列是「只补跑失败集」的**唯一依据**：没有它就只能整单重跑。
     * 列名下划线转驼峰（failed_episodes → failedEpisodes）由 MyBatis-Plus 自动映射。
     */
    private String failedEpisodes;
    private Date createdAt;
    private Date updatedAt;
}
