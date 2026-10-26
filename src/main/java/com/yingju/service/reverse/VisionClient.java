package com.yingju.service.reverse;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yingju.entity.ModelProvider;
import com.yingju.entity.ThirdPartyCallLog;
import com.yingju.mapper.ModelProviderMapper;
import com.yingju.mapper.ThirdPartyCallLogMapper;
import com.yingju.util.Secure;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * [B6] 视觉理解客户端：把抽好的帧图喂给多模态模型，产出结构化「剧本/资产/分镜/提示词」JSON。
 *
 * <p><b>为什么单独写而不复用 {@code ModelGatewayService.invokeChat}：</b>
 * 后者只支持纯文本 prompt（{@code messages:[{role:user,content:"..."}]}）。
 * 多模态需要 {@code content:[{type:text},{type:image_url,image_url:{url:data-uri}}]}，
 * 报文结构不同，强行塞进去会把 chat 主链路搞脏。
 *
 * <p><b>模型选择（2026-10-10 实测结论）：</b>
 * 库中 {@code model_catalog} 的 6 个 vision 模型在 Ark 上**全部 404**（无视觉权限，纯属抄文档抄来的）。
 * 唯一实测可用的视觉通道是 **8api 的 qwen3.8-max**（{@code prompt_tokens_details.image_tokens} 有值
 * 即证明图真被读）。故按「配置的兜底模型名 → catalog 里带 vision 的可用模型」取模型名，
 * 供应商按「配置 ID → apiUrl 含 8api → 首个有 key 的 active」三级取。
 */
@Component
public class VisionClient {

    private static final Logger log = LoggerFactory.getLogger(VisionClient.class);
    /** [v172] 图片路径超时（实测 6 帧约 20~45s，300s 余量充足） */
    private static final int TIMEOUT_SEC = 300;
    /**
     * [v172] 原生视频路径超时。
     * <p><b>为什么从 300s 提到 480s</b>：实测成功案例耗时波动极大（同一条 96s 视频，
     * 三次探测分别 85s / 19s / 45s，历史上还有 152s / 202s / 212s），300s 太贴边
     * → 长视频或上游排队时会被判「request timed out」而失败（库中 5 条此类记录）。
     */
    private static final int VIDEO_TIMEOUT_SEC = 480;
    /**
     * [v172] 图片路径最大尝试次数（含首次）。
     * <p><b>为什么必须重试（2026-10-14 实测结论）</b>：上游 8api 网关在**大请求**下会
     * 间歇性返回 502 {@code bad_response_status_code} —— 同一条 96s 视频多次探测中
     * 多数 200、偶发 502，而纯文本小请求同刻稳定 200 → 属**上游网关波动**，非配置错误。
     * 旧实现只发一次请求：一次抖动就让整个拆解任务失败、用户白等几分钟还得手动重来。
     */
    private static final int IMAGE_ATTEMPTS = 3;
    /** [v172] 原生视频路径最大尝试次数（单次尝试很贵，只补一次） */
    private static final int VIDEO_ATTEMPTS = 2;
    /** [v172] 重试退避基数（指数退避：2s / 4s） */
    private static final long RETRY_BASE_MS = 2000L;
    /** [B6-fix] 请求体落库上限：与 ModelGatewayService.LOG_BODY_LIMIT 同口径（200KB） */
    private static final int LOG_BODY_LIMIT = 200_000;
    /** [B6-fix] 响应体落库上限 */
    private static final int LOG_RESP_LIMIT = 200_000;

    private final ObjectMapper om = new ObjectMapper();
    private final ModelProviderMapper providerMapper;
    /** [B6-fix] 补三方调用日志：视觉理解此前是本项目**唯一不写 third_party_call_logs** 的出站调用 */
    private final ThirdPartyCallLogMapper callLogMapper;

    /** 兜底模型名（catalog 无可用视觉模型时用它，实测 qwen3.8-max 支持图片输入） */
    private final String fallbackModel;
    /** 兜底供应商 ID（空则自动挑 8api） */
    private final String fallbackProviderId;

