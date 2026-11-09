package com.yingju.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yingju.common.ApiException;
import com.yingju.dto.Dtos;
import com.yingju.entity.VolcTtsConfig;
import com.yingju.mapper.VolcTtsConfigMapper;
import com.yingju.storage.StorageService;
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
import java.util.Map;
import java.util.UUID;

/**
 * [v293] 火山语音合成（豆包 TTS）—— 数字人口播链路的**第一段**。
 *
 * <h3>为什么单独做一个服务，不复用 ModelGatewayService.invokeTts</h3>
 * 现有的 {@code invokeTts} 是给「分镜批量配音」用的，挂在 MiniMax 的 OpenAI 风格协议上
 * （{@code {model, text, voice_setting, audio_setting}} → 返回 {@code data.audio}）。
 * 火山语音是**另一套协议**，差异不止字段名：
 * <ul>
 *   <li>鉴权：{@code Authorization: Bearer; <token>}（<b>分号</b>分隔，火山的历史写法，不是空格）</li>
 *   <li>地址：{@code https://openspeech.bytedance.com/api/v1/tts}（不是 /v1/chat/completions）</li>
 *   <li>响应：外层是 {@code {code, message, data}}，<b>音频 base64 在顶层 data 字段</b>，
 *       而现有 {@code extractAudioB64} 只认 {@code data.audio} —— 直接复用会拿到 null，
 *       表现为「合成成功但没有音频」。</li>
 * </ul>
 * 硬把它塞进 invokeTts 会让那个方法里再多一个 if 分支，且两种协议的错误语义不同
 * （火山即使 HTTP 200 也会在 code 里报错）。所以单开一个服务，职责清楚。
 *
 * <h3>v1 与 v3 两套接口</h3>
 * 火山现在主推 v3（{@code /api/v3/tts/unidirectional}，{@code X-Api-Key} 单头鉴权），
 * 但 v1 返回**一次性完整 JSON**（音频在 data 里 base64），比 v3 的流式更好处理，
 * 且我们的场景是「短台词合成完再交给 s2v」，不需要流式。
 * 所以默认走 v1；配置里填了 {@code apiKey} 时改走 v3。
 */
@Slf4j
@Service
public class VolcTtsService {

    private static final String V1_ENDPOINT = "https://openspeech.bytedance.com/api/v1/tts";
    private static final String V3_ENDPOINT = "https://openspeech.bytedance.com/api/v3/tts/unidirectional";

    /** 默认业务集群（大模型语音合成固定值）与默认音色，配置页留空时回落到这里 */
    private static final String DEFAULT_CLUSTER = "volcano_tts";
    /**
     * 默认音色。
     *
     * <p>🔴 这里必须和 {@link #DEFAULT_RESOURCE_ID} 的版本对齐：
     * 2.0 音色（形如 {@code *_uranus_bigtts}）只能在 {@code seed-tts-2.0} 下使用；
     * 1.0 音色（如 {@code zh_female_qingxin}）只能在 {@code seed-tts-1.0} 下使用。
     * 配错接口直接报错（不是降级、不是静音）。
     *
     * <p>[v294c] 改用 2.0 音色作为默认：实测该账号只开通了 TTS 2.0
     * （1.0 报 {@code 45000030 requested resource not granted}），
     * 用 1.0 音色当默认会导致「什么都不改就点不动」。
     */
    private static final String DEFAULT_VOICE = "zh_female_vv_uranus_bigtts";

    /** v3 默认资源版本：与上面的 2.0 音色配套 */
    private static final String DEFAULT_RESOURCE_ID = "seed-tts-2.0";

    /**
     * 「清空」哨兵值。
     *
     * <p>为什么需要它：保存接口的默认语义是「留空 = 不修改」，这在「只改音色不想重填密钥」时很方便，
     * 但导致**凭据一旦写入就永远清不掉**。用户在两种真实场景下需要清空：
     * <ul>
     *   <li>填错了 Key，想先删掉再说</li>
     *   <li>凭据泄露，要先清空再换新的（不希望旧值残留在库里）</li>
     * </ul>
     * 用 {@code "-"} 作哨兵：它不可能是合法的 AppID / Token / Key，且输入成本最低。
     * 前端在「已配置」状态下提供「清空」按钮，点它就发这个值。
     */
    private static final String CLEAR_SENTINEL = "-";

    private final VolcTtsConfigMapper configMapper;
    private final StorageService storage;
    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    public VolcTtsService(VolcTtsConfigMapper configMapper, StorageService storage) {
        this.configMapper = configMapper;
        this.storage = storage;
    }

