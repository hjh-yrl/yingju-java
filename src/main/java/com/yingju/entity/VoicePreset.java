package com.yingju.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

/**
 * [v236c] 系统音色库 voice_presets。
 *
 * <p><b>一个音色 = 一个名字 + 一段参考音频</b>。这是本表唯一的语义。
 *
 * <p>为什么不是 voice_id 表：产品的消费端是「资产管理 → 角色 → 年龄段 → 音色」，
 * 那条链路上 {@code assets.voice_url} 存的是一段**参考音频文件 URL**，
 * 最终以 Seedance {@code reference_audio} 的形式交给上游（只给音色/声线，不给台词）。
 * 所以音色的载体就是音频文件本身，{@code voice_id} 在这个链路里无用。
 *
 * <p>用户在资产弹窗里选中某个系统音色时，后台把这个 {@code audioUrl} 直接写进
 * {@code assets.voice_url}（不复制文件，引用同一份存储对象），并置 {@code voice_enabled = 1}。
 *
 * @see com.yingju.service.VoicePresetService
 */
@Data
@TableName("voice_presets")
public class VoicePreset {

    @TableId(type = IdType.INPUT)
    private String id;

    /** 音色中文名（后台唯一，用户端展示） */
    private String name;

    /** 音色参考音频 URL —— 本表的实质内容 */
    private String audioUrl;

    /**
     * 音色描述（一句话，如「低厚温润的中年男声」）。**只用于展示**，不写进提示词。
     *
     * <p>⚠️ 别和 {@code assets.voice_desc} 混：那个挂在年龄段资产上、会拼进视频提示词；
     * 这个只是帮用户挑音色时读一眼。
     */
    private String description;

    private Integer sortNo;

    /** enabled / disabled */
    private String status;

    private Date createdAt;

    private Date updatedAt;
}
