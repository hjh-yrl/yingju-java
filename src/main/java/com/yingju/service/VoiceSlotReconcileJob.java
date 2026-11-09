package com.yingju.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yingju.entity.UserVoice;
import com.yingju.entity.VoiceSlotClaim;
import com.yingju.mapper.UserVoiceMapper;
import com.yingju.mapper.VoiceSlotClaimMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * [v302] 音色槽位对账：把「我们以为占着」和「上游真实状态」对齐。
 *
 * <h3>不跑这个任务会怎样</h3>
 * 槽位占用的唯一凭据是 {@code voice_slot_claim} 那张表。但音色是可以**在我们看不见的地方**
 * 消失的：
 * <ul>
 *   <li>用户自己跑去火山控制台把音色删了 / 重新训练覆盖了</li>
 *   <li>火山对长期不调用的后付费音色做回收</li>
 * </ul>
 * 这些情况下上游已经没有这个音色了，而我们的 claim 行还在 → <b>这个位置永久泄漏</b>。
 * 20 来个位置，泄漏几轮之后全站就「明明没人用却提示没位置了」，而且从界面上完全看不出原因。
 *
 * <h3>两个方向都要修</h3>
 * <ul>
 *   <li><b>正向清理</b>：claim 指向的槽位上游已经没了 → 删 claim，音色标成「已回收」</li>
 *   <li><b>反向补登记</b>：音色还在上游、也还是可用状态，但 claim 行丢了 →
 *       补回一行。否则这个槽位会被当成空的再分给别人，两个音色抢同一个位置，
 *       结果就是一个人说话变成另一个人的声音</li>
 * </ul>
 */
@Slf4j
@Component
public class VoiceSlotReconcileJob {

    private final VoiceSlotService slots;
    private final VoiceSlotClaimMapper claimMapper;
    private final UserVoiceMapper voiceMapper;

    public VoiceSlotReconcileJob(VoiceSlotService slots,
                                 VoiceSlotClaimMapper claimMapper,
                                 UserVoiceMapper voiceMapper) {
        this.slots = slots;
        this.claimMapper = claimMapper;
        this.voiceMapper = voiceMapper;
    }

    /** 默认 30 分钟一次；首次延迟 2 分钟，避开启动时的迁移/预热 */
    @Scheduled(fixedDelayString = "${yingju.voice.slot-reconcile-ms:1800000}",
            initialDelayString = "${yingju.voice.slot-reconcile-delay-ms:120000}")
    public void run() {
        try {
            reconcile();
        } catch (Exception e) {
            /* 定时任务抛异常会被调度器吞掉且不再重试，这里必须自己收口 */
            log.warn("[v302] 槽位对账失败：{}", e.getMessage());
        }
    }