    /** 合成结果（audioUrl 已落自有存储，可以直接喂给 s2v 或前端播放） */
    public record Result(boolean ok, String audioUrl, String reason) {
    }

    /**
     * 配置是否可用 —— 数字人入口**先查这个**再放行。
     *
     * <p>为什么要显式拦截：现有 MiniMax 配音渠道没有 key，会静默降级成
     * 「1 秒静音 mp3」。数字人场景下静音等于「数字人张嘴不出声」，
     * 用户会以为是功能坏了。宁可在入口处直接告诉他没配置。
     */
    public boolean isReady() {
        return notReadyReason() == null;
    }

    /**
     * [v294b] 不可用原因 —— 让「开关没开」和「凭据没填」分开说。
     *
     * <p>🔴 为什么必须拆开：这两件事用户能做的动作完全不同。原本统一报
     * 「未启用…请到后台配置 AppID / AccessToken」，会导致
     * ① 已经填好 API Key 的人被叫去填 AppID/Token（新版控制台根本没有这两样）；
     * ② 压根不知道「启用语音合成」是个独立开关，填完凭据仍然不通，
     *    反复填凭据却始终报同一句话。
     *
     * @return null 表示可用；否则是给人看的、指明「下一步该干什么」的原因
     */
    public String notReadyReason() {
        VolcTtsConfig c = config();
        boolean hasV3 = c != null && notBlank(c.getApiKey());
        boolean hasV1 = c != null && notBlank(c.getAppId()) && notBlank(c.getAccessToken());
        if (!hasV3 && !hasV1) {
            return "火山语音合成还没配凭据。请管理员打开「后台 → 语音合成配置」，"
                    + "填入 API Key（新版控制台）或 AppID + AccessToken（旧版），"
                    + "再打开「启用语音合成」开关。取 Key：https://console.volcengine.com/speech/app";
        }
        if (c.getEnabled() == null || c.getEnabled() != 1) {
            return "火山语音合成凭据已配好，但「启用语音合成」开关没打开。"
                    + "请到「后台 → 语音合成配置」把开关打开即可（凭据不用重填）。";
        }
        return null;
    }

    public VolcTtsConfig config() {
        return configMapper.selectById(1L);
    }

    /**
     * 文本 → 音频 → 落库 → 返回 URL。
     *
     * @param text    待合成文本（台词）
     * @param voiceType 火山音色 ID；空则用配置里的默认音色
     * @param bizKey  用于生成存储路径（一般传任务 ID，便于排查和清理）
     */
    public Result synthesize(String text, String voiceType, String bizKey) {
        return synthesize(text, voiceType, null, bizKey);
    }

    /**
     * [v301] 带「资源版本覆盖」的合成。
     *
     * <p>为什么要多这个参数：音色改成用户级可维护之后，同一个用户可能既有系统音色
     * （{@code seed-tts-2.0}）又有自己复刻的音色（{@code seed-icl-2.0}）。
     * 资源版本原先只从配置里读一个全局值 —— 用它去合成复刻音色会直接
     * {@code 55000000 mismatched with speaker}，而错误文案完全不指向「版本配错」。
     * 所以版本必须**跟着音色走**，配置里那个值只作为系统音色的默认。
     *
     * @param resourceId 覆盖值；null/空则用配置里的（系统音色默认）
     */
    public Result synthesize(String text, String voiceType, String resourceId, String bizKey) {
        if (text == null || text.isBlank()) {
            return new Result(false, null, "台词为空");
        }
        VolcTtsConfig c = config();
        /* [v294b] 复用 notReadyReason()，别再各自抄一份判断 ——
           原来这里和 isReady() 各写一遍，改文案 / 改判据必然漏一处 */
        String notReady = notReadyReason();
        if (notReady != null) {
            return new Result(false, null, notReady);
        }
        String voice = notBlank(voiceType) ? voiceType.trim()
                : (notBlank(c.getDefaultVoice()) ? c.getDefaultVoice().trim() : DEFAULT_VOICE);
        boolean cloned = notBlank(resourceId) && resourceId.trim().startsWith("seed-icl");
        if (cloned && !notBlank(c.getApiKey())) {
            return new Result(false, null,
                    "复刻音色只能通过新版通道（API Key）合成。请管理员到「后台 → 语音合成配置」补上 API Key。");
        }
        try {
            byte[] audio = notBlank(c.getApiKey())
                    ? callV3(c, text, voice, resourceId)
                    : callV1(c, text, voice);
            if (audio == null || audio.length == 0) {
                return new Result(false, null, "上游未返回音频数据");
            }
            String key = (bizKey == null || bizKey.isBlank() ? UUID.randomUUID().toString() : bizKey);
            String url = storage.put("digital-human/audio/" + key + ".mp3", audio, "audio/mpeg");
            log.info("[v293] 火山 TTS 合成成功：{} 字符 → {} 字节，voice={}", text.length(), audio.length, voice);
            return new Result(true, url, null);
        } catch (ApiException e) {
            return new Result(false, null, hintForUpstreamError(e.getMessage()));
        } catch (Exception e) {
            /* 🔴 必须打全栈，不能只打 getMessage()：NPE 这类异常的 message 是 null，
               只打 message 会在日志里留下「火山 TTS 异常：null」，等于没打。
               （v294 实测踩过：试音失败只看到 null，完全无法定位） */
            log.warn("[v293] 火山 TTS 异常：{}", e.toString(), e);
            return new Result(false, null, "语音合成失败：" + describeErr(e));
        }
    }

