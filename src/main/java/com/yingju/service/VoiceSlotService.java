package com.yingju.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yingju.entity.UserVoice;
import com.yingju.entity.VoiceSlotClaim;
import com.yingju.entity.VolcAssetConfig;
import com.yingju.mapper.UserVoiceMapper;
import com.yingju.mapper.VoiceSlotClaimMapper;
import com.yingju.mapper.VolcAssetConfigMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * [v301] 平台音色槽位池：**用户不该知道「音色槽位 ID」这种东西**。
 *
 * <h3>为什么要有这个类</h3>
 * 第一版让用户自己去火山控制台找「声音ID」再粘进来 —— 那是给开发者看的字段，
 * 普通用户根本不知道它是什么，等于把内部实现细节甩给用户。槽位是**平台买的资源**，
 * 应该由系统自己管池子、自动分配。
 *
 * <h3>槽位从哪来</h3>
 * 调用火山 OpenAPI {@code ListMegaTTSTrainStatus}（账号下所有已购音色位），
 * 用**火山引擎 AK/SK + V4 签名**（与 {@link VolcAssetService} 共用同一份凭据）。
 * 注意这套鉴权和 {@link VolcVoiceCloneService} 用的 {@code X-Api-Key} 完全是两套：
 * <ul>
 *   <li>训练 / 查询音色：openspeech + {@code X-Api-Key}</li>
 *   <li>查账号下有哪些槽位：{@code open.volcengineapi.com} + AK/SK V4 签名，service={@code speech_saas_prod}</li>
 * </ul>
 *
 * <h3>槽位满了怎么办（v302）</h3>
 * 账号下只有二十几个槽位，全平台共享。第一版是「满了就报错」，但那等于
 * <b>用户量一到这个数，全站再也发不出新音色</b>，而其中大部分复刻音色建完就没人用了。
 * 现在改为 <b>LRU 回收</b>：抢不到空位时，回收「最后使用时间最早」的那一个让出来。
 * 两个前提缺一不可：
 * <ul>
 *   <li>{@code last_used_at} —— 没有它只能按创建时间回收，会把天天在用的老用户踢掉</li>
 *   <li>被回收的音色必须置为 {@code recycled} —— 否则那位用户还能选中它，
 *       而槽位内容马上被新用户覆盖，他会用<b>别人的声音</b>说话</li>
 * </ul>
 *
 * <h3>并发怎么防</h3>
 * 两个用户同时点「开始复刻」会同时看到同一个空闲槽位。所以抢占走
 * {@code voice_slot_claim} 表的主键：<b>INSERT 成功才算抢到</b>，
 * 主键冲突就换下一个。不用进程内锁 —— 重启/多实例下那种锁靠不住。
 */
@Slf4j
@Service
public class VoiceSlotService {

    private static final String HOST = "open.volcengineapi.com";
    private static final String REGION = "cn-north-1";
    private static final String SERVICE = "speech_saas_prod";
    private static final String VERSION = "2025-05-21";
    private static final String ACTION_LIST = "ListMegaTTSTrainStatus";

    /** 复刻 2.0 / 1.0 的资源版本；2.0 音质更好，优先分配 */
    private static final String RES_ICL2 = "seed-icl-2.0";
    private static final String RES_ICL1 = "seed-icl-1.0";

    /** 槽位列表缓存：运营临时查控制台时不必每次打接口，10 分钟足够 */
    private static final long CACHE_TTL_MS = 10 * 60 * 1000L;

    /** 回收时最多试几个受害者（并发下同一个可能被抢先，撞了就换下一个） */
    private static final int MAX_EVICT_TRIES = 6;

    /** 刚建好的音色不参与回收：用户可能正等着用它，抢走等于白花钱 */
    private static final long FRESH_GUARD_MS = 10 * 60 * 1000L;

    private final VolcAssetConfigMapper assetConfigMapper;
    private final VoiceSlotClaimMapper claimMapper;
    /** 判「这个占用对应哪个音色、它在不在训练中」用；只读，不反向依赖 UserVoiceService（会成环） */
    private final UserVoiceMapper userVoiceMapper;
    private final VolcTtsService tts;
    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();

