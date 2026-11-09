package com.yingju.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

/**
 * [v301] 音色槽位占用：一个槽位同时只能被一个 user_voice 占着。
 *
 * <p>主键就是 speaker_id —— 插入成功即「抢到」，重复插入报主键冲突即「被抢走」。
 * 靠数据库做闸门，不用进程内锁（进程重启/多实例下进程锁都不可靠）。
 */
@Data
@TableName("voice_slot_claim")
public class VoiceSlotClaim {

    /** 火山音色槽位 ID（如 S_JOVHLOkk2） */
    @TableId(type = IdType.INPUT)
    private String speakerId;

    private String userId;

    private String userVoiceId;

    private Date createdAt;

    /**
     * [v302] 最近一次被用于合成的时间；NULL = 建好后一次都没用过。
     *
     * <p>这是 LRU 回收的判据：槽位满了要腾位置时，回收这个时间最早的那个。
     * 不能拿 {@code createdAt} 代替 —— 老用户天天在用、新人建完就放着，
     * 按创建时间回收会把最活跃的人踢掉。
     */
    private Date lastUsedAt;
}