    /**
     * [v294b] 把火山的错误码翻译成「下一步该做什么」。
     *
     * <p>🔴 为什么必须做这一层：这三个错误码的原文（如
     * {@code requested resource not granted}）看起来像「代码写错了」或「凭据是假的」，
     * 实际含义是**账号没开通这项服务**，用户会在 Key 和代码之间反复怀疑，
     * 完全想不到要去控制台点「开通」。实测 v1 返回 {@code 3001}、v3 返回 {@code 45000030}，
     * 两条通道同一个原因。
     */
    static String hintForUpstreamError(String raw) {
        if (raw == null || raw.isBlank()) {
            return "语音合成失败（上游无返回信息）";
        }
        String s = raw;
        /* 账号级：服务没开通 / 资源没授权 —— 两条通道各自的码 */
        if (s.contains("45000030") || s.contains("3001") || s.contains("requested resource not granted")) {
            return "火山账号还没开通「语音合成」服务（不是 Key 填错，Key 是有效的）。"
                    + "请到 https://console.volcengine.com/speech/service 确认已开通"
                    + "「语音合成大模型」，并确认账号有可用额度/资源包，然后重试。原始错误：" + s;
        }
        if (s.contains("45000000") || s.contains("speaker permission denied")) {
            return "音色没有授权：这个音色不在该 API Key 所属应用的可用范围内。"
                    + "请到 https://console.volcengine.com/speech/new/voices?projectName=default 复制一个已授权音色的 ID 换上。原始错误：" + s;
        }
        if (s.contains("55000000")) {
            return "音色和资源版本不配套（例如 1.0 音色配了 2.0 资源）。"
                    + "请把「资源版本」与「音色」改成同一代再试。原始错误：" + s;
        }
        if (s.contains("40402003")) {
            return "台词太长，超过火山单次合成的字数上限，请分段后再合成。原始错误：" + s;
        }
        if (s.contains("quota exceeded")) {
            return "并发超限：同时合成的请求太多，等其它合成任务跑完再重试。原始错误：" + s;
        }
        return raw;
    }

    /** 异常转可读文本：message 为空时退化成类名，避免给用户看到「失败：null」 */
    private static String describeErr(Throwable e) {
        if (e == null) {
            return "未知错误";
        }
        String m = e.getMessage();
        if (m != null && !m.isBlank()) {
            return m;
        }
        Throwable cause = e.getCause();
        if (cause != null && cause != e) {
            String cm = cause.getMessage();
            if (cm != null && !cm.isBlank()) {
                return cm;
            }
            return cause.getClass().getSimpleName();
        }
        return e.getClass().getSimpleName();
    }

    /* ---------------- v294：后台配置读写 ---------------- */

    /**
     * 读取配置（脱敏）。
     *
     * <p>约定：{@code appId} 明文返回（只是应用编号，不是密钥，用户要能确认配的是哪个应用）；
     * {@code accessToken} / {@code apiKey} 只返回「有没有配」，真值不出库。
     */
    public Dtos.VolcTtsConfigDto adminGetConfig() {
        VolcTtsConfig c = config();
        if (c == null) {
            /* 没配置过也要返回一个可用的默认骨架，前端表单才有默认值可显示 */
            return new Dtos.VolcTtsConfigDto("", DEFAULT_CLUSTER, DEFAULT_VOICE, false,
                    false, false, false, DEFAULT_RESOURCE_ID, null);
        }
        return new Dtos.VolcTtsConfigDto(
                c.getAppId() == null ? "" : c.getAppId(),
                notBlank(c.getCluster()) ? c.getCluster() : DEFAULT_CLUSTER,
                notBlank(c.getDefaultVoice()) ? c.getDefaultVoice() : DEFAULT_VOICE,
                c.getEnabled() != null && c.getEnabled() == 1,
                notBlank(c.getAppId()),
                notBlank(c.getAccessToken()),
                notBlank(c.getApiKey()),
                notBlank(c.getApiKeyResourceId()) ? c.getApiKeyResourceId() : DEFAULT_RESOURCE_ID,
                c.getUpdatedAt() == null ? null : com.yingju.util.Secure.fmtCn(c.getUpdatedAt()));
    }

