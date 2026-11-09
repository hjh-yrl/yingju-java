package com.yingju.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yingju.common.ApiException;
import com.yingju.dto.Dtos;
import com.yingju.entity.UserVoice;
import com.yingju.entity.VoiceSlotClaim;
import com.yingju.mapper.UserVoiceMapper;
import com.yingju.storage.StorageService;
import com.yingju.util.Secure;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * [v301] 我的音色：用户级音色库的业务层。
 *
 * <h3>为什么要有「系统池 + 播种」这套</h3>
 * 音色原先写死在 {@code DigitalHumanController.VOICES}（6 个常量）。用户要能「自己增删改」，
 * 但火山官方音色 ID 又是固定的 —— 所以拆成两层：
 * <ol>
 *   <li><b>系统池</b>（{@code user_id IS NULL}）：只读模板，就是那 6 个官方音色，运维可增补</li>
 *   <li><b>我的音色</b>（{@code user_id = 我}）：第一次打开时从池里**播种**一份副本，
 *       之后改名 / 排序 / 上下架 / 删除都只影响自己</li>
 * </ol>
 * 为什么播种而不是「直接展示池里的」：不播种的话用户改个名就会改到全局，
 * 一旦多租户就不堪设想；而「复制一份再改」是最符合直觉的语义（和收藏夹一个道理）。
 *
 * <h3>三条来源</h3>
 * <ul>
 *   <li>{@code builtin}/{@code added}：从系统池来的，零成本</li>
 *   <li>{@code bound}：用户把控制台里已复刻好的音色 ID 粘进来，零成本、立即可用</li>
 *   <li>{@code cloned}：在本站上传录音真调火山训练，**按音色计费**，训练是异步的</li>
 * </ul>
 */
@Slf4j
@Service
public class UserVoiceService {

    /** 系统音色的资源版本（与 v294c 实测一致：该账号只开通了 TTS 2.0） */
    private static final String RES_TTS2 = "seed-tts-2.0";
    /** 复刻音色的资源版本 */
    private static final String RES_ICL2 = VolcVoiceCloneService.RESOURCE_ID;

    private static final long MAX_SAMPLE_BYTES = 10L * 1024 * 1024;
    private static final int MAX_OWN_VOICES = 50;
    /** 试听默认台词（不想让用户为了听一句还得先编词） */
    private static final String PREVIEW_TEXT = "你好，我是这条视频里的声音，现在试听一下效果。";

    private final UserVoiceMapper mapper;
    private final VolcVoiceCloneService clone;
    private final VolcTtsService tts;
    private final StorageService storage;
    private final VoiceSlotService slots;

    public UserVoiceService(UserVoiceMapper mapper, VolcVoiceCloneService clone,
                            VolcTtsService tts, StorageService storage, VoiceSlotService slots) {
        this.mapper = mapper;
        this.clone = clone;
        this.tts = tts;
        this.storage = storage;
        this.slots = slots;
    }

    /* ==================== 查询 ==================== */

    /** 系统池（只读模板） */
    public List<UserVoice> pool() {
        return mapper.selectList(new LambdaQueryWrapper<UserVoice>()
                .isNull(UserVoice::getUserId)
                .orderByAsc(UserVoice::getSortNo).orderByDesc(UserVoice::getCreatedAt));
    }

    /**
     * 我的音色。
     *
     * @param includeDisabled 是否包含已下架的（管理页要 true，口播选音色要 false）
     */
    public List<UserVoice> myList(String userId, boolean includeDisabled) {
        ensureSeeded(userId);
        LambdaQueryWrapper<UserVoice> qw = new LambdaQueryWrapper<UserVoice>()
                .eq(UserVoice::getUserId, userId);
        if (!includeDisabled) {
            qw.eq(UserVoice::getEnabled, 1);
        }
        qw.orderByAsc(UserVoice::getSortNo).orderByDesc(UserVoice::getCreatedAt);
        return mapper.selectList(qw);
    }

