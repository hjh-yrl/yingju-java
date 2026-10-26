package com.yingju.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yingju.common.ApiException;
import com.yingju.entity.ThirdPartyCallLog;
import com.yingju.mapper.ThirdPartyCallLogMapper;
import com.yingju.storage.StorageService;
import com.yingju.util.FfmpegRunner;   // [v236] ffmpeg 子进程工具（防输出流死锁）
import com.yingju.util.Secure;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.File;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * [v236] 火山 AI MediaKit「语音转字幕（ASR）」服务。
 *
 * <p><b>用户诉求（原话）：</b>「用火山的这个 AI MediaKit 做转换……要求这个 key 能管理员后台配置
 * ……调用的时候，后台要有请求日志」；「我上传一段参考视频，在视频复刻的模式下，我点击提取提示词，
 * <b>自动能分离参考视频的音频</b>去掉这个 AI MediaKit 的提交语音转字幕（ASR）任务 API 的接口」。
 *
 * <p><b>为什么先分离音频再提交：</b>
 * <ul>
 *   <li>体积：12MB 视频 → 202KB mp3，上传与解析都快得多（实测抽音频仅 0.98s，ASR 完成 9s vs 12s）</li>
 *   <li>ASR 只需要声音，视频流纯属浪费带宽</li>
 *   <li>{@code audio_url} 与 {@code video_url} 两条路的返回结构完全一致（已实测），切换风险为零</li>
 * </ul>
 *
 * <p><b>官方接口契约（2026-10-22 用真实 key 逐个探测确认，勿凭记忆改）：</b>
 * <ul>
 *   <li>提交：{@code POST /api/v1/tools/asr-subtitles}，body {@code {audio_url | video_url}}，
 *       返回 {@code {success, task_id, request_id}}</li>
 *   <li>查询：{@code GET /api/v1/tasks/{task_id}} —— ⚠️ <b>不是</b>
 *       {@code /tools/asr-subtitles/{task_id}}（后者返回 {@code Not Found}，已实测）</li>
 *   <li>查询响应：{@code {success, task_id, task_type, status, result:{duration, subtitles:[...]}}}
 *       <ul>
 *         <li>{@code status}：{@code running} → {@code completed}；失败为 {@code failed}</li>
 *         <li>每条字幕字段 {@code subtitle_text} / {@code start_time} / {@code end_time}，
 *             <b>时间是秒</b>（浮点），不是毫秒</li>
 *       </ul>
 *   </li>
 *   <li>鉴权：{@code Authorization: Bearer {MediaKit API Key}}（AKLT 开头），
 *       与方舟 Ark 的 AK/SK V4 签名<b>不是</b>同一套凭据</li>
 * </ul>
 */
@Slf4j
@Service
public class MediaKitAsrService {

    /** 火山 AI MediaKit 服务端点（北京区）。 */
    private static final String BASE = "https://mediakit.cn-beijing.volces.com/api/v1";

    /** 日志表里的业务节点名，后台「第三方调用日志」按此筛选。 */
    private static final String NODE_NAME = "ASR语音转字幕";

    /** [v236-fix] 响应体落库上限：终态轮询会带回 subtitles 全文（十几段也才几 KB），
        这里给到 8000 足够完整留存，同时防极端长视频把单行撑爆。 */
    private static final int RESP_BODY_MAX = 8000;

    private final SysConfigService sysConfig;
    private final ThirdPartyCallLogMapper logMapper;
    private final StorageService storage;
    private final ObjectMapper om = new ObjectMapper();

    /** 与成片合成共用同一套 ffmpeg 二进制（缺省 ./ffmpeg/bin/ffmpeg.exe）。 */
    @Value("${yingju.render.ffmpeg-bin:./ffmpeg/bin/ffmpeg.exe}")
    private String ffmpegBin;

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    public MediaKitAsrService(SysConfigService sysConfig, ThirdPartyCallLogMapper logMapper,
                              StorageService storage) {
        this.sysConfig = sysConfig;
        this.logMapper = logMapper;
        this.storage = storage;
    }

    /** 一段字幕。{@code start}/{@code end} 单位秒。 */
    public record Segment(double start, double end, String text) {
    }