    /**
     * 保存配置。
     *
     * <p>逐字段「留空 = 不修改」：前端输入框不回填密钥，用户只改音色时不必重填 Token。
     * 这与「火山人像库」页的行为一致 —— 两个配置页行为不一致会让运营反复试错。
     *
     * <p><b>返回值里的 message 必须说清还缺什么</b>，不能说一句「已保存」就完事：
     * 用户保存后去数字人页面点生成，如果仍被拦，他需要知道是「没启用」还是「缺 Token」。
     */
    public Dtos.VolcTtsConfigSaveResp adminSaveConfig(String adminUserId, Dtos.VolcTtsConfigSaveReq req) {
        VolcTtsConfig c = config();
        boolean exists = c != null;
        if (c == null) {
            c = new VolcTtsConfig();
            c.setId(1L);
        }
        if (isRealInput(req.appId())) {
            c.setAppId(CLEAR_SENTINEL.equals(req.appId().trim()) ? "" : req.appId().trim());
        }
        if (isRealInput(req.accessToken())) {
            c.setAccessToken(CLEAR_SENTINEL.equals(req.accessToken().trim()) ? "" : req.accessToken().trim());
        }
        if (isRealInput(req.apiKey())) {
            /* 🔴 支持显式清空：传特殊值 "-" 表示「删除已存的 Key」。
               为什么必须有这个能力：用户填错 Key 后想撤掉，而「留空=不修改」的语义
               让他永远清不掉，只能拿另一个值覆盖 —— 这在实际运维里是真实痛点
               （比如凭据泄露后要先清空再换）。 */
            c.setApiKey(CLEAR_SENTINEL.equals(req.apiKey().trim()) ? "" : req.apiKey().trim());
        }
        /* v3 资源版本：用户在页面上选，不传则保留原值（首次保存落默认值） */
        if (req.apiKeyResourceId() != null) {
            String v = req.apiKeyResourceId().trim();
            c.setApiKeyResourceId(v.isEmpty() ? DEFAULT_RESOURCE_ID : v);
        } else if (!notBlank(c.getApiKeyResourceId())) {
            c.setApiKeyResourceId(DEFAULT_RESOURCE_ID);
        }
        if (req.cluster() != null) {
            String v = req.cluster().trim();
            c.setCluster(v.isEmpty() ? DEFAULT_CLUSTER : v);
        } else if (notBlank(c.getCluster()) == false) {
            c.setCluster(DEFAULT_CLUSTER);
        }
        if (req.defaultVoice() != null) {
            String v = req.defaultVoice().trim();
            c.setDefaultVoice(v.isEmpty() ? DEFAULT_VOICE : v);
        } else if (!notBlank(c.getDefaultVoice())) {
            c.setDefaultVoice(DEFAULT_VOICE);
        }
        /* enabled 显式传才改；不传时：首次保存 或 这次刚填进可用凭据 → 默认启用。
           🔴 [v294b] 必须补上「刚填进可用凭据」这一条：v293 建表时就插了一行 enabled=0，
           所以 exists 永远是 true，`!exists` 那条永远跑不到 ——
           结果用户填好 API Key、保存成功，却一直报「未启用」，还以为凭据没生效。
           用户来这个页面的目的就是「配好能用」，填了凭据还不启用属于反直觉。 */
        boolean justConfigured = (notBlank(c.getApiKey())
                || (notBlank(c.getAppId()) && notBlank(c.getAccessToken())));
        if (req.enabled() != null) {
            c.setEnabled(req.enabled() ? 1 : 0);
        } else if (!exists || justConfigured) {
            c.setEnabled(1);
        }

        c.setUpdatedAt(new java.util.Date());
        c.setUpdatedBy(adminUserId);
        if (exists) {
            configMapper.updateById(c);
        } else {
            configMapper.insert(c);
        }
        log.info("[v294] 火山 TTS 配置已保存：appId={} hasToken={} hasKey={} enabled={}",
                c.getAppId(), notBlank(c.getAccessToken()), notBlank(c.getApiKey()), c.getEnabled());

        boolean ready = isReady();
        String message;
        /* 先查最隐蔽的坑：走 v3 时音色版本必须与 ResourceId 对齐。
           这个错配不会在保存时报错，只会在试音/生成时失败，且错误信息往往看不出原因。 */
        String mismatch = voiceResourceMismatch(c);
        if (ready && mismatch != null) {
            return new Dtos.VolcTtsConfigSaveResp(true, false, "已保存，但" + mismatch);
        }
        if (ready) {
            message = "已保存，语音合成可用";
        } else {
            /* [v294b] 直接用 notReadyReason()，不再手写一串 else-if ——
               手写那串既漏了「新版只有 ApiKey、根本没有 AppID/Token」这种情况，
               也把「开关没开」和「凭据没填」混在同一句里 */
            message = "已保存，但还不能用：" + notReadyReason();
        }
        return new Dtos.VolcTtsConfigSaveResp(true, ready, message);
    }