    /**
     * 第一次使用时，把系统池复制一份到用户名下。
     *
     * <p>🔴 播种只在「一条都没有」时发生 —— 不能用 {@code count(enabled=1)==0} 判，
     * 否则用户把音色全下架后，一刷新又被重置回 6 个（用户会觉得「我删的又回来了」）。
     *
     * <p>并发：两个标签页同时进来可能各插一份。用进程内锁 + 二次确认挡住绝大多数，
     * 真重复了也不致命（只是列表里多一条同名），故不加分布式锁 —— 代价不成比例。
     */
    private void ensureSeeded(String userId) {
        if (userId == null || userId.isBlank()) return;
        if (countOwn(userId) > 0) return;
        synchronized (("uservoice-seed:" + userId).intern()) {
            if (countOwn(userId) > 0) return;
            List<UserVoice> p = pool();
            if (p.isEmpty()) return;
            Date now = new Date();
            for (UserVoice src : p) {
                UserVoice v = new UserVoice();
                v.setId(Secure.uuid());
                v.setUserId(userId);
                v.setName(src.getName());
                v.setVoiceType(src.getVoiceType());
                v.setResourceId(src.getResourceId());
                v.setSource("builtin");
                v.setStatus("ready");
                v.setLanguage(src.getLanguage() == null ? 0 : src.getLanguage());
                v.setEnabled(1);
                v.setSortNo(src.getSortNo() == null ? 0 : src.getSortNo());
                v.setCreatedAt(now);
                v.setUpdatedAt(now);
                mapper.insert(v);
            }
            log.info("[v301] 为 {} 播种 {} 个系统音色", userId, p.size());
        }
    }

    private long countOwn(String userId) {
        Long n = mapper.selectCount(new LambdaQueryWrapper<UserVoice>().eq(UserVoice::getUserId, userId));
        return n == null ? 0 : n;
    }

    /* ==================== 增加 ==================== */

    /** 从系统池添加一个到我的列表（已存在同 voice_type 则不重复加） */
    public UserVoice addFromPool(String userId, String poolId) {
        UserVoice src = mapper.selectById(poolId);
        if (src == null || src.getUserId() != null) {
            throw ApiException.notFound("系统音色不存在");
        }
        ensureSeeded(userId);
        requireUnique(userId, src.getVoiceType(), null);
        return copyInto(userId, src, "added");
    }

    /**
     * 绑定一个已有音色 ID（用户在火山控制台复刻好、或从别处拿到的）。
     *
     * <p>零成本路径：不调任何训练接口，落库即可合成时使用。
     */
    public UserVoice bind(String userId, String name, String voiceType, String resourceId) {
        String vt = voiceType == null ? "" : voiceType.trim();
        if (!vt.matches("[A-Za-z0-9_\\-]{3,128}")) {
            throw ApiException.badRequest("音色 ID 格式不对（形如 zh_female_vv_uranus_bigtts 或 S_abcd1234）");
        }
        ensureSeeded(userId);
        requireLimit(userId);
        requireUnique(userId, vt, null);

        UserVoice v = new UserVoice();
        v.setId(Secure.uuid());
        v.setUserId(userId);
        v.setName(trimName(name, vt));
        v.setVoiceType(vt);
        v.setResourceId(isBlank(resourceId) ? inferResourceId(vt) : resourceId.trim());
        v.setSource("bound");
        v.setStatus("ready");
        v.setLanguage(0);
        v.setEnabled(1);
        v.setSortNo(nextSortNo(userId));
        Date now = new Date();
        v.setCreatedAt(now);
        v.setUpdatedAt(now);
        mapper.insert(v);
        log.info("[v301] 绑定音色 userId={} {} -> {}", userId, vt, v.getResourceId());
        return v;
    }

