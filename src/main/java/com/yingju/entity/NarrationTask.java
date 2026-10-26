package com.yingju.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

/**
 * [v237] 口播视频生成任务 narration_tasks。
 *
 * <p>承载「项目列表 → 口播视频生成」这一条链路里唯一的一次异步动作：
 * <b>把后台配好的分段模板（15s / 30s）连同参考图信息提交给大模型，产出带
 * 「片段1：」「片段2：」标识的提示词全文</b>。
 *
 * <p><b>为什么与项目解耦</b>：用户流程是「先生成提示词 → 再填项目名称/集数/风格」，
 * 任务提交时项目还不存在，所以本表在任务阶段**没有项目**（{@code projectId} 为空），
 * 也就不可能复用 {@code script_tasks}（那张表的 project_id 是 NOT NULL）。
 * 项目与分镜在 {@code POST /narration/commit} 时才创建，创建成功后把 id 回填到
 * {@code projectId}（既是结果回填，也是「点两次下一步」的幂等闸门）。
 *
 * <p>{@code refImages} / {@code resultPrompt} 存 JSON 与长文本，
 * MyBatis-Plus 直接按 String 读写（不做 TypeHandler），调用方自行序列化。
 *
 * @see com.yingju.service.NarrationService
 */
@Data
@TableName("narration_tasks")
public class NarrationTask {

    @TableId(type = IdType.INPUT)
    private String id;

    private String userId;

    /** running / done / failed */
    private String status;

    /** 当前步骤文案（内联展示给用户，不弹 toast） */
    private String currentStep;

    /** 分段档位：15 / 30，决定用哪张模板 */
    private Integer segmentSeconds;

    /** upload 上传 / link 链接 */
    private String sourceKind;

    /** 源视频地址（上传后的对象存储 URL，或解析出的直链） */
    private String sourceUrl;

    /** 参考图 URL 数组（JSON 数组字符串），按上传顺序，最多 9 张 */
    private String refImages;

    /** 生成结果全文（含「片段N：」标识） */
    private String resultPrompt;

    /** 解析出的片段数（= commit 时将创建的分镜数） */
    private Integer fragmentCount;

    /** 失败原因 */
    private String error;

    /** 落库生成的项目 id（空 = 尚未落库）；commit 时用 CAS 抢占，防重复建项目 */
    private String projectId;

    /**
     * [v240] 用户在「分类确认」页确认过的每张图类目（JSON 数组 [{index,kind,name}]）。
     * 提交与异步生成不在同一请求里，只能落库带过去；生成时注入正文，模型不用再猜哪张是什么。
     */
    private String refKinds;

    private Date createdAt;

    private Date updatedAt;
}
