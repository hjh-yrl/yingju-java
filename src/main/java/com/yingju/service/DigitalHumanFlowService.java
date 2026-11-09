package com.yingju.service;

import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.yingju.common.ApiException;
import com.yingju.entity.DigitalHumanTask;
import com.yingju.entity.User;
import com.yingju.mapper.DigitalHumanTaskMapper;
import com.yingju.mapper.UserMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * [v293] 数字人口播任务编排：台词 → TTS 音频 → 形象创建 → 视频生成 → 轮询 → 转存。
 *
 * <h3>为什么要把编排单独抽一层</h3>
 * {@link DigitalHumanService} 只负责「怎么跟火山说话」（签名、报文、解析），
 * 本类负责「什么时候说、失败了怎么办、钱怎么退」。混在一起会让签名代码和业务状态机互相纠缠，
 * 这个项目已经因为「闸门写在业务方法里」踩过并发穿透的坑（见 MEMORY 的 v250 条目）。
 *
 * <h3>并发安全：状态流转即闸门</h3>
 * <ul>
 *   <li><b>建任务</b>：{@code dedupe_key} + 5 分钟窗口查重，防止用户连点两次扣两次钱。</li>
 *   <li><b>推进任务</b>：每步都用 {@code UPDATE ... WHERE status='旧值'} 抢占，
 *       {@code affected==1} 才算抢到。**不能「先读 status 再判断」** ——
 *       两个并发轮询都会读到同一状态然后都执行，而这里是按秒计费的下游，重复执行=双倍烧钱。</li>
 *   <li><b>退款</b>：只在 {@code status='failed'} 的条件更新成功后才退
 *       （{@code affected==1}），且退款本身再包 try —— 收口代码不能再抛异常。</li>
 * </ul>
 *
 * <h3>🔥 成本提示（写在这里防止后人踩）</h3>
 * 火山官方口径：形象创建 <b>0.1 元/形象</b>，视频生成 <b>0.3 元/秒</b>。
 * 15 秒视频 ≈ 4.5 元 + 0.1 元。所以：
 * <ul>
 *   <li>同一个形象必须复用 {@code volc_avatar_id}，不要每次重新创建；</li>
 *   <li>开发调试**不要**为了看报文而真提交（会真扣费），
 *       报文已在调用前打日志，看日志即可核对。</li>
 * </ul>
 */
@Slf4j
@Service
public class DigitalHumanFlowService {

    /** 轮询间隔：一次 15s 视频实测几十秒到几分钟，5 秒足够灵敏又不打爆上游 */
    private static final long POLL_MS = 5000L;
    /** 单任务最长等待（视频生成 + 排队）；超时按失败收口并退款 */
    private static final long MAX_WAIT_MS = 20 * 60 * 1000L;
    /** 查重窗口：同一用户 + 同一形象 + 同一台词 + 同一音色，5 分钟内视为重复提交 */
    private static final long DEDUPE_WINDOW_MS = 5 * 60 * 1000L;

    /* 状态常量：与 DB 注释、前端文案三处必须一致 */
    public static final String ST_PENDING = "pending";
    public static final String ST_TTS = "tts";
    public static final String ST_CREATING = "creating";
    public static final String ST_GENERATING = "generating";
    public static final String ST_DONE = "done";
    public static final String ST_FAILED = "failed";
    public static final String ST_CANCELLED = "cancelled";

    private final DigitalHumanTaskMapper taskMapper;
    private final UserMapper userMapper;
    private final DigitalHumanService service;
    private final VolcTtsService tts;
    private final BillingService billing;

    /** 每个任务一把进程内锁：挡住「同一任务被多次触发将导致的双重提交」。
     *  🔴 进程内锁只防同进程并发，多实例部署时仍要靠 DB 条件更新兜底 —— 两者都必须有。 */
    private final Map<String, Boolean> running = new ConcurrentHashMap<>();

    private final ExecutorService pool = Executors.newFixedThreadPool(3, r -> {
        Thread t = new Thread(r, "digital-human-" + SEQ.getAndIncrement());
        t.setDaemon(true);
        return t;
    });
    private static final AtomicInteger SEQ = new AtomicInteger();

    public DigitalHumanFlowService(DigitalHumanTaskMapper taskMapper, UserMapper userMapper,
                                   DigitalHumanService service, VolcTtsService tts, BillingService billing) {
        this.taskMapper = taskMapper;
        this.userMapper = userMapper;
        this.service = service;
        this.tts = tts;
        this.billing = billing;
    }

    /* ==================== 创建任务 ==================== */