    private volatile List<Slot> cache = null;
    private volatile long cacheAt = 0L;

    public VoiceSlotService(VolcAssetConfigMapper assetConfigMapper,
                            VoiceSlotClaimMapper claimMapper,
                            UserVoiceMapper userVoiceMapper,
                            VolcTtsService tts) {
        this.assetConfigMapper = assetConfigMapper;
        this.claimMapper = claimMapper;
        this.userVoiceMapper = userVoiceMapper;
        this.tts = tts;
    }

    /**
     * 一个可分配的音色槽位。
     *
     * @param speakerId      火山槽位 ID（S_xxx）——内部使用，不下发给用户
     * @param resourceId     seed-icl-2.0 / seed-icl-1.0，合成时要跟着音色走
     * @param availableTimes 剩余训练次数
     */
    public record Slot(String speakerId, String resourceId, int availableTimes) {
    }

    /**
     * 一次分配的结果。
     *
     * @param slot    分到的槽位
     * @param evicted 为了让出位置被回收的旧占用；{@code null} 表示本来就是空位。
     *                <b>调用方必须把它对应的音色置为「已回收」</b>，否则那位用户还能选中它去合成 ——
     *                而槽位内容马上就要被新用户覆盖，他会用**别人的声音**说话。
     */
    public record Allocation(Slot slot, VoiceSlotClaim evicted) {
    }

    /* ==================== 对外：池子状态 ==================== */

    /**
     * 当前还能分配几个（空闲槽位）。
     *
     * <p>数的是「音色位」不是「人头名额」。界面已不展示这个数字 ——
     * 一是容易被读成「只能 N 个人用」，二是现在满了会自动回收、并不构成阻塞。
     */
    public int freeCount() {
        try {
            Set<String> taken = claimedIds();
            return (int) slots().stream()
                    .filter(s -> s.availableTimes() > 0)
                    .filter(s -> !taken.contains(s.speakerId()))
                    .count();
        } catch (Exception e) {
            log.warn("[v301] 统计空闲槽位失败：{}", e.getMessage());
            return 0;
        }
    }

    /**
     * 抢一个槽位。策略：**先抢空位，抢不到就回收最久未用的那一个**。
     *
     * <p>为什么不「满了就报错」：槽位是账号级采购的二十几个位子，全平台共享。
     * 报错意味着「用户一到这个数就再也加不了音色」，而实际绝大部分复刻音色
     * 建完就没人用了 —— 让一堆僵尸音色挡住所有人，不合理。
     *
     * @param userVoiceId 预先算好的 user_voice 主键，用于占位登记
     * @return 分到的槽位 + 被回收的旧占用（没回收则为 null）
     * @throws IllegalStateException 取不到槽位列表（凭据缺失/上游异常）。
     *         <b>必须和「真的没位置」区分开</b>，否则用户看到「音色位用完了」
     *         把自己音色删光了也没用 —— 那是查不到，不是满了。
     */
    public Allocation allocate(String userId, String userVoiceId) {
        List<Slot> candidates;
        try {
            candidates = slots().stream()
                    .filter(s -> s.availableTimes() > 0)
                    /* 2.0 优先：音质更好；1.0 只在 2.0 用尽时才用（并如实记录其 resourceId） */
                    .sorted(Comparator.comparingInt((Slot s) -> resRank(s.resourceId()))
                            .thenComparing(Slot::speakerId))
                    .toList();
        } catch (Exception e) {
            log.warn("[v301] 取槽位列表失败，无法分配：{}", e.getMessage());
            throw new IllegalStateException("查询平台音色位失败：" + e.getMessage(), e);
        }
        if (candidates.isEmpty()) {
            log.warn("[v301] 账号下没有任何可用音色位（未采购或训练次数都用尽），user={}", userId);
            return null;
        }

        /* ① 先抢空位 */
        for (Slot s : candidates) {
            if (tryInsert(s, userId, userVoiceId)) {
                log.info("[v301] 分配空闲槽位 {}（{}，剩余 {} 次）给 user={}",
                        s.speakerId(), s.resourceId(), s.availableTimes(), userId);
                return new Allocation(s, null);
            }
        }

        /* ② 都占着 → 回收最久未用的。最多试几次，防并发下反复撞同一个受害者 */
        for (int i = 0; i < MAX_EVICT_TRIES; i++) {
            VoiceSlotClaim victim = pickVictim(candidates);
            if (victim == null) {
                log.warn("[v301] 槽位全满且没有可回收的对象（都在训练中或刚建），user={}", userId);
                return null;
            }
            Slot s = candidates.stream()
                    .filter(x -> x.speakerId().equals(victim.getSpeakerId()))
                    .findFirst().orElse(null);
            if (s == null) return null;

            /* 🔴 原子改主：WHERE 带上「旧占用者」，affected==1 才算抢到。
               不能「先删再插」—— 中间那一瞬别的线程能插进来，
               受害者的 claim 已经没了、音色行还在，就成了指不到位置的孤儿。
               判据必须是数据库的 affected，和扣积分 setSql + ge 是同一个道理。 */
            int n = claimMapper.update(null, new UpdateWrapper<VoiceSlotClaim>()
                    .eq("speaker_id", victim.getSpeakerId())
                    .eq("user_voice_id", victim.getUserVoiceId())
                    .set("user_id", userId)
                    .set("user_voice_id", userVoiceId)
                    .set("created_at", new Date())
                    .set("last_used_at", null));
            if (n != 1) {
                log.debug("[v301] 回收槽位 {} 时被别人抢先，重挑", victim.getSpeakerId());
                continue;
            }
            log.warn("[v301] 槽位已满，回收最久未用的音色 voice={}（user={}）→ 让给 user={}",
                    victim.getUserVoiceId(), victim.getUserId(), userId);
            return new Allocation(s, victim);
        }
        return null;
    }