    /**
     * 试音：真调一次合成来验凭据。
     *
     * <p>为什么不只校验「字段非空」：AppID 与 AccessToken 必须属于**同一个应用**，
     * 填错组合时字段全都非空但请求会被上游拒。只有真发一次才知道。
     * 火山是合成成功才计费，失败不扣钱，所以这个自检成本可以接受。
     */
    public Dtos.VolcTtsTestResp adminTest(String text, String voiceType) {
        String t = notBlank(text) ? text.trim() : "你好，这是一段语音合成测试。";
        if (t.length() > 200) {
            t = t.substring(0, 200);
        }
        Result r = synthesize(t, voiceType, "tts-test-" + UUID.randomUUID());
        if (r.ok()) {
            return new Dtos.VolcTtsTestResp(true, r.audioUrl(), "语音合成成功，试听地址已生成");
        }
        return new Dtos.VolcTtsTestResp(false, null, r.reason());
    }

    /**
     * 输入框里的假值判定：空 / 掩码占位符都算「没改」。
     *
     * <p>注意 {@code "-"}（清空哨兵）**算真值**，要放行 —— 它不是「没改」而是「改成空」，
     * 这两种语义完全不同，混在一起会让清空功能失效。
     */
    private static boolean isRealInput(String v) {
        return v != null && !v.isBlank() && !"******".equals(v.trim());
    }

    /**
     * 检查「音色版本 ↔ v3 ResourceId」是否错配，错配返回人话，正常返回 null。
     *
     * <p>为什么值得单独写一个方法：这是火山最容易踩的坑，而且**报错信息不指向原因**。
     * 规则只有三条 ——
     * <ul>
     *   <li>{@code seed-tts-2.0} 只能配 2.0 音色，官方命名形如 {@code *_bigtts} / {@code *moon_bigtts}</li>
     *   <li>{@code seed-tts-1.0} 只能配 1.0 音色，形如 {@code zh_female_qingxin}、{@code BV700_streaming}</li>
     *   <li>{@code seed-icl-*} 是**声音复刻**专用，只能配用户自己克隆出来的音色（ICL_ 开头），
     *       拿它配任何官方预置音色都不会出声</li>
     * </ul>
     * 基于命名后缀判断是经验规则（官方没有给出稳定的判定接口），
     * 所以这里只做**提示**不做拦截：万一某个音色命名不符合惯例，硬拦反而会挡住正常配置。
     * 最终以「试音能不能成功」为准。
     */
    private static String voiceResourceMismatch(VolcTtsConfig c) {
        if (c == null || !notBlank(c.getApiKey())) {
            /* 走 v1 时不存在这个约束 */
            return null;
        }
        String voice = c.getDefaultVoice() == null ? "" : c.getDefaultVoice().trim();
        String resource = notBlank(c.getApiKeyResourceId()) ? c.getApiKeyResourceId().trim() : DEFAULT_RESOURCE_ID;
        if (voice.isEmpty()) {
            return null;
        }
        boolean voiceIsV2 = voice.endsWith("_bigtts") || voice.contains("moon_bigtts");
        /* 🔴 [v294b] seed-icl-* 单独成一类。原先只认 seed-tts-2.0，
           于是 seed-icl-2.0 被当成「1.0 资源」放过去，而它是声音复刻专用 ——
           配官方预置音色根本不会出声，却一路无提示。 */
        boolean resIsIcl = resource.startsWith("seed-icl");
        boolean resIsV2 = resource.startsWith("seed-tts-2.0");
        if (resIsIcl && !voice.startsWith("ICL_")) {
            return "资源版本是 " + resource + "（声音复刻专用），但音色 " + voice
                    + " 不是克隆音色。官方预置音色请把资源版本改成 "
                    + (voiceIsV2 ? "seed-tts-2.0" : "seed-tts-1.0") + "，否则合成不出声；"
                    + "只有用自己训练的音色（ID 以 ICL_ 开头）时才选 seed-icl 系列";
        }
        if (voiceIsV2 && !resIsV2 && !resIsIcl) {
            return "音色 " + voice + " 属于 2.0 音色，资源版本需选 seed-tts-2.0（现在选的是 " + resource + "），否则会报错";
        }
        if (!voiceIsV2 && resIsV2) {
            return "资源版本是 " + resource + "，但音色 " + voice + " 是 1.0 音色，两者不匹配；"
                    + "要么把资源版本改成 seed-tts-1.0，要么换一个 2.0 音色（名称带 _bigtts 后缀）";
        }
        return null;
    }