    /**
     * 上传录音做声音复刻（真调火山训练，按音色计费）。
     *
     * <p>🔴 V3 接口的 {@code speaker_id} 不是随便造的：预付费音色必须用**控制台分配的槽位 ID**
     * （形如 {@code S_JQvHLOk2}），每个槽位固定 15 次训练。所以这里必须让用户填 ID，
     * 不能像 V1 那样自己拼一个 —— 自己拼的 ID 在 V3 下会因为「槽位不存在」直接失败。
     *
     * @param file      录音文件（wav/mp3/m4a/ogg/aac/pcm，≤10MB）
     * @param text      🔴 录音里念的原文，必须逐字一致，否则 45001109 WERError
     * @param speakerId 控制台分配的音色槽位 ID
     */
    public UserVoice cloneFromUpload(String userId, MultipartFile file, String text,
                                     String name, String speakerId) {
        /* 用 cloneBlockedReason 而不是 notReadyReason：前者连「凭据有没有复刻授权」一起判，
           否则用户会把录音传完、点提交，才收到 403 */
        String notReady = clone.cloneBlockedReason();
        if (notReady != null) {
            throw ApiException.badRequest(notReady);
        }
        if (file == null || file.isEmpty()) {
            throw ApiException.badRequest("请上传一段录音");
        }
        String fname = (file.getOriginalFilename() == null ? "" : file.getOriginalFilename()).toLowerCase(Locale.ROOT);
        if (!fname.matches(".*\\.(wav|mp3|m4a|ogg|aac|pcm)$")) {
            throw ApiException.badRequest("仅支持 wav / mp3 / m4a / ogg / aac / pcm 格式的录音");
        }
        if (file.getSize() > MAX_SAMPLE_BYTES) {
            throw ApiException.badRequest("录音超过 10MB，请截短到 10~30 秒后再传");
        }
        if (text == null || text.trim().length() < 5) {
            throw ApiException.badRequest("请填写录音里念的原文（火山会逐字比对，填错会训练失败）");
        }

        /*
         * [v301] 槽位怎么来：默认由系统自动分配（用户根本不该知道「音色槽位 ID」是什么），
         * 只有在运维手工指定时才用传入值。
         */
        String newId = Secure.uuid();
        String sid;
        String resourceId;
        /* 为了腾位置被顶掉的音色；等新音色真的提交上去了才处理它 */
        VoiceSlotClaim evicted = null;
        String manual = speakerId == null ? "" : speakerId.trim();
        if (manual.isEmpty()) {
            VoiceSlotService.Allocation alloc;
            try {
                alloc = slots.allocate(userId, newId);
            } catch (RuntimeException e) {
                /* 「查不到」和「满了」必须分开说：混成一句，用户会去删自己的音色，
                   删光了也还是失败 —— 因为根本不是满了，是上游查不到。 */
                log.warn("[v302] 分配音色位失败：{}", e.getMessage());
                throw ApiException.badRequest("暂时查不到平台的复刻音色位（上游接口异常），请稍后重试");
            }
            if (alloc == null) {
                /* 注意措辞：这里数的是「同时能存在几个复刻音色」，不是「几个用户」。
                   说成「名额」会被理解成人头配额（用户就问过「是不是只能 22 个人用」）。 */
                throw ApiException.badRequest("平台的复刻音色位暂时用完了。"
                        + "稍后再试，或联系管理员加音色位。");
            }
            sid = alloc.slot().speakerId();
            resourceId = alloc.slot().resourceId();
            evicted = alloc.evicted();
        } else {
            if (!manual.matches("S_[A-Za-z0-9]{4,32}")) {
                throw ApiException.badRequest("槽位 ID 格式不对：应为 S_ 开头");
            }
            sid = manual;
            resourceId = RES_ICL2;
        }

        /* 从这里开始槽位已经被占住了，任何一步失败都必须把槽位放回去，否则名额会漏 */
        try {
            ensureSeeded(userId);
            requireLimit(userId);
            requireUnique(userId, sid, null);

            /* 提交前只读查一次槽位。注意这里**只能**因为「没开通」而拦截：
               🔴 空音色槽位（买了但还没录过音的）查 get_voice 会返回
               55000000 / 45001107「查不到」，而空槽位恰恰是最常见的正常起点 ——
               在这里拦掉等于永远无法训练新槽位。教训见 VolcVoiceCloneService 类注释。 */
            VolcVoiceCloneService.StatusResult probe = clone.probe(sid);
            if (probe.error() != null && VolcVoiceCloneService.looksUnentitled(probe.error())) {
                throw ApiException.badRequest(probe.error());
            }
            if (probe.availableTrainTimes() != null && probe.availableTrainTimes() <= 0) {
                throw ApiException.badRequest("这个音色位的训练次数已用完，请换一个");
            }

            String ext = fname.substring(fname.lastIndexOf('.') + 1);
            byte[] data;
            try {
                data = file.getBytes();
            } catch (Exception e) {
                throw ApiException.badRequest("读取录音失败，请重试");
            }

            String sampleUrl = null;
            try {
                sampleUrl = storage.put("user-voice/samples/" + Secure.uuid() + "." + ext, data,
                        "audio/" + ("mp3".equals(ext) ? "mpeg" : ext));
            } catch (Exception e) {
                log.warn("[v301] 复刻样本落存储失败（不影响提交）", e);
            }

            VolcVoiceCloneService.CloneResult r = clone.upload(sid, data, ext, text.trim(), 0);
            if (!r.ok()) {
                throw ApiException.badRequest(r.error());
            }

            /* [v302] 新音色已经提交上去了，现在才把被顶掉的音色标成「已回收」。
               为什么不更早：训练万一失败我们会把槽位还回去，那时人家的音色一点没动，
               白白标死就冤了。为什么不更晚：训练一完成槽位内容就被覆盖，
               再晚他就可能拿着这个位置用**别人的声音**说话。 */
            if (evicted != null) {
                UserVoice old = mapper.selectById(evicted.getUserVoiceId());
                if (old != null) {
                    VoiceSlotReconcileJob.markRecycled(old,
                            "长时间未使用，这个音色位已经让给其他用户了，可以重新复刻");
                    mapper.updateById(old);
                    log.warn("[v302] 回收音色 voice={}（user={}）把槽位 {} 让给 user={}",
                            old.getId(), old.getUserId(), sid, userId);
                }
            }

            UserVoice v = new UserVoice();
            v.setId(newId);
            v.setUserId(userId);
            v.setName(trimName(name, "我的音色"));
            v.setVoiceType(sid);
            /* 资源版本跟着槽位走：槽位是 1.0 的就得用 seed-icl-1.0 合成，配错直接没声音 */
            v.setResourceId(resourceId);
            v.setSource("cloned");
            v.setStatus("training");
            v.setSampleAudioUrl(sampleUrl);
            v.setSampleText(text.trim());
            v.setProviderSpeakerId(sid);
            v.setLanguage(0);
            v.setEnabled(1);
            v.setSortNo(nextSortNo(userId));
            Date now = new Date();
            v.setCreatedAt(now);
            v.setUpdatedAt(now);
            mapper.insert(v);
            log.info("[v301] 复刻任务已建 userId={} 槽位={} 资源={} sample={}KB 剩余次数={}",
                    userId, sid, resourceId, data.length / 1024, probe.availableTrainTimes());
            return v;
        } catch (RuntimeException e) {
            /* 槽位已占但没建成 → 放回去。注意这里不能吞异常，要原样抛给用户看。
               带上 newId：只放属于自己的那一条，别误删别人刚抢到手上的 */
            slots.release(sid, newId);
            throw e;
        }
    }

