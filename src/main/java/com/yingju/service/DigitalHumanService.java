package com.yingju.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yingju.common.ApiException;
import com.yingju.entity.DigitalHumanTask;
import com.yingju.entity.VolcAssetConfig;
import com.yingju.mapper.DigitalHumanTaskMapper;
import com.yingju.mapper.VolcAssetConfigMapper;
import com.yingju.storage.StorageService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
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
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * [v293] 火山「单图音频驱动」数字人（OmniHuman 系）—— s2v 驱动段。
 *
 * <h3>接口形状（不是可选的，这是火山定的）</h3>
 * 三步异步，都在 {@code https://visual.volcengineapi.com}，Header 固定
 * {@code Region=cn-north-1} + {@code Service=cv}：
 * <ol>
 *   <li><b>形象创建</b> {@code CVSubmitTask} + {@code req_key=jimeng_realman_avatar_picture_create_role_omni_v15}
 *       → 返回 task_id</li>
 *   <li><b>视频生成</b> {@code CVSubmitTask} + {@code req_key=jimeng_realman_avatar_picture_omni_v15}
 *       → 返回 task_id</li>
 *   <li><b>轮询</b> {@code CVGetResult} + 对应 req_key + task_id</li>
 * </ol>
 *
 * <p><b>🔴 本类最容易搞错的四件事：</b>
 * <ul>
 *   <li><b>台词不在这个接口里。</b> 没有 text 字段 —— 说什么话全由 {@code audio_url} 决定，
 *       {@code prompt} 只控制动作表情。文本必须先经 {@link VolcTtsService} 合成音频。</li>
 *   <li><b>签名 service 是 {@code cv} 不是 {@code ark}。</b> 虽然用的是同一对 AK/SK，
 *       但 credential scope 必须写 {@code {date}/cn-north-1/cv/request} ——
 *       照抄 {@link VolcAssetService} 的 {@code cn-beijing/ark} 会直接 403
 *       （SignatureDoesNotMatch，且报错不会告诉你 scope 写错了）。</li>
 *   <li><b>图片/音频必须是火山能回源拉取的公网地址。</b>
 *       本地 {@code localhost:8080} 火山取不到，会一直 Failed。</li>
 *   <li><b>[v294h] req_key 必须带 {@code jimeng_} 前缀。</b>
 *       不带前缀的 {@code realman_avatar_picture_omni_v15} 返回 {@code 50200 not supported}；
 *       老的无前缀 {@code realman_avatar_picture_omni_v2} 返回 {@code 50400 Access Denied}。
 *       这两个错误看起来像「没开通」，实际是「名字不对」—— 逐 req_key 穷举才能确认。</li>
 * </ul>
 *
 * <p>计费（官方口径）：形象创建 0.1 元/形象（失败不计费），视频生成 0.3 元/秒（失败不计费）。
 * 所以同一个形象必须复用，不能每次都重新创建 —— {@code volc_avatar_id} 落库就是为了这个。
 */
@Slf4j
@Service
public class DigitalHumanService {

    /* ---------------- 常量：改这里之前先读上面的类注释 ---------------- */

    private static final String HOST = "visual.volcengineapi.com";
    private static final String BASE_URL = "https://" + HOST;
    private static final String PATH = "/";
    /** 🔴 数字人属于视觉服务，service=cv（不是 ark） */
    private static final String SERVICE = "cv";
    private static final String REGION = "cn-north-1";
    private static final String API_VERSION = "2022-08-31";

    /**
     * 形象创建（OmniHuman 1.5 主体识别）。
     *
     * <p>🔴 [v294d] 必须带 {@code jimeng_} 前缀。<b>不带前缀的同名服务是另一个产品线，
     * 在本账号里未开通</b>，调用只会返回 {@code 50400 Access Denied}，
     * 而那句报错完全看不出「req_key 走错了产品」，极容易误判成密钥问题。
     * 实测（2026-11-04）：{@code realman_avatar_picture_create_role} → Access Denied；
     * {@code jimeng_realman_avatar_picture_create_role_omni_v15} → 10000 Success。
     */
    public static final String REQ_KEY_CREATE = "jimeng_realman_avatar_picture_create_role_omni_v15";
    /** 视频生成（OmniHuman 1.5）—— 同样必须 jimeng_ 前缀，见上面说明 */
    public static final String REQ_KEY_GEN = "jimeng_realman_avatar_picture_omni_v15";

    private static final DateTimeFormatter X_DATE_FMT =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'");

    private final DigitalHumanTaskMapper taskMapper;
    private final VolcAssetConfigMapper volcConfigMapper;
    private final VolcTtsService ttsService;
    private final StorageService storage;
    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(15))
            .build();

    public DigitalHumanService(DigitalHumanTaskMapper taskMapper,
                               VolcAssetConfigMapper volcConfigMapper,
                               VolcTtsService ttsService,
                               StorageService storage) {
        this.taskMapper = taskMapper;
        this.volcConfigMapper = volcConfigMapper;
        this.ttsService = ttsService;
        this.storage = storage;
    }

    /* ==================== 对外：三步 ==================== */

    /**
     * 第 1 步：形象创建。返回火山 task_id。
     *
     * <p>返回的 task 还需再查一次 {@code CVGetResult} 才拿得到 avatar_id，
     * 由调用方（{@link DigitalHumanFlow}）轮询。这里只提交。
     */
    public String submitCreateAvatar(String imageUrl) {
        VolcAssetConfig cfg = requireConfig();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("req_key", REQ_KEY_CREATE);
        body.put("image_url", toPublicUrl(imageUrl));
        String resp = call(cfg, "CVSubmitTask", body);
        return extractTaskId(resp, "形象创建");
    }

    /**
     * 第 2 步：视频生成。返回火山 task_id。
     *
     * @param avatarImageUrl 形象图（火山要求与原图一致的单人正脸）
     * @param audioUrl       驱动音频 —— <b>这就是「数字人说什么」的唯一来源</b>
     * @param prompt         动作/表情描述（可为空；不影响台词）
     * @param resolution     720 / 1080 —— <b>仅落库记录，不再下发给火山</b>（见下方说明）
     */
    public String submitGenerateVideo(String avatarImageUrl, String audioUrl, String prompt, String resolution) {
        VolcAssetConfig cfg = requireConfig();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("req_key", REQ_KEY_GEN);
        body.put("image_url", toPublicUrl(avatarImageUrl));
        body.put("audio_url", toPublicUrl(audioUrl));
        if (prompt != null && !prompt.isBlank()) {
            body.put("prompt", prompt.trim());
        }
        /*
         * [v294h] 🔴 不要下发 output_resolution / pe_fast_mode。
         * 这两个是 OmniHuman **v2** 的参数，v15（jimeng_realman_avatar_picture_omni_v15）不收：
         * 传了会直接报 algo_code=101002 preprocess fail，
         * message = "invalid output_resolution" —— 而报错文本完全没提 req_key 版本，
         * 极易被误判成「值写错了」，实测 "1080" / "1080p" / "1080P" 三种写法全部报同一个错。
         * 不传则由上游按原图自适应出片（实测立即 status=generating 并正常出片）。
         * resolution 参数保留在方法签名与 digital_human_task.resolution 字段里，仅作展示/回溯用。
         */
        if (resolution != null && !resolution.isBlank()) {
            log.info("[v294h] 数字人视频分辨率 {} 仅记录、不下发（v15 不支持 output_resolution）", resolution.trim());
        }
        String resp = call(cfg, "CVSubmitTask", body);
        return extractTaskId(resp, "视频生成");
    }

    /**
     * 第 3 步：查结果。
     *
     * <p>返回体形状随 req_key 不同而变，这里统一归一成：
     * {@code status}(done/running/failed) + {@code videoUrl} + {@code avatarId} + {@code reason}。
     */
    public Result query(String reqKey, String taskId) {
        VolcAssetConfig cfg = requireConfig();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("req_key", reqKey);
        body.put("task_id", taskId);
        String resp = call(cfg, "CVGetResult", body);
        try {
            JsonNode root = json.readTree(resp);
            /* 火山的 data 层：status 可能是 string 或 int，两种都试 */
            JsonNode data = root.path("data");
            String status = data.path("status").asText("");
            if (status.isEmpty()) {
                status = String.valueOf(data.path("status").asInt(-1));
            }
            String videoUrl = firstNonEmpty(
                    data.path("video_url").asText(""),
                    data.path("resp_data").path("video_url").asText(""));
            String avatarId = firstNonEmpty(
                    data.path("avatar_id").asText(""),
                    data.path("resp_data").path("avatar_id").asText(""),
                    data.path("resp_data").path("role_id").asText(""));
            String reason = firstNonEmpty(
                    root.path("message").asText(""),
                    data.path("resp_data").path("error_message").asText(""));

            boolean done = "done".equalsIgnoreCase(status) || "2".equals(status)
                    || "success".equalsIgnoreCase(status);
            boolean failed = "failed".equalsIgnoreCase(status) || "3".equals(status)
                    || "error".equalsIgnoreCase(status);
            if (failed) {
                return new Result("failed", null, null, reason.isEmpty() ? "上游生成失败" : reason);
            }
            if (done) {
                return new Result("done", emptyToNull(videoUrl), emptyToNull(avatarId), null);
            }
            return new Result("running", null, emptyToNull(avatarId), null);
        } catch (Exception e) {
            log.warn("[v293] 解析火山结果失败：{} / {}", e.getMessage(), brief(resp));
            return new Result("running", null, null, null);
        }
    }

    /** 查询结果归一 */
    public record Result(String status, String videoUrl, String avatarId, String reason) {
    }

    /* ==================== 下游产物转存 ==================== */

    /**
     * 把火山的视频下载回来存到自有存储。
     *
     * <p><b>为什么必须转存：</b>火山返回的 video_url 是**临时签名链接**，
     * 过期后 403。直接存进库 = 过几个小时整条记录的视频全裂
     * （人像库已经踩过同一个坑：TOS 签名 11.5 小时过期）。
     */
    public String persistVideo(String remoteUrl, String taskId) {
        if (remoteUrl == null || remoteUrl.isBlank()) {
            throw ApiException.badRequest("上游未返回视频地址");
        }
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(remoteUrl))
                    /* 视频文件可能几十 MB，给足时间 */
                    .timeout(Duration.ofMinutes(5))
                    .GET()
                    .build();
            HttpResponse<byte[]> res = http.send(req, HttpResponse.BodyHandlers.ofByteArray());
            if (res.statusCode() < 200 || res.statusCode() >= 300) {
                throw new IOException("下载视频 HTTP " + res.statusCode());
            }
            byte[] data = res.body() == null ? new byte[0] : res.body();
            if (data.length < 1024) {
                throw new IOException("视频数据异常（" + data.length + " 字节）");
            }
            String url = storage.put("digital-human/video/" + taskId + ".mp4", data, "video/mp4");
            log.info("[v293] 数字人视频已转存：{} → {}（{} MB）", taskId, url, data.length / 1024 / 1024);
            return url;
        } catch (Exception e) {
            log.warn("[v293] 数字人视频转存失败：{}", e.getMessage());
            throw ApiException.badRequest("视频转存失败：" + e.getMessage());
        }
    }

    /* ==================== 内部：签名与调用 ==================== */

    private VolcAssetConfig requireConfig() {
        VolcAssetConfig cfg = volcConfigMapper.selectById(1L);
        if (cfg == null || blank(cfg.getAccessKey()) || blank(cfg.getSecretKey())) {
            throw ApiException.badRequest("未配置火山 AccessKey / SecretAccessKey，无法调用数字人服务");
        }
        return cfg;
    }

    /**
     * 本地地址 → 火山能回源的公网地址。
     *
     * <p>{@code toUpstreamImage} 对 localhost 会转成 base64 data URI —— 那是给
     * 「请求体里内联图片」的模型用的（如 gpt-image）。但 s2v 要的是**能让服务端自己下载的 URL**，
     * data URI 它不认。所以这里显式拦下并给出人话错误，
     * 而不是让它跑到上游变成一句「Input invalid」。
     */
    private String toPublicUrl(String url) {
        if (url == null || url.isBlank()) {
            throw ApiException.badRequest("图片或音频地址为空");
        }
        String u = url.trim();
        String lower = u.toLowerCase(java.util.Locale.ROOT);
        if (lower.startsWith("http://localhost") || lower.startsWith("http://127.0.0.1")
                || lower.startsWith("https://localhost")) {
            throw ApiException.badRequest(
                    "图片/音频是本地地址（localhost），火山上游无法访问。请把存储配置成公网可访问的地址");
        }
        return u;
    }

    /** 火山 V4 签名调用（service=cv，与 Ark 的 ark 不同） */
    private String call(VolcAssetConfig cfg, String action, Map<String, Object> body) {
        try {
            String bodyJson = json.writeValueAsString(body);
            String ak = cfg.getAccessKey().trim();
            String sk = cfg.getSecretKey().trim();

            String xDate = X_DATE_FMT.format(ZonedDateTime.now(ZoneOffset.UTC));
            String dateShort = xDate.substring(0, 8);
            String payloadHash = sha256hex(bodyJson);

            /* query 按 key 字典序：Action < Version */
            String query = "Action=" + rfc3986(action) + "&Version=" + rfc3986(API_VERSION);
            String signedHeaders = "content-type;host;x-content-sha256;x-date";
            String canonicalHeaders = "content-type:application/json\n"
                    + "host:" + HOST + "\n"
                    + "x-content-sha256:" + payloadHash + "\n"
                    + "x-date:" + xDate + "\n";
            String canonicalRequest = "POST\n" + PATH + "\n" + query + "\n"
                    + canonicalHeaders + "\n" + signedHeaders + "\n" + payloadHash;

            String credentialScope = dateShort + "/" + REGION + "/" + SERVICE + "/request";
            String stringToSign = "HMAC-SHA256\n" + xDate + "\n" + credentialScope + "\n"
                    + sha256hex(canonicalRequest);

            byte[] signKey = hmac256(sk.getBytes(StandardCharsets.UTF_8), dateShort.getBytes(StandardCharsets.UTF_8));
            signKey = hmac256(signKey, REGION.getBytes(StandardCharsets.UTF_8));
            signKey = hmac256(signKey, SERVICE.getBytes(StandardCharsets.UTF_8));
            signKey = hmac256(signKey, "request".getBytes(StandardCharsets.UTF_8));
            String signature = hex(hmac256(signKey, stringToSign.getBytes(StandardCharsets.UTF_8)));

            String auth = "HMAC-SHA256 Credential=" + ak + "/" + credentialScope
                    + ", SignedHeaders=" + signedHeaders + ", Signature=" + signature;

            /*
             * [v294h] 报文先落日志再发送。
             * 以后再遇「参数不受支持」这类问题（如 output_resolution），看日志就知道我们到底发了什么字段，
             * 不必再为了看报文真提交一次任务、白烧用户额度 —— 视频生成按秒计费，一次探测就是真金白银。
             */
            log.info("[v294h] 火山数字人 {} 请求体：{}", action, bodyJson);

            HttpRequest req = HttpRequest.newBuilder(URI.create(BASE_URL + PATH + "?" + query))
                    .timeout(Duration.ofSeconds(60))
                    .header("Content-Type", "application/json")
                    .header("X-Date", xDate)
                    .header("X-Content-Sha256", payloadHash)
                    .header("Authorization", auth)
                    .POST(HttpRequest.BodyPublishers.ofString(bodyJson, StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (res.statusCode() >= 400) {
                throw ApiException.badRequest("火山数字人接口 " + action + " HTTP " + res.statusCode()
                        + "：" + hintForCvError(res.body()));
            }
            /* 火山即使 200 也可能带业务错误 */
            String err = describeError(res.body());
            if (!err.isEmpty()) {
                throw ApiException.badRequest("火山数字人接口 " + action + " 业务错误：" + err);
            }
            return res.body();
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            log.warn("[v293] 火山数字人接口 {} 异常：{}", action, e.getMessage());
            throw ApiException.badRequest("调用火山数字人接口失败：" + e.getMessage());
        }
    }

    /**
     * 把视觉接口的错误翻译成「下一步做什么」。
     *
     * <p>🔴 [v294d] 为什么必须做：{@code 401 + 50400 Access Denied} 这句原文
     * 完全看不出真实原因。实测（2026-11-04）结论：
     * <ul>
     *   <li>AK/SK 都正确、但服务没开通 → 恰好也是 {@code 50400 Access Denied}</li>
     *   <li>AK 写错 → {@code 100009 InvalidAccessKey}</li>
     *   <li>SK 写错 → {@code 100010 SignatureDoesNotMatch}</li>
     * </ul>
     * 所以看到 Access Denied 时不要去怀疑密钥，而要先去控制台确认服务已开通。
     * 这三者长得像但处理动作完全不同，不翻译就会在「改密钥 / 改代码」之间白折腾。
     */
    private String hintForCvError(String body) {
        String raw = brief(body);
        if (body == null) {
            return raw;
        }
        if (body.contains("50400") || body.contains("Access Denied")) {
            return "火山账号对「即梦AI / 数字人」服务没有权限。"
                    + "多半是该服务还没开通（不是密钥错——密钥错会返回 InvalidAccessKey）。"
                    + "请到 https://console.volcengine.com/ai/ 在「即梦AI-视频生成」里点「开通服务」，"
                    + "找 OmniHuman / 数字人相关能力开通后重试。"
                    + "如果确认已开通，则要怀疑 req_key 名字不对：v15 必须带 jimeng_ 前缀，"
                    + "不带前缀会同样返回 50400 / 50200 not supported。原始错误：" + raw;
        }
        /* [v294h] v2 参数混进 v15 的典型报错：文本完全不提版本，极易误判成「值写错了」 */
        if (body.contains("101002") || body.contains("invalid output_resolution")) {
            return "参数与 req_key 版本不匹配：output_resolution / pe_fast_mode 是 OmniHuman v2 的参数，"
                    + "v15（jimeng_realman_avatar_picture_omni_v15）不接受，必须不下发。"
                    + "请检查 DigitalHumanService.submitGenerateVideo() 有没有把它们放进请求体。原始错误：" + raw;
        }
        if (body.contains("100009") || body.contains("InvalidAccessKey")) {
            return "Access Key ID 无效（可能被删除或复制不全）。"
                    + "请到 https://console.volcengine.com/iam/keymanage 重新复制，注意要整串 "
                    + "AKLT 开头的 47 个字符。原始错误：" + raw;
        }
        if (body.contains("100010") || body.contains("SignatureDoesNotMatch")) {
            return "Secret Access Key 与 Access Key ID 不配套（签名对不上）。"
                    + "请确认这一对是同一次创建的，密钥被删除重建后必须两个都换。"
                    + "地址：https://console.volcengine.com/iam/keymanage 。原始错误：" + raw;
        }
        if (body.contains("50411") || body.contains("Pre Img Risk Not Pass")) {
            return "输入图片没通过内容审核，换一张正面、清晰的单人照再试。原始错误：" + raw;
        }
        if (body.contains("50430") || body.contains("Concurrent Limit")) {
            return "并发超限，等其它生成任务跑完再试。原始错误：" + raw;
        }
        return raw;
    }

    private String describeError(String body) {
        if (body == null || body.isBlank()) {
            return "";
        }
        try {
            JsonNode n = json.readTree(body);
            JsonNode meta = n.path("ResponseMetadata");
            if (meta.isObject()) {
                JsonNode err = meta.path("Error");
                if (err.isObject() && !err.isEmpty()) {
                    String code = err.path("Code").asText("");
                    String msg = err.path("Message").asText("");
                    return (code.isEmpty() ? "" : code + "：") + msg;
                }
            }
        } catch (Exception ignored) {
            /* 不是 JSON 就交给上层看原文 */
        }
        return "";
    }

    private String extractTaskId(String resp, String step) {
        try {
            JsonNode n = json.readTree(resp);
            String id = n.path("data").path("task_id").asText("");
            if (id.isEmpty()) {
                id = n.path("task_id").asText("");
            }
            if (id.isEmpty()) {
                throw ApiException.badRequest("火山" + step + "未返回 task_id：" + brief(resp));
            }
            return id;
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            throw ApiException.badRequest("解析火山" + step + "响应失败：" + e.getMessage());
        }
    }

    /* ---------------- 签名工具（与 VolcAssetService 同源算法，仅 scope 不同） ---------------- */

    private static String rfc3986(String s) {
        return java.net.URLEncoder.encode(s == null ? "" : s, StandardCharsets.UTF_8)
                .replace("+", "%20").replace("*", "%2A").replace("%7E", "~");
    }

    private static String sha256hex(String s) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        return hex(md.digest(s.getBytes(StandardCharsets.UTF_8)));
    }

    private static byte[] hmac256(byte[] key, byte[] msg) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return mac.doFinal(msg);
    }

    private static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) {
            sb.append(Character.forDigit((x >> 4) & 0xF, 16)).append(Character.forDigit(x & 0xF, 16));
        }
        return sb.toString();
    }

    private static String brief(String s) {
        if (s == null) {
            return "";
        }
        String t = s.replaceAll("\\s+", " ").trim();
        return t.length() > 300 ? t.substring(0, 300) + "…" : t;
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }

    private static String emptyToNull(String s) {
        return (s == null || s.isBlank()) ? null : s;
    }

    private static String firstNonEmpty(String... vals) {
        for (String v : vals) {
            if (v != null && !v.isBlank()) {
                return v;
            }
        }
        return "";
    }
}