    /* ---------------- v1：一次性返回完整 JSON ---------------- */

    /**
     * v1 请求体形状（火山官方 demo 的原样结构，三层嵌套都要有）：
     * <pre>
     * { "app":     { appid, token, cluster },
     *   "user":    { uid },
     *   "audio":   { voice_type, encoding, speed_ratio, ... },
     *   "request": { reqid, text, text_type, operation } }
     * </pre>
     * <b>reqid 每次必须唯一</b>（火山要求），否则可能被当成重复请求。
     */
    private byte[] callV1(VolcTtsConfig c, String text, String voice) throws Exception {
        Map<String, Object> app = new LinkedHashMap<>();
        app.put("appid", c.getAppId().trim());
        app.put("token", c.getAccessToken().trim());
        app.put("cluster", notBlank(c.getCluster()) ? c.getCluster().trim() : "volcano_tts");

        Map<String, Object> user = new LinkedHashMap<>();
        user.put("uid", "yingju");

        Map<String, Object> audio = new LinkedHashMap<>();
        audio.put("voice_type", voice);
        audio.put("encoding", "mp3");
        audio.put("speed_ratio", 1.0);
        audio.put("volume_ratio", 1.0);
        audio.put("pitch_ratio", 1.0);

        Map<String, Object> request = new LinkedHashMap<>();
        request.put("reqid", UUID.randomUUID().toString());
        request.put("text", text);
        request.put("text_type", "plain");
        request.put("operation", "query");

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("app", app);
        body.put("user", user);
        body.put("audio", audio);
        body.put("request", request);

        /* 🔴 `Bearer;` 后面是分号不是空格 —— 这是火山自己的格式，写成空格会 401 */
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Authorization", "Bearer; " + c.getAccessToken().trim());
        headers.put("Content-Type", "application/json");

        String resp = post(V1_ENDPOINT, headers, json.writeValueAsString(body));
        JsonNode node = json.readTree(resp);

        /* 火山即使 HTTP 200 也可能带业务错误码：0 才是成功 */
        int code = node.path("code").asInt(-1);
        if (code != 0 && code != 3000) {
            String msg = node.path("message").asText("");
            throw ApiException.badRequest("火山语音合成失败（code=" + code + "）：" + (msg.isEmpty() ? "未知错误" : msg));
        }
        String b64 = node.path("data").asText("");
        if (b64.isEmpty()) {
            throw ApiException.badRequest("火山语音合成未返回 data 字段");
        }
        return Base64.getDecoder().decode(stripDataPrefix(b64));
    }

    /* ---------------- v3：X-Api-Key 单头鉴权（新版控制台推荐） ---------------- */