    /**
     * [v301] 只读预检一个槽位：能不能查到、还剩几次训练。<b>不训练、不计费</b>。
     *
     * <p>让用户在「填完 ID」这一步就拿到结论，而不是传完录音、勾完计费确认之后才发现抄错。
     */
    public Dtos.MyVoiceProbeResp probeSlot(String speakerId) {
        String sid = speakerId == null ? "" : speakerId.trim();
        if (sid.isEmpty()) {
            return new Dtos.MyVoiceProbeResp(false, null, "请先填音色槽位 ID");
        }
        if (!sid.matches("S_[A-Za-z0-9]{4,32}")) {
            return new Dtos.MyVoiceProbeResp(false, null,
                    "格式不对：应为 S_ 开头，如 S_JQvHLOk2（去控制台点「声音ID」旁的复制按钮最稳）");
        }
        if (clone.cloneBlockedReason() != null) {
            return new Dtos.MyVoiceProbeResp(false, null, clone.cloneBlockedReason());
        }
        VolcVoiceCloneService.StatusResult r = clone.probe(sid);
        if (r.error() != null && VolcVoiceCloneService.looksUnentitled(r.error())) {
            return new Dtos.MyVoiceProbeResp(false, null, r.error());
        }
        Integer times = r.availableTrainTimes();
        if (times != null && times <= 0) {
            return new Dtos.MyVoiceProbeResp(false, times,
                    "这个槽位的训练次数已用完（每个槽位固定 15 次），请换一个槽位");
        }
        if (r.ready()) {
            return new Dtos.MyVoiceProbeResp(true, times,
                    "这个槽位已经训练好了，可以直接拿去口播，再训练会覆盖现有音色");
        }
        if (r.error() != null) {
            /* 🔴 空槽位（买了还没录过音）查 get_voice 就是查不到 —— 这是**正常状态**，不是错。
               早期我把这里当成「槽位 ID 抄错」，用户按提示去核对却发现 ID 完全正确，白折腾。 */
            return new Dtos.MyVoiceProbeResp(true, times,
                    "这个槽位还没训练过（新买的槽位都是这个状态），直接上传录音提交即可。"
                            + "若控制台显示的 ID 与这里不同，再点复制按钮重新粘贴。");
        }
        return new Dtos.MyVoiceProbeResp(true, times,
                "槽位可用，剩余训练次数 " + (times == null ? "未知" : times) + " 次");
    }

