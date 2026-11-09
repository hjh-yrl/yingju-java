package com.yingju.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.math.BigDecimal;
import java.util.Date;

/**
 * [v293] 数字人口播任务表 digital_human_task。
 *
 * <p>为什么必须落表：火山「单图音频驱动」是**两段异步任务**
 * （形象创建 → 视频生成 → CVGetResult 轮询），一次 15 秒视频实测要几十秒到几分钟，
 * HTTP 同步等不起。落任务行后前端轮询，与项目里其它长耗时生成（分镜/视频/配音）同一套形态。
 *
 * <p>状态机：{@code pending → tts → creating → generating → done}，
 * 任一步失败落 {@code failed}；{@code creating/generating} 分开是为了失败时能定位
 * 到底卡在形象创建还是视频生成（两者上游计费不同，退款口径也不一样）。
 */
@Data
@TableName("digital_human_task")
public class DigitalHumanTask {

    @TableId(type = IdType.INPUT)
    private String id;

    private String userId;

    /** 用哪张形象（人像库 id，可为空 —— 也支持直接用参考图 URL 生成） */
    private String portraitId;

    /** 形象图地址：存快照，人像被下架也不影响已发起的任务 */
    private String imageUrl;

    /**
     * 台词原文。
     * <p>🔴 这是「数字人说什么」的<b>唯一来源</b>：火山 s2v 接口没有文本输入字段，
     * 文本必须先经 TTS 合成音频。落库用于重试、审计和前端回显。
     */
    private String dialogue;

    /** 火山音色 ID（voice_type，如 zh_female_qingxin / 复刻的 S_xxx） */
    private String voiceType;

    /**
     * [v301] 合成时用的资源版本（seed-tts-2.0 / seed-icl-2.0）。
     *
     * <p>为什么要落库而不是合成时现查：合成跑在后台线程，可能距建任务已过几分钟，
     * 期间用户完全可能把这个音色改名甚至删掉 —— 现查会失配或查不到。
     * 任务自包含才可重试、可追溯（和 audio_url / voice_type 落库同一个道理）。
     */
    private String voiceResourceId;

    /** 合成音频地址（自有存储） */
    private String audioUrl;

    /** 音频时长（秒）；火山上游按秒计费，也用它做前端展示 */
    private BigDecimal audioSeconds;

    /** 动作/表情提示词 —— ⚠️ 不决定台词，只控制表情动作 */
    private String prompt;

    /** 输出分辨率 720 / 1080 */
    private String resolution;

    private String status;

    private String currentStep;

    /** 火山形象 ID（形象创建成功后回填，同形象可复用，不必重复计费） */
    private String volcAvatarId;

    /** 形象创建任务 ID */
    private String volcAvatarTask;

    /** 视频生成任务 ID */
    private String volcVideoTask;

    /** 产物视频地址（自有存储，**不能存火山临时链接**） */
    private String videoUrl;

    /** 失败原因（人话，不塞上游原始报文） */
    private String error;

    /** 预扣积分 */
    private Integer creditsCost;

    /** 已退还积分 */
    private Integer creditsRefunded;

    /** 幂等键 md5(userId|imageUrl|dialogue|voiceType)，防连点重复扣费 */
    private String dedupeKey;

    private Date createdAt;

    private Date updatedAt;
}
