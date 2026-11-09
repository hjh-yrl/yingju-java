package com.yingju.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

/**
 * [v301] 我的音色（user_voice）。
 *
 * <p><b>为什么独立一张表，而不是继续写死在常量里：</b>
 * 原先音色是 {@code DigitalHumanController.VOICES} 的 6 个常量，用户既改不了名，
 * 也放不进自己在火山复刻的音色 —— 想加一个就得改代码发版。
 *
 * <p><b>三个字段的关系必须一起看，配错就是报错不是降级：</b>
 * <ul>
 *   <li>{@code voice_type}：火山音色 ID（系统音色形如 {@code zh_female_vv_uranus_bigtts}，
 *       复刻音色形如 {@code S_xxx}）</li>
 *   <li>{@code resource_id}：合成时必须配套的资源版本。系统音色配 {@code seed-tts-2.0}，
 *       复刻音色必须配 {@code seed-icl-2.0} —— 配错返回 55000000 mismatched with speaker</li>
 *   <li>{@code userId}：{@code NULL} 表示系统池（只读模板），非空表示某用户的私有音色</li>
 * </ul>
 */
@Data
@TableName("user_voice")
public class UserVoice {

    @TableId(type = IdType.INPUT)
    private String id;

    /** NULL=系统池（所有人可见的只读模板）；非空=某用户私有 */
    private String userId;

    /** 显示名，用户可改 */
    private String name;

    /** 火山音色 ID */
    private String voiceType;

    /** 合成时配套的 X-Api-Resource-Id */
    private String resourceId;

    /** builtin=池里播种 / added=从池添加 / bound=绑定已有 ID / cloned=本站复刻 */
    private String source;

    /** ready / training / failed */
    private String status;

    /** 训练失败原因 */
    private String failReason;

    /** 试听音频（本地或火山返回的示例音） */
    private String demoAudioUrl;

    /** 复刻样本录音（已转存本地） */
    private String sampleAudioUrl;

    /** 样本录音对应的文本（复刻必需） */
    private String sampleText;

    /** 提交给火山的 speaker_id */
    private String providerSpeakerId;

    /** 语言：0=中文 */
    private Integer language;

    /** 是否启用；下架不删行，避免已引用它的任务取不到 */
    private Integer enabled;

    private Integer sortNo;

    private Date createdAt;
    private Date updatedAt;
}