    /**
     * [v303] 「可选音色」的唯一口径：我的（已启用）；一条都没有时回落到系统池。
     *
     * <p>🔴 口播下拉、形象绑定校验都必须走这里。原先两边各写一份判断，
     * 结果「我下架了自己的那份」时，下拉里已经没有它、绑定校验却还说可用 ——
     * 选形象自动带出的音色在下拉里根本不存在，界面看着像什么都没选。
     */
    public List<UserVoice> selectable(String userId) {
        List<UserVoice> mine = myList(userId, false);
        return mine.isEmpty() ? pool() : mine;
    }

    /**
     * [v301] 平台还剩几个可分配的复刻音色位（空闲槽位）。
     * 注意：数的是「音色位」不是「人头名额」，界面已不再展示这个数字，只在为 0 时提示。
     *
     * <p>查不到（凭据缺失/网络问题）时返回 0 而不是抛异常 —— 这个数字只用于界面提示，
     * 不该因为它让整个音色列表打不开。
     */
    public int freeSlotCount() {
        return slots.freeCount();
    }

    /* ==================== 状态刷新 ==================== */

    /**
     * 查一次训练状态并回写。
     *
     * <p>为什么要在这里下载 demo_audio 转存：火山返回的试听地址带签名有效期，
     * 直接存进库半天后就播不了（和 v292 人像 URL 11.5 小时过期同一个坑）。
     */
    public UserVoice refreshStatus(String userId, String id) {
        UserVoice v = requireOwn(userId, id);
        if (!"cloned".equals(v.getSource())) {
            return v; // 绑定来的音色没有训练过程
        }
        /* [v302] 已被回收的槽位可能已经装上了别人的音色，再去查会把**别人的**训练结果
           写到自己这一行上（甚至把状态刷回 ready），然后他就用别人的声音说话了。 */
        if ("recycled".equals(v.getStatus())) {
            return v;
        }
        String speakerId = isBlank(v.getProviderSpeakerId()) ? v.getVoiceType() : v.getProviderSpeakerId();
        VolcVoiceCloneService.StatusResult r = clone.status(speakerId);
        if (r.error() != null) {
            /* 查询失败不改状态：可能只是网络抖了，别把一次查询失败写成「训练失败」 */
            v.setFailReason(r.error());
            v.setUpdatedAt(new Date());
            mapper.updateById(v);
            return v;
        }
        String st;
        if (r.ready()) {
            st = "ready";
        } else if (r.status() == 3) {
            st = "failed";
        } else if (r.status() == 1) {
            st = "training";
        } else if (r.status() == 0) {
            st = "failed";
        } else {
            st = v.getStatus();
        }
        v.setStatus(st);
        if ("failed".equals(st)) {
            v.setFailReason(r.status() == 0
                    ? "火山侧查不到这个音色（可能提交没成功或已被删除），可以重录一条"
                    : "火山训练失败：录音质量、噪声或与原文不符都可能导致，建议换一段安静环境下的清晰录音重试");
        } else {
            v.setFailReason(null);
        }
        if (r.demoAudioUrl() != null) {
            v.setDemoAudioUrl(r.demoAudioUrl());
        }
        v.setUpdatedAt(new Date());
        mapper.updateById(v);
        log.info("[v301] 复刻状态刷新 id={} speaker={} status={}({})", id, speakerId, r.status(), st);
        return v;
    }

    /* ==================== 编辑 ==================== */

    public UserVoice rename(String userId, String id, String name) {
        UserVoice v = requireOwn(userId, id);
        String n = name == null ? "" : name.trim();
        if (n.isEmpty()) {
            throw ApiException.badRequest("名称不能为空");
        }
        v.setName(n.length() > 64 ? n.substring(0, 64) : n);
        v.setUpdatedAt(new Date());
        mapper.updateById(v);
        return v;
    }

    public void setEnabled(String userId, String id, boolean enabled) {
        UserVoice v = requireOwn(userId, id);
        v.setEnabled(enabled ? 1 : 0);
        v.setUpdatedAt(new Date());
        mapper.updateById(v);
    }