    /** 转写结果：带时间戳的分行文本 + 结构化分段 + 媒体总时长。 */
    public record AsrResult(String text, List<Segment> segments, double durationSec, String taskId,
                            String audioUrl) {
    }

    /**
     * 从参考视频里自动分离音频 → 提交 ASR → 轮询到完成，返回带时间戳的台词。
     *
     * <p>同步阻塞：整个方法会等到任务完成或超时。接口层需保证自身超时大于
     * {@link SysConfigService#mediaKitAsrTimeoutSec()}。
     *
     * @param videoUrl 参考视频的公网 URL
     * @param userId   发起人（写日志用，可为 null）
     */
    public AsrResult transcribeFromVideo(String videoUrl, String userId) {
        requireConfigured();
        if (videoUrl == null || videoUrl.isBlank()) {
            throw new ApiException(400, "缺少参考视频地址");
        }
        /* 第一步：从视频里抽出音频并转存公网（ASR 只需要声音）。
           [v236-修] extractAudio 返回 null = 分离失败，必须回落到 video_url —— 否则 submit 收到 null 直接 NPE。 */
        String audioUrl = extractAudio(videoUrl, userId);
        if (audioUrl == null) {
            log.info("[MEDIAKIT-ASR] 音频分离不可用，回落用 video_url 直接提交");
            String taskId = submit(videoUrl, false, userId);
            AsrResult r = poll(taskId, userId);
            return new AsrResult(r.text(), r.segments(), r.durationSec(), r.taskId(), null);
        }
        /* 第二步：用 audio_url 提交并轮询 */
        String taskId = submit(audioUrl, true, userId);
        AsrResult r = poll(taskId, userId);
        return new AsrResult(r.text(), r.segments(), r.durationSec(), r.taskId(), audioUrl);
    }

    /** 前置校验：未配 key 或未启用时直接拦下，不出网。 */
    private void requireConfigured() {
        if (sysConfig.mediaKitAsrApiKey().isEmpty()) {
            throw new ApiException(400,
                    "未配置 MediaKit API Key，请在后台「系统管理 → 系统配置 → 火山语音转字幕」中填写");
        }
        if (!sysConfig.mediaKitAsrEnabled()) {
            throw new ApiException(400, "语音转字幕功能未启用（后台系统配置 mediakit.asr.enabled 填 1 开启）");
        }
    }

    // ---------------- 第零步：分离音频 ----------------

    /**
     * ffmpeg 直接从 HTTP URL 抽音频（不落地原视频），转 mp3 后上传到存储，返回公网 URL。
     *
     * <p>【失败降级】ffmpeg 不可用（如本机未装）或抽取失败时，<b>返回 null 而不是抛异常</b>，
     * 由调用方回落到「直接提交 video_url」的旧路径。理由是：
     * ASR 本身能处理视频，分离音频只是提速手段，不该因为一个优化项把主功能弄挂。
     */
    private String extractAudio(String videoUrl, String userId) {
        Path tmpDir = null;
        long t0 = System.currentTimeMillis();
        try {
            tmpDir = Files.createTempDirectory("yingju-asr-");
            File out = tmpDir.resolve("audio.mp3").toFile();
            /* -vn 丢视频流；单声道 16k 足够语音识别，体积更小 */
            FfmpegRunner.Result r = FfmpegRunner.run(ffmpegBin, List.of(
                    "-y", "-i", videoUrl,
                    "-vn", "-ac", "1", "-ar", "16000",
                    "-acodec", "libmp3lame", "-q:a", "4", out.getAbsolutePath()), 120);
            if (!r.ok() || !out.exists() || out.length() == 0) {
                throw new IllegalStateException("ffmpeg 退出码 " + r.exitCode()
                        + " out=" + (out.exists() ? out.length() + "B" : "缺失")
                        + " log=" + truncate(r.output(), 300));
            }

            String path = "audios/asr/" + Secure.uuid() + "_asr.mp3";
            String url = storage.put(path, Files.readAllBytes(out.toPath()), "audio/mpeg");
            int ms = (int) (System.currentTimeMillis() - t0);
            writeLog(userId, "ffmpeg://extract-audio", "LOCAL", "POST",
                    "{\"video_url\":\"" + truncate(videoUrl, 300) + "\",\"size\":" + out.length() + "}",
                    200, "{\"ok\":true,\"size\":" + out.length() + ",\"audio_url\":\"" + truncate(url, 300) + "\"}",
                    null, ms, "");
            log.info("[MEDIAKIT-ASR] 音频分离完成 {}({}KB) → {} 耗时 {}ms",
                    videoUrl, out.length() / 1024, url, ms);
            return url;
        } catch (Exception e) {
            /* 降级：记一条日志便于排查，但返回 null 让上层走 video_url */
            writeLog(userId, "ffmpeg://extract-audio", "LOCAL", "POST",
                    "{\"video_url\":\"" + truncate(videoUrl, 300) + "\"}",
                    0, null, "音频分离失败（回落 video_url）：" + e,
                    (int) (System.currentTimeMillis() - t0), "");
            log.warn("[MEDIAKIT-ASR] 音频分离失败，回落用 video_url 提交：{}", e.toString());
            return null;
        } finally {
            deleteQuietly(tmpDir);
        }
    }