    /**
     * 建任务结果。
     *
     * <p>{@code reused=true} 表示命中幂等窗口（5 分钟内同参数已提交过）——
     * 此时**没有再扣一次积分**、也没有重复提交给上游，前端应提示「已在生成中」而不是当成新任务。
     */
    public record CreateResult(DigitalHumanTask task, boolean reused) {
    }

    /**
     * 建任务并异步跑。
     *
     * @param voiceResourceId [v301] 音色自带的资源版本（复刻音色=seed-icl-2.0，系统音色=seed-tts-2.0）
     */
    public CreateResult create(String userId, String imageUrl, String dialogue,
                               String voiceType, String voiceResourceId,
                               String prompt, String resolution, int cost) {
        /* ---- 幂等查重：同参数 5 分钟内不重复建 ----
         * [v295] 🔴 查重范围**不能包含 done**。
         * done 是「已经完成的历史结果」，把它算进查重会出现这种故障：
         * 用户对同一形象 + 同一台词再点一次生成 → 后端直接返回上一轮的旧任务，
         * 既不扣费、也不发任何上游请求 —— 后台零日志，界面显示「已完成」，
         * 用户以为新的一条出来了，其实看的是旧视频。
         * 幂等的唯一目的是挡「连点两次」造成的双扣费，那只会发生在运行中的状态，
         * 所以范围就锁在四个中间态。 */
        String dedupe = md5(userId + "|" + imageUrl + "|" + dialogue + "|" + voiceType);
        long since = System.currentTimeMillis() - DEDUPE_WINDOW_MS;
        List<DigitalHumanTask> dup = taskMapper.selectList(
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<DigitalHumanTask>()
                        .eq(DigitalHumanTask::getDedupeKey, dedupe)
                        .in(DigitalHumanTask::getStatus, ST_PENDING, ST_TTS, ST_CREATING, ST_GENERATING)
                        .ge(DigitalHumanTask::getCreatedAt, new Date(since))
                        .orderByDesc(DigitalHumanTask::getCreatedAt)
                        .last("limit 1"));
        if (!dup.isEmpty()) {
            log.info("[v293] 数字人任务命中幂等：{}", dup.get(0).getId());
            return new CreateResult(dup.get(0), true);
        }

        /* ---- 原子扣费：0 行 = 余额不足 ---- */
        int paid = charge(userId, cost);
        if (paid == 0) {
            throw ApiException.badRequest("积分不足（需要 " + cost + "），请先充值");
        }

        DigitalHumanTask t = new DigitalHumanTask();
        t.setId(java.util.UUID.randomUUID().toString());
        t.setUserId(userId);
        t.setImageUrl(imageUrl);
        t.setDialogue(dialogue);
        t.setVoiceType(voiceType == null ? "" : voiceType);
        t.setVoiceResourceId(voiceResourceId);
        t.setPrompt(prompt);
        t.setResolution(resolution == null || resolution.isBlank() ? "1080" : resolution);
        t.setStatus(ST_PENDING);
        t.setCurrentStep("排队中");
        t.setCreditsCost(cost);
        t.setCreditsRefunded(0);
        t.setDedupeKey(dedupe);
        t.setCreatedAt(new Date());
        t.setUpdatedAt(new Date());
        taskMapper.insert(t);

        submit(t.getId());
        return new CreateResult(t, false);
    }

    /** 提交到线程池（重复提交由 running 集合挡住，不会并发跑同一任务） */
    public void submit(String taskId) {
        if (running.putIfAbsent(taskId, Boolean.TRUE) != null) {
            return;
        }
        pool.submit(() -> {
            try {
                execute(taskId);
            } finally {
                running.remove(taskId);
            }
        });
    }

    /* ==================== 执行 ==================== */