    /**
     * 跑一次对账，返回处理条数（供手工触发/验证用）。
     *
     * <p>用 {@code fetchNow()} 而不是缓存：拿 10 分钟前的列表对账，
     * 会把刚被删的槽位当成还活着，泄漏照样修不掉。
     */
    public int reconcile() throws Exception {
        List<VoiceSlotClaim> claims = claimMapper.selectList(null);
        List<UserVoice> cloned = voiceMapper.selectList(new LambdaQueryWrapper<UserVoice>()
                .eq(UserVoice::getSource, "cloned"));
        if (claims.isEmpty() && cloned.isEmpty()) {
            return 0;                      // 没复刻过任何音色：不必白打一次上游接口
        }

        Set<String> real = new HashSet<>();
        for (VoiceSlotService.Slot s : slots.fetchNow()) {
            real.add(s.speakerId());
        }

        int fixed = 0;
        Set<String> claimedIds = new HashSet<>();

        /* ---------- 正向：claim 表里上游已经没有的，清掉 ---------- */
        Map<String, VoiceSlotClaim> byVoiceId = new HashMap<>();
        for (VoiceSlotClaim c : claims) {
            if (c.getSpeakerId() == null) continue;
            byVoiceId.put(c.getUserVoiceId(), c);
            if (!real.contains(c.getSpeakerId())) {
                claimMapper.deleteById(c.getSpeakerId());
                UserVoice v = c.getUserVoiceId() == null ? null : voiceMapper.selectById(c.getUserVoiceId());
                if (v != null && !isDead(v)) {
                    markRecycled(v, "平台已经查不到这个音色了（可能长期未使用被上游清理），可以重新复刻一个");
                    voiceMapper.updateById(v);      // markRecycled 只改内存对象，这里必须落库
                }
                log.warn("[v302] 清理失效占用：槽位 {} 上游已不存在（voice={}, user={}）",
                        c.getSpeakerId(), c.getUserVoiceId(), c.getUserId());
                fixed++;
                continue;
            }
            UserVoice v = c.getUserVoiceId() == null ? null : voiceMapper.selectById(c.getUserVoiceId());
            if (v == null) {
                claimMapper.deleteById(c.getSpeakerId());
                log.warn("[v302] 清理孤儿占用：槽位 {} 对应的音色 {} 已删除", c.getSpeakerId(), c.getUserVoiceId());
                fixed++;
                continue;
            }
            /* 🔴 只有确认「这条占用还站得住」之后才记进 claimedIds。
               如果先记后判，刚被清掉/删掉的位置会一直留在集合里，
               下面反向补登记就会以为「这个槽位有人占着」而跳过 —— 孤儿再也补不回来，
               位置就永久泄漏了。（第一版就是这么写的，验证时当场露馅） */
            claimedIds.add(c.getSpeakerId());
            /* 占用登记的人和音色真正的主人不是同一个 → 以音色为准修正，否则归属判断全乱 */
            if (!v.getUserId().equals(c.getUserId())) {
                VoiceSlotClaim upd = new VoiceSlotClaim();
                upd.setSpeakerId(c.getSpeakerId());
                upd.setUserId(v.getUserId());
                upd.setUserVoiceId(v.getId());
                upd.setCreatedAt(c.getCreatedAt() == null ? new Date() : c.getCreatedAt());
                upd.setLastUsedAt(c.getLastUsedAt());
                claimMapper.updateById(upd);
                log.warn("[v302] 修正占用归属：槽位 {} 的 user 从 {} 改为 {}", c.getSpeakerId(), c.getUserId(), v.getUserId());
                fixed++;
            }
        }

        /* ---------- 反向：音色还活着但没登记占用 → 补回来，防止被重复分配 ---------- */
        for (UserVoice v : cloned) {
            String sid = speakerIdOf(v);
            if (sid == null || !real.contains(sid) || isDead(v)) continue;
            if (claimedIds.contains(sid)) continue;
            if (byVoiceId.containsKey(v.getId())) continue;   // 它有一条指向别的槽位的旧登记，留给正向逻辑处理
            VoiceSlotClaim c = new VoiceSlotClaim();
            c.setSpeakerId(sid);
            c.setUserId(v.getUserId());
            c.setUserVoiceId(v.getId());
            c.setCreatedAt(v.getCreatedAt() == null ? new Date() : v.getCreatedAt());
            c.setLastUsedAt(v.getUpdatedAt());
            try {
                claimMapper.insert(c);
                claimedIds.add(sid);
                log.warn("[v302] 补登记占用：音色 {} 的槽位 {} 没有占用记录，已补回", v.getId(), sid);
                fixed++;
            } catch (Exception e) {
                log.debug("[v302] 补登记撞主键（别人刚占），跳过 {}：{}", sid, e.getMessage());
            }
        }

        if (fixed > 0) {
            log.info("[v302] 槽位对账完成：修正 {} 条，上游共 {} 个槽位", fixed, real.size());
        }
        return fixed;
    }

    /** 已经不能用的音色就别再改它的原因了，免得把「训练失败」覆盖成「已回收」 */
    private static boolean isDead(UserVoice v) {
        return "recycled".equals(v.getStatus()) || "failed".equals(v.getStatus());
    }

    /** 音色对应的槽位 ID：优先 provider_speaker_id，早期数据只有 voice_type */
    private static String speakerIdOf(UserVoice v) {
        if (v.getProviderSpeakerId() != null && !v.getProviderSpeakerId().isBlank()) {
            return v.getProviderSpeakerId().trim();
        }
        if (v.getVoiceType() != null && v.getVoiceType().startsWith("S_")) {
            return v.getVoiceType().trim();
        }
        return null;
    }

    /**
     * 标记「这个音色位已经被回收」。
     *
     * <p>🔴 必须同时 {@code enabled=0}：只改 status 的话，口播选音色的下拉里它还在，
     * 用户点了才报错（而那时候他已经在等视频了）。
     */
    static void markRecycled(UserVoice v, String reason) {
        v.setStatus("recycled");
        v.setEnabled(0);
        v.setFailReason(reason);
        v.setUpdatedAt(new Date());
    }
}
