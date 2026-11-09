package com.yingju.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yingju.common.ApiException;
import com.yingju.entity.VolcTtsConfig;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * [v301] 火山「声音复刻 2.0」客户端（**V3 接口**）：上传录音训练 + 查询训练状态。
 *
 * <h3>🔴 为什么必须用 V3，不能用 V1</h3>
 * 第一版照着网上大量示例写的是 V1：{@code /api/v1/mega_tts/audio/upload} +
 * {@code appid} + {@code Authorization: Bearer; <access_token>}。本地一直报
 * {@code 403 parameter license not found for appid 2997976501}。
 *
 * <p>官方对 V3 的说明很明确：<b>V1 训练接口已停止迭代，且 V1 训练出的音色只能用于单个模型产品</b>；
 * V3 训练的音色可在声音复刻 1.0 / 2.0 / 豆包端到端实时语音之间复用。新版控制台签发的资源必须走
 * {@code /api/v3/tts/voice_clone} + 请求头 {@code X-Api-Key}（不需要 appid）。
 *
 * <h3>V3 协议要点（已按官方文档核对，别再凭印象改）</h3>
 * <ul>
 *   <li>训练：{@code POST /api/v3/tts/voice_clone}，体 {@code {speaker_id, audio:{data,format}, text, language}}</li>
 *   <li>查询：{@code POST /api/v3/tts/get_voice}，体 {@code {speaker_id}}</li>
 *   <li>🔴 这两个接口的请求头<b>只有</b> {@code Content-Type} / {@code X-Api-Key} / {@code X-Api-Request-Id}。
 *       <b>不要加 {@code X-Api-Resource-Id}</b> —— 那是**语音合成**接口用来选版本的
 *       （{@code seed-tts-2.0} / {@code seed-icl-2.0}），加到训练/查询接口上会被判成资源不匹配。</li>
 *   <li>🔴 {@code speaker_id} 不能自己造：<b>预付费音色必须填控制台分配的槽位 ID</b>（形如 {@code S_JQvHLOk2}），
 *       每个槽位有固定训练次数（实测 15 次）。后付费才用 {@code speaker_id="custom_speaker_id"} +
 *       {@code custom_speaker_id=自定义名}，且首次合成即收槽位费。我们只做预付费槽位这条路。</li>
 *   <li>{@code text} 是「录音里念的内容」，服务会逐字比对，差异过大返回 {@code 45001109 WERError}</li>
 *   <li>返回 {@code status}：0 NotFound / 1 Training / 2 Success / 3 Failed / 4 Active；
 *       2 或 4 都可以拿去合成。{@code demo_audio} <b>只有 1 小时有效期</b>，要立刻转存。</li>
 *   <li>复刻 2.0 的 {@code speaker_status[].model_type} 是 4（ICL V2）或 5（ICL V3）。</li>
 * </ul>
 *
 * <h3>🔴 错误码怎么读（踩过的坑，2026-11-05）</h3>
 * <ul>
 *   <li>{@code 45000030 requested resource not granted}：<b>这才是「没开通」</b>。
 *       原文里会带出具体资源名，例如后付费路径的 {@code [resource_id=volc.megatts.timbre]}。</li>
 *   <li>{@code 45001107 SpeakerID未找到} / {@code 55000000 resource ID is mismatched with speaker related resource}：
 *       <b>都是「这个音色查不到」</b>，凭据本身没问题。</li>
 *   <li>🔴 <b>最常见的正常情况也会报这两句</b>：<b>空音色槽位</b>（买了但还没录过音的槽位），
 *       查 {@code get_voice} 就是查不到 —— 因为它还不是一个「音色」。所以<b>绝不能</b>拿这个结果去
 *       拦用户的提交，否则新槽位永远开不了训练（我第一版就这么干过）。</li>
 *   <li>🔴 判定依据（别再来回猜）：拿<b>已开通</b>的 {@code seed-tts-2.0} 去合成一个乱编音色
 *       {@code S_zzzzzzzz}，返回的<b>同样是</b> {@code 55000000}。资源明明是通的，它照样报这句 ——
 *       说明它只跟「音色能不能查到」有关。早期我把它当成「凭据看不到复刻资源」，
 *       于是用户明明开通了却被提示「未开通」，方向被带偏了一整轮。</li>
 *   <li>所以 {@link #looksUnentitled} <b>不许</b>包含 55000000，
 *       另立 {@link #looksSpeakerUnknown} 管这一类（<b>只用于给人看的文案，不用于拦截</b>）。</li>
 * </ul>
 *
 * <h3>零成本探测</h3>
 * {@link #probe(String)} 用 {@code get_voice} 查一个 speaker_id：只读、不训练、不计费。
 * 判据是 {@link #looksUnentitled(String)} —— <b>只有</b>它认出来的错误才算「没开通」，
 * 认不出来的一律按可用放行（网络抖动不该让功能整块变灰）。
 */
@Slf4j
@Service
public class VolcVoiceCloneService {

    private static final String CLONE_URL = "https://openspeech.bytedance.com/api/v3/tts/voice_clone";
    private static final String GET_VOICE_URL = "https://openspeech.bytedance.com/api/v3/tts/get_voice";

    /** 声音复刻 2.0 的资源版本；也是合成克隆音色时必须用的 X-Api-Resource-Id */
    public static final String RESOURCE_ID = "seed-icl-2.0";

    public static final String CONSOLE_SERVICE_URL = "https://console.volcengine.com/speech/service";
    public static final String CONSOLE_VOICES_URL =
            "https://console.volcengine.com/speech/new/voices?projectName=default";
    /** API Key 管理页：🔴 Key 是**按项目**签发的，Key 所属项目必须和开通资源的项目一致 */
    public static final String CONSOLE_APIKEYS_URL =
            "https://console.volcengine.com/speech/new/setting/apikeys?projectName=default";

    private final VolcTtsService tts;
    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();

    public VolcVoiceCloneService(VolcTtsService tts) {
        this.tts = tts;
    }

    /** 上传结果：ok=false 时 error 已经是给人看的话 */
    public record CloneResult(boolean ok, String error) {
    }

    /**
     * 状态/探测结果。
     *
     * @param status               火山原值：0未找到 1训练中 2成功 3失败 4已激活
     * @param availableTrainTimes  剩余训练次数（拿不到时为 null）
     * @param demoAudioUrl         试听地址（**1 小时过期**）
     * @param error                非空表示查询本身失败
     */
    public record StatusResult(int status, Integer availableTrainTimes, String demoAudioUrl, String error) {
        /** 2=成功、4=已激活，都可以直接拿去合成 */
        public boolean ready() {
            return status == 2 || status == 4;
        }
    }

    public VolcTtsConfig config() {
        return tts.config();
    }

    /** 凭据是否齐备（V3 只需 API Key；旧版应用则需 AppID + AccessToken） */
    public String notReadyReason() {
        VolcTtsConfig c = config();
        if (c == null || (isBlank(c.getApiKey()) && (isBlank(c.getAppId()) || isBlank(c.getAccessToken())))) {
            return "声音复刻需要凭据：新版控制台填 API Key，旧版应用填 AppID + AccessToken。"
                    + "请管理员到「后台 → 语音合成配置」补齐。取 Key：https://console.volcengine.com/speech/app";
        }
        if (c.getEnabled() == null || c.getEnabled() != 1) {
            return "语音合成配置里的「启用」开关没打开，复刻也会被挡住。请到「后台 → 语音合成配置」打开开关。";
        }
        return null;
    }

    /**
     * 复刻被挡住的原因（凭据 + 服务是否真的能用）。
     *
     * <p>🔴 只判凭据是不够的：界面上会一路绿灯，用户填完录音点提交才看到报错。
     */
    public String cloneBlockedReason() {
        String basic = notReadyReason();
        if (basic != null) {
            return basic;
        }
        if (!entitled()) {
            return "这份凭据没有「声音复刻」的授权：控制台「豆包声音复刻模型 2.0」可能还没开通，"
                    + "或者这份 API Key 属于另一个火山账号。开通地址：" + CONSOLE_SERVICE_URL;
        }
        return null;
    }

    /* 开通状态缓存：探测要打一次外部接口，不必每次列表请求都打 */
    private volatile Boolean entitledCache = null;
    private volatile long entitledAt = 0L;
    private static final long ENTITLED_TTL_MS = 2 * 60 * 1000L;

    /**
     * 探测「声音复刻」是否可用。
     *
     * <p>用 {@code get_voice} 查一个不存在的 speaker_id：
     * <ul>
     *   <li>能进业务层（返回 NotFound / 业务错码）→ 有授权</li>
     *   <li>被挡在门外（license not found / not granted / 45000030）→ 没授权</li>
     * </ul>
     * 这条路径**不训练、不计费**。
     */
    public boolean entitled() {
        Boolean cached = entitledCache;
        if (cached != null && System.currentTimeMillis() - entitledAt < ENTITLED_TTL_MS) {
            return cached;
        }
        String notReady = notReadyReason();
        if (notReady != null) {
            return false;
        }
        boolean ok;
        try {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("speaker_id", "S_yingju_probe");
            JsonNode resp = post(GET_VOICE_URL, body);
            int code = resp.path("code").asInt(0);
            String msg = resp.path("message").asText("");
            ok = !looksUnentitled(msg) && code != 403;
            log.info("[v301] 声音复刻开通探测：code={} msg={} -> {}", code, brief(msg), ok ? "可用" : "不可用");
        } catch (ApiException e) {
            String m = e.getMessage() == null ? "" : e.getMessage();
            if (looksUnentitled(m)) {
                ok = false;
                log.info("[v301] 声音复刻开通探测：不可用（{}）", brief(m));
            } else {
                /* 业务性错误（如参数/NotFound）说明已经进了业务层 = 有授权 */
                log.info("[v301] 声音复刻开通探测：按可用处理（{}）", brief(m));
                ok = true;
            }
        } catch (Exception e) {
            log.warn("[v301] 声音复刻开通探测异常，本次按可用处理：{}", describeErr(e));
            return true;
        }
        entitledCache = ok;
        entitledAt = System.currentTimeMillis();
        return ok;
    }

    /**
     * 这个错误串是不是「这份凭据用不了声音复刻」这一类（两套鉴权各有各的说法）。
     *
     * <p>🔴 {@code 55000000 mismatched with speaker related resource} <b>不能</b>算进来。
     * 实测对照（2026-11-05）：拿**已开通**的 {@code seed-tts-2.0} 资源去合成一个乱编音色
     * {@code S_zzzzzzzz}，返回的同样是 {@code 55000000} —— 说明它的真实含义是
     * <b>「这个音色/槽位 ID 查不到」</b>，跟资源是否开通无关。
     * 真正的「没开通」长这样：{@code [resource_id=volc.megatts.timbre] requested resource not granted}。
     *
     * <p>早期我把 55000000 当成「没开通」，导致用户明明开通了却被告知没开通，
     * 方向被带偏了一大圈。判据要认准 {@code 45000030 / not granted}。
     */
    static boolean looksUnentitled(String raw) {
        if (raw == null) return false;
        String s = raw.toLowerCase();
        return s.contains("license not found")
                || s.contains("not granted")
                || s.contains("45000030")
                || s.contains("seedicl")
                || s.contains("no permission")
                || s.contains("not authorized")
                || s.contains("invalid x-api-key")
                || s.contains("45000010");
    }

    /**
     * 这个错误串是不是「音色 / 槽位 ID 查不到」。
     *
     * <p>{@code 45001107 SpeakerID未找到} 与 {@code 55000000 mismatched with speaker related resource}
     * 都属于这一类：进得了业务层、凭据是好的，只是这个 ID 在这份凭据下不存在。
     * 常见原因是槽位 ID 抄错字符（把控制台的「复制」按钮点一下最稳），
     * 或者槽位买在另一个火山账号下。
     */
    static boolean looksSpeakerUnknown(String raw) {
        if (raw == null) return false;
        String s = raw.toLowerCase();
        return s.contains("45001107") || s.contains("55000000") || s.contains("mismatched with speaker");
    }

    /**
     * 提交一段录音去做声音复刻训练。
     *
     * @param speakerId 控制台分配的**音色槽位 ID**（形如 {@code S_JQvHLOk2}）；每个槽位有固定训练次数
     * @param audio     录音字节（≤10MB，默认只取前 25 秒）
     * @param format    wav / mp3 / m4a / ogg / aac / pcm（pcm 需 24k 单声道）
     * @param text      录音里念的原文（🔴 必须逐字一致，否则 45001109 WERError）
     * @param language  0=中文 1=英文 …（见文档枚举）
     */
    public CloneResult upload(String speakerId, byte[] audio, String format, String text, int language) {
        String notReady = cloneBlockedReason();
        if (notReady != null) {
            return new CloneResult(false, notReady);
        }

        Map<String, Object> audioObj = new LinkedHashMap<>();
        audioObj.put("data", Base64.getEncoder().encodeToString(audio));
        audioObj.put("format", format);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("speaker_id", speakerId);
        body.put("audio", audioObj);
        if (!isBlank(text)) {
            body.put("text", text);
        }
        body.put("language", language);
        /* 2.0 默认不降噪（官方默认 false）；样本噪声大时才该开，开了会损失声音细节，
           所以不主动传，交给默认值 —— 需要时再加开关。 */

        try {
            log.info("[v301] 声音复刻提交：speaker={} {}KB format={} textLen={}",
                    speakerId, audio.length / 1024, format, text == null ? 0 : text.length());
            JsonNode resp = post(CLONE_URL, body);
            int code = resp.path("code").asInt(0);
            String msg = resp.path("message").asText("");
            if (code != 0) {
                String raw = code + " " + msg;
                log.warn("[v301] 声音复刻提交失败 speaker={} -> {}", speakerId, raw);
                return new CloneResult(false, hint(raw));
            }
            log.info("[v301] 声音复刻已提交训练 speaker={} 剩余次数={}",
                    speakerId, resp.path("available_training_times").asInt(-1));
            return new CloneResult(true, null);
        } catch (ApiException e) {
            return new CloneResult(false, hint(e.getMessage()));
        } catch (Exception e) {
            log.warn("[v301] 声音复刻提交异常 speaker={}", speakerId, e);
            return new CloneResult(false, "提交复刻失败：" + describeErr(e));
        }
    }

    /** 查训练状态 / 校验槽位（只读，免费） */
    public StatusResult status(String speakerId) {
        String notReady = notReadyReason();
        if (notReady != null) {
            return new StatusResult(0, null, null, notReady);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("speaker_id", speakerId);
        try {
            JsonNode resp = post(GET_VOICE_URL, body);
            int code = resp.path("code").asInt(0);
            if (code != 0) {
                return new StatusResult(0, null, null, hint(code + " " + resp.path("message").asText("")));
            }
            int st = resp.path("status").asInt(0);
            Integer times = resp.has("available_training_times") ? resp.path("available_training_times").asInt() : null;
            String demo = "";
            for (JsonNode one : resp.path("speaker_status")) {
                if (!one.path("demo_audio").asText("").isBlank()) {
                    demo = one.path("demo_audio").asText();
                    break;
                }
            }
            return new StatusResult(st, times, isBlank(demo) ? null : demo, null);
        } catch (Exception e) {
            log.warn("[v301] 查询复刻状态失败 speaker={}", speakerId, e);
            /* 走 hint 翻译一遍：`post()` 在非 2xx 时抛的是「HTTP 500：{...55000000...}」，
               直接把这段丢给用户等于没说。hint 会把 55000000 翻成「查不到这个槽位」。 */
            return new StatusResult(0, null, null, hint("查询失败：" + describeErr(e)));
        }
    }

    /** 探测一个槽位：用户填 ID 时当场告诉他「存不存在、还剩几次训练」 */
    public StatusResult probe(String speakerId) {
        return status(speakerId);
    }

    /* ==================== 内部 ==================== */

    private JsonNode post(String url, Map<String, Object> body) throws Exception {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", "application/json");
        headers.put("X-Api-Request-Id", UUID.randomUUID().toString());
        VolcTtsConfig c = config();
        /* 🔴 新版控制台只要 X-Api-Key；旧版应用才用 X-Api-App-Key + X-Api-Access-Key。
           注意旧版头名是 App-Key（不是 App-Id），写错会报鉴权失败。 */
        if (c != null && !isBlank(c.getApiKey())) {
            headers.put("X-Api-Key", c.getApiKey().trim());
        } else if (c != null) {
            headers.put("X-Api-App-Key", c.getAppId().trim());
            headers.put("X-Api-Access-Key", c.getAccessToken().trim());
        }

        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(120))
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body), StandardCharsets.UTF_8));
        headers.forEach(b::header);

        HttpResponse<byte[]> res = http.send(b.build(), HttpResponse.BodyHandlers.ofByteArray());
        String raw = res.body() == null ? "" : new String(res.body(), StandardCharsets.UTF_8);
        String logId = res.headers().firstValue("X-Tt-Logid").orElse("-");
        if (res.statusCode() < 200 || res.statusCode() >= 300) {
            throw ApiException.badRequest("HTTP " + res.statusCode() + "：" + brief(raw) + "（logid=" + logId + "）");
        }
        JsonNode node = json.readTree(raw);
        /* 业务码非 0 时把 logid 一起带上：找火山排查时没有 logid 基本没法查 */
        int code = node.path("code").asInt(0);
        if (code != 0) {
            log.warn("[v301] 声音复刻业务错误 code={} msg={} logid={}",
                    code, node.path("message").asText(""), logId);
        }
        return node;
    }

    /**
     * 把火山错误翻成「下一步做什么」。
     *
     * <p>🔴 为什么要翻译：这些码的原文全都不指向真实原因 ——
     * {@code license not found} 看着像参数错，实际是资源挂在别的鉴权体系下；
     * {@code 45001109 WERError} 看着像系统错，实际是「录音和文字对不上」。
     */
    static String hint(String raw) {
        if (isBlank(raw)) {
            return "声音复刻失败（上游无返回信息）";
        }
        String s = raw;
        if (looksUnentitled(s)) {
            return "这份凭据没有「声音复刻」的授权（不是参数问题）。请确认控制台「豆包声音复刻模型 2.0」"
                    + "是否已开通，以及用的 API Key 是否属于开通资源的那个账号/项目。"
                    + "开通地址：" + CONSOLE_SERVICE_URL + "　原始错误：" + s;
        }
        if (s.contains("45001107") || s.contains("55000000") || s.contains("mismatched with speaker")) {
            return "上游查不到这个音色槽位。请核对控制台「声音ID」与填的是否一致（点复制按钮最稳）；"
                    + "若 ID 确认无误，说明这个槽位不在当前 API Key 所属账号下。原始错误：" + s;
        }
        if (s.contains("45001109") || s.contains("WERError")) {
            return "录音内容和你填的「录音原文」对不上（火山会逐字比对，差异过大会拒绝训练）。"
                    + "请把原文改成与录音一字不差的版本，或重录一段照原文念的音频。原始错误：" + s;
        }
        if (s.contains("45001114")) {
            return "音频质量较差（噪声大 / 人声弱）。建议换安静环境重录，或用手机自带录音机录后上传。原始错误：" + s;
        }
        if (s.contains("45001122")) {
            return "音频里没检测到人声。确认传的是你说话的录音，不是纯音乐或空白。原始错误：" + s;
        }
        if (s.contains("45001123")) {
            return "这个音色槽位的训练次数已用完（每个槽位固定 15 次）。换一个槽位，或在控制台购买新的音色。原始错误：" + s;
        }
        if (s.contains("45001102")) {
            return "ASR 转写失败：音频质量差或超时。换一段 10~30 秒的清晰录音重试。原始错误：" + s;
        }
        if (s.contains("45001001")) {
            return "请求参数有误（检查 speaker_id 是否为控制台分配的槽位 ID、音频格式是否在支持列表里）。原始错误：" + s;
        }
        if (s.toLowerCase().contains("quota") || s.contains("concurrent")) {
            return "额度或并发不足：复刻按音色计费，请确认还有剩余次数。原始错误：" + s;
        }
        return raw;
    }

    private static String brief(String s) {
        if (s == null) return "";
        String t = s.replaceAll("\\s+", " ").trim();
        return t.length() <= 300 ? t : t.substring(0, 300) + "...";
    }

    private static String describeErr(Throwable e) {
        if (e == null) return "未知错误";
        String m = e.getMessage();
        return m == null || m.isBlank() ? e.getClass().getSimpleName() : m;
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    /** 供排查：列出请求体（音频字段已截断） */
    static List<String> describeBody(Map<String, Object> body) {
        return body.entrySet().stream().map(e -> {
            Object v = e.getValue();
            String sv = v instanceof String s && s.length() > 60 ? s.substring(0, 60) + "..." : String.valueOf(v);
            return e.getKey() + "=" + sv;
        }).toList();
    }
}
