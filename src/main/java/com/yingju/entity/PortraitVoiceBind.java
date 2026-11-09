package com.yingju.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

/**
 * [v303] 形象 ↔ 音色 绑定（每个用户各自一份）。
 *
 * <p>主键是 (userId, portraitId) 联合主键，所以实体上用 {@code @TableId} 不合适 ——
 * 走 MyBatis-Plus 的 {@code BaseMapper} 时用 Wrapper 查询/更新即可。
 *
 * <p>为什么不是形象表上的一列：公共形象（user_id=NULL）是所有人共用的，
 * 绑在行上会互相覆盖。详见 V58 迁移注释。
 */
@Data
@TableName("portrait_voice_bind")
public class PortraitVoiceBind {

    private String userId;

    private String portraitId;

    /** 绑定的音色 ID（user_voice.voice_type），不是 user_voice.id */
    private String voiceType;

    private Date updatedAt;
}