    private boolean tryInsert(Slot s, String userId, String userVoiceId) {
        VoiceSlotClaim c = new VoiceSlotClaim();
        c.setSpeakerId(s.speakerId());
        c.setUserId(userId);
        c.setUserVoiceId(userVoiceId);
        c.setCreatedAt(new Date());
        try {
            /* 主键冲突 = 别人刚抢走 → 换下一个。空位分配的唯一并发闸门。 */
            claimMapper.insert(c);
            return true;
        } catch (Exception e) {
            log.debug("[v301] 槽位 {} 已被占用，换下一个（{}）", s.speakerId(), e.getMessage());
            return false;
        }
    }

    /**
     * 挑一个最该被回收的占用：**最后使用时间最早**的那个。
     *
     * <p>三个排除项都不是洁癖：
     * <ul>
     *   <li>没使用过（{@code last_used_at} 为 NULL）拿 {@code created_at} 当基准 → 建完就放着的最先回收</li>
     *   <li>训练中的不回收 → 用户等了三分钟才被告知「你的音色没了」，比一开始就拒绝更糟</li>
     *   <li>{@link #FRESH_GUARD_MS} 内刚建的不回收 → 刚花钱复刻完还没开始用就被抢，体感就是白花钱</li>
     * </ul>
     */
    private VoiceSlotClaim pickVictim(List<Slot> candidates) {
        Set<String> ids = candidates.stream().map(Slot::speakerId).collect(Collectors.toSet());
        List<VoiceSlotClaim> all;
        try {
            all = claimMapper.selectList(new LambdaQueryWrapper<VoiceSlotClaim>()
                    .in(VoiceSlotClaim::getSpeakerId, ids));
        } catch (Exception e) {
            log.warn("[v301] 查占用列表失败，无法回收：{}", e.getMessage());
            return null;
        }
        all.sort(Comparator.comparing(VoiceSlotService::lastActiveAt));
        long now = System.currentTimeMillis();
        for (VoiceSlotClaim c : all) {
            if (c.getCreatedAt() != null && now - c.getCreatedAt().getTime() < FRESH_GUARD_MS) {
                continue;
            }
            UserVoice v = c.getUserVoiceId() == null ? null : userVoiceMapper.selectById(c.getUserVoiceId());
            /* 音色行已经没了 = 孤儿占用。不在这里删（删了就轮不到空位分支），交给对账任务 */
            if (v == null) continue;
            if ("training".equals(v.getStatus())) continue;
            return c;
        }
        return null;
    }