    public VisionClient(ModelProviderMapper providerMapper,
                        ThirdPartyCallLogMapper callLogMapper,
                        @Value("${yingju.reverse.vision-model:qwen3.8-max}") String fallbackModel,
                        @Value("${yingju.reverse.vision-provider-id:}") String fallbackProviderId) {
        this.providerMapper = providerMapper;
        this.callLogMapper = callLogMapper;
        this.fallbackModel = fallbackModel;
        this.fallbackProviderId = fallbackProviderId == null ? "" : fallbackProviderId;
        log.info("[B6] VisionClient 就绪 model={} providerId={}", this.fallbackModel,
                this.fallbackProviderId.isBlank() ? "(auto)" : this.fallbackProviderId);
    }

    public record VisionResult(boolean ok, String content, Integer promptTokens,
                               Integer imageTokens, Integer totalTokens, String error) {
    }

    /**
     * 调多模态模型。
     *
     * @param provider       已选定的供应商（须有 apiUrl + apiKey）
     * @param modelName      上游模型名
     * @param frames         按时间顺序的帧图（本地路径）
     * @param perFrameLabel  与 frames 等长的帧标签（如「第 3 秒」）
     * @param instruction    文本指令（含 JSON schema 说明）
     */
    public VisionResult invoke(ModelProvider provider, String modelName,
                               List<Path> frames, List<String> perFrameLabel,
                               String instruction) {
        return invoke(provider, modelName, frames, perFrameLabel, instruction, null, "");
    }