    // ---------------- 第一步：提交任务 ----------------

    /** @param asAudio true 用 {@code audio_url}，false 用 {@code video_url} */
    private String submit(String mediaUrl, boolean asAudio, String userId) {
        long t0 = System.currentTimeMillis();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put(asAudio ? "audio_url" : "video_url", mediaUrl.trim());
        String lang = sysConfig.mediaKitAsrLanguage();
        if (!lang.isEmpty()) {
            /* 显式指定语种：官方文档提示自动探测对短音频容易误判（如把粤语判成英文） */
            body.put("language", lang);
        }
        String bodyJson;
        try {
            bodyJson = om.writeValueAsString(body);
        } catch (Exception e) {
            throw new ApiException(500, "构造请求失败：" + e.getMessage());
        }

        String endpoint = BASE + "/tools/asr-subtitles";
        HttpResponse<String> res;
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(endpoint))
                    .timeout(Duration.ofSeconds(60))
                    .header("Authorization", "Bearer " + sysConfig.mediaKitAsrApiKey())
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(bodyJson, StandardCharsets.UTF_8))
                    .build();
            res = http.send(req, BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (Exception e) {
            writeLog(userId, endpoint, "volc-mediakit", "POST", bodyJson, null, null,
                    "提交失败：" + e, elapsed(t0), "");
            throw new ApiException(502, "提交语音转字幕任务失败：" + e.getMessage());
        }

        String respBody = res.body() == null ? "" : res.body();
        JsonNode node = readTree(respBody);
        boolean ok = res.statusCode() >= 200 && res.statusCode() < 300
                && node != null && node.path("success").asBoolean(false);
        String taskId = node == null ? "" : node.path("task_id").asText("");
        /* [v236-fix] 响应体必须落库：提交这步的全部价值就是那串 task_id（后续轮询全靠它），
           之前这里传 null → 日志里只有空的 response_body，等于看不出「提交到底回了什么」。 */
        writeLog(userId, endpoint, "volc-mediakit", "POST", bodyJson, res.statusCode(),
                truncate(respBody, RESP_BODY_MAX), ok ? null : ("提交被拒：" + truncate(respBody, 500)),
                elapsed(t0), taskId);

        if (!ok) {
            throw new ApiException(502, "提交语音转字幕任务失败："
                    + (extractErr(node) != null ? extractErr(node) : truncate(respBody, 200)));
        }
        if (taskId.isEmpty()) {
            throw new ApiException(502, "上游未返回 task_id");
        }
        return taskId;
    }

    // ---------------- 第二步：轮询任务结果 ----------------

    private AsrResult poll(String taskId, String userId) {
        String endpoint = BASE + "/tasks/" + taskId;
        long interval = sysConfig.mediaKitAsrPollIntervalMs();
        long deadline = System.currentTimeMillis() + sysConfig.mediaKitAsrTimeoutSec() * 1000L;
        int round = 0;
        String lastState = null;
        /* [v236-fix] 上一次落库的状态：用来「只在状态变化时写一条」，
           既保证 running→completed 的完整轨迹可见，又不会每 3 秒刷一行同样的 running。 */
        String loggedStatus = null;

        while (System.currentTimeMillis() < deadline) {
            sleepQuietly(interval);
            round++;
            long t0 = System.currentTimeMillis();
            HttpResponse<String> res;
            try {
                HttpRequest req = HttpRequest.newBuilder(URI.create(endpoint))
                        .timeout(Duration.ofSeconds(30))
                        .header("Authorization", "Bearer " + sysConfig.mediaKitAsrApiKey())
                        .GET().build();
                res = http.send(req, BodyHandlers.ofString(StandardCharsets.UTF_8));
            } catch (Exception e) {
                lastState = "轮询异常：" + e;
                writeLog(userId, endpoint, "volc-mediakit", "GET",
                        "{\"round\":" + round + "}", null, null, lastState, elapsed(t0), taskId);
                continue;
            }

            String respBody = res.body() == null ? "" : res.body();
            JsonNode node = readTree(respBody);
            if (node == null || res.statusCode() < 200 || res.statusCode() >= 300) {
                lastState = "HTTP " + res.statusCode() + " " + truncate(respBody, 200);
                writeLog(userId, endpoint, "volc-mediakit", "GET",
                        "{\"round\":" + round + "}", res.statusCode(),
                        truncate(respBody, RESP_BODY_MAX), lastState, elapsed(t0), taskId);
                continue;
            }

            String status = node.path("status").asText("");
            lastState = status;
            boolean terminal = isSuccess(status) || "failed".equals(status);
            /* [v236-fix] 终态必记；非终态但状态变了也记（首次 running、running→其他）。
               响应体一并落库：终态那条就是用户要的「轮询得出的结果」（subtitles 全文）。
               running 阶段只记精简体，避免同一个任务反复存大 JSON。 */
            if (terminal || !status.equals(loggedStatus)) {
                writeLog(userId, endpoint, "volc-mediakit", "GET",
                        "{\"round\":" + round + "}", res.statusCode(),
                        terminal ? truncate(respBody, RESP_BODY_MAX)
                                 : "{\"status\":\"" + truncate(status, 40) + "\"}",
                        "failed".equals(status) ? ("任务失败：" + extractErr(node)) : null,
                        elapsed(t0), taskId);
                loggedStatus = status;
            } else {
                log.debug("[MEDIAKIT-ASR] task={} status={} round={}", taskId, status, round);
            }

            if ("failed".equals(status)) {
                throw new ApiException(502, "语音转字幕失败："
                        + (extractErr(node) != null ? extractErr(node) : "上游未说明原因"));
            }
            if (isSuccess(status)) {
                return parseResult(node, taskId);
            }
        }

        writeLog(userId, endpoint, "volc-mediakit", "GET", "{\"timeout\":true}", 0,
                null, "等待超时（" + sysConfig.mediaKitAsrTimeoutSec() + "s）", 0, taskId);
        throw new ApiException(504, "语音转字幕超时（已等待 " + sysConfig.mediaKitAsrTimeoutSec()
                + " 秒，最后状态：" + (lastState == null ? "未知" : lastState) + "）");
    }

    /** 终态判定：兼容官方文档里 completed 与 success 两种叫法。 */
    private boolean isSuccess(String status) {
        return "completed".equals(status) || "success".equals(status) || "succeeded".equals(status);
    }

    /** 解析 {@code result.subtitles[]}，拼出「带时间戳的分行文本」供提示词使用。 */
    private AsrResult parseResult(JsonNode node, String taskId) {
        JsonNode result = node.path("result");
        double duration = result.path("duration").asDouble(0);
        List<Segment> segs = new ArrayList<>();
        JsonNode arr = result.path("subtitles");
        if (arr.isArray()) {
            for (JsonNode it : arr) {
                String text = it.path("subtitle_text").asText("").trim();
                if (text.isEmpty()) {
                    continue;
                }
                segs.add(new Segment(it.path("start_time").asDouble(0),
                        it.path("end_time").asDouble(0), text));
            }
        }
        StringBuilder sb = new StringBuilder();
        for (Segment s : segs) {
            if (sb.length() > 0) {
                sb.append('\n');
            }
            /* 输出形如「0.3-2.1s：怎么浑身上下干干净净」——
               用户要的正是「多少秒到多少秒说什么台词」。 */
            sb.append(fmtSec(s.start())).append('-').append(fmtSec(s.end())).append("s：").append(s.text());
        }
        log.info("[MEDIAKIT-ASR] 转写完成 task={} 段数={} 媒体时长={}s", taskId, segs.size(), duration);
        return new AsrResult(sb.toString(), segs, duration, taskId, null);
    }

    /** 秒 → 一位小数，去掉无意义的 ".0"（1.0 → 1）。 */
    private String fmtSec(double v) {
        String s = String.format(java.util.Locale.ROOT, "%.1f", v);
        return s.endsWith(".0") ? s.substring(0, s.length() - 2) : s;
    }

    // ---------------- 日志 ----------------

    /**
     * 写第三方请求日志（third_party_call_logs），后台「第三方调用日志」页可直接看。
     *
     * <p>【为什么不脱敏】api_key 走的是 HTTP header，而本方法记录的 {@code requestParams}
     * 只有业务参数（audio_url / video_url / language / round），密钥从未进入该字段，
     * 所以不存在日志泄漏密钥的问题。
     *
     * <p>日志失败绝不影响主流程（方法内吞掉所有异常）。
     */
    private void writeLog(String userId, String endpoint, String provider, String method,
                          String reqParams, Integer statusCode, String responseBody, String error,
                          int durationMs, String taskId) {
        try {
            ThirdPartyCallLog l = new ThirdPartyCallLog();
            l.setId(Secure.uuid());
            l.setUserId(userId);
            l.setNodeName(NODE_NAME);
            l.setProviderName(provider);
            l.setModelCode("asr-subtitles");
            l.setUpstreamModel("mediakit-asr-subtitles");
            l.setEndpoint(endpoint);
            l.setMethod(method);
            l.setRequestParams(reqParams == null ? "{}" : reqParams);
            l.setStatusCode(statusCode == null ? 0 : statusCode);
            /* [v236-fix] 上游原始响应体：提交那步含 task_id/request_id，轮询终态含 subtitles 全文。
               这是排查「到底回了什么」的唯一依据，不允许留空。 */
            l.setResponseBody(responseBody == null ? "" : truncate(responseBody, RESP_BODY_MAX));
            l.setError(error);
            l.setTaskId(taskId == null ? "" : truncate(taskId, 60));
            l.setDurationMs(durationMs);
            l.setCreatedAt(new Date());
            logMapper.insert(l);
        } catch (Exception e) {
            log.warn("[MEDIAKIT-ASR] 写请求日志失败（不影响主流程）：{}", e.toString());
        }
    }

    // ---------------- 工具 ----------------

    private JsonNode readTree(String json) {
        try {
            return om.readTree(json);
        } catch (Exception e) {
            return null;
        }
    }

    /** 取错误信息：官方可能是 {@code error_message} / {@code message} / {@code error} / {@code msg}。 */
    private String extractErr(JsonNode node) {
        if (node == null) {
            return null;
        }
        for (String f : new String[]{"error_message", "message", "error", "msg"}) {
            JsonNode v = node.path(f);
            if (!v.isMissingNode() && !v.isNull()) {
                String t = v.isObject() ? v.path("message").asText("") : v.asText("");
                if (!t.isBlank()) {
                    return t;
                }
            }
        }
        return null;
    }

    /** 递归删临时目录（含本次生成的音频），失败只记 warn。 */
    private void deleteQuietly(Path dir) {
        if (dir == null) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (Exception ignored) {
                    /* 单个文件删不掉不阻断 */
                }
            });
        } catch (Exception e) {
            log.warn("[MEDIAKIT-ASR] 清理临时目录失败 {}：{}", dir, e.toString());
        }
    }

    private static int elapsed(long t0) {
        return (int) Math.min(Integer.MAX_VALUE, System.currentTimeMillis() - t0);
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ApiException(500, "任务被中断");
        }
    }
}