    /** 删除：只删「我的」；系统池动不了。样本录音一并删。 */
    public void delete(String userId, String id) {
        UserVoice v = requireOwn(userId, id);
        if (!isBlank(v.getSampleAudioUrl())) {
            try {
                storage.delete(v.getSampleAudioUrl());
            } catch (Exception e) {
                log.warn("[v301] 删除复刻样本失败（行仍会删）id={}", id, e);
            }
        }
        mapper.deleteById(id);
        /* 槽位回到池子里，否则平台名额会被一个已删除的音色永久占掉 */
        if ("cloned".equals(v.getSource())) {
            /* 🔴 带上自己的 id：这个槽位可能早被回收给别人了，
               无脑按 speaker_id 删会把现主人的占用一起删掉（见 release 的注释） */
            slots.release(isBlank(v.getProviderSpeakerId()) ? v.getVoiceType() : v.getProviderSpeakerId(),
                    id);
        }
    }

    /* ==================== 供口播使用 ==================== */

    /**
     * 校验「这个音色是不是该用户能用的」，并返回它的资源版本。
     *
     * <p>🔴 必须校验：合成接口是公开的，不校验就能拿任意音色 ID 去打上游，
     * 既可能撞别人的私有音色，也会让计费口径失控。
     */
    public UserVoice resolveForUser(String userId, String voiceType) {
        String vt = voiceType == null ? "" : voiceType.trim();
        if (vt.isEmpty()) {
            throw ApiException.badRequest("请先选择音色");
        }
        ensureSeeded(userId);
        UserVoice own = mapper.selectOne(new LambdaQueryWrapper<UserVoice>()
                .eq(UserVoice::getUserId, userId).eq(UserVoice::getVoiceType, vt).last("limit 1"));
        if (own != null) {
            if (own.getEnabled() != null && own.getEnabled() == 0) {
                throw ApiException.badRequest("音色「" + own.getName() + "」已下架，请换一个");
            }
            /* [v302] 被回收的要单独说：说成「训练失败」用户会一直重试，而它永远不会好了 */
            if ("recycled".equals(own.getStatus())) {
                throw ApiException.badRequest("音色「" + own.getName()
                        + "」的音色位已经被回收了，选别的音色，或重新复刻一个");
            }
            if (!"ready".equals(own.getStatus())) {
                throw ApiException.badRequest("training".equals(own.getStatus())
                        ? "音色还在训练中，等它变成「可用」再用"
                        : "音色训练失败，请换一个或重新复刻");
            }
            /* [v302] 记一次使用：LRU 回收就看这个时间。不记的话，天天在用的音色
               会被当成「建完就没人用」，反而最先被回收。 */
            touchIfCloned(own);
            return own;
        }
        /* 系统池里的也允许（兼容老前端传 6 个官方 ID 的情况） */
        UserVoice pool = mapper.selectOne(new LambdaQueryWrapper<UserVoice>()
                .isNull(UserVoice::getUserId).eq(UserVoice::getVoiceType, vt).last("limit 1"));
        if (pool != null) {
            return pool;
        }
        throw ApiException.badRequest("音色不在可用列表里（可能已被删除），请重新选择");
    }

    /** 试听：合成一句话，返回音频地址（不涉及视频，所以不扣视频的钱） */
    public VolcTtsService.Result preview(String userId, String id, String text) {
        UserVoice v = requireOwn(userId, id);
        if ("training".equals(v.getStatus())) {
            throw ApiException.badRequest("音色还在训练中，训练完成后才能试听");
        }
        if ("recycled".equals(v.getStatus())) {
            throw ApiException.badRequest("这个音色位已经被回收了，可以重新复刻一个");
        }
        touchIfCloned(v);
        String t = isBlank(text) ? PREVIEW_TEXT : text.trim();
        return tts.synthesize(t, v.getVoiceType(), v.getResourceId(),
                "voice-preview-" + Secure.uuid());
    }

    /**
     * [v302] 复刻音色每被用一次就记一笔，供槽位 LRU 回收判断。
     *
     * <p>为什么只记复刻音色：系统音色不占槽位，记它没意义还多一次写库。
     */
    private void touchIfCloned(UserVoice v) {
        if ("cloned".equals(v.getSource())
                && v.getProviderSpeakerId() != null && !v.getProviderSpeakerId().isBlank()) {
            slots.touch(v.getProviderSpeakerId());
        }
    }