    /**
     * 调多模态模型（带 userId/taskId，用于写三方调用日志）。
     *
     * @param userId 触发本次调用的用户（可为 null → 日志记空串）
     * @param taskId 视频拆解任务 id（可为 null）
     */
    public VisionResult invoke(ModelProvider provider, String modelName,
                               List<Path> frames, List<String> perFrameLabel,
                               String instruction, String userId, String taskId) {
        if (provider == null) {
            return new VisionResult(false, null, null, null, null, "未找到可用的视觉模型供应商");
        }
        String base = nz(provider.getApiUrl()).replaceAll("/+$", "").replaceAll("(?i)/chat/completions$", "");
        String endpoint = base + "/chat/completions";
        /* [B6-fix] 日志用：图片字节数统计 + 图片占位符（**base64 绝不落库**，见 logCall 注释） */
        List<Map<String, String>> frameLog = new ArrayList<>();
        long t0 = System.currentTimeMillis();
        try {
            List<Map<String, Object>> content = new ArrayList<>();
            for (int i = 0; i < frames.size(); i++) {
                Path f = frames.get(i);
                if (!Files.isRegularFile(f)) {
                    continue;
                }
                String label = i < perFrameLabel.size() ? perFrameLabel.get(i) : ("第 " + (i + 1) + " 帧");
                content.add(Map.of("type", "text", "text", "【" + label + "】"));
                byte[] raw = Files.readAllBytes(f);
                String b64 = Base64.getEncoder().encodeToString(raw);
                content.add(Map.of("type", "image_url",
                        "image_url", Map.of("url", "data:image/jpeg;base64," + b64)));
                frameLog.add(Map.of("label", label, "bytes", String.valueOf(raw.length)));
            }
            content.add(Map.of("type", "text", "text", instruction));

            Map<String, Object> body = new LinkedHashMap<>();
            body.put("model", modelName);
            body.put("messages", List.of(Map.of("role", "user", "content", content)));
            body.put("max_tokens", 8000);
            body.put("temperature", 0.3);
            body.put("stream", false);

            String bodyJson = om.writeValueAsString(body);
            HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).build();

            /* [v172] 带重试的请求循环：上游大请求偶发 502 / 超时 / 网络抖动时自动补发。
               只有「可重试错误」才重试（402/429/5xx/超时/网络异常）；4xx 参数类错误直接返回。 */
            VisionResult last = null;
            for (int attempt = 1; attempt <= IMAGE_ATTEMPTS; attempt++) {
                long a0 = System.currentTimeMillis();
                try {
                    HttpRequest req = HttpRequest.newBuilder(URI.create(endpoint))
                            .timeout(Duration.ofSeconds(TIMEOUT_SEC))
                            .header("Content-Type", "application/json")
                            .header("Authorization", "Bearer " + nz(provider.getApiKey()))
                            .POST(HttpRequest.BodyPublishers.ofString(bodyJson, StandardCharsets.UTF_8))
                            .build();
                    HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                    int ms = (int) (System.currentTimeMillis() - a0);
                    String text = res.body() == null ? "" : res.body();
                    if (res.statusCode() < 200 || res.statusCode() >= 300) {
                        String err = "视觉模型 HTTP " + res.statusCode() + "：" + brief(text);
                        log.warn("[B6] 视觉模型失败 HTTP {} ({}ms) attempt={}/{}: {}",
                                res.statusCode(), ms, attempt, IMAGE_ATTEMPTS, brief(text));
                        /* 只记最终结果，避免重试把日志表刷满（中间尝试仅打 log） */
                        last = new VisionResult(false, null, null, null, null, err);
                        if (attempt < IMAGE_ATTEMPTS && isRetryableStatus(res.statusCode(), text)) {
                            sleepBackoff(attempt, "图片路径", taskId, res.statusCode());
                            continue;
                        }
                        logCall(userId, taskId, provider, modelName, endpoint, frameLog, instruction,
                                res.statusCode(), text, err, ms);
                        return last;
                    }
                    JsonNode data = om.readTree(text);
                    JsonNode choices = data.get("choices");
                    if (choices == null || !choices.isArray() || choices.isEmpty()) {
                        logCall(userId, taskId, provider, modelName, endpoint, frameLog, instruction,
                                res.statusCode(), text, "视觉模型返回无 choices", ms);
                        return new VisionResult(false, null, null, null, null, "视觉模型返回无 choices：" + brief(text));
                    }
                    String out = choices.get(0).path("message").path("content").asText("");
                    JsonNode usage = data.path("usage");
                    int pt = usage.path("prompt_tokens").asInt(0);
                    int it = usage.path("prompt_tokens_details").path("image_tokens").asInt(0);
                    int tt = usage.path("total_tokens").asInt(0);
                    log.info("[B6] 视觉模型完成 {}ms prompt={} image={} total={} attempt={}/{}",
                            ms, pt, it, tt, attempt, IMAGE_ATTEMPTS);
                    String err = out.isBlank() ? "视觉模型返回空内容" : "";
                    logCall(userId, taskId, provider, modelName, endpoint, frameLog, instruction,
                            res.statusCode(), text, err, (int) (System.currentTimeMillis() - t0));
                    if (out.isBlank()) {
                        return new VisionResult(false, null, pt, it, tt, "视觉模型返回空内容");
                    }
                    return new VisionResult(true, out, pt, it, tt, null);
                } catch (Exception e) {
                    int ms = (int) (System.currentTimeMillis() - a0);
                    String err = "视觉模型调用异常：" + describeErr(e);
                    log.warn("[B6] 视觉模型异常 attempt={}/{} ({}ms): {}", attempt, IMAGE_ATTEMPTS, ms, e.toString());
                    last = new VisionResult(false, null, null, null, null, err);
                    if (attempt < IMAGE_ATTEMPTS && isRetryableException(e)) {
                        sleepBackoff(attempt, "图片路径", taskId, null);
                        continue;
                    }
                    logCall(userId, taskId, provider, modelName, endpoint, frameLog, instruction,
                            null, null, err, (int) (System.currentTimeMillis() - t0));
                    return last;
                }
            }
            /* 理论上不可达（循环内必 return），兜底返回最后一次结果 */
            return last != null ? last
                    : new VisionResult(false, null, null, null, null, "视觉模型调用失败（未知原因）");
        } catch (Exception e) {
            log.warn("[B6] 视觉模型异常: {}", e.toString());
            logCall(userId, taskId, provider, modelName, endpoint, frameLog, instruction,
                    null, null, "视觉模型调用异常：" + e.getMessage(),
                    (int) (System.currentTimeMillis() - t0));
            return new VisionResult(false, null, null, null, null, "视觉模型调用异常：" + e.getMessage());
        }
    }

    /**
     * [v172] 判断 HTTP 状态是否值得重试。
     * <p>重试集合：402（上游余额/配额瞬时问题）、408、425、429（限流）、5xx（含本次踩到 502）。
     * 4xx 参数类错误（400/401/403/404/422）重试没有意义，直接失败更快暴露问题。
     */
    private static boolean isRetryableStatus(int status, String body) {
        if (status == 402 || status == 408 || status == 425 || status == 429) {
            return true;
        }
        if (status >= 500 && status <= 599) {
            return true;
        }
        /* 上游把「无可用渠道」这类临时态包在 400 里时也值得再试一次 */
        String b = body == null ? "" : body.toLowerCase();
        return b.contains("no available channel") || b.contains("rate limit")
                || b.contains("overloaded") || b.contains("upstream");
    }

    /** [v172] 判断异常是否值得重试：超时 / 连接中断 / DNS 抖动等网络类异常 */
    private static boolean isRetryableException(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof java.net.http.HttpTimeoutException
                    || t instanceof java.net.ConnectException
                    || t instanceof java.net.SocketException
                    || t instanceof java.io.IOException) {
                return true;
            }
        }
        return false;
    }

    /** [v172] 指数退避（2s / 4s），并把「准备重试」写进日志便于排查 */
    private static void sleepBackoff(int attempt, String path, String taskId, Integer status) {
        long wait = RETRY_BASE_MS * (1L << (attempt - 1));
        log.warn("[v172] {} 第 {} 次尝试失败（HTTP {}），{}ms 后重试 task={}",
                path, attempt, status == null ? "网络异常" : status, wait, taskId);
        try {
            Thread.sleep(wait);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * [B6-fix] 补写三方调用日志 —— 视频拆解的视觉理解此前是**唯一不写
     * {@code third_party_call_logs} 的出站调用**（自己 new HttpClient，没走 ModelGatewayService），
     * 导致后台「请求日志」页看不到拆解用了哪个模型、耗时多久、返回了什么。
     *
     * <p><b>⚠️ base64 图片绝不落库</b>：6 帧 jpeg 的 base64 可达数百 KB，
     * {@code request_params} 是 MySQL JSON 字段，塞进去会把日志表撑爆。
     * 故这里只把每帧记成 {@code {"label":"第 3 秒","bytes":"48723"}}（**纯体积统计**），
     * text 指令原样保留，并在 {@code image_frames} 列记录帧数。
     */
    private void logCall(String userId, String taskId, ModelProvider provider, String modelName,
                         String endpoint, List<Map<String, String>> frameLog, String instruction,
                         Integer statusCode, String respBody, String error, int durationMs) {
        try {
            Map<String, Object> params = new LinkedHashMap<>();
            params.put("model", modelName);
            params.put("image_frames", frameLog.size());
            /* ⚠️ 只存「占位 + 字节数」，不存 data:image/jpeg;base64,... 原文 */
            params.put("images", frameLog.isEmpty() ? List.of() : frameLog);
            params.put("instruction", instruction);
            params.put("max_tokens", 8000);
            params.put("temperature", 0.3);

            ThirdPartyCallLog l = new ThirdPartyCallLog();
            l.setId(Secure.uuid());
            l.setUserId(userId == null ? "" : userId);
            l.setNodeName("视频拆解-视觉理解");
            l.setProviderName(nz(provider.getName()));
            l.setModelCode(modelName);
            l.setUpstreamModel(modelName);
            l.setEndpoint(endpoint);
            l.setMethod("POST");
            String reqJson = om.writeValueAsString(params);
            l.setRequestParams(reqJson.length() > LOG_BODY_LIMIT ? reqJson.substring(0, LOG_BODY_LIMIT) : reqJson);
            l.setStatusCode(statusCode);
            l.setResponseBody(respBody == null ? ""
                    : (respBody.length() > LOG_RESP_LIMIT ? respBody.substring(0, LOG_RESP_LIMIT) : respBody));
            l.setError(error == null ? "" : (error.length() > 500 ? error.substring(0, 500) : error));
            l.setTaskId(taskId == null ? "" : taskId);
            l.setDurationMs(durationMs);
            l.setCreatedAt(new Date());
            l.setImageFrames(frameLog.size());
            callLogMapper.insert(l);
        } catch (Exception e) {
            /* 日志失败绝不影响主流程（与 ModelGatewayService.logThirdParty 同策略） */
            log.error("write third_party_call_log failed (video-reverse vision): reason={}", e.getMessage(), e);
        }
    }

    /**
     * [v157] 原生视频理解：把**整条视频**直接喂给多模态模型。
     *
     * <p><b>为什么加这个方法（2026-10-12 实测结论）：</b>通道本来就支持原生视频——
     * 8api {@code qwen3.8-max} 收 {@code content:[{type:"video_url",video_url:{url:"...mp4"}}]}
     * 返回 200 且 {@code usage.prompt_tokens_details.video_tokens} 有值。
     * 同一条 14s 视频 A/B：原生视频拆出 8 个分镜、时间码精确对上剪辑点；
     * 抽帧 6 张只拆出 6 个、时间码全挤在前 6 秒（帧被标成「第 N 秒」，模型只能顺着标签编）。
     * → **抽帧是「实现选择」，不是「能力限制」**。
     *
     * <p><b>与抽帧的分工：</b>本方法用于主路径；抽帧（{@link #invoke}）保留作兜底——
     * 当存储不可公网访问、视频过大、或原生视频调用失败时回退。
     *
     * @param videoArg 视频引用：公网 http(s) URL（首选）或 {@code data:video/mp4;base64,...} 内联
     */
    public VisionResult invokeVideo(ModelProvider provider, String modelName, String videoArg,
                                    String instruction, String userId, String taskId) {
        if (provider == null) {
            return new VisionResult(false, null, null, null, null, "未找到可用的视觉模型供应商");
        }
        if (videoArg == null || videoArg.isBlank()) {
            return new VisionResult(false, null, null, null, null, "缺少视频引用");
        }
        String base = nz(provider.getApiUrl()).replaceAll("/+$", "").replaceAll("(?i)/chat/completions$", "");
        String endpoint = base + "/chat/completions";
        long t0 = System.currentTimeMillis();
        /* [v157] 日志占位：data URI 的 base64 绝不上报（可达数十 MB），只记体积 */
        long videoBytes = 0;
        String videoLog;
        if (videoArg.startsWith("data:")) {
            videoBytes = (long) (videoArg.length() * 3L / 4L);
            videoLog = "inline-base64";
        } else {
            videoLog = videoArg;
        }
        try {
            List<Map<String, Object>> content = new ArrayList<>();
            content.add(Map.of("type", "text", "text", "【完整视频（含画面与声音）】"));
            content.add(Map.of("type", "video_url", "video_url", Map.of("url", videoArg)));
            content.add(Map.of("type", "text", "text", instruction));

            Map<String, Object> body = new LinkedHashMap<>();
            body.put("model", modelName);
            body.put("messages", List.of(Map.of("role", "user", "content", content)));
            body.put("max_tokens", 8000);
            body.put("temperature", 0.3);
            body.put("stream", false);

            String bodyJson = om.writeValueAsString(body);
            HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).build();

            /* [v172] 原生视频带重试：单次尝试很贵（几十秒~几分钟），故只补一次，
               且**仅对可重试错误**（502/503/504/超时/网络）重试；超时上限提到 VIDEO_TIMEOUT_SEC。 */
            VisionResult last = null;
            for (int attempt = 1; attempt <= VIDEO_ATTEMPTS; attempt++) {
                long a0 = System.currentTimeMillis();
                try {
                    HttpRequest req = HttpRequest.newBuilder(URI.create(endpoint))
                            .timeout(Duration.ofSeconds(VIDEO_TIMEOUT_SEC))
                            .header("Content-Type", "application/json")
                            .header("Authorization", "Bearer " + nz(provider.getApiKey()))
                            .POST(HttpRequest.BodyPublishers.ofString(bodyJson, StandardCharsets.UTF_8))
                            .build();
                    HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                    int ms = (int) (System.currentTimeMillis() - a0);
                    String text = res.body() == null ? "" : res.body();
                    if (res.statusCode() < 200 || res.statusCode() >= 300) {
                        String err = "原生视频理解 HTTP " + res.statusCode() + "：" + brief(text);
                        log.warn("[B6] 原生视频理解失败 HTTP {} ({}ms) attempt={}/{}: {}",
                                res.statusCode(), ms, attempt, VIDEO_ATTEMPTS, brief(text));
                        last = new VisionResult(false, null, null, null, null, err);
                        if (attempt < VIDEO_ATTEMPTS && isRetryableStatus(res.statusCode(), text)) {
                            sleepBackoff(attempt, "原生视频路径", taskId, res.statusCode());
                            continue;
                        }
                        logVideoCall(userId, taskId, provider, modelName, endpoint, videoLog, videoBytes,
                                instruction, res.statusCode(), text, err, ms);
                        return last;
                    }
                    JsonNode data = om.readTree(text);
                    JsonNode choices = data.get("choices");
                    if (choices == null || !choices.isArray() || choices.isEmpty()) {
                        logVideoCall(userId, taskId, provider, modelName, endpoint, videoLog, videoBytes,
                                instruction, res.statusCode(), text, "原生视频理解返回无 choices", ms);
                        return new VisionResult(false, null, null, null, null, "原生视频理解返回无 choices：" + brief(text));
                    }
                    String out = choices.get(0).path("message").path("content").asText("");
                    JsonNode usage = data.path("usage");
                    int pt = usage.path("prompt_tokens").asInt(0);
                    /* 原生视频模式下 token 记在 video_tokens（不是 image_tokens），一并透出便于核对 */
                    int it = usage.path("prompt_tokens_details").path("video_tokens").asInt(0);
                    int tt = usage.path("total_tokens").asInt(0);
                    log.info("[B6] 原生视频理解完成 {}ms prompt={} video={} total={} attempt={}/{}",
                            ms, pt, it, tt, attempt, VIDEO_ATTEMPTS);
                    String err = out.isBlank() ? "原生视频理解返回空内容" : "";
                    logVideoCall(userId, taskId, provider, modelName, endpoint, videoLog, videoBytes,
                            instruction, res.statusCode(), text, err, (int) (System.currentTimeMillis() - t0));
                    if (out.isBlank()) {
                        return new VisionResult(false, null, pt, it, tt, "原生视频理解返回空内容");
                    }
                    return new VisionResult(true, out, pt, it, tt, null);
                } catch (Exception e) {
                    int ms = (int) (System.currentTimeMillis() - a0);
                    String err = "原生视频理解调用异常：" + describeErr(e);
                    log.warn("[B6] 原生视频理解异常 attempt={}/{} ({}ms): {}",
                            attempt, VIDEO_ATTEMPTS, ms, e.toString());
                    last = new VisionResult(false, null, null, null, null, err);
                    if (attempt < VIDEO_ATTEMPTS && isRetryableException(e)) {
                        sleepBackoff(attempt, "原生视频路径", taskId, null);
                        continue;
                    }
                    logVideoCall(userId, taskId, provider, modelName, endpoint, videoLog, videoBytes,
                            instruction, null, null, err, (int) (System.currentTimeMillis() - t0));
                    return last;
                }
            }
            return last != null ? last
                    : new VisionResult(false, null, null, null, null, "原生视频理解失败（未知原因）");
        } catch (Exception e) {
            log.warn("[B6] 原生视频理解异常: {}", e.toString());
            logVideoCall(userId, taskId, provider, modelName, endpoint, videoLog, videoBytes,
                    instruction, null, null, "原生视频理解调用异常：" + describeErr(e),
                    (int) (System.currentTimeMillis() - t0));
            return new VisionResult(false, null, null, null, null, "原生视频理解调用异常：" + describeErr(e));
        }
    }

    /**
     * [v157] 原生视频调用的三方日志。
     *
     * <p>⚠️ 与 {@link #logCall} 的关键差别：这里**不能把 videoArg 原样写进 request_params**——
     * 内联 base64 可达数十 MB，会把 MySQL JSON 字段撑爆（与「base64 图绝不落库」同一条铁律）。
     * 故只记 {@code video_url}（http 外链）或 {@code inline-base64}+字节数。
     * {@code image_frames} 记 0（本次没有帧）。
     */
    private void logVideoCall(String userId, String taskId, ModelProvider provider, String modelName,
                              String endpoint, String videoLog, long videoBytes, String instruction,
                              Integer statusCode, String respBody, String error, int durationMs) {
        try {
            Map<String, Object> params = new LinkedHashMap<>();
            params.put("model", modelName);
            params.put("image_frames", 0);
            params.put("video_url", videoLog);
            params.put("video_bytes", String.valueOf(videoBytes));
            params.put("instruction", instruction);
            params.put("max_tokens", 8000);
            params.put("temperature", 0.3);

            ThirdPartyCallLog l = new ThirdPartyCallLog();
            l.setId(Secure.uuid());
            l.setUserId(userId == null ? "" : userId);
            l.setNodeName("视频拆解-原生视频理解");
            l.setProviderName(nz(provider.getName()));
            l.setModelCode(modelName);
            l.setUpstreamModel(modelName);
            l.setEndpoint(endpoint);
            l.setMethod("POST");
            String reqJson = om.writeValueAsString(params);
            l.setRequestParams(reqJson.length() > LOG_BODY_LIMIT ? reqJson.substring(0, LOG_BODY_LIMIT) : reqJson);
            l.setStatusCode(statusCode);
            l.setResponseBody(respBody == null ? ""
                    : (respBody.length() > LOG_RESP_LIMIT ? respBody.substring(0, LOG_RESP_LIMIT) : respBody));
            l.setError(error == null ? "" : (error.length() > 500 ? error.substring(0, 500) : error));
            l.setTaskId(taskId == null ? "" : taskId);
            l.setDurationMs(durationMs);
            l.setCreatedAt(new Date());
            l.setImageFrames(0);
            callLogMapper.insert(l);
        } catch (Exception e) {
            log.error("write third_party_call_log failed (video-reverse native): reason={}", e.getMessage(), e);
        }
    }

    /**
     * 异常文本化。
     * ⚠️ 连接类异常（ConnectException/HttpTimeoutException）的 {@code getMessage()} 常为 null，
     * 直接拼进用户可见错误里会变成「...异常：null」，故退回 {@code toString()}。
     */
    public static String describeErr(Throwable e) {
        if (e == null) {
            return "未知错误";
        }
        String m = e.getMessage();
        if (m == null || m.isBlank()) {
            m = e.toString();
        }
        return m.length() > 300 ? m.substring(0, 300) + "…" : m;
    }

    /**
     * 选一个可用于视觉的供应商。
     * ⚠️ [B6-fix] 8api 的 key 是**按分组绑定**的：「智数云视频」的 key 在「国产视频生成」分组下，
     * 该分组没有 qwen3.8-max 渠道（503 model_not_found）。只有 type=llm 的「智数云」key 能调通。
     * 因此顺序必须是：① 显式配置 id → ② type=llm 且 apiUrl 含 8api 的 → ③ 任意含 8api 的
     * → ④ 任意 type=llm 且有 key 的 → ⑤ 第一个有 key 的 active。
     */
    public ModelProvider pickProvider() {
        List<ModelProvider> actives = providerMapper.selectList(
                new LambdaQueryWrapper<ModelProvider>().eq(ModelProvider::getStatus, "active"));
        if (actives == null || actives.isEmpty()) {
            return null;
        }
        if (!fallbackProviderId.isBlank()) {
            for (ModelProvider p : actives) {
                if (fallbackProviderId.equals(p.getId())) {
                    return p;
                }
            }
        }
        /* ② 8api + llm 类型（视觉模型挂在 llm 分组，视频/图像分组的 key 调不通） */
        for (ModelProvider p : actives) {
            if (nz(p.getApiUrl()).contains("8api.ai") && isLlm(p) && !nz(p.getApiKey()).isBlank()) {
                return p;
            }
        }
        /* ③ 任意 8api */
        for (ModelProvider p : actives) {
            if (nz(p.getApiUrl()).contains("8api.ai")) {
                return p;
            }
        }
        /* ④ 任意 llm 且有 key */
        for (ModelProvider p : actives) {
            if (isLlm(p) && !nz(p.getApiKey()).isBlank()) {
                return p;
            }
        }
        /* ⑤ 第一个有 key 的 */
        for (ModelProvider p : actives) {
            if (!nz(p.getApiKey()).isBlank()) {
                return p;
            }
        }
        return actives.get(0);
    }

    /** provider.type 是否为 llm（大小写不敏感，兼容 null） */
    private static boolean isLlm(ModelProvider p) {
        return "llm".equalsIgnoreCase(nz(p.getType()));
    }

    /** 兜底模型名（供上层拼装请求） */
    public String fallbackModelName() {
        return fallbackModel;
    }

    private static String brief(String s) {
        if (s == null) {
            return "";
        }
        String t = s.replaceAll("\\s+", " ").trim();
        return t.length() > 400 ? t.substring(0, 400) + "…" : t;
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }
}