    private void execute(String taskId) {
        DigitalHumanTask t = taskMapper.selectById(taskId);
        if (t == null) {
            return;
        }
        try {
            /* ---- 第 1 段：TTS。失败直接收口（此时还没花火山的钱） ---- */
            if (!advance(taskId, ST_PENDING, ST_TTS, "合成语音中")) {
                /* 抢不到说明已被别人推进（或已终态），直接退出，不重复执行 */
                return;
            }
            VolcTtsService.Result ttsResult = tts.synthesize(t.getDialogue(), t.getVoiceType(),
                    t.getVoiceResourceId(), taskId);
            if (!ttsResult.ok()) {
                fail(taskId, "语音合成失败：" + ttsResult.reason());
                return;
            }
            updateFields(taskId, u -> u
                    .set(DigitalHumanTask::getAudioUrl, ttsResult.audioUrl()));

            /* ---- 第 2 段：形象创建 ---- */
            if (!advance(taskId, ST_TTS, ST_CREATING, "创建数字人形象中")) {
                return;
            }
            String avatarTask = service.submitCreateAvatar(t.getImageUrl());
            updateFields(taskId, u -> u.set(DigitalHumanTask::getVolcAvatarTask, avatarTask));

            long deadline = System.currentTimeMillis() + MAX_WAIT_MS;
            String avatarId = awaitAvatar(avatarTask, deadline);
            if (avatarId == null) {
                fail(taskId, "数字人形象创建超时或失败");
                return;
            }
            updateFields(taskId, u -> u.set(DigitalHumanTask::getVolcAvatarId, avatarId));

            /* ---- 第 3 段：视频生成 ---- */
            if (!advance(taskId, ST_CREATING, ST_GENERATING, "生成数字人视频中")) {
                return;
            }
            String videoTask = service.submitGenerateVideo(
                    t.getImageUrl(), ttsResult.audioUrl(), t.getPrompt(), t.getResolution());
            updateFields(taskId, u -> u.set(DigitalHumanTask::getVolcVideoTask, videoTask));

            String remoteVideo = awaitVideo(videoTask, deadline);
            if (remoteVideo == null) {
                fail(taskId, "视频生成超时或失败");
                return;
            }

            /* ---- 第 4 段：转存（火山链接是临时的，过期 403） ---- */
            String localUrl = service.persistVideo(remoteVideo, taskId);
            /* 用条件更新收尾：只有仍处于 generating 才改成 done，
               避免「已被用户取消」的记录被晚到的成功结果覆盖 */
            int ok = taskMapper.update(null, new LambdaUpdateWrapper<DigitalHumanTask>()
                    .set(DigitalHumanTask::getVideoUrl, localUrl)
                    .set(DigitalHumanTask::getStatus, ST_DONE)
                    .set(DigitalHumanTask::getCurrentStep, "已完成")
                    .set(DigitalHumanTask::getUpdatedAt, new Date())
                    .eq(DigitalHumanTask::getId, taskId)
                    .eq(DigitalHumanTask::getStatus, ST_GENERATING));
            if (ok == 0) {
                log.info("[v293] 数字人任务 {} 收尾时状态已变（可能被取消），产物地址保留但不改状态", taskId);
            }
        } catch (ApiException e) {
            fail(taskId, e.getMessage());
        } catch (Exception e) {
            log.warn("[v293] 数字人任务 {} 执行异常：{}", taskId, e.getMessage(), e);
            fail(taskId, "生成失败：" + e.getMessage());
        }
    }

    /** 轮询形象创建结果，成功返回 avatar_id */
    private String awaitAvatar(String taskId, long deadline) {
        while (System.currentTimeMillis() < deadline) {
            DigitalHumanService.Result r = service.query(DigitalHumanService.REQ_KEY_CREATE, taskId);
            if ("done".equals(r.status())) {
                return r.avatarId() == null ? "" : r.avatarId();
            }
            if ("failed".equals(r.status())) {
                log.warn("[v293] 形象创建失败：{}", r.reason());
                return null;
            }
            sleep();
        }
        return null;
    }

    /** 轮询视频生成结果，成功返回远端 video_url */
    private String awaitVideo(String taskId, long deadline) {
        while (System.currentTimeMillis() < deadline) {
            DigitalHumanService.Result r = service.query(DigitalHumanService.REQ_KEY_GEN, taskId);
            if ("done".equals(r.status()) && r.videoUrl() != null) {
                return r.videoUrl();
            }
            if ("failed".equals(r.status())) {
                log.warn("[v293] 视频生成失败：{}", r.reason());
                return null;
            }
            sleep();
        }
        return null;
    }