    /* ==================== 辅助 ==================== */

    private UserVoice copyInto(String userId, UserVoice src, String source) {
        UserVoice v = new UserVoice();
        v.setId(Secure.uuid());
        v.setUserId(userId);
        v.setName(src.getName());
        v.setVoiceType(src.getVoiceType());
        v.setResourceId(src.getResourceId());
        v.setSource(source);
        v.setStatus(src.getStatus() == null ? "ready" : src.getStatus());
        v.setLanguage(src.getLanguage() == null ? 0 : src.getLanguage());
        v.setEnabled(1);
        v.setSortNo(nextSortNo(userId));
        Date now = new Date();
        v.setCreatedAt(now);
        v.setUpdatedAt(now);
        mapper.insert(v);
        return v;
    }

    private UserVoice requireOwn(String userId, String id) {
        UserVoice v = mapper.selectById(id);
        if (v == null) {
            throw ApiException.notFound("音色不存在");
        }
        if (v.getUserId() == null) {
            throw ApiException.badRequest("系统音色是只读模板，不能修改。可以「添加到我的音色」后再改。");
        }
        if (!v.getUserId().equals(userId)) {
            throw ApiException.badRequest("只能修改自己的音色");
        }
        return v;
    }

    private void requireUnique(String userId, String voiceType, String excludeId) {
        UserVoice exist = mapper.selectOne(new LambdaQueryWrapper<UserVoice>()
                .eq(UserVoice::getUserId, userId).eq(UserVoice::getVoiceType, voiceType).last("limit 1"));
        if (exist != null && !exist.getId().equals(excludeId)) {
            throw ApiException.badRequest("这个音色已经在你的列表里了");
        }
    }

    private void requireLimit(String userId) {
        if (countOwn(userId) >= MAX_OWN_VOICES) {
            throw ApiException.badRequest("音色数量已达上限（" + MAX_OWN_VOICES + " 个），请先删掉不用的");
        }
    }

    private int nextSortNo(String userId) {
        List<UserVoice> own = mapper.selectList(new LambdaQueryWrapper<UserVoice>()
                .eq(UserVoice::getUserId, userId).orderByDesc(UserVoice::getSortNo).last("limit 1"));
        return own.isEmpty() || own.get(0).getSortNo() == null ? 10 : own.get(0).getSortNo() + 10;
    }

    /**
     * 按音色 ID 的形态推断资源版本。
     *
     * <p>规则来自官方对照表：{@code S_}/{@code ICL_} 是复刻音色（seed-icl-2.0），
     * {@code *_bigtts} 是 TTS 2.0 音色。猜错的后果是 55000000 mismatched with speaker，
     * 所以界面上允许手动覆盖。
     */
    static String inferResourceId(String voiceType) {
        String v = voiceType == null ? "" : voiceType.trim();
        if (v.startsWith("S_") || v.startsWith("ICL_")) {
            return RES_ICL2;
        }
        if (v.endsWith("_bigtts")) {
            return RES_TTS2;
        }
        return "seed-tts-1.0";
    }

    private String trimName(String name, String fallback) {
        String n = name == null ? "" : name.trim();
        if (n.isEmpty()) n = fallback;
        return n.length() > 64 ? n.substring(0, 64) : n;
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    /** 供 controller 拼 DTO 用：把「状态」翻成一句人话 */
    public static String statusLabel(String status) {
        if (status == null) return "可用";
        return switch (status) {
            case "training" -> "训练中";
            case "failed" -> "训练失败";
            case "recycled" -> "音色位已回收";
            default -> "可用";
        };
    }

    /** 给前端列的来源说明 */
    public static String sourceLabel(String source) {
        if (source == null) return "系统";
        return switch (source) {
            case "cloned" -> "本站复刻";
            case "bound" -> "绑定音色";
            case "added" -> "从系统添加";
            default -> "系统内置";
        };
    }

    /** 池里还有哪些是「我还没有」的（前端只显示这些，避免加了又加） */
    public List<UserVoice> poolNotOwned(String userId) {
        List<UserVoice> own = myList(userId, true);
        List<String> owned = new ArrayList<>();
        for (UserVoice v : own) {
            owned.add(v.getVoiceType());
        }
        List<UserVoice> out = new ArrayList<>();
        for (UserVoice p : pool()) {
            if (!owned.contains(p.getVoiceType())) {
                out.add(p);
            }
        }
        return out;
    }
}