    /** 排序基准：用过就按最后使用时间，没用过就按创建时间（没用过的损失最小，优先回收） */
    private static Date lastActiveAt(VoiceSlotClaim c) {
        Date t = c.getLastUsedAt() != null ? c.getLastUsedAt() : c.getCreatedAt();
        return t == null ? new Date(0) : t;
    }

    /**
     * [v302] 记一次「这个音色被用了」。LRU 全靠它，
     * 没有它就只能退化成「按创建时间回收」，会把天天在用的老用户踢掉。
     */
    public void touch(String speakerId) {
        if (speakerId == null || speakerId.isBlank()) return;
        try {
            claimMapper.update(null, new UpdateWrapper<VoiceSlotClaim>()
                    .eq("speaker_id", speakerId)
                    .set("last_used_at", new Date()));
        } catch (Exception e) {
            /* 记时间失败不该让「生成视频」跟着失败 */
            log.debug("[v302] 更新槽位使用时间失败 {}：{}", speakerId, e.getMessage());
        }
    }

    /**
     * 释放占用（删音色、训练提交失败都要调，否则槽位会漏）。
     *
     * <p>🔴 必须带上 {@code userVoiceId} 做条件：槽位是会被回收给别人重用的。
     * 如果只按 speaker_id 删，一个已被回收的音色被删掉时，会把<b>现主人</b>的占用一起删掉 ——
     * 那位用户的音色还活着、位置却没了，而且下次分配会把这个槽位再发给第三个人，
     * 两个人共用一个音色位，谁说话都可能是对方的声音。
     *
     * @param userVoiceId 这个槽位应当属于哪个音色；不匹配就什么都不删
     */
    public void release(String speakerId, String userVoiceId) {
        if (speakerId == null || speakerId.isBlank()) return;
        try {
            int n = claimMapper.delete(new LambdaQueryWrapper<VoiceSlotClaim>()
                    .eq(VoiceSlotClaim::getSpeakerId, speakerId)
                    .eq(userVoiceId != null, VoiceSlotClaim::getUserVoiceId, userVoiceId));
            if (n > 0) {
                log.info("[v301] 已释放音色槽位 {}（voice={}）", speakerId, userVoiceId);
            } else {
                log.info("[v301] 槽位 {} 已不属于 voice={}，无需释放", speakerId, userVoiceId);
            }
        } catch (Exception e) {
            log.warn("[v301] 释放槽位失败 {}：{}", speakerId, e.getMessage());
        }
    }

    /* ==================== 内部：拉取槽位列表 ==================== */

    /**
     * [v302] 强制重拉一次槽位列表（绕过 10 分钟缓存），给对账任务用。
     *
     * <p>对账必须看**当下真实的**账号槽位：拿缓存去对账，会把刚被删掉的槽位当成还活着，
     * 泄漏就永远修不掉。
     */
    public List<Slot> fetchNow() throws Exception {
        List<Slot> fresh = fetchSlots();
        cache = fresh;
        cacheAt = System.currentTimeMillis();
        return fresh;
    }

    /** 账号下所有已购槽位（带 10 分钟缓存） */
    private List<Slot> slots() throws Exception {
        List<Slot> c = cache;
        if (c != null && System.currentTimeMillis() - cacheAt < CACHE_TTL_MS) {
            return c;
        }
        List<Slot> fresh = fetchSlots();
        cache = fresh;
        cacheAt = System.currentTimeMillis();
        return fresh;
    }