    /**
     * v3 用 {@code /api/v3/tts/unidirectional}，返回 HTTP Chunked 流式音频。
     *
     * <h3>🔴 这里有两个必须照官方规定做的细节，写错不报错但结果不对</h3>
     * <ol>
     *   <li><b>分片要逐个 base64 解码后拼接字节，不能把 base64 字符串首尾相接</b>。
     *       官方「最佳实践」原文：{@code 音频数据返回的是base64格式，需要解析后拼接到字节数组}。
     *       直接拼字符串会在每个分片边界产生非法的 padding，解码出来是噪音。</li>
     *   <li><b>不能「找到第一段就返回」</b>。长台词会被切成多个分片依次返回，
     *       只取第一段的结果是「只有第一句有声音」——这个 bug 很隐蔽，
     *       因为短台词（一个分片）测试时完全正常。</li>
     * </ol>
     *
     * <h3>响应有两种形态，都要处理</h3>
     * 按 Content-Type 分流：
     * <ul>
     *   <li>{@code application/json} 或逐行 JSON → 每行取 {@code data} 字段（base64）</li>
     *   <li>裸二进制（部分版本直接返回 mp3 字节流）→ 整段就是音频</li>
     * </ul>
     * 早期我把「裸二进制」当成唯一形态，遇到 JSON 形态时会把整段 JSON 当 mp3 存下来，
     * 表现为「合成成功但播放不了」。
     */
    private byte[] callV3(VolcTtsConfig c, String text, String voice) throws Exception {
        return callV3(c, text, voice, null);
    }