    private static void sleep() {
        try {
            Thread.sleep(POLL_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /* ==================== 状态与退款 ==================== */

    /**
     * 状态流转（CAS）。{@code affected==1} 才算抢到。
     *
     * <p>参数校验必须排在这个 CAS 之前（本项目踩过「校验排在 CAS 之后 → 并发穿透」）。
     */
    private boolean advance(String taskId, String from, String to, String step) {
        int n = taskMapper.update(null, new LambdaUpdateWrapper<DigitalHumanTask>()
                .set(DigitalHumanTask::getStatus, to)
                .set(DigitalHumanTask::getCurrentStep, step)
                .set(DigitalHumanTask::getUpdatedAt, new Date())
                .eq(DigitalHumanTask::getId, taskId)
                .eq(DigitalHumanTask::getStatus, from));
        if (n == 0) {
            log.info("[v293] 数字人任务 {} 状态流转 {}→{} 未抢到（已被其它线程推进或已终态）", taskId, from, to);
        }
        return n == 1;
    }

    /**
     * 失败收口 + 退款。
     *
     * <p><b>四条铁律</b>（本项目反复栽过）：
     * <ol>
     *   <li>收口代码必须再包 try —— 它本身若抛异常，任务会永远停在中间态；</li>
     *   <li>{@code status} 用**旧值条件**更新，{@code affected==1} 才退款，
     *       否则并发下两个线程都会退；</li>
     *   <li>本方法永不抛异常；</li>
     *   <li>余额没回补就不要写流水（流水与余额必须一致，否则对账崩）。</li>
     * </ol>
     */
    public void fail(String taskId, String reason) {
        try {
            String human = reason == null || reason.isBlank() ? "生成失败" : reason;
            if (human.length() > 500) {
                human = human.substring(0, 500);
            }
            int n = taskMapper.update(null, new LambdaUpdateWrapper<DigitalHumanTask>()
                    .set(DigitalHumanTask::getStatus, ST_FAILED)
                    .set(DigitalHumanTask::getError, human)
                    .set(DigitalHumanTask::getCurrentStep, "已失败")
                    .set(DigitalHumanTask::getUpdatedAt, new Date())
                    .eq(DigitalHumanTask::getId, taskId)
                    .in(DigitalHumanTask::getStatus, ST_PENDING, ST_TTS, ST_CREATING, ST_GENERATING));
            if (n != 1) {
                return; // 已被别的线程收口 / 已是终态：不重复退款
            }
            DigitalHumanTask t = taskMapper.selectById(taskId);
            if (t == null) {
                return;
            }
            int cost = t.getCreditsCost() == null ? 0 : t.getCreditsCost();
            if (cost <= 0) {
                return;
            }
            /* 原子加回 + 回读，再写流水（余额与流水必须一致） */
            userMapper.update(null, new LambdaUpdateWrapper<User>()
                    .setSql("credits = credits + " + cost)
                    .eq(User::getId, t.getUserId()));
            User after = userMapper.selectById(t.getUserId());
            int newBalance = after == null || after.getCredits() == null ? 0 : after.getCredits();
            taskMapper.update(null, new LambdaUpdateWrapper<DigitalHumanTask>()
                    .set(DigitalHumanTask::getCreditsRefunded, cost)
                    .eq(DigitalHumanTask::getId, taskId));
            log.info("[v293] 数字人任务 {} 失败已退款 {} 积分，余额 {}", taskId, cost, newBalance);
        } catch (Exception e) {
            log.error("[v293] 数字人任务 {} 失败收口本身异常（需人工核对积分）：{}", taskId, e.getMessage(), e);
        }
    }

    /** 用户取消：仅在未进入 generating 时允许（已经花掉的火山费用退不回来） */
    public boolean cancel(String taskId, String userId) {
        int n = taskMapper.update(null, new LambdaUpdateWrapper<DigitalHumanTask>()
                .set(DigitalHumanTask::getStatus, ST_CANCELLED)
                .set(DigitalHumanTask::getCurrentStep, "已取消")
                .set(DigitalHumanTask::getUpdatedAt, new Date())
                .eq(DigitalHumanTask::getId, taskId)
                .eq(DigitalHumanTask::getUserId, userId)
                .in(DigitalHumanTask::getStatus, ST_PENDING, ST_TTS, ST_CREATING));
        return n == 1;
    }

    private void updateFields(String taskId, java.util.function.Consumer<LambdaUpdateWrapper<DigitalHumanTask>> fn) {
        LambdaUpdateWrapper<DigitalHumanTask> u = new LambdaUpdateWrapper<>();
        u.eq(DigitalHumanTask::getId, taskId);
        u.set(DigitalHumanTask::getUpdatedAt, new Date());
        fn.accept(u);
        taskMapper.update(null, u);
    }

    /* ==================== 计费 ==================== */

    /**
     * 原子扣费。
     *
     * <p>🔴 <b>禁止</b>「读旧余额 → 算新值 → 按旧值当条件更新」：
     * 并发下第二个请求会 0 行，抛出的错与真实原因（余额不足）无关。
     * 也<b>禁止</b> {@code greatest(0, credits-N)}：两笔都落 N 的流水却只扣掉 1 份，对账必崩。
     *
     * @return 实际扣掉的积分（0 = 余额不足，未扣）
     */
    private int charge(String userId, int cost) {
        if (cost <= 0) {
            return 0;
        }
        int updated = userMapper.update(null, new LambdaUpdateWrapper<User>()
                .setSql("credits = credits - " + cost)
                .eq(User::getId, userId)
                .ge(User::getCredits, cost));
        return updated == 0 ? 0 : cost;
    }

    /* ==================== 工具 ==================== */

    private static String md5(String s) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("MD5");
            byte[] d = md.digest(s.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(32);
            for (byte b : d) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (Exception e) {
            return String.valueOf(s.hashCode());
        }
    }
}