    private List<Slot> fetchSlots() throws Exception {
        VolcAssetConfig cfg = assetConfigMapper.selectList(
                        new LambdaQueryWrapper<VolcAssetConfig>().last("LIMIT 1"))
                .stream().findFirst().orElse(null);
        String ak = cfg == null ? "" : nz(cfg.getAccessKey());
        String sk = cfg == null ? "" : nz(cfg.getSecretKey());
        if (ak.isBlank() || sk.isBlank()) {
            throw new IllegalStateException("缺少火山 AccessKey/SecretKey（在「火山人像库」配置页填，同一账号即可）");
        }
        var ttsCfg = tts.config();
        String appId = ttsCfg == null ? "" : nz(ttsCfg.getAppId());
        if (appId.isBlank()) {
            throw new IllegalStateException("语音合成配置里缺 AppID");
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("AppID", appId);

        String query = "Action=" + ACTION_LIST + "&Version=" + VERSION;
        String payload = json.writeValueAsString(body);
        String resp = call(ak, sk, query, payload);
        JsonNode root = json.readTree(resp);
        JsonNode statuses = root.path("Result").path("Statuses");
        List<Slot> out = new ArrayList<>();
        for (JsonNode one : statuses) {
            String sid = one.path("SpeakerID").asText("");
            if (sid.isBlank()) continue;
            out.add(new Slot(sid,
                    one.path("ResourceID").asText(RES_ICL2),
                    one.path("AvailableTrainingTimes").asInt(0)));
        }
        log.info("[v301] 火山账号下共 {} 个音色槽位", out.size());
        return out;
    }

    private Set<String> claimedIds() {
        return claimMapper.selectList(null).stream()
                .map(VoiceSlotClaim::getSpeakerId)
                .collect(Collectors.toSet());
    }

    private static int resRank(String resourceId) {
        if (resourceId == null) return 9;
        if (resourceId.startsWith(RES_ICL2)) return 0;
        if (resourceId.startsWith(RES_ICL1)) return 1;
        return 5;
    }

    /* ==================== 火山 OpenAPI V4 签名 ==================== */

    private String call(String ak, String sk, String query, String payload) throws Exception {
        String payloadHash = sha256Hex(payload.getBytes(StandardCharsets.UTF_8));
        String xDate = ZonedDateTime.now(ZoneOffset.UTC)
                .format(DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'"));
        String dateShort = xDate.substring(0, 8);

        String signedHeaders = "content-type;host;x-content-sha256;x-date";
        String canonicalHeaders = "content-type:application/json\n"
                + "host:" + HOST + "\n"
                + "x-content-sha256:" + payloadHash + "\n"
                + "x-date:" + xDate + "\n";
        String canonicalRequest = "POST\n/\n" + query + "\n" + canonicalHeaders + "\n"
                + signedHeaders + "\n" + payloadHash;

        String scope = dateShort + "/" + REGION + "/" + SERVICE + "/request";
        String stringToSign = "HMAC-SHA256\n" + xDate + "\n" + scope + "\n"
                + sha256Hex(canonicalRequest.getBytes(StandardCharsets.UTF_8));

        byte[] key = hmac256(sk.getBytes(StandardCharsets.UTF_8), dateShort.getBytes(StandardCharsets.UTF_8));
        key = hmac256(key, REGION.getBytes(StandardCharsets.UTF_8));
        key = hmac256(key, SERVICE.getBytes(StandardCharsets.UTF_8));
        key = hmac256(key, "request".getBytes(StandardCharsets.UTF_8));
        String signature = HexFormat.of().formatHex(
                hmac256(key, stringToSign.getBytes(StandardCharsets.UTF_8)));

        String auth = "HMAC-SHA256 Credential=" + ak + "/" + scope
                + ", SignedHeaders=" + signedHeaders + ", Signature=" + signature;

        HttpRequest req = HttpRequest.newBuilder(URI.create("https://" + HOST + "/?" + query))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json")
                .header("X-Date", xDate)
                .header("X-Content-Sha256", payloadHash)
                .header("Authorization", auth)
                .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        String raw = res.body() == null ? "" : res.body();
        if (res.statusCode() < 200 || res.statusCode() >= 300) {
            String msg = json.readTree(raw).path("ResponseMetadata").path("Error").path("Message").asText("");
            throw new IllegalStateException("查询音色槽位失败（HTTP " + res.statusCode() + "）："
                    + (msg.isBlank() ? raw : msg));
        }
        return raw;
    }

    private static String sha256Hex(byte[] b) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b));
    }

    private static byte[] hmac256(byte[] key, byte[] data) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return mac.doFinal(data);
    }

    private static String nz(String s) {
        return s == null ? "" : s.trim();
    }
}