    /**
     * @param resourceIdOverride 音色自带的资源版本（复刻音色必须 seed-icl-2.0）；空则用配置值
     */
    private byte[] callV3(VolcTtsConfig c, String text, String voice, String resourceIdOverride) throws Exception {
        Map<String, Object> reqParams = new LinkedHashMap<>();
        reqParams.put("text", text);
        reqParams.put("speaker", voice);

        Map<String, Object> audioParams = new LinkedHashMap<>();
        audioParams.put("format", "mp3");
        audioParams.put("sample_rate", 24000);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("user", Map.of("uid", "yingju"));
        body.put("namespace", "BidirectionalTTS");
        body.put("req_params", reqParams);
        /* audio_params 官方标为必选，放在 req_params 内（v3 的层级就是这样，
           放到顶层会被忽略，表现为「用了默认格式」而不是报错） */
        reqParams.put("audio_params", audioParams);

        /* 🔴 X-Api-Resource-Id 必选，且它决定「哪些音色能用」与「怎么计费」：
           seed-tts-2.0 只能配 2.0 音色，seed-tts-1.0 只能配 1.0 音色。
           配错不是「音质差一点」，而是直接报错或没有声音。
           [v301] 音色自带的版本优先于配置里的全局值（复刻音色必须 seed-icl-2.0）。 */
        String resourceId = notBlank(resourceIdOverride) ? resourceIdOverride.trim()
                : (notBlank(c.getApiKeyResourceId()) ? c.getApiKeyResourceId().trim() : DEFAULT_RESOURCE_ID);

        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("X-Api-Key", c.getApiKey().trim());
        headers.put("X-Api-Resource-Id", resourceId);
        headers.put("X-Api-Request-Id", UUID.randomUUID().toString());
        headers.put("Content-Type", "application/json");

        HttpRequest req = HttpRequest.newBuilder(URI.create(V3_ENDPOINT))
                .timeout(Duration.ofSeconds(120))
                .headers(flatten(headers))
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body), StandardCharsets.UTF_8))
                .build();
        HttpResponse<byte[]> res = http.send(req, HttpResponse.BodyHandlers.ofByteArray());
        byte[] raw = res.body() == null ? new byte[0] : res.body();
        if (res.statusCode() < 200 || res.statusCode() >= 300) {
            String msg = new String(raw, StandardCharsets.UTF_8);
            throw ApiException.badRequest("火山语音合成 HTTP " + res.statusCode() + "：" + brief(msg));
        }
        log.info("[v293] 火山 TTS(v3) 返回 {} 字节，resourceId={}，voice={}", raw.length, resourceId, voice);

        byte[] audio = extractV3Audio(raw);
        if (audio == null || audio.length == 0) {
            /* 把响应前 300 字节带上，否则「没音频」时完全无从排查 */
            throw ApiException.badRequest("火山语音合成未返回音频：" + brief(new String(raw, StandardCharsets.UTF_8)));
        }
        return audio;
    }

    /**
     * 从 v3 响应里提取音频字节。
     *
     * <p>判据是「这段字节看起来像不像 JSON」而不是看 Content-Type：
     * 实际返回里 Content-Type 可能缺失或被中间层改掉，靠内容判断更可靠。
     *
     * <p>JSON 形态下**逐个分片独立解码再拼接**（见 {@link #callV3} 的说明）。
     */
    private byte[] extractV3Audio(byte[] raw) {
        if (raw.length == 0) {
            return null;
        }
        /* 先看开头是不是 '{'：是就当逐行 JSON 处理，否则认为整段是裸音频 */
        int probe = 0;
        while (probe < raw.length && (raw[probe] == '\n' || raw[probe] == '\r' || raw[probe] == ' ')) {
            probe++;
        }
        boolean looksJson = probe < raw.length && raw[probe] == '{';
        if (!looksJson) {
            return raw;
        }

        String text = new String(raw, StandardCharsets.UTF_8);
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        int chunks = 0;
        for (String line : text.split("\\R")) {
            String t = line.trim();
            if (t.isEmpty()) {
                continue;
            }
            /* 多分片可能被包在数组里，也可能是逐行对象，统一按「每行一个 JSON」处理 */
            if (t.startsWith(",")) {
                t = t.substring(1).trim();
            }
            if (!t.startsWith("{")) {
                continue;
            }
            try {
                JsonNode n = json.readTree(t);
                /* 有的版本把音频放在 data，有的是嵌套的 data.audio */
                String b64 = n.path("data").asText("");
                if (b64.isEmpty()) {
                    b64 = n.path("data").path("audio").asText("");
                }
                if (b64.isEmpty()) {
                    b64 = n.path("audio").asText("");
                }
                if (b64.isEmpty()) {
                    /* 业务错误藏在这些字段里：code 非 0 要报出来，不然只看到「没音频」。
                       🔴 [v294c] 但 code=20000000 是**成功结束标记**，不是错误！
                       官方错误码表原文：「20000000 ok — 音频合成结束的成功状态码」。
                       实测一条正常响应有 9 行：前 7 行是 code=0 的音频分片，第 8 行带 sentence
                       但 data 为空，第 9 行 code=20000000 / message=OK 且 data 为空。
                       原先这里 `code != 0` 一律 throw —— 于是**在最后一行把前面收好的音频全丢了**，
                       表现为「合成失败（code=20000000）：OK」这种自相矛盾的报错。
                       结果就是：短文本、长文本全部失败，而调上游单独看是 200 成功。 */
                    int code = n.path("code").asInt(0);
                    if (code != 0 && !isV3SuccessTerminator(code)) {
                        throw ApiException.badRequest("火山语音合成失败（code=" + code + "）："
                                + n.path("message").asText("未知错误"));
                    }
                    continue;
                }
                /* 🔴 每个分片独立解码，再写入同一个输出流 */
                out.writeBytes(Base64.getDecoder().decode(stripDataPrefix(b64)));
                chunks++;
            } catch (ApiException e) {
                throw e;
            } catch (Exception ignored) {
                /* 单行解析失败不影响其它行；可能是 keep-alive 的空行或日志行 */
            }
        }
        if (chunks > 1) {
            log.info("[v293] 火山 TTS(v3) 共收到 {} 个音频分片，已按序拼接", chunks);
        }
        return out.size() == 0 ? null : out.toByteArray();
    }

    /**
     * v3 的「成功结束标记」判定。
     *
     * <p>官方错误码表里 {@code 20000000 / ok} 的含义是
     * <b>「音频合成结束的成功状态码」</b>，它出现在流的最后一行且 data 为空。
     * 把它当错误会让整段音频被丢弃 —— 这是 v294c 定位到的一个真实缺陷。
     */
    private static boolean isV3SuccessTerminator(int code) {
        return code == 20000000;
    }

    /* ---------------- 工具 ---------------- */

    private String post(String endpoint, Map<String, String> headers, String bodyJson) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(endpoint))
                .timeout(Duration.ofSeconds(120))
                .headers(flatten(headers))
                .POST(HttpRequest.BodyPublishers.ofString(bodyJson, StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (res.statusCode() < 200 || res.statusCode() >= 300) {
            throw ApiException.badRequest("火山语音合成 HTTP " + res.statusCode() + "：" + brief(res.body()));
        }
        return res.body() == null ? "" : res.body();
    }

    /** java.net.http 的 .headers() 是变参，逐对展开（不要写 "k:v" 单串，会被当非法 header） */
    private static String[] flatten(Map<String, String> headers) {
        return headers.entrySet().stream()
                .flatMap(e -> java.util.stream.Stream.of(e.getKey(), e.getValue()))
                .toArray(String[]::new);
    }

    private static String stripDataPrefix(String b64) {
        int idx = b64.indexOf("base64,");
        return idx >= 0 ? b64.substring(idx + 7) : b64;
    }

    private static String brief(String s) {
        if (s == null) {
            return "";
        }
        String t = s.replaceAll("\\s+", " ").trim();
        return t.length() > 200 ? t.substring(0, 200) + "…" : t;
    }

    private static boolean notBlank(String s) {
        return s != null && !s.isBlank();
    }
}
