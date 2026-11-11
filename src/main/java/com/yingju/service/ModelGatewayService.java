package com.yingju.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
/* [v269] 参考视频格式闸：把「上游只认 mp4/mov」这条约束在本地就报成人话 */
import com.yingju.common.ApiException;
import com.yingju.entity.ModelCatalog;
import com.yingju.entity.ModelChannel;
import com.yingju.entity.ModelProvider;
import com.yingju.entity.ThirdPartyCallLog;
import com.yingju.mapper.ModelChannelMapper;
import com.yingju.mapper.ModelProviderMapper;
import com.yingju.mapper.ThirdPartyCallLogMapper;
import com.yingju.util.KeyGate;
import com.yingju.util.Secure;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.URLEncoder;
import java.util.Base64;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Pattern;

/**
 * LLM 渠道网关（Java 版，语义对齐线上 invokeModelWithFailover + callViaChannel）：
 *  - 选路：model_catalog -> model_channels(enabled, priority 升序分组；同 priority 组内 weight 加权随机抽 1) -> model_providers(须 active)
 *  - 每渠道尝试 retries(渠道?供应商?2) 次；isRetryableFail 判定重试/换渠道（401/403/429/5xx/网络/超时/余额/model_not_found）
 *  - 出网统一走 key 维度门闩（同 key 串行 + 200ms 间隔，防上游限流）；429 自动睡 5s 重试 1 次
 *  - 所有生成类调用统一超时 ≥600s；chat 请求体仅 model+messages+stream:false
 *  - 无 api_key 的渠道为演示渠道：模拟成功不出网（日志不入 third_party_call_logs）
 *  - 每次真实 HTTP 写 third_party_call_logs（请求参数递归脱敏 api_key/token/secret -> ****）
 * 当前批次只实现 chat 协议（剧本生成）；video/image 协议留待后续批（结构与这里一致）。
 */
@Service
public class ModelGatewayService {

    private static final Logger log = LoggerFactory.getLogger(ModelGatewayService.class);
    /** 生成类调用统一外部超时 600s（对齐线上 v42）。
     *  ⚠️ v187 期间曾临时改成 8 做过超时路径 E2E（复现用户报的「请求超时 → 任务永久卡住」），
     *  验证后已恢复 600。**不要再为图省事把它改小**：642s 前的历史教训是「600s 的调用」
     *  实际上会超过 600s（postUnchecked 各阶段各自计时），改小会大面积误杀正常长任务。 */
    public static final int EXTERNAL_TIMEOUT_SEC = 600;
    /** [v49-剧本截断修复] chat 输出上限：默认 32768 tokens（覆盖 20+ 集剧本 JSON），
     *  上游 400 且提示 max_tokens 超限时自动降级 16384 -> 8192 重试（见 callChannelHttp）。 */
    public static final int MAX_OUTPUT_TOKENS = 32768;
    private static final Pattern SENSITIVE_KEY =
            Pattern.compile("(?i)api[_-]?key|authorization|token|secret");
    private static final Pattern RETRYABLE_MSG =
            Pattern.compile("(?i)timeout|abort|econn|balance|quota|insufficient|rate.?limit|model_not_found|no available channel");

    private final ModelChannelMapper channelMapper;
    private final ModelProviderMapper providerMapper;
    private final ThirdPartyCallLogMapper thirdPartyLogMapper;
    private final ObjectMapper om;
    private final HttpClient http;

    public ModelGatewayService(ModelChannelMapper channelMapper, ModelProviderMapper providerMapper,
                               ThirdPartyCallLogMapper thirdPartyLogMapper, ObjectMapper om) {
        this.channelMapper = channelMapper;
        this.providerMapper = providerMapper;
        this.thirdPartyLogMapper = thirdPartyLogMapper;
        this.om = om;
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    }

    /* ---------------- 结果模型 ---------------- */

    /** 单个渠道尝试记录（api_call_logs.attempted_channels 素材） */
    public record Attempt(String channelId, String providerName, boolean ok, String reason) {
    }

    public record ChatResult(
            boolean ok,
            boolean simulated,
            String content,
            Integer totalTokens,
            int latencyMs,
            ModelProvider provider,
            ModelChannel channel,
            List<Attempt> attempted,
            String reason,
            String code,
            Integer retryAfter) {
    }

    /** 视频异步任务轮询结果（videos/{id} 用） */
    public record VideoPollResult(boolean done, String status, String videoUrl, Integer progress,
                                  String reason, String rawCompletedAt, String endpoint,
                                  Integer statusCode, String responseBody, int latencyMs) {
    }

    /** 供应商连通测试结果（providers/{id}/test 用） */
    public record ProviderTestResult(boolean ok, Integer latency, String reason, Integer modelCount,
                                     String endpoint) {
    }

    /* ---------------- 对外：chat 调用（带故障转移） ---------------- */

    /**
     * @param model       model_catalog 行（须 enabled；本方法不再校验）
     * @param prompt      用户消息内容
     * @param userId      三方日志归属（可为 null）
     * @param nodeName    三方日志归属节点（如"剧本"）
     * @param keyOverride 非空时覆盖 provider.api_key（每用户每节点的自有中转 Token；为空用供应商 key）
     */
    public ChatResult invokeChat(ModelCatalog model, String prompt, String userId, String nodeName, String keyOverride) {
        return invokeChat(model, prompt, null, userId, nodeName, keyOverride, false);
    }

    /**
     * [v277] {@code noThinking=true} 时在请求体里带 {@code "thinking":{"type":"disabled"}}。
     *
     * <p>为什么要这个开关：默认 chat 模型（deepseek-v4.1-flash）是**思考模型**，
     * 实测「剧本结构抽取」这种纯格式化任务的 completion 里 85~90% 是 reasoning
     * （单块 12k completion / 10.8k reasoning，单块耗时 45~75 秒），
     * 而关掉思考后**正文质量不变**（同一段对比 content 完全一致）、token 降一个数量级。
     *
     * <p>只给「结构化抽取」这类节点用；需要推理的节点（分镜/资产提示词等）保持默认。
     */
    public ChatResult invokeChat(ModelCatalog model, String prompt, String userId, String nodeName,
                                 String keyOverride, boolean noThinking) {
        return invokeChat(model, prompt, null, userId, nodeName, keyOverride, noThinking);
    }

    /**
     * [v238] 多模态 chat：usage 与纯文本完全一致，只是 `messages[0].content` 换成 content 数组
     * （`[{type:text},{type:image_url,image_url:{url}},{type:video_url,video_url:{url}}]`）。
     *
     * <p>为什么要单开一个入口：口播视频生成的后台模板**要求模型真的看到参考图与参考视频**
     * （识别素材分类 / 统计原视频时长 / 逐镜头复刻），只发文字它只会回一句「没检测到素材」。
     * 纯文本链路（剧本/分镜/资产…）保持原样，不受影响。
     *
     * @param contentParts 非空时**整段替换** content；为空退回纯文本
     */
    public ChatResult invokeChat(ModelCatalog model, String prompt, List<Map<String, Object>> contentParts,
                                 String userId, String nodeName, String keyOverride) {
        return invokeChat(model, prompt, contentParts, userId, nodeName, keyOverride, false);
    }

    public ChatResult invokeChat(ModelCatalog model, String prompt, List<Map<String, Object>> contentParts,
                                 String userId, String nodeName, String keyOverride, boolean noThinking) {
        String modelId = model.getId();
        List<ModelChannel> list = channelMapper.selectList(new LambdaQueryWrapper<ModelChannel>()
                .eq(ModelChannel::getModelCatalogId, modelId)
                .eq(ModelChannel::getEnabled, 1)
                .orderByAsc(ModelChannel::getPriority));
        // 无渠道配置：沿用 provider_id 直连（兼容旧数据）
        List<ModelChannel> candidates = new ArrayList<>(list);
        if (candidates.isEmpty()) {
            ModelChannel direct = new ModelChannel();
            direct.setProviderId(model.getProviderId());
            candidates.add(direct);
        }
        // 按 priority 分组，同组 >1 时 weight 加权随机抽 1 个尝试
        List<ModelChannel> ordered = new ArrayList<>();
        Map<Integer, List<ModelChannel>> groups = new LinkedHashMap<>();
        for (ModelChannel c : candidates) {
            int k = c.getPriority() == null ? 1 : c.getPriority();
            groups.computeIfAbsent(k, x -> new ArrayList<>()).add(c);
        }
        List<Integer> keys = new ArrayList<>(groups.keySet());
        keys.sort(Integer::compareTo);
        for (int k : keys) {
            List<ModelChannel> g = groups.get(k);
            ordered.add(g.size() == 1 ? g.get(0) : weightedPick(g));
        }
        List<Attempt> attempted = new ArrayList<>();
        String lastReason = "无可用渠道";
        String lastCode = null;
        Integer lastRetryAfter = null;
        long started = System.currentTimeMillis();
        for (ModelChannel ch : ordered) {
            ModelProvider provider = ch.getProviderId() == null ? null : providerMapper.selectById(ch.getProviderId());
            if (provider == null || !"active".equals(provider.getStatus())) {
                continue; // 渠道归属供应商缺失/未启用：跳过（基线同语义，不记 attempted）
            }
            String channelId = ch.getId();
            String providerName = provider.getName() == null ? "" : provider.getName();
            int retries = intOr(ch.getRetries(), intOr(provider.getRetries(), 2));
            String providerKey = nz(provider.getApiKey());
            // [修正] 掩码占位 key（含 '*'）视为无 key -> 走模拟；避免把 'bce-****' 之类当真 key 强行走 HTTP
            String effectiveKey = usableKey(keyOverride);
            if (effectiveKey.isEmpty()) {
                effectiveKey = usableKey(providerKey);
            }
            String lastChannelReason = "";
            String channelCode = null;
            Integer channelRetryAfter = null;
            for (int attempt = 0; attempt <= retries; attempt++) {
                boolean hasKey = !effectiveKey.isBlank();
                ChannelResp r = hasKey
                        ? callChannelHttp(provider, model, prompt, contentParts, EXTERNAL_TIMEOUT_SEC,
                                userId, nodeName, noThinking)
                        : simulatedResp(provider, model);
                if (r.ok()) {
                    markChannel(channelId, "ok", "");
                    attempted.add(new Attempt(channelId == null ? "" : channelId, providerName, true, null));
                    return new ChatResult(true, !hasKey, r.content(), r.totalTokens(),
                            (int) (System.currentTimeMillis() - started), provider, ch, attempted, null, null, null);
                }
                lastChannelReason = r.reason() == null ? "未知错误" : r.reason();
                channelCode = r.code();
                channelRetryAfter = r.retryAfter();
                // 不可重试失败（如 4xx 参数错误）直接换下一渠道
                if (!isRetryableFail(r.status(), lastChannelReason)) {
                    break;
                }
            }
            attempted.add(new Attempt(channelId == null ? "" : channelId, providerName, false, lastChannelReason));
            markChannel(channelId, "fail", lastChannelReason.length() > 200 ? lastChannelReason.substring(0, 200) : lastChannelReason);
            lastReason = lastChannelReason;
            lastCode = channelCode;
            lastRetryAfter = channelRetryAfter;
        }
        return new ChatResult(false, false, null, null, (int) (System.currentTimeMillis() - started),
                null, null, attempted,
                "尝试了 " + attempted.size() + " 个渠道，最终错误：" + lastReason, lastCode, lastRetryAfter);
    }

    /* ================= [v247] 助手流式对话（SSE + tools） ================= */

    /** 流式增量回调：正文 / 思考过程。工具调用分片不走这里，由 StreamResult 汇总返回。 */
    public interface StreamSink {
        default void onContent(String delta) {
        }

        default void onReasoning(String delta) {
        }
    }

    /** 一次工具调用（分片已拼好）。id 缺失时自动生成，回灌时必须原样带回。 */
    public record ToolCall(int index, String id, String name, String arguments) {
    }

    /**
     * 流式调用结果。
     *
     * <p>🔴 {@code emitted} = 是否**已经向 sink 吐出过字节**。这是「首字节闸门」：
     * 一旦吐字，外层就**不允许再换渠道**（否则用户会看到两段拼接的乱码回答）。
     * 未吐字前（含 status≠200 的阶段）换渠道是安全的。
     */
    public record StreamResult(boolean ok, String reason, String content, String reasoning,
                               List<ToolCall> toolCalls, String finishReason,
                               int tokensIn, int tokensOut, long latencyMs,
                               ModelProvider provider, String channelId,
                               List<Attempt> attempted, boolean emitted) {
    }

    /** 渠道选择（priority 分组 + 同组加权随机）。与 invokeChat 内的逻辑一致，独立一份避免互相影响。 */
    private List<ModelChannel> orderedCandidates(ModelCatalog model) {
        List<ModelChannel> list = channelMapper.selectList(new LambdaQueryWrapper<ModelChannel>()
                .eq(ModelChannel::getModelCatalogId, model.getId())
                .eq(ModelChannel::getEnabled, 1)
                .orderByAsc(ModelChannel::getPriority));
        List<ModelChannel> candidates = new ArrayList<>(list);
        if (candidates.isEmpty()) {
            ModelChannel direct = new ModelChannel();
            direct.setProviderId(model.getProviderId());
            candidates.add(direct);
        }
        List<ModelChannel> ordered = new ArrayList<>();
        Map<Integer, List<ModelChannel>> groups = new LinkedHashMap<>();
        for (ModelChannel c : candidates) {
            int k = c.getPriority() == null ? 1 : c.getPriority();
            groups.computeIfAbsent(k, x -> new ArrayList<>()).add(c);
        }
        List<Integer> keys = new ArrayList<>(groups.keySet());
        keys.sort(Integer::compareTo);
        for (int k : keys) {
            List<ModelChannel> g = groups.get(k);
            ordered.add(g.size() == 1 ? g.get(0) : weightedPick(g));
        }
        return ordered;
    }

    /**
     * 流式对话（带工具）。与 {@link #invokeChat} 的区别：走 SSE、支持 tools、不重试（除首字节前）。
     *
     * <p>为什么不复用 invokeChat：那条链路 {@code body.put("stream", false)} 写死、且带
     * 32768→16384→8192 的降级重试；流式下一旦出字就不能重发，两者语义冲突。
     */
    public StreamResult invokeChatStream(ModelCatalog model, List<Map<String, Object>> messages,
                                         List<Map<String, Object>> tools, String userId, String nodeName,
                                         StreamSink sink) {
        long started = System.currentTimeMillis();
        List<Attempt> attempted = new ArrayList<>();
        String lastReason = "无可用渠道";
        for (ModelChannel ch : orderedCandidates(model)) {
            ModelProvider provider = ch.getProviderId() == null ? null : providerMapper.selectById(ch.getProviderId());
            if (provider == null || !"active".equals(provider.getStatus())) {
                continue;
            }
            String channelId = ch.getId();
            String providerName = nz(provider.getName());
            if (usableKey(provider.getApiKey()).isBlank()) {
                lastReason = "供应商未配置 API Key";
                attempted.add(new Attempt(channelId == null ? "" : channelId, providerName, false, lastReason));
                continue;
            }
            try {
                StreamResult r = streamOnce(provider, model, messages, tools, userId, nodeName, sink, started, channelId);
                if (r.ok()) {
                    markChannel(channelId, "ok", "");
                    attempted.add(new Attempt(channelId == null ? "" : channelId, providerName, true, null));
                    return new StreamResult(true, null, r.content(), r.reasoning(), r.toolCalls(), r.finishReason(),
                            r.tokensIn(), r.tokensOut(), r.latencyMs(), provider, channelId,
                            List.copyOf(attempted), r.emitted());
                }
                lastReason = r.reason() == null ? "未知错误" : r.reason();
                markChannel(channelId, "fail", lastReason.length() > 200 ? lastReason.substring(0, 200) : lastReason);
                attempted.add(new Attempt(channelId == null ? "" : channelId, providerName, false, lastReason));
                /* 🔴 首字节闸门：已经吐过字就不能换渠道，否则用户看到两段拼接回答 */
                if (r.emitted()) {
                    return r;
                }
            } catch (Exception e) {
                lastReason = "流式调用异常：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
                attempted.add(new Attempt(channelId == null ? "" : channelId, providerName, false, lastReason));
                markChannel(channelId, "fail", lastReason.length() > 200 ? lastReason.substring(0, 200) : lastReason);
            }
        }
        return new StreamResult(false, "尝试了 " + attempted.size() + " 个渠道，最终错误：" + lastReason,
                null, null, List.of(), null, 0, 0, System.currentTimeMillis() - started,
                null, null, attempted, false);
    }

    /** 单渠道 SSE 真调用。status≠200 阶段未吐字（emitted=false），外层可安全换渠道。 */
    private StreamResult streamOnce(ModelProvider provider, ModelCatalog model, List<Map<String, Object>> messages,
                                    List<Map<String, Object>> tools, String userId, String nodeName,
                                    StreamSink sink, long started, String channelId) throws Exception {
        String apiUrl = nz(provider.getApiUrl());
        String base = apiUrl.replaceAll("/+$", "").replaceAll("/chat/completions$", "");
        String endpoint = apiUrl.toLowerCase().endsWith("/chat/completions") ? apiUrl : base + "/chat/completions";
        String upstreamModel = effectiveModel(model);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", upstreamModel);
        body.put("messages", messages);
        body.put("stream", true);
        /* 对话场景上限 4096 足够；不要用 32768（那会诱使模型长篇大论，白白烧 token） */
        body.put("max_tokens", 4096);
        if (tools != null && !tools.isEmpty()) {
            body.put("tools", tools);
            body.put("tool_choice", "auto");
        }
        /* 流式默认不返回 usage，显式要一下；不支持时下游退回估算 */
        body.put("stream_options", Map.of("include_usage", true));

        String bodyJson = write(body);
        Map<String, String> headers = buildProviderHeaders(provider);
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(endpoint))
                .timeout(Duration.ofSeconds(300))
                .POST(HttpRequest.BodyPublishers.ofString(bodyJson));
        headers.forEach(b::header);
        b.header("Accept", "text/event-stream");
        HttpResponse<java.io.InputStream> resp = http.send(b.build(), HttpResponse.BodyHandlers.ofInputStream());

        if (resp.statusCode() != 200) {
            String err;
            try (java.io.InputStream in = resp.body()) {
                err = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            }
            String brief = err == null ? "" : err.replaceAll("\\s+", " ");
            return new StreamResult(false, "HTTP " + resp.statusCode() + " " + truncate(brief, 300),
                    null, null, List.of(), null, 0, 0, System.currentTimeMillis() - started,
                    provider, channelId, List.of(), false);
        }

        StringBuilder content = new StringBuilder();
        StringBuilder reasoning = new StringBuilder();
        Map<Integer, String[]> acc = new java.util.TreeMap<>();
        int tokensIn = 0;
        int tokensOut = 0;
        String finishReason = null;
        boolean emitted = false;

        try (java.io.BufferedReader br = new java.io.BufferedReader(
                new java.io.InputStreamReader(resp.body(), java.nio.charset.StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.isEmpty() || !line.startsWith("data:")) {
                    continue;
                }
                String payload = line.substring(5).trim();
                if (payload.isEmpty()) {
                    continue;
                }
                if ("[DONE]".equals(payload)) {
                    break;
                }
                JsonNode j;
                try {
                    j = om.readTree(payload);
                } catch (Exception ignore) {
                    continue;
                }
                JsonNode usage = j.get("usage");
                if (usage != null && !usage.isNull()) {
                    tokensIn = Math.max(tokensIn, usage.path("prompt_tokens").asInt(0));
                    tokensOut = Math.max(tokensOut, usage.path("completion_tokens").asInt(0));
                }
                JsonNode choices = j.get("choices");
                if (choices == null || !choices.isArray() || choices.isEmpty()) {
                    continue;
                }
                JsonNode c0 = choices.get(0);
                String fr = c0.path("finish_reason").asText("");
                if (!fr.isBlank()) {
                    finishReason = fr;
                }
                JsonNode delta = c0.get("delta");
                if (delta == null || delta.isNull()) {
                    continue;
                }
                JsonNode rc = delta.get("reasoning_content");
                if (rc != null && !rc.isNull()) {
                    String s = rc.asText("");
                    if (!s.isEmpty()) {
                        reasoning.append(s);
                        emitted = true;
                        sink.onReasoning(s);
                    }
                }
                JsonNode ct = delta.get("content");
                if (ct != null && !ct.isNull()) {
                    String s = ct.asText("");
                    if (!s.isEmpty()) {
                        content.append(s);
                        emitted = true;
                        sink.onContent(s);
                    }
                }
                JsonNode tcs = delta.get("tool_calls");
                if (tcs != null && tcs.isArray()) {
                    for (JsonNode t : tcs) {
                        int idx = t.path("index").asInt(0);
                        String id = t.path("id").asText("");
                        JsonNode fn = t.get("function");
                        String name = fn == null ? "" : fn.path("name").asText("");
                        String args = fn == null ? "" : fn.path("arguments").asText("");
                        String[] slot = acc.computeIfAbsent(idx, k -> new String[]{"", "", ""});
                        if (!id.isBlank()) {
                            slot[0] = id;
                        }
                        /* name 可能整块重发也可能分片：已含则不重复追加 */
                        if (!name.isBlank() && !slot[1].contains(name)) {
                            slot[1] = slot[1] + name;
                        }
                        if (!args.isEmpty()) {
                            slot[2] = slot[2] + args;
                        }
                    }
                }
            }
        }

        List<ToolCall> calls = new ArrayList<>();
        for (Map.Entry<Integer, String[]> e : acc.entrySet()) {
            String[] s = e.getValue();
            if (s[1].isBlank()) {
                continue;
            }
            String id = s[0].isBlank()
                    ? "call_" + com.yingju.util.Secure.uuid().replace("-", "").substring(0, 18) : s[0];
            calls.add(new ToolCall(e.getKey(), id, s[1], s[2]));
        }

        /* usage 缺失时估算（中文约 1 字 1 token，英文约 4 字符 1 token，粗按 1.6 字符/token） */
        if (tokensIn <= 0) {
            int chars = 0;
            for (Map<String, Object> m : messages) {
                Object c = m.get("content");
                if (c != null) {
                    chars += String.valueOf(c).length();
                }
            }
            tokensIn = Math.max(1, chars / 2);
        }
        if (tokensOut <= 0) {
            tokensOut = Math.max(1, (content.length() + reasoning.length()) / 2);
        }

        long latency = System.currentTimeMillis() - started;
        boolean ok = !content.isEmpty() || !calls.isEmpty() || "stop".equals(finishReason) || "tool_calls".equals(finishReason);
        logThirdParty(userId, nodeName, nz(provider.getName()), nz(model.getModelCode()), upstreamModel,
                endpoint, "POST", Map.of("stream", true, "tools", tools == null ? 0 : tools.size()),
                200, "SSE contentLen=" + content.length() + " toolCalls=" + calls.size(),
                ok ? null : "流结束但没有任何内容", null, latency);
        return new StreamResult(ok, ok ? null : "模型返回空响应（可能是该模型不支持 stream+tools 组合）",
                content.toString(), reasoning.toString(), calls, finishReason,
                tokensIn, tokensOut, latency, provider, channelId, List.of(), emitted);
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max);
    }

    /* ---------------- 单渠道真实 HTTP（chat） ---------------- */

    private record ChannelResp(boolean ok, Integer status, String reason, String content,
                               Integer totalTokens, String code, Integer retryAfter) {
    }

    private ChannelResp callChannelHttp(ModelProvider provider, ModelCatalog model, String prompt,
                                        int timeoutSec, String userId, String nodeName) {
        return callChannelHttp(provider, model, prompt, null, timeoutSec, userId, nodeName, false);
    }

    /** [v238] contentParts 非空 → 多模态 content 数组；否则保持原来的纯文本字符串 */
    private ChannelResp callChannelHttp(ModelProvider provider, ModelCatalog model, String prompt,
                                        List<Map<String, Object>> contentParts,
                                        int timeoutSec, String userId, String nodeName) {
        return callChannelHttp(provider, model, prompt, contentParts, timeoutSec, userId, nodeName, false);
    }

    /** [v277] {@code noThinking} → 请求体带 thinking:disabled；上游若不认（400/422）自动摘掉该字段重试同档位。 */
    private ChannelResp callChannelHttp(ModelProvider provider, ModelCatalog model, String prompt,
                                        List<Map<String, Object>> contentParts,
                                        int timeoutSec, String userId, String nodeName,
                                        boolean noThinking) {
        String apiUrl = nz(provider.getApiUrl());
        String base = apiUrl.replaceAll("/+$", "").replaceAll("/chat/completions$", "");
        String upstreamModel = effectiveModel(model);
        String endpoint = apiUrl.toLowerCase().endsWith("/chat/completions")
                ? apiUrl : base + "/chat/completions";
        String providerName = nz(provider.getName());
        String modelCode = nz(model.getModelCode());
        /* [v49-剧本截断修复] 输出 token 上限逐级降级：32768 -> 16384 -> 8192（请求体 max_tokens）
         * 根因：20 集剧本 JSON 单次输出超出模型默认上限，finish_reason=length 截断导致解析失败。 */
        int[] maxTokens = {MAX_OUTPUT_TOKENS, 16384, 8192};
        HttpResponse<String> res = null;
        Integer resStatus = null;
        String resBody = null;
        Map<String, Object> body = null;
        long started = System.currentTimeMillis();
        int attemptIdx = 0;
        /* [v277] 思考开关：上游不认这个字段时会 400，此时摘掉它重试同一档位（不静默降级成"没识别"） */
        boolean disableThinking = noThinking;
        for (; attemptIdx < maxTokens.length; attemptIdx++) {
            int mt = maxTokens[attemptIdx];
            body = new LinkedHashMap<>();
            body.put("model", upstreamModel);
            body.put("messages", List.of(Map.of("role", "user", "content",
                    (contentParts != null && !contentParts.isEmpty())
                            ? contentParts
                            : (prompt == null ? "测试调用" : prompt))));
            body.put("stream", false);
            body.put("max_tokens", mt);
            if (disableThinking) {
                /* 关掉「思考」：纯结构化抽取任务，思考只把耗时/token 放大一个数量级，正文质量不变 */
                body.put("thinking", Map.of("type", "disabled"));
            }
            String bodyJson = write(body);
            // 统一 header 构建（bearer / api-key / custom_headers 叠加，与测试/轮询共用）
            Map<String, String> headers = buildProviderHeaders(provider);
            // key 维度门闩标识（同 key 串行 + 200ms 间隔）
            String key = nz(provider.getApiKey());
            try {
                // key 维度门闩内出网（串行 + 200ms 间隔），429 睡 5s 后重试 1 次
                HttpResponse<String> r = KeyGate.run(key.isBlank() ? providerName : key,
                        () -> postUnchecked(endpoint, headers, bodyJson, timeoutSec));
                if (r.statusCode() == 429) {
                    int retryAfter = parseRetryAfter(r.headers().firstValue("retry-after").orElse(null));
                    try {
                        Thread.sleep(5000);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    r = KeyGate.run(key.isBlank() ? providerName : key,
                            () -> postUnchecked(endpoint, headers, bodyJson, timeoutSec));
                    if (r.statusCode() == 429) {
                        String reason = "HTTP 429" + briefBody(r.body());
                        logThirdParty(userId, nodeName, providerName, modelCode, upstreamModel, endpoint, "POST",
                                body, r.statusCode(), truncateJson(r.body()), reason, "", (int) (System.currentTimeMillis() - started));
                        return new ChannelResp(false, 429, reason, null, null, "UPSTREAM_RATE_LIMITED", retryAfter);
                    }
                }
                res = r;
                resStatus = r.statusCode();
                resBody = r.body() == null ? "" : r.body();
                if (resStatus >= 200 && resStatus < 300) {
                    break; // 成功：使用当前 body
                }
                // 上游拒绝超大 max_tokens（常见于网关钳制输出上限）且还有更低档位 -> 降级重试
                String lower = resBody.toLowerCase();
                /* [v277] 先判「思考开关被拒」：未知字段 / 不支持的参数 → 摘掉字段重试同一档位。
                   注意 attemptIdx-- 后 continue 会让循环自增回同一档位，而 disableThinking 已置 false，
                   所以这个分支最多触发一次，不会死循环。 */
                boolean thinkingRejected = disableThinking
                        && (resStatus == 400 || resStatus == 422 || resStatus == 500)
                        && (lower.contains("thinking") || lower.contains("reasoning")
                            || lower.contains("unknown") || lower.contains("unsupported")
                            || lower.contains("invalid"));
                if (thinkingRejected) {
                    disableThinking = false;
                    attemptIdx--;
                    continue;
                }
                boolean maxTokensRejected = (resStatus == 400 || resStatus == 422 || resStatus == 413)
                        && (lower.contains("max_tokens") || lower.contains("maximum context length")
                            || lower.contains("max context") || lower.contains("output token"));
                if (maxTokensRejected && attemptIdx + 1 < maxTokens.length) {
                    continue; // 降档重试
                }
                break; // 非可降级错误：直接返回
            } catch (Exception e) {
                long elapsed = System.currentTimeMillis() - started;
                String msg = String.valueOf(e.getMessage());
                boolean isTimeout = msg.toLowerCase().contains("timeout") || msg.toLowerCase().contains("timed out");
                String reason = isTimeout
                        ? "请求超时（" + timeoutSec + "s，实际等待 " + elapsed + "ms）"
                        : "网络异常：" + msg;
                logThirdParty(userId, nodeName, providerName, modelCode, upstreamModel, endpoint, "POST",
                        body, null, null, reason, "", (int) elapsed);
                return new ChannelResp(false, null, reason, null, null, isTimeout ? "TIMEOUT" : null, null);
            }
        }
        if (res == null) {
            // 全部档位异常兜底（理论上不可达）
            return new ChannelResp(false, null, "请求失败（重试档位耗尽）", null, null, null, null);
        }
        String text = resBody == null ? "" : resBody;
        if (resStatus < 200 || resStatus >= 300) {
            String reason = "HTTP " + resStatus + briefBody(text);
            logThirdParty(userId, nodeName, providerName, modelCode, upstreamModel, endpoint, "POST",
                    body, resStatus, truncateJson(text), reason, "", (int) (System.currentTimeMillis() - started));
            return new ChannelResp(false, resStatus, reason, null, null, null, null);
        }
        JsonNode data = tryParse(text);
        String content = "";
        JsonNode choices = data == null ? null : data.get("choices");
        if (choices != null && choices.isArray() && !choices.isEmpty()) {
            JsonNode msg = choices.get(0).get("message");
            if (msg != null && msg.get("content") != null) {
                content = msg.get("content").asText("");
            }
        }
        Integer totalTokens = data == null ? null : intAt(data, "usage", "total_tokens");
        logThirdParty(userId, nodeName, providerName, modelCode, upstreamModel, endpoint, "POST",
                body, resStatus, truncateJson(text), "", "", (int) (System.currentTimeMillis() - started));
        return new ChannelResp(true, resStatus, null, content, totalTokens, null, null);
    }

    /** 演示渠道（无 key）：模拟成功不出网 */
    private ChannelResp simulatedResp(ModelProvider provider, ModelCatalog model) {
        return new ChannelResp(true, 200, null, null, null, null, null);
    }

    private HttpResponse<String> doPost(String endpoint, Map<String, String> headers, String bodyJson, int timeoutSec)
            throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(endpoint))
                .timeout(Duration.ofSeconds(Math.max(5, timeoutSec)))
                .POST(HttpRequest.BodyPublishers.ofString(bodyJson));
        headers.forEach(b::header);
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    /** [v59p] 字节版 POST：用于返回原始音频的 TTS 接口（ofString 会把二进制解码坏） */
    private HttpResponse<byte[]> doPostBytes(String endpoint, Map<String, String> headers, String bodyJson,
                                             int timeoutSec) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(endpoint))
                .timeout(Duration.ofSeconds(Math.max(5, timeoutSec)))
                .POST(HttpRequest.BodyPublishers.ofString(bodyJson));
        headers.forEach(b::header);
        return http.send(b.build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private HttpResponse<byte[]> postUncheckedBytes(String endpoint, Map<String, String> headers,
                                                    String bodyJson, int timeoutSec) {
        try {
            return doPostBytes(endpoint, headers, bodyJson, timeoutSec);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    /** [v59p] 中文音色名 / MiniMax voice_id → OpenAI 兼容 TTS 声音名（未知则原样透传，支持 Azure 等自带声音名） */
    private static final Map<String, String> OPENAI_TTS_VOICE = Map.ofEntries(
            Map.entry("清亮女声", "shimmer"), Map.entry("温柔女声", "nova"), Map.entry("磁性男声", "onyx"),
            Map.entry("沉稳男声", "echo"), Map.entry("少年音", "fable"), Map.entry("御姐音", "alloy"),
            Map.entry("female-chenxixiaoge", "shimmer"), Map.entry("female-tianmei", "nova"),
            Map.entry("male-qn-qingse", "onyx"), Map.entry("male-chengshu", "echo"),
            Map.entry("male-jianxi", "fable"), Map.entry("female-yujie", "alloy"));

    private static final java.util.Set<String> OPENAI_TTS_VOICES = java.util.Set.of(
            "alloy", "echo", "fable", "onyx", "nova", "shimmer", "ash", "coral", "sage", "ballad", "verse");

    static String openAiTtsVoice(String voiceId) {
        String v = voiceId == null ? "" : voiceId.trim();
        if (v.isEmpty()) {
            return "alloy";
        }
        String mapped = OPENAI_TTS_VOICE.get(v);
        if (mapped != null) {
            return mapped;
        }
        return OPENAI_TTS_VOICES.contains(v.toLowerCase(java.util.Locale.ROOT))
                ? v.toLowerCase(java.util.Locale.ROOT) : v;
    }

    /** 供 Supplier（KeyGate.run）使用：受检异常包装为非受检，外层 catch(Exception) 兜底 */
    private HttpResponse<String> postUnchecked(String endpoint, Map<String, String> headers,
                                               String bodyJson, int timeoutSec) {
        try {
            return doPost(endpoint, headers, bodyJson, timeoutSec);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    /* ---------------- 三方日志 ---------------- */

    private void logThirdParty(String userId, String nodeName, String providerName, String modelCode,
                               String upstreamModel, String endpoint, String method, Object reqParams,
                               Integer statusCode, String responseBody, String error, String taskId, long durationMs) {
        try {
            ThirdPartyCallLog l = new ThirdPartyCallLog();
            l.setId(Secure.uuid());
            l.setUserId(userId);
            l.setNodeName(nodeName);
            l.setProviderName(providerName);
            l.setModelCode(modelCode);
            l.setUpstreamModel(upstreamModel);
            l.setEndpoint(endpoint);
            l.setMethod(method);
            l.setRequestParams(write(sanitize(reqParams)));
            l.setStatusCode(statusCode);
            l.setResponseBody(responseBody);
            l.setError(error == null ? "" : error.length() > 500 ? error.substring(0, 500) : error);
            l.setTaskId(taskId == null ? "" : taskId);
            l.setDurationMs((int) durationMs);
            l.setCreatedAt(new Date());
            thirdPartyLogMapper.insert(l);
        } catch (Exception e) {
            // [诊断] 升级为 ERROR，并附上 userId/nodeName，方便定位哪些调用丢了日志
            log.error("write third_party_call_log failed: userId={}, nodeName={}, provider={}, model={}, reason={}",
                    userId, nodeName, providerName, modelCode, e.getMessage(), e);
        }
    }

    /* ---------------- 判定与工具 ---------------- */

    private static boolean isRetryableFail(Integer status, String msg) {
        if (status == null) {
            return true;
        }
        if (status >= 500) {
            return true;
        }
        if (status == 401 || status == 403 || status == 429) {
            return true;
        }
        return RETRYABLE_MSG.matcher(msg == null ? "" : msg).find();
    }

    private static String effectiveModel(ModelCatalog model) {
        String up = model.getUpstreamModel() == null ? "" : model.getUpstreamModel().trim();
        return up.isBlank() ? nz(model.getModelCode()) : up;
    }

    /** [v145] 视频最大时长（秒）：
     *  ① 优先读 model_catalog.max_duration（后台可配置）；
     *  ② 未配置（null）时按模型族回退：Seedance 2.5 / sora 2.5 系列 → 30s，其余 → 15s（官方口径）。
     *  [v174-需求6] 可见性由 package-private 升为 public：视频拆解的分段逻辑
     *  （{@code VideoReverseService.segmentSecondsFor}，在 reverse 子包）也要用同一口径，
     *  避免两处各写一份「15/30 兜底规则」而慢慢走偏。 */
    public static int videoMaxDurationSec(ModelCatalog model) {
        if (model != null && model.getMaxDuration() != null && model.getMaxDuration() > 0) {
            return model.getMaxDuration();
        }
        String c = (model == null || model.getModelCode() == null) ? "" : model.getModelCode().toLowerCase();
        if (c.contains("2.5") || c.contains("2-5")) {
            return 30;
        }
        return 15;
    }

    private static int parseRetryAfter(String header) {
        if (header == null || header.isBlank()) {
            return 30;
        }
        try {
            int n = Integer.parseInt(header.trim());
            if (n > 0) {
                return Math.min(300, n);
            }
        } catch (NumberFormatException ignored) {
            // 可能为 HTTP 日期，回退默认
        }
        return 30;
    }

    /** 同组渠道 weight 加权随机（weight floor 到 1） */
    private static ModelChannel weightedPick(List<ModelChannel> group) {
        int total = 0;
        for (ModelChannel c : group) {
            total += Math.max(1, c.getWeight() == null ? 1 : c.getWeight());
        }
        int r = ThreadLocalRandom.current().nextInt(total);
        for (ModelChannel c : group) {
            r -= Math.max(1, c.getWeight() == null ? 1 : c.getWeight());
            if (r < 0) {
                return c;
            }
        }
        return group.get(group.size() - 1);
    }

    private void markChannel(String channelId, String status, String error) {
        if (channelId == null || channelId.isBlank()) {
            return;
        }
        try {
            ModelChannel upd = new ModelChannel();
            upd.setId(channelId);
            upd.setLastStatus(status);
            upd.setLastError(error);
            upd.setUpdatedAt(new Date());
            channelMapper.updateById(upd);
        } catch (Exception e) {
            log.warn("mark channel {} failed: {}", channelId, e.getMessage());
        }
    }

    private void mergeCustomHeaders(String raw, Map<String, String> headers) {
        if (raw == null || raw.isBlank()) {
            return;
        }
        try {
            JsonNode node = om.readTree(raw);
            if (node.isObject()) {
                node.fields().forEachRemaining(e -> {
                    if (e.getValue().isTextual()) {
                        headers.put(e.getKey(), e.getValue().asText());
                    }
                });
            }
        } catch (JsonProcessingException ignored) {
            // 非法 custom_headers 忽略
        }
    }

    private static Object sanitize(Object obj) {
        if (obj == null) {
            return null;
        }
        if (obj instanceof List<?> list) {
            List<Object> out = new ArrayList<>();
            for (Object o : list) {
                out.add(sanitize(o));
            }
            return out;
        }
        if (obj instanceof Map<?, ?> map) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : map.entrySet()) {
                String k = String.valueOf(e.getKey());
                out.put(k, SENSITIVE_KEY.matcher(k).find() ? "****" : sanitize(e.getValue()));
            }
            return out;
        }
        return obj;
    }

    private String write(Object o) {
        try {
            return om.writeValueAsString(o);
        } catch (JsonProcessingException e) {
            return "{}";
        }
    }

    /** 响应体截 2000 容错：能解析为 JSON 则存 JSON 文本，否则存普通字符串（同基线 v42 修复） */
    /** 响应体落库截断：上限 200KB（覆盖正常 LLM 长响应如 11K tokens ≈ 60KB）。
     *  之前硬切 2000 会破坏 JSON 结构 → 展示层 parseNode 失败 → "成功但响应体 null"。 */
    private static final int LOG_BODY_LIMIT = 200_000;

    private String truncateJson(String raw) {
        if (raw == null) {
            return null;
        }
        return raw.length() > LOG_BODY_LIMIT ? raw.substring(0, LOG_BODY_LIMIT) : raw;
    }

    private JsonNode tryParse(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        try {
            return om.readTree(text);
        } catch (JsonProcessingException e) {
            return null;
        }
    }

    private static Integer intAt(JsonNode root, String... path) {
        JsonNode n = nodeAt(root, path);
        return n == null || !n.canConvertToInt() ? null : n.asInt();
    }

    private static JsonNode nodeAt(JsonNode root, String... path) {
        JsonNode n = root;
        for (String p : path) {
            if (n == null || !n.isContainerNode()) {
                return null;
            }
            if (n.isArray()) {
                n = n.isEmpty() ? null : n.get(0);
                if (n == null) {
                    return null;
                }
                continue;
            }
            n = n.get(p);
        }
        return n;
    }

    private static String briefBody(String text) {
        if (text == null || text.isBlank()) {
            return "";
        }
        String shortText = text.replaceAll("\\s+", " ");
        return ": " + (shortText.length() > 500 ? shortText.substring(0, 500) : shortText);
    }

    private static int intOr(Integer v, int def) {
        return v == null ? def : v;
    }

    /** key 须非空且非掩码占位（含 '*' 视为未配置）才可用于真实出网 */
    private static String usableKey(String k) {
        if (k == null) {
            return "";
        }
        String s = k.trim();
        return s.isEmpty() || s.contains("*") ? "" : s;
    }

    private static String nz(String v) {
        return v == null ? "" : v;
    }

    /* ================ B1 批：视频任务轮询 + 供应商连通测试 ================ */

    /** 统一供应商 header（GET/POST 共用；含自定义头合并） */
    private Map<String, String> buildProviderHeaders(ModelProvider provider) {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", "application/json");
        String key = nz(provider.getApiKey());
        if (!key.isBlank()) {
            if ("api-key".equalsIgnoreCase(nz(provider.getAuthType()))) {
                headers.put("X-API-Key", key);
                headers.put("api-key", key);
            } else {
                headers.put("Authorization", "Bearer " + key);
            }
        }
        mergeCustomHeaders(provider.getCustomHeaders(), headers);
        return headers;
    }

    /** base：去尾斜杠 + 去 /chat/completions（对齐线上 providerBase） */
    private static String providerBase(String apiUrl) {
        return String.valueOf(apiUrl == null ? "" : apiUrl).trim()
                .replaceAll("/+$", "").replaceAll("(?i)/chat/completions$", "");
    }

    /** 供应商模型列表候选端点：base 含 /vN 则不重复拼 /v1/models */
    private static List<String> modelListPaths(String base) {
        String b = base.replaceAll("/+$", "");
        if (b.matches("(?i).*/v\\d+$")) {
            return List.of(b + "/models");
        }
        return List.of(b + "/v1/models", b + "/models");
    }

    private static String urlenc(String s) {
        return URLEncoder.encode(s == null ? "" : s, StandardCharsets.UTF_8);
    }

    /** key 维度门闩内 GET（日志外由调用方写）；超时 = max(5, timeoutSec) */
    private HttpResponse<String> getUnchecked(String gateKey, String endpoint,
                                              Map<String, String> headers, int timeoutSec) {
        try {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(endpoint))
                    .timeout(Duration.ofSeconds(Math.max(5, timeoutSec)))
                    .GET();
            headers.forEach(b::header);
            return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private record GetResp(boolean ok, int statusCode, String text, JsonNode json) {
    }

    private GetResp doGet(String gateKey, String endpoint, Map<String, String> headers, int timeoutSec) {
        try {
            HttpResponse<String> res = KeyGate.run(gateKey == null || gateKey.isBlank() ? "gate-get" : gateKey,
                    () -> getUnchecked(gateKey, endpoint, headers, timeoutSec));
            String text = res.body() == null ? "" : res.body();
            return new GetResp(res.statusCode() >= 200 && res.statusCode() < 300,
                    res.statusCode(), text, tryParse(text));
        } catch (Exception e) {
            return new GetResp(false, 0, "", null);
        }
    }

    /**
     * 8api 视频异步任务轮询（videos/{id} 前端轮询代理）。
     * primary={base}/videos/{id}；404/状态 unknown 时回退 {base}/video/generations/{id}
     * （new-api 风格：SUCCESS/FAILURE/IN_PROGRESS + result_url/fail_reason）。
     */
    public VideoPollResult pollVideoTask(ModelProvider provider, String taskId, int timeoutSec,
                                         String userId, String nodeName, String modelCode,
                                         String upstreamModel, boolean silent) {
        String base = providerBase(nz(provider.getApiUrl()));
        String providerName = nz(provider.getName());
        String key = nz(provider.getApiKey());
        String gateKey = key.isBlank() ? providerName : key;
        Map<String, String> headers = buildProviderHeaders(provider);
        String enc = urlenc(taskId);
        /* [v131] DashScope 原生视频轮询：GET /api/v1/tasks/{task_id}，响应在 output.task_status / output.video_url */
        boolean dsVideo = isDashScopeVideoProvider(provider) || isDashScopeVideoCode(modelCode);
        /* [v141] 火山方舟 Ark 视频轮询：GET /contents/generations/tasks/{id}，终态 succeeded，视频在 content[0].video_url */
        boolean arkVideo = isArkVideoProvider(provider);
        String primary;
        if (dsVideo) {
            primary = base + "/api/v1/tasks/" + enc;
        } else if (arkVideo) {
            primary = base + "/contents/generations/tasks/" + enc;
        } else {
            primary = base + "/videos/" + enc;
        }
        String fallback = base + "/video/generations/" + enc;
        String endpoint = primary;
        long started = System.currentTimeMillis();
        try {
            GetResp first = doGet(gateKey, primary, headers, timeoutSec);
            String text = first.text();
            JsonNode data = first.json();
            String status = statusOf(data);
            // unknown/空状态：回退老端点查真实状态
            if (("unknown".equals(status) || status.isEmpty()) && first.ok()) {
                JsonNode fbData = doGet(gateKey, fallback, headers, timeoutSec).json();
                JsonNode fd = dataObject(fbData);
                if (fd != null) {
                    endpoint = fallback;
                    status = str(fd, "status").toLowerCase();
                    String failReason = str(fd, "fail_reason");
                    String fbUrl = str(fd, "result_url");
                    if ("failure".equals(status)) {
                        String reason = failReason.isEmpty() ? "视频生成失败（上游返回无法识别的消息）" : failReason;
                        if (!silent) {
                            logThirdParty(userId, nodeName(nodeName), providerName, nz(modelCode),
                                nz(upstreamModel), endpoint, "GET", Map.of("task_id", taskId),
                                first.statusCode(), first.text().length() > 300 ? first.text().substring(0, 300) : first.text(),
                                reason, taskId, System.currentTimeMillis() - started);
                        }
                        return new VideoPollResult(true, "failed", null, null, reason, null,
                                endpoint, first.statusCode(),
                                first.text().length() > 300 ? first.text().substring(0, 300) : first.text(),
                                (int) (System.currentTimeMillis() - started));
                    }
                    if ("success".equals(status) && fbUrl.matches("https?://.*")) {
                        if (!silent) {
                            logThirdParty(userId, nodeName(nodeName), providerName, nz(modelCode),
                                    nz(upstreamModel), endpoint, "GET", Map.of("task_id", taskId),
                                    first.statusCode(), first.text().length() > 300 ? first.text().substring(0, 300) : first.text(),
                                    "", taskId, System.currentTimeMillis() - started);
                        }
                        return new VideoPollResult(true, "success", fbUrl, 100, null,
                                completedAt(fbData), endpoint, first.statusCode(),
                                first.text().length() > 300 ? first.text().substring(0, 300) : first.text(),
                                (int) (System.currentTimeMillis() - started));
                    }
                }
            }
            if (first.statusCode() == 404) {
                endpoint = fallback;
                GetResp fb = doGet(gateKey, fallback, headers, timeoutSec);
                data = fb.json();
                text = fb.text();
                status = statusOf(data);
            }
            long elapsed = System.currentTimeMillis() - started;
            String rawSub = text.length() > 300 ? text.substring(0, 300) : text;
            int progress = progressOf(data);
            String videoUrl = anyUrl(data, text);
            String err = status.equals("failed") || status.equals("error") || status.equals("failure")
                    ? errText(data) : "";
            if (!silent) {
                logThirdParty(userId, nodeName(nodeName), providerName, nz(modelCode), nz(upstreamModel),
                        endpoint, "GET", Map.of("task_id", taskId), first.ok() ? first.statusCode() : null,
                        rawSub, first.ok() ? "" : "HTTP " + first.statusCode(), taskId, elapsed);
            }
            if (status.equals("success") || status.equals("succeed") || status.equals("completed")
                    || status.equals("succeeded")  /* [v131] DashScope wan2.7 终态 */
                    || (status.isEmpty() && !videoUrl.isEmpty())) {
                return new VideoPollResult(true, "success", videoUrl, progress >= 0 ? progress : 100,
                        null, completedAt(data), endpoint, first.ok() ? first.statusCode() : null,
                        rawSub, (int) elapsed);
            }
            if (status.equals("failed") || status.equals("error") || status.equals("failure")
                    || status.equals("expired")  /* [v141] Ark 任务超时（48h 未完成） */) {
                String reason = err.isEmpty() ? "视频生成失败" : err;
                return new VideoPollResult(true, "failed", videoUrl, progress, reason,
                        completedAt(data), endpoint, first.ok() ? first.statusCode() : null, rawSub,
                        (int) elapsed);
            }
            return new VideoPollResult(false, status.isEmpty() ? "processing" : status, videoUrl,
                    progress >= 0 ? progress : null, null, completedAt(data), endpoint,
                    first.ok() ? first.statusCode() : null, rawSub, (int) elapsed);
        } catch (Exception e) {
            log.warn("pollVideoTask error: {}", e.getMessage());
            return new VideoPollResult(false, "processing", null, null,
                    String.valueOf(e.getMessage()), null, "", null, "", (int) (System.currentTimeMillis() - started));
        }
    }

    /**
     * 供应商连通测试：依次请求 /v1/models、/models 直至命中（对齐线上 testProviderConn）。
     * 10s 超时；401/403 -> 鉴权失败；404 -> 试下一路径。
     */
    public ProviderTestResult testProvider(ModelProvider provider, String userId) {
        String base = nz(provider.getApiUrl()).trim().replaceAll("/+$", "");
        if (base.isEmpty()) {
            return new ProviderTestResult(false, null, "未配置 Base URL", null, null);
        }
        if (!base.matches("https?://.*")) {
            return new ProviderTestResult(false, null, "Base URL 需以 http:// 或 https:// 开头", null, null);
        }
        String providerName = nz(provider.getName());
        String key = nz(provider.getApiKey());
        String gateKey = key.isBlank() ? providerName : key;
        Map<String, String> headers = buildProviderHeaders(provider);
        String lastReason = "";
        for (String endpoint : modelListPaths(base)) {
            long started = System.currentTimeMillis();
            GetResp res = doGet(gateKey, endpoint, headers, 10);
            long elapsed = System.currentTimeMillis() - started;
            String rawSub = res.text().length() > 300 ? res.text().substring(0, 300) : res.text();
            if (res.statusCode() == 401 || res.statusCode() == 403) {
                logThirdParty(userId, "测试连接", providerName, "", "", endpoint, "GET", Map.of(),
                        res.statusCode(), rawSub, "HTTP " + res.statusCode(), "", elapsed);
                return new ProviderTestResult(false, (int) elapsed, "鉴权失败：请检查 API Key 与鉴权方式", null, endpoint);
            }
            if (res.statusCode() == 404) {
                logThirdParty(userId, "测试连接", providerName, "", "", endpoint, "GET", Map.of(),
                        res.statusCode(), rawSub, "HTTP 404", "", elapsed);
                lastReason = "404：未找到模型列表接口";
                continue;
            }
            if (!res.ok()) {
                logThirdParty(userId, "测试连接", providerName, "", "", endpoint, "GET", Map.of(),
                        res.statusCode(), rawSub, "HTTP " + res.statusCode(), "", elapsed);
                return new ProviderTestResult(false, (int) elapsed, "服务端返回 HTTP " + res.statusCode(), null, endpoint);
            }
            JsonNode body = res.json();
            JsonNode list = null;
            if (body != null && body.get("data") != null && body.get("data").isArray()) {
                list = body.get("data");
            } else if (body != null && body.isArray()) {
                list = body;
            }
            int count = list == null ? 0 : list.size();
            logThirdParty(userId, "测试连接", providerName, "", "", endpoint, "GET", Map.of(),
                    res.statusCode(), rawSub, "", "", elapsed);
            return new ProviderTestResult(true, (int) elapsed, null, count, endpoint);
        }
        return new ProviderTestResult(false, null, lastReason.isEmpty()
                ? "未找到 /models 或 /v1/models 接口，请确认网关为 OpenAI 兼容协议" : lastReason, null, null);
    }

    /* ---- 视频轮询解析小工具 ---- */

    private static String nodeName(String n) {
        return n == null || n.isBlank() ? "视频轮询" : n;
    }

    private static JsonNode dataObject(JsonNode root) {
        if (root == null) {
            return null;
        }
        JsonNode d = root.get("data");
        return d != null && d.isObject() ? d : root;
    }

    private static String statusOf(JsonNode root) {
        /* [v131] DashScope 原生：output.task_status (SUCCEEDED/FAILED/PENDING/RUNNING/CANCELED/UNKNOWN) */
        JsonNode out = root != null ? root.get("output") : null;
        if (out != null && out.get("task_status") != null && out.get("task_status").isTextual()) {
            return out.get("task_status").asText("").toLowerCase();
        }
        /* [v141] 火山方舟 Ark 视频：顶层 status（queued/running/succeeded/failed/expired），nodeOrData 已覆盖 */
        JsonNode n = nodeOrData(root, "status");
        return n == null || n.isNull() ? "" : n.asText("").toLowerCase();
    }

    private static String str(JsonNode node, String field) {
        if (node == null || node.get(field) == null) {
            return "";
        }
        return node.get(field).asText("");
    }

    private static int progressOf(JsonNode root) {
        JsonNode n = nodeOrData(root, "progress");
        if (n == null || n.isNull()) {
            return -1;
        }
        try {
            return (int) Math.round(n.asDouble());
        } catch (Exception e) {
            return -1;
        }
    }

    private static String completedAt(JsonNode root) {
        JsonNode n = nodeOrData(root, "completed_at");
        return n == null || n.isNull() ? null : n.asText("");
    }

    private static String errText(JsonNode root) {
        if (root == null) {
            return "";
        }
        /* [v131] DashScope 错误格式：output.code + output.message */
        JsonNode out = root.get("output");
        if (out != null) {
            JsonNode code = out.get("code");
            JsonNode msg = out.get("message");
            if (code != null && code.isTextual() && msg != null && msg.isTextual()) {
                return code.asText() + ": " + msg.asText();
            }
            if (msg != null && msg.isTextual()) return msg.asText();
        }
        JsonNode e = root.get("error");
        if (e != null && e.isTextual()) {
            return e.asText();
        }
        if (e != null && e.get("message") != null) {
            return e.get("message").asText("");
        }
        JsonNode d = root.get("data");
        if (d != null && d.isObject()) {
            if (d.get("error") != null) {
                return d.get("error").asText("");
            }
            if (d.get("fail_reason") != null) {
                return d.get("fail_reason").asText("");
            }
        }
        return "";
    }

    /** node 或 node.data（同字段双层级回退取数） */
    private static JsonNode nodeOrData(JsonNode root, String field) {
        if (root == null) {
            return null;
        }
        JsonNode v = root.get(field);
        if (v == null || v.isNull()) {
            JsonNode d = root.get("data");
            if (d != null && d.isObject()) {
                v = d.get(field);
            }
        }
        return v;
    }

    private static JsonNode pick(JsonNode node, String... path) {
        JsonNode n = node;
        for (String p : path) {
            if (n == null || !n.isObject()) {
                return null;
            }
            n = n.get(p);
        }
        return n;
    }

    private static boolean isText(JsonNode n) {
        return n != null && n.isTextual() && !n.asText().isEmpty();
    }

    /** 按基线优先级链提取视频结果 URL；再按 mp4/m3u8 等特征正则兜底 */
    private static String anyUrl(JsonNode root, String text) {
        if (root != null) {
            JsonNode dd = (root.get("data") != null && root.get("data").isObject()) ? root.get("data") : null;
            String[][] paths = {
                    {"metadata", "url"}, {"result_url"}, {"output", "video_url"},
                    {"video_url"}, {"url"}, {"completed_at"},
                    /* [v141] 火山方舟 Ark 视频：content[0].video_url（多模态内容数组，取第一段视频） */
                    {"content", "0", "video_url"}
            };
            for (String[] p : paths) {
                JsonNode v = pick(root, p);
                if (isText(v)) {
                    return v.asText();
                }
                if (dd != null) {
                    JsonNode v2 = pick(dd, p);
                    if (isText(v2)) {
                        return v2.asText();
                    }
                }
            }
        }
        if (text != null) {
            java.util.regex.Matcher m = Pattern.compile("https?://[^\\s\"\\\\]+?\\.(?:mp4|m3u8|mov|webm)[^\\s\"\\\\]*", Pattern.CASE_INSENSITIVE).matcher(text);
            if (m.find()) {
                return m.group();
            }
        }
        return "";
    }

    /* ================ B3 批：image / video 协议（对齐线上 callViaChannel / invokeModelWithFailover） ================ */

    public record ImageResult(boolean ok, boolean simulated, String imageUrl, int latencyMs,
                              ModelProvider provider, ModelChannel channel, List<Attempt> attempted,
                              String reason, String code, Integer retryAfter) {
    }

    public record VideoSubmitResult(boolean ok, boolean simulated, String taskId, int latencyMs,
                                    ModelProvider provider, ModelChannel channel, List<Attempt> attempted,
                                    String reason, String code, Integer retryAfter) {
    }

    private record GenOutcome(boolean ok, boolean simulated, String imageUrl, String taskId, int latencyMs,
                              ModelProvider provider, ModelChannel channel, List<Attempt> attempted,
                              String reason, String code, Integer retryAfter) {
    }

    private record GenHttp(boolean ok, Integer status, String reason, String imageUrl, String taskId,
                           String code, Integer retryAfter, int latencyMs) {
    }

    /** 图片生成（带故障转移）：{base}/images/generations；size 已归一 WIDTHxHEIGHT */
    public ImageResult invokeImage(ModelCatalog model, String prompt, String size, String userId, String nodeName) {
        Map<String, Object> payload = imagePayload(prompt, size, null);
        GenOutcome o = genLoop(model, "image", payload, userId, nodeName);
        return new ImageResult(o.ok(), o.simulated(), o.imageUrl(), o.latencyMs(), o.provider(), o.channel(),
                o.attempted(), o.reason(), o.code(), o.retryAfter());
    }

    /** [v73d] 图片生成（支持参考图）：images≥2 -> images 数组，1 张 -> image 字段（与 invokeVideo 同口径）。
     *  用于资产制作工作台的「人物 / 服饰 / 发型 / 鞋子参考图」等多参考图生图。 */
    public ImageResult invokeImage(ModelCatalog model, String prompt, String size, List<String> images,
                                   String userId, String nodeName) {
        Map<String, Object> payload = imagePayload(prompt, size, images);
        GenOutcome o = genLoop(model, "image", payload, userId, nodeName);
        return new ImageResult(o.ok(), o.simulated(), o.imageUrl(), o.latencyMs(), o.provider(), o.channel(),
                o.attempted(), o.reason(), o.code(), o.retryAfter());
    }

    /** [v228] 图片生成（参考图 + **透明底 PNG**）：给「造型反推」用——要的是能直接当参考图的干净单品图，
     *  白底会带一圈背景色，顶到下游生成时容易被当成画面内容。
     *
     *  <p>为什么单开方法而不是加个 boolean 参数：`background` / `output_format` 是 gpt-image 系上游的
     *  私有字段，其它上游收到未知字段会直接 400。这里按 model_code 判断后再下发，调用方不必关心协议差异；
     *  不支持该字段族的模型退化成普通生成（白底），不报错，反推链路照常可用。
     *
     *  <p>实测（v228 探针）：gpt-image-2-c + background=transparent + output_format=png
     *  → 返回 RGBA PNG，四角 alpha=0，采样 74% 像素全透明。 */
    public ImageResult invokeImageTransparent(ModelCatalog model, String prompt, String size, List<String> images,
                                              String userId, String nodeName) {
        Map<String, Object> payload = imagePayload(prompt, size, images);
        String code = model == null || model.getModelCode() == null ? "" : model.getModelCode().toLowerCase(Locale.ROOT);
        if (code.startsWith("gpt-image")) {
            payload.put("background", "transparent");
            payload.put("output_format", "png");
        }
        GenOutcome o = genLoop(model, "image", payload, userId, nodeName);
        return new ImageResult(o.ok(), o.simulated(), o.imageUrl(), o.latencyMs(), o.provider(), o.channel(),
                o.attempted(), o.reason(), o.code(), o.retryAfter());
    }

    /** [v228] 图像请求体公共部分：原先两处 invokeImage 各自拼一遍，抽出来避免三份口径漂移。 */
    private Map<String, Object> imagePayload(String prompt, String size, List<String> images) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("prompt", prompt == null ? "" : prompt);
        payload.put("size", normalizeImageSize(size));
        payload.put("n", 1);
        if (images != null) {
            List<String> imgs = new ArrayList<>();
            for (String x : images) {
                if (x != null && !x.trim().isEmpty()) {
                    imgs.add(x.trim());
                }
            }
            if (imgs.size() >= 2) {
                payload.put("images", imgs);
            } else if (imgs.size() == 1) {
                payload.put("image", imgs.get(0));
            }
        }
        return payload;
    }

    /** [v131] wan2.7 系模型走 DashScope 原生异步协议，不经过 8api OpenAI 中转。
     * 代码分流点：model_code 含 wan2 或 dashscope-video 判为 DashScope 原生视频。 */
    private static boolean isDashScopeVideoCode(String modelCode) {
        String c = modelCode == null ? "" : modelCode.toLowerCase();
        return c.contains("wan2") || c.contains("dashscope-video");
    }

    /** [v131] provider protocol 为 dashscope-video 时走原生协议 */
    private static boolean isDashScopeVideoProvider(ModelProvider provider) {
        return provider != null && "dashscope-video".equalsIgnoreCase(nz(provider.getProtocol()));
    }

    /** [v141] 火山方舟 Ark 视频协议：provider.protocol == "ark-video" */
    private static boolean isArkVideoProvider(ModelProvider provider) {
        return provider != null && "ark-video".equalsIgnoreCase(nz(provider.getProtocol()));
    }

    /**
     * [v308] 是不是火山方舟的端点。
     *
     * <p><b>为什么按域名判而不是按 protocol 判</b>：seedream 这类**图像**模型挂在
     * protocol=ark-video 的提供商下（同一个火山账号、同一个 key），但图像接口走的是
     * {@code /api/v3/images/generations} 的扁平体，与 ark-video 的 {@code content[]} 协议完全不同。
     * 按 protocol 判会把图像误当成视频协议处理；按域名判才对准「到底打到谁家」。
     */
    private static boolean isArkHost(ModelProvider provider) {
        String url = provider == null ? "" : nz(provider.getApiUrl()).toLowerCase(Locale.ROOT);
        return url.contains("volces.com");
    }

    /** [v131] DashScope 原生视频提交：构建 input.media + parameters 结构，
     *  POST /api/v1/services/aigc/video-generation/video-synthesis，异步 X-DashScope-Async:enable */
    private VideoSubmitResult invokeDashScopeVideo(ModelCatalog model, String prompt, String size,
                                                    List<String> images, String userId, String nodeName,
                                                    Map<String, Object> extraParams) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("__ds", true);  // 标记，callGenHttp 据此分流
        /* input */
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("prompt", prompt == null ? "" : prompt);
        List<Map<String, String>> media = new ArrayList<>();
        if (images != null) {
            for (String u : images) {
                if (u != null && !u.trim().isEmpty()) {
                    Map<String, String> m = new LinkedHashMap<>();
                    m.put("type", "reference_image");
                    m.put("url", u.trim());
                    media.add(m);
                }
            }
        }
        input.put("media", media);
        payload.put("__input", input);
        /* parameters */
        Map<String, Object> params = new LinkedHashMap<>();
        /* size 在 8api 格式是 "720p"/"1080p"，DashScope 用 "720P"/"1080P"（大写 P） */
        String res = size == null ? "720P" : size.toUpperCase().replace("P", "P");
        if (!res.endsWith("P")) res = "720P";
        params.put("resolution", res);
        if (extraParams != null) {
            for (Map.Entry<String, Object> e : extraParams.entrySet()) {
                if (e.getKey() == null || e.getValue() == null) continue;
                String k = e.getKey().toString();
                /* 只透传 ratio/duration；size/aspect_ratio 已在 resolution/ratio 中处理 */
                if ("ratio".equals(k) || "aspect_ratio".equals(k)) {
                    params.putIfAbsent("ratio", e.getValue());
                } else if ("duration".equals(k)) {
                    params.put("duration", e.getValue());
                }
            }
        }
        if (!params.containsKey("ratio")) params.put("ratio", "16:9");
        /* watermark 默认关（不加水印） */
        params.put("watermark", false);
        payload.put("__params", params);
        GenOutcome o = genLoop(model, "video", payload, userId, nodeName);
        return new VideoSubmitResult(o.ok(), o.simulated(), o.taskId(), o.latencyMs(), o.provider(),
                o.channel(), o.attempted(), o.reason(), o.code(), o.retryAfter());
    }

    /** 视频生成提交（异步任务，返回 taskId）：{base}/video/generations；images≥2 -> images 数组，1 张 -> image 字段
     *  [v65] 新增 extraParams：透传 duration/resolution/motion 等视频生成参数到上游（happyhorse 等模型按秒计费需要 duration）
     *  [v131] DashScope 原生协议分流已移至 callGenHttp 层（按 provider protocol 判断，而非 model code）。
     *  wan2.7 挂在智数云（8api）时走平坦体（与 happyhorse 完全一致），挂在 dashscope-video provider 时才走原生体。 */
    public VideoSubmitResult invokeVideo(ModelCatalog model, String prompt, String size,
                                         List<String> images, String singleImage,
                                         String userId, String nodeName, Map<String, Object> extraParams) {
        /* 所有模型统一走平坦体；DashScope 原生转换由 callGenHttp 按 provider protocol 决定 */
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("prompt", prompt == null ? "" : prompt);
        payload.put("size", size == null ? "" : size);
        if (extraParams != null) {
            for (Map.Entry<String, Object> e : extraParams.entrySet()) {
                if (e.getKey() == null || e.getValue() == null) {
                    continue;
                }
                payload.put(e.getKey(), e.getValue());
            }
        }
        if (images != null) {
            List<String> imgs = new ArrayList<>();
            for (String x : images) {
                if (x != null && !x.trim().isEmpty()) {
                    imgs.add(x.trim());
                }
            }
            if (imgs.size() >= 2) {
                payload.put("images", imgs);
            } else if (imgs.size() == 1) {
                payload.put("image", imgs.get(0));
            }
        } else if (singleImage != null && !singleImage.isBlank()) {
            payload.put("image", singleImage.trim());
        }
        GenOutcome o = genLoop(model, "video", payload, userId, nodeName);
        return new VideoSubmitResult(o.ok(), o.simulated(), o.taskId(), o.latencyMs(), o.provider(),
                o.channel(), o.attempted(), o.reason(), o.code(), o.retryAfter());
    }

    /* ---------------- TTS 配音（v54） ---------------- */

    /** TTS 合成结果：audioBase64（mp3 data，可能带 data:audio/mp3;base64, 前缀）、simulated、渠道信息 */
    public record TtsResult(boolean ok, boolean simulated, String audioBase64, int latencyMs,
                            ModelProvider provider, ModelChannel channel, List<Attempt> attempted,
                            String reason, String code, Integer retryAfter) {
    }

    /** TTS HTTP 层返回：ok、HTTP status、错误原因、audioB64（base64 mp3）、错误码、retryAfter（429 时秒数） */
    public record TtsHttp(boolean ok, Integer status, String reason, String audioB64,
                          String code, Integer retryAfter) {
    }

    /** 语音合成（带故障转移）：
     *  - endpoint 直接用 provider.apiUrl（MiniMax t2a_v2 是完整端点，不再拼 /chat/completions）
     *  - body: { model, text, voice_setting:{voice_id, speed}, audio_setting:{format, sample_rate} }
     *  - 响应解析：data.audio（base64 mp3，可能带前缀）/ 原始 audio 字段 / 直接 base64 文本
     *  - 无 key 渠道：模拟返回（simulated=true，不烧积分） */
    public TtsResult invokeTts(ModelCatalog model, String text, String voiceId, Double speed,
                               String userId, String nodeName) {
        String modelId = model.getId();
        List<ModelChannel> list = channelMapper.selectList(new LambdaQueryWrapper<ModelChannel>()
                .eq(ModelChannel::getModelCatalogId, modelId)
                .eq(ModelChannel::getEnabled, 1)
                .orderByAsc(ModelChannel::getPriority));
        List<ModelChannel> candidates = new ArrayList<>(list);
        if (candidates.isEmpty()) {
            ModelChannel direct = new ModelChannel();
            direct.setProviderId(model.getProviderId());
            candidates.add(direct);
        }
        Map<Integer, List<ModelChannel>> groups = new LinkedHashMap<>();
        for (ModelChannel c : candidates) {
            int k = c.getPriority() == null ? 1 : c.getPriority();
            groups.computeIfAbsent(k, x -> new ArrayList<>()).add(c);
        }
        List<Integer> keys = new ArrayList<>(groups.keySet());
        keys.sort(Integer::compareTo);
        List<ModelChannel> ordered = new ArrayList<>();
        for (int k : keys) {
            List<ModelChannel> g = groups.get(k);
            ordered.add(g.size() == 1 ? g.get(0) : weightedPick(g));
        }
        List<Attempt> attempted = new ArrayList<>();
        String lastReason = "无可用渠道";
        String lastCode = null;
        Integer lastRetryAfter = null;
        long started = System.currentTimeMillis();
        for (ModelChannel ch : ordered) {
            ModelProvider provider = ch.getProviderId() == null ? null : providerMapper.selectById(ch.getProviderId());
            if (provider == null || !"active".equals(provider.getStatus())) {
                continue;
            }
            String channelId = ch.getId();
            String providerName = provider.getName() == null ? "" : provider.getName();
            int retries = intOr(ch.getRetries(), intOr(provider.getRetries(), 2));
            boolean hasKey = !nz(provider.getApiKey()).isBlank();
            String lastChannelReason = "";
            String channelCode = null;
            Integer channelRetryAfter = null;
            for (int attempt = 0; attempt <= retries; attempt++) {
                if (!hasKey) {
                    /* 演示渠道（无 key）：模拟成功不出网——返回占位音频（由调用方生成静音） */
                    markChannel(channelId, "ok", "");
                    attempted.add(new Attempt(channelId == null ? "" : channelId, providerName, true, null));
                    return new TtsResult(true, true, null, (int) (System.currentTimeMillis() - started),
                            provider, ch, attempted, null, null, null);
                }
                TtsHttp r = callTtsHttp(provider, model, text, voiceId, speed, userId, nodeName);
                if (r.ok()) {
                    markChannel(channelId, "ok", "");
                    attempted.add(new Attempt(channelId == null ? "" : channelId, providerName, true, null));
                    return new TtsResult(true, false, r.audioB64(), (int) (System.currentTimeMillis() - started),
                            provider, ch, attempted, null, null, null);
                }
                lastChannelReason = r.reason() == null ? "未知错误" : r.reason();
                channelCode = r.code();
                channelRetryAfter = r.retryAfter();
                if (!isRetryableFail(r.status(), lastChannelReason)) {
                    break;
                }
            }
            attempted.add(new Attempt(channelId == null ? "" : channelId, providerName, false, lastChannelReason));
            markChannel(channelId, "fail", lastChannelReason.length() > 200 ? lastChannelReason.substring(0, 200) : lastChannelReason);
            lastReason = lastChannelReason;
            lastCode = channelCode;
            lastRetryAfter = channelRetryAfter;
        }
        return new TtsResult(false, false, null, (int) (System.currentTimeMillis() - started),
                null, null, attempted,
                "尝试了 " + attempted.size() + " 个渠道，最终错误：" + lastReason, lastCode, lastRetryAfter);
    }

    /** 慢图像模型超时提示（仅日志/信息用途；统一出网仍为 600s 上限） */
    private static int imageTimeoutSec(String modelCode) {
        String n = String.valueOf(modelCode == null ? "" : modelCode).toLowerCase();
        String[] slow = {"gpt-image", "dall-e-3", "dall-e-2", "kling", "seedream", "flux", "recraft", "ideogram", "imagen", "sora"};
        for (String s : slow) {
            if (n.contains(s)) {
                return 300;
            }
        }
        return 90;
    }

    /** 图片生成 size 归一：{width,height} 对象 / 比例简写 / 分辨率简写 / WxH|W*H|W×H -> WIDTHxHEIGHT */
    static String normalizeImageSize(Object raw) {
        if (raw instanceof Map<?, ?> o) {
            Object w = o.get("width");
            Object h = o.get("height");
            if (w instanceof Number nw && h instanceof Number nh && nw.doubleValue() > 0 && nh.doubleValue() > 0) {
                return nw.intValue() + "x" + nh.intValue();
            }
        }
        String s = String.valueOf(raw == null ? "" : raw).trim().toLowerCase();
        if (s.isEmpty()) {
            return "720x1280";
        }
        Map<String, String> ratio = new LinkedHashMap<>();
        ratio.put("9:16", "720x1280");
        ratio.put("16:9", "1280x720");
        ratio.put("4:3", "1024x768");
        ratio.put("3:4", "768x1024");
        ratio.put("1:1", "1024x1024");
        if (ratio.containsKey(s)) {
            return ratio.get(s);
        }
        if ("720p".equals(s)) {
            return "720x1280";
        }
        if ("1080p".equals(s)) {
            return "1080x1920";
        }
        java.util.regex.Matcher m = Pattern.compile("^(\\d+)[*x×](\\d+)$").matcher(s);
        if (m.find()) {
            return m.group(1) + "x" + m.group(2);
        }
        return "720x1280";
    }

    /** [v74] 图片分辨率（1K/2K/4K）× 比例（9:16 等） -> 最终尺寸 WIDTHxHEIGHT。
     *  1K=1080 档（默认）、2K=1440 档、4K=2160 档：以「高」（9:16/3:4/4:3 的竖向）或「短边基准」推导。
     *  约定：分辨率档位按竖向长边（高度）归一——
     *    - 竖向（9:16 / 3:4）：高=base，宽=按比例推导
     *    - 横向（16:9 / 4:3）：宽=base，高=按比例推导
     *    - 方形（1:1）：base x base
     *  ⚠️ [v74c] 8api 上游要求宽高都必须能被 16 整除（否则 HTTP 400 "Invalid size ... divisible by 16"）
     *    → 结果宽高统一对齐到 16 的倍数（向下取整）。
     *  与 AssetService.ratioSize 保持同一基准（该处同样对齐），确保真实生成与演示占位尺寸一致。 */
    /** [v76l] 上游最小像素预算（gpt-image 系）：总面积低于该值会被拒 ——
     *  实测 9:16 的 1K 档 `608x1072`（≈0.65MP）返回 400
     *  "Requested resolution is below the current minimum pixel budget"。
     *  → 统一以 1MP（1024×1024）为下限，不足则**等比放大**（留 2% 余量）后再对齐 16。 */
    private static final long MIN_IMAGE_PIXELS = 1024L * 1024L;

    static String imageSizeFor(String ratio, String resolution) {
        String r = ratio == null || ratio.isBlank() ? "9:16" : ratio.trim();
        String res = resolution == null || resolution.isBlank() ? "1K" : resolution.trim().toUpperCase();
        int base;
        switch (res) {
            case "2K" -> base = 1440;
            case "4K" -> base = 2160;
            default -> base = 1080; // 1K
        }
        int w, h;
        switch (r) {
            case "16:9" -> { w = base; h = Math.round(base * 9f / 16f); }
            case "4:3" -> { w = base; h = Math.round(base * 3f / 4f); }
            case "3:4" -> { w = Math.round(base * 3f / 4f); h = base; }
            case "1:1" -> { w = base; h = base; }
            default -> { w = Math.round(base * 9f / 16f); h = base; } // 9:16 竖屏
        }
        int aw = (int) Math.floor(w / 16.0) * 16;
        int ah = (int) Math.floor(h / 16.0) * 16;
        /* [v76l] 面积低于上游最小像素预算 → 等比放大（保持画面比例），再对齐 16 */
        if ((long) aw * ah < MIN_IMAGE_PIXELS) {
            double scale = Math.sqrt(MIN_IMAGE_PIXELS / (double) ((long) aw * ah)) * 1.02;
            aw = (int) Math.ceil(aw * scale / 16.0) * 16;
            ah = (int) Math.ceil(ah * scale / 16.0) * 16;
            while ((long) aw * ah < MIN_IMAGE_PIXELS) {
                aw += 16;
                ah += 16;
            }
        }
        return aw + "x" + ah;
    }

    /** 图像/视频通用故障转移选路（与 invokeChat 同构） */
    private GenOutcome genLoop(ModelCatalog model, String kind, Map<String, Object> payload,
                               String userId, String nodeName) {
        String modelId = model.getId();
        List<ModelChannel> list = channelMapper.selectList(new LambdaQueryWrapper<ModelChannel>()
                .eq(ModelChannel::getModelCatalogId, modelId)
                .eq(ModelChannel::getEnabled, 1)
                .orderByAsc(ModelChannel::getPriority));
        List<ModelChannel> candidates = new ArrayList<>(list);
        if (candidates.isEmpty()) {
            ModelChannel direct = new ModelChannel();
            direct.setProviderId(model.getProviderId());
            candidates.add(direct);
        }
        Map<Integer, List<ModelChannel>> groups = new LinkedHashMap<>();
        for (ModelChannel c : candidates) {
            int k = c.getPriority() == null ? 1 : c.getPriority();
            groups.computeIfAbsent(k, x -> new ArrayList<>()).add(c);
        }
        List<Integer> keys = new ArrayList<>(groups.keySet());
        keys.sort(Integer::compareTo);
        List<ModelChannel> ordered = new ArrayList<>();
        for (int k : keys) {
            List<ModelChannel> g = groups.get(k);
            ordered.add(g.size() == 1 ? g.get(0) : weightedPick(g));
        }
        List<Attempt> attempted = new ArrayList<>();
        String lastReason = "无可用渠道";
        String lastCode = null;
        Integer lastRetryAfter = null;
        long started = System.currentTimeMillis();
        for (ModelChannel ch : ordered) {
            ModelProvider provider = ch.getProviderId() == null ? null : providerMapper.selectById(ch.getProviderId());
            if (provider == null || !"active".equals(provider.getStatus())) {
                continue;
            }
            String channelId = ch.getId();
            String providerName = provider.getName() == null ? "" : provider.getName();
            int retries = intOr(ch.getRetries(), intOr(provider.getRetries(), 2));
            boolean hasKey = !nz(provider.getApiKey()).isBlank();
            String lastChannelReason = "";
            String channelCode = null;
            Integer channelRetryAfter = null;
            for (int attempt = 0; attempt <= retries; attempt++) {
                if (!hasKey) {
                    // 演示渠道（无 key）：模拟成功不出网
                    long ms = ThreadLocalRandom.current().nextInt(300, 800);
                    String simUrl = null;
                    String simTaskId = null;
                    if ("image".equals(kind)) {
                        simUrl = "https://placehold.co/540x960/241F35/E8DEFF?text="
                                + URLEncoder.encode(nz(model.getModelCode()), StandardCharsets.UTF_8);
                    } else {
                        simTaskId = "simulated-" + System.currentTimeMillis();
                    }
                    markChannel(channelId, "ok", "");
                    attempted.add(new Attempt(channelId == null ? "" : channelId, providerName, true, null));
                    return new GenOutcome(true, true, simUrl, simTaskId, (int) ms, provider, ch, attempted,
                            null, null, null);
                }
                GenHttp r = callGenHttp(provider, model, kind, payload, userId, nodeName);
                if (r.ok()) {
                    markChannel(channelId, "ok", "");
                    attempted.add(new Attempt(channelId == null ? "" : channelId, providerName, true, null));
                    return new GenOutcome(true, false, r.imageUrl(), r.taskId(),
                            (int) (System.currentTimeMillis() - started), provider, ch, attempted, null, null, null);
                }
                lastChannelReason = r.reason() == null ? "未知错误" : r.reason();
                channelCode = r.code();
                channelRetryAfter = r.retryAfter();
                if (!isRetryableFail(r.status(), lastChannelReason)) {
                    break;
                }
            }
            attempted.add(new Attempt(channelId == null ? "" : channelId, providerName, false, lastChannelReason));
            markChannel(channelId, "fail", lastChannelReason.length() > 200 ? lastChannelReason.substring(0, 200) : lastChannelReason);
            lastReason = lastChannelReason;
            lastCode = channelCode;
            lastRetryAfter = channelRetryAfter;
        }
        return new GenOutcome(false, false, null, null, (int) (System.currentTimeMillis() - started),
                null, null, attempted,
                "尝试了 " + attempted.size() + " 个渠道，最终错误：" + lastReason, lastCode, lastRetryAfter);
    }

    /** 单渠道 TTS 真实 HTTP：provider.apiUrl 即完整端点（MiniMax t2a_v2），返回 base64 音频 */
    private TtsHttp callTtsHttp(ModelProvider provider, ModelCatalog model, String text, String voiceId,
                                Double speed, String userId, String nodeName) {
        String endpoint = nz(provider.getApiUrl()).trim();
        if (endpoint.isEmpty()) {
            return new TtsHttp(false, null, "供应商未配置 API 地址", null, null, null);
        }
        String providerName = nz(provider.getName());
        String modelCode = nz(model.getModelCode());
        String upstreamModel = effectiveModel(model);
        /* [v59p] 两种 TTS 协议：MiniMax t2a_v2 与 OpenAI 兼容 /audio/speech */
        String protocol = nz(provider.getProtocol()).toLowerCase(java.util.Locale.ROOT);
        boolean miniMaxTts = endpoint.toLowerCase(java.util.Locale.ROOT).contains("t2a")
                || protocol.contains("minimax");
        /* 注意：不能改写 endpoint 本身（MiniMax 分支的 lambda 依赖它 effectively final） */
        String ttsEndpoint = endpoint;
        if (!miniMaxTts && !endpoint.toLowerCase(java.util.Locale.ROOT).endsWith("/audio/speech")) {
            ttsEndpoint = endpoint.replaceAll("/+$", "") + "/audio/speech";
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", upstreamModel);
        if (miniMaxTts) {
            body.put("text", text == null ? "" : text);
            Map<String, Object> vs = new LinkedHashMap<>();
            vs.put("voice_id", voiceId == null || voiceId.isBlank() ? "male-qn-qingse" : voiceId);
            vs.put("speed", speed == null ? 1.0 : speed);
            body.put("voice_setting", vs);
            Map<String, Object> as = new LinkedHashMap<>();
            as.put("format", "mp3");
            as.put("sample_rate", 32000);
            body.put("audio_setting", as);
        } else {
            body.put("input", text == null ? "" : text);
            body.put("voice", openAiTtsVoice(voiceId));
            body.put("speed", speed == null ? 1.0 : speed);
            body.put("response_format", "mp3");
        }
        String bodyJson = write(body);
        Map<String, String> headers = buildProviderHeaders(provider);
        String key = nz(provider.getApiKey());
        long started = System.currentTimeMillis();
        if (!miniMaxTts) {
            return callOpenAiTts(provider, ttsEndpoint, headers, key, bodyJson, body, userId, nodeName,
                    providerName, modelCode, upstreamModel, started);
        }
        try {
            HttpResponse<String> res = KeyGate.run(key.isBlank() ? providerName : key,
                    () -> postUnchecked(endpoint, headers, bodyJson, EXTERNAL_TIMEOUT_SEC));
            if (res.statusCode() == 429) {
                int retryAfter = parseRetryAfter(res.headers().firstValue("retry-after").orElse(null));
                try {
                    Thread.sleep(5000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                res = KeyGate.run(key.isBlank() ? providerName : key,
                        () -> postUnchecked(endpoint, headers, bodyJson, EXTERNAL_TIMEOUT_SEC));
                if (res.statusCode() == 429) {
                    String reason = "HTTP 429" + briefBody(res.body());
                    logThirdParty(userId, nodeName, providerName, modelCode, upstreamModel, endpoint, "POST",
                            body, res.statusCode(), truncateJson(res.body()), reason, "",
                            (int) (System.currentTimeMillis() - started));
                    return new TtsHttp(false, 429, reason, null, "UPSTREAM_RATE_LIMITED", retryAfter);
                }
            }
            String text2 = res.body() == null ? "" : res.body();
            if (res.statusCode() < 200 || res.statusCode() >= 300) {
                String reason = "HTTP " + res.statusCode() + briefBody(text2);
                logThirdParty(userId, nodeName, providerName, modelCode, upstreamModel, endpoint, "POST",
                        body, res.statusCode(), truncateJson(text2), reason, "",
                        (int) (System.currentTimeMillis() - started));
                return new TtsHttp(false, res.statusCode(), reason, null, null, null);
            }
            String audioB64 = extractAudioB64(text2);
            String reason = null;
            if (audioB64 == null || audioB64.isEmpty()) {
                reason = "未返回音频数据";
            }
            logThirdParty(userId, nodeName, providerName, modelCode, upstreamModel, endpoint, "POST",
                    body, res.statusCode(), truncateJson(text2), reason == null ? "" : reason, "",
                    (int) (System.currentTimeMillis() - started));
            return new TtsHttp(reason == null, res.statusCode(), reason, audioB64, null, null);
        } catch (Exception e) {
            long elapsed = System.currentTimeMillis() - started;
            String msg = String.valueOf(e.getMessage());
            boolean isTimeout = msg.toLowerCase().contains("timeout") || msg.toLowerCase().contains("timed out");
            String reason = isTimeout
                    ? "请求超时（" + EXTERNAL_TIMEOUT_SEC + "s，实际等待 " + elapsed + "ms）"
                    : "网络异常：" + msg;
            logThirdParty(userId, nodeName, providerName, modelCode, upstreamModel, endpoint, "POST",
                    body, null, null, reason, "", (int) elapsed);
            return new TtsHttp(false, null, reason, null, isTimeout ? "TIMEOUT" : null, null);
        }
    }

    /** [v59p] OpenAI 兼容 TTS：POST {api}/audio/speech，响应即原始音频字节 → base64 交接给上层存储 */
    private TtsHttp callOpenAiTts(ModelProvider provider, String endpoint, Map<String, String> headers, String key,
                                  String bodyJson, Map<String, Object> body, String userId, String nodeName,
                                  String providerName, String modelCode, String upstreamModel, long started) {
        try {
            HttpResponse<byte[]> res = KeyGate.run(key.isBlank() ? providerName : key,
                    () -> postUncheckedBytes(endpoint, headers, bodyJson, EXTERNAL_TIMEOUT_SEC));
            if (res.statusCode() == 429) {
                int retryAfter = parseRetryAfter(res.headers().firstValue("retry-after").orElse(null));
                try {
                    Thread.sleep(5000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                res = KeyGate.run(key.isBlank() ? providerName : key,
                        () -> postUncheckedBytes(endpoint, headers, bodyJson, EXTERNAL_TIMEOUT_SEC));
                if (res.statusCode() == 429) {
                    String reason = "HTTP 429" + briefBody(new String(res.body() == null ? new byte[0] : res.body(), StandardCharsets.UTF_8));
                    logThirdParty(userId, nodeName, providerName, modelCode, upstreamModel, endpoint, "POST",
                            body, res.statusCode(), reason, reason, "",
                            (int) (System.currentTimeMillis() - started));
                    return new TtsHttp(false, 429, reason, null, "UPSTREAM_RATE_LIMITED", retryAfter);
                }
            }
            byte[] raw = res.body() == null ? new byte[0] : res.body();
            if (res.statusCode() < 200 || res.statusCode() >= 300) {
                String errText = new String(raw, StandardCharsets.UTF_8);
                String reason = "HTTP " + res.statusCode() + briefBody(errText);
                logThirdParty(userId, nodeName, providerName, modelCode, upstreamModel, endpoint, "POST",
                        body, res.statusCode(), truncateJson(errText), reason, "",
                        (int) (System.currentTimeMillis() - started));
                return new TtsHttp(false, res.statusCode(), reason, null, null, null);
            }
            if (raw.length == 0) {
                logThirdParty(userId, nodeName, providerName, modelCode, upstreamModel, endpoint, "POST",
                        body, res.statusCode(), "(空响应)", "未返回音频数据", "",
                        (int) (System.currentTimeMillis() - started));
                return new TtsHttp(false, res.statusCode(), "未返回音频数据", null, null, null);
            }
            String audioB64 = Base64.getEncoder().encodeToString(raw);
            logThirdParty(userId, nodeName, providerName, modelCode, upstreamModel, endpoint, "POST",
                    body, res.statusCode(), "(mp3 音频 " + raw.length + " 字节)", "", "",
                    (int) (System.currentTimeMillis() - started));
            return new TtsHttp(true, res.statusCode(), null, audioB64, null, null);
        } catch (Exception e) {
            long elapsed = System.currentTimeMillis() - started;
            String msg = String.valueOf(e.getMessage());
            boolean isTimeout = msg.toLowerCase().contains("timeout") || msg.toLowerCase().contains("timed out");
            String reason = isTimeout
                    ? "请求超时（" + EXTERNAL_TIMEOUT_SEC + "s，实际等待 " + elapsed + "ms）"
                    : "网络异常：" + msg;
            logThirdParty(userId, nodeName, providerName, modelCode, upstreamModel, endpoint, "POST",
                    body, null, null, reason, "", (int) elapsed);
            return new TtsHttp(false, null, reason, null, isTimeout ? "TIMEOUT" : null, null);
        }
    }

    /** 从 TTS 响应提取 base64 音频：优先 data.audio，其次顶层 audio，再退化为整段（若本身是 base64） */
    private String extractAudioB64(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        JsonNode data = tryParse(text);
        if (data != null) {
            JsonNode d = data.get("data");
            if (d != null) {
                JsonNode audio = d.get("audio");
                if (audio != null && audio.isTextual()) {
                    return stripDataPrefix(audio.asText());
                }
            }
            JsonNode audio = data.get("audio");
            if (audio != null && audio.isTextual()) {
                return stripDataPrefix(audio.asText());
            }
            JsonNode arr = data.get("data");
            if (arr != null && arr.isArray() && !arr.isEmpty() && arr.get(0) != null) {
                JsonNode a0 = arr.get(0);
                if (a0.get("audio") != null && a0.get("audio").isTextual()) {
                    return stripDataPrefix(a0.get("audio").asText());
                }
                if (a0.get("data") != null && a0.get("data").isTextual()) {
                    return stripDataPrefix(a0.get("data").asText());
                }
            }
        }
        return null;
    }

    private static String stripDataPrefix(String b64) {
        int idx = b64.indexOf("base64,");
        return idx >= 0 ? b64.substring(idx + 7) : b64;
    }

    /** 单渠道 image/video 真实 HTTP（对齐线上 callViaChannel 的 image/video 分支）
     *  [v131] DashScope 原生视频：按 provider.protocol == "dashscope-video" 分流 */
    private GenHttp callGenHttp(ModelProvider provider, ModelCatalog model, String kind,
                                Map<String, Object> payload, String userId, String nodeName) {
        String base = providerBase(nz(provider.getApiUrl()));
        boolean dsVideo = "video".equals(kind) && isDashScopeVideoProvider(provider);
        boolean arkVideo = "video".equals(kind) && isArkVideoProvider(provider);
        String path;
        Map<String, Object> body;
        if (dsVideo) {
            /* DashScope 原生视频：POST /api/v1/services/aigc/video-generation/video-synthesis */
            path = "/api/v1/services/aigc/video-generation/video-synthesis";
            body = new LinkedHashMap<>();
            body.put("model", effectiveModel(model));
            /* input：优先预构建的 __input，否则从平坦 payload 转换 */
            @SuppressWarnings("unchecked")
            Map<String, Object> input = (Map<String, Object>) payload.get("__input");
            if (input == null) {
                input = new LinkedHashMap<>();
                input.put("prompt", payload.getOrDefault("prompt", ""));
                /* images[] / image → media[{type:"reference_image", url}] */
                List<Map<String, String>> media = new ArrayList<>();
                @SuppressWarnings("unchecked")
                List<String> imgs = (List<String>) payload.get("images");
                if (imgs != null) {
                    for (String u : imgs) {
                        if (u != null && !u.isEmpty()) {
                            Map<String, String> m = new LinkedHashMap<>();
                            m.put("type", "reference_image");
                            m.put("url", u);
                            media.add(m);
                        }
                    }
                }
                String single = (String) payload.get("image");
                if (media.isEmpty() && single != null && !single.isEmpty()) {
                    Map<String, String> m = new LinkedHashMap<>();
                    m.put("type", "reference_image");
                    m.put("url", single);
                    media.add(m);
                }
                input.put("media", media);
            }
            body.put("input", input);
            /* parameters：优先预构建的 __params，否则从平坦 payload 转换 */
            @SuppressWarnings("unchecked")
            Map<String, Object> params = (Map<String, Object>) payload.get("__params");
            if (params == null) {
                params = new LinkedHashMap<>();
                String sz = String.valueOf(payload.getOrDefault("size", "720p")).toUpperCase();
                params.put("resolution", sz.endsWith("P") ? sz : "720P");
                if (payload.containsKey("ratio")) params.put("ratio", payload.get("ratio"));
                else if (payload.containsKey("aspect_ratio")) params.put("ratio", payload.get("aspect_ratio"));
                else params.put("ratio", "16:9");
                if (payload.get("duration") instanceof Number dn) {
                    /* [v145] 上限取 model_catalog.max_duration（后台可配置），未配置按模型族回退（2.5→30，其余→15） */
                    int dur = Math.min(Math.max(dn.intValue(), 4), videoMaxDurationSec(model));
                    params.put("duration", dur);
                }
                params.put("watermark", false);
            }
            body.put("parameters", params);
        } else if (arkVideo) {
            /* [v141] 火山方舟 Ark 多模态创作视频：POST /contents/generations/tasks
             * body: { model, content:[{type:text,text},{type:image_url,image_url:{url}}],
             *         ratio, resolution, duration, watermark }
             * 注意：Ark 的 ratio 支持 16:9/9:16/1:1/4:3/3:4/21:9/adaptive；resolution 仅 480p/720p/1080p（小写） */
            path = "/contents/generations/tasks";
            body = new LinkedHashMap<>();
            body.put("model", effectiveModel(model));
            List<Map<String, Object>> content = new ArrayList<>();
            content.add(Map.of("type", "text", "text", payload.getOrDefault("prompt", "")));
            List<Map<String, Object>> imgRefs = new ArrayList<>();
            /* [v151] Ark 三场景互斥（官方 doc/82379/1393047）：
                 ① 图生视频-首帧      role=first_frame（1 张）
                 ② 图生视频-首尾帧    role=first_frame + last_frame（**恰好 2 张**）
                 ③ 多模态参考生视频   role=reference_image（Seedance 2.0 系列 1~9 张）
               三者**不可混用**：首尾帧模式必须全部打 first/last，参考模式必须全部打 reference_image。
               本方法按 payload 内部键 __imageMode == "firstlast" 分流（由 ShotGenService 注入）。 */
            boolean firstLastMode = "firstlast".equalsIgnoreCase(
                    String.valueOf(payload.getOrDefault("__imageMode", "")));
            List<String> urls = new ArrayList<>();
            @SuppressWarnings("unchecked")
            List<String> imgs = (List<String>) payload.get("images");
            if (imgs != null) {
                for (String u : imgs) {
                    if (u != null && !u.trim().isEmpty()) {
                        urls.add(u.trim());
                    }
                }
            }
            String single = (String) payload.get("image");
            if (urls.isEmpty() && single != null && !single.trim().isEmpty()) {
                urls.add(single.trim());
            }
            for (int i = 0; i < urls.size(); i++) {
                String role;
                if (firstLastMode) {
                    /* 首尾帧：第 1 张首帧、第 2 张尾帧；超出 2 张忽略（ShotGenService 已校验恰好 2 张） */
                    role = i == 0 ? "first_frame" : (i == 1 ? "last_frame" : null);
                    if (role == null) {
                        log.warn("[v151] 首尾帧模式收到超过 2 张图，忽略第 {} 张", i + 1);
                        continue;
                    }
                } else {
                    role = "reference_image";
                }
                imgRefs.add(Map.of("type", "image_url", "image_url", Map.of("url", urls.get(i)), "role", role));
            }
            content.addAll(imgRefs);
            /* [v221] 参考视频（Seedance 2.0 系列多模态参考生视频，官方 doc/6492/2595411 + 创建任务 API）：
               content 追加 {type:"video_url", role:"reference_video", video_url:{url}}。
               官方约束：
                 ① 格式 mp4 / mov；单段 [2,15]s；最多 3 段；所有视频总时长 ≤15s；单个 ≤200MB；
                 ② 提示词里用「视频1 / 视频2」按 content 顺序指代（所以顺序必须稳定）；
                 ③ 2.x 不支持直接上传含真人人脸的参考视频（需 LAS 素材库白名单）；
                 ④ 与「图生视频-首尾帧」是两个任务类型，ShotGenService 已在首尾帧模式不注入本键。
               放在 image 之后、audio 之前：顺序 = 图片 → 视频 → 音频，与官方「图片(9)/视频(3)/音频(3)」一致。 */
            @SuppressWarnings("unchecked")
            List<String> refVideoUrls = (List<String>) payload.get("__refVideoUrls");
            if (refVideoUrls != null && !refVideoUrls.isEmpty()) {
                int addedVideos = 0;
                /* [v236-fix] 记录**实际下发**的 URL 列表（截断后的真实值），
                   用于零成本核对「视频复刻的参考视频是否已去原声」：
                   看这条日志就能判断给上游的是 _muted.mp4 还是原始带音轨文件，
                   不必真发一次生成请求去翻 request_params（用户明确反对拿真实生成做验证）。 */
                java.util.List<String> injectedVideoUrls = new java.util.ArrayList<>();
                for (String vu : refVideoUrls) {
                    if (vu == null || vu.isBlank() || addedVideos >= 3) {
                        continue;
                    }
                    /* [v269-修] 🔴 根上拦一道格式闸：官方只接受 mp4 / mov。
                       为什么要在这里拦：深度动捕产物是浏览器用 WebCodecs 编的 **webm(VP8)**，
                       一旦上游拿到的是它，Ark 只会回
                       `400 content[2] ... the parameter video format specified in the request is not valid`——
                       用户完全看不懂，而真实原因是「没转成 mp4 就发出去了」（2026-10-27 已实际发生）。
                       ShotGenService 现在保证先转 mp4，这里是最后一道防线：宁可本地报一句人话，
                       也不要把不支持的格式发给上游白烧一次调用。 */
                    if (!isArkVideoFormat(vu)) {
                        throw ApiException.badRequest("参考视频格式不支持（" + videoExtOf(vu)
                                + "）：火山 Ark 只接受 mp4 / mov，请先把参考视频转成 mp4 再生成");
                    }
                    content.add(Map.of("type", "video_url", "role", "reference_video",
                            "video_url", Map.of("url", vu.trim())));
                    injectedVideoUrls.add(vu.trim());
                    addedVideos++;
                }
                log.info("[v221] Ark 报文已注入参考视频 {} 段：{}", addedVideos, injectedVideoUrls);
            }
            /* [v218] 音色参考（Seedance 2.0/2.5，官方 doc/82379/1393047）：
               content 追加 {type:"audio_url", role:"reference_audio", audio_url:{url}}。
               官方硬约束：
                 ① 音频**不能作为唯一输入** → 必须同时有 ≥1 个参考图/视频
                    （无图时 ShotGenService 不会注入 __voiceUrls，这里再兜一道：无图直接丢弃音频）；
                 ② 2.0 系列单段 [2,15]s、最多 3 段、合计 ≤15s（2.5 为 [2,30]s / 10 段）；
                    本项目音色在资产上传时就已裁到 [2,5]s，天然合规；
                 ③ 提示词需用「参考<音频N>中的音色」指代（由 ShotGenService 在提示词前补，序号与这里一致）。
               仅 Ark 通道有此分支：8api/DashScope 不认 audio_url，会直接报参数错误。 */
            @SuppressWarnings("unchecked")
            List<String> voiceUrls = (List<String>) payload.get("__voiceUrls");
            if (voiceUrls != null && !voiceUrls.isEmpty()) {
                if (imgRefs.isEmpty()) {
                    log.warn("[v218] 收到音色参考但本次无参考图，按官方约束丢弃音频（音频不能作为唯一输入）");
                } else {
                    int added = 0;
                    for (String vu : voiceUrls) {
                        if (vu == null || vu.isBlank() || added >= 3) {
                            continue;
                        }
                        content.add(Map.of("type", "audio_url", "role", "reference_audio",
                                "audio_url", Map.of("url", vu.trim())));
                        added++;
                    }
                    log.info("[v218] Ark 报文已注入音色参考 {} 段", added);
                }
            }
            body.put("content", content);            /* size（720p/480p）→ Ark 小写 resolution */
            String sz = String.valueOf(payload.getOrDefault("size", "720p")).toLowerCase();
            if (sz.contains("1080")) body.put("resolution", "1080p");
            else if (sz.contains("540")) body.put("resolution", "480p");
            else body.put("resolution", "720p");
            /* ratio：8api 比例键（aspect_ratio/ratio）转 Ark
               [v151] 首尾帧模式下官方要求 ratio **必须为 adaptive**（自动沿用首帧宽高比），
               否则上游异步报错。此处强制覆盖，避免用户选的比例把首帧拉变形。 */
            if (firstLastMode) {
                body.put("ratio", "adaptive");
            } else {
                Object ratio = payload.get("ratio");
                if (ratio == null) ratio = payload.get("aspect_ratio");
                body.put("ratio", ratio == null ? "16:9" : String.valueOf(ratio));
            }
            /* duration 纯数字秒：默认按模型族钳 [4, max]（Seedance 2.0 mini 官方 4~15s，2.5 系列 4~30s）；
               上限取 model_catalog.max_duration（后台可配置，NULL 时按模型族回退 15/30）——
               曾误写成 2~12 导致 15s 被截成 12s；超出范围钳制，避免上游拒绝 */
            if (payload.get("duration") instanceof Number dn) {
                int max = videoMaxDurationSec(model);
                int dur = Math.min(Math.max(dn.intValue(), 4), max);
                body.put("duration", dur);
            }
            body.put("watermark", false);
        } else {
            path = "image".equals(kind) ? "/images/generations" : "/video/generations";
            body = new LinkedHashMap<>(payload);
            body.remove("__ds");
            body.remove("__input");
            body.remove("__params");
            body.remove("__imageMode");   /* [v151] 内部键，仅 ark-video 分支消费，不得下发上游 */
            body.remove("__voiceUrls");   /* [v218] 同上：音色参考只在 Ark content[] 里表达，扁平体不得透传 */
            body.remove("__refVideoUrls"); /* [v221] 参考视频同样只在 Ark content[] 里表达 */
            body.put("model", effectiveModel(model));

            /* [v308] 🔴 火山方舟的**图像**接口只认单数 `image`（string 或 string[]）。
               复数 `images` 不会报错，会被**静默忽略** —— 上游直接当纯文生图，产出与参考图毫无关系。
               实测（2026-11-09 形象换装探针）：同一份报文走 `images` → 出图是一个跟原照片无关的路人；
               改走 `image` 并故意给一个取不到的地址 → 上游立刻 400
               `InvalidParameter ... Error while downloading`，反过来证明这个字段确实被读。
               同一次排查还发现二个坑：Ark 默认给成品打「AI生成」水印（其余分支早就显式关掉了，
               只有这条扁平分支漏了），所以这里补 `watermark=false`。
               只对 Ark 生效：8api 那类 OpenAI 兼容中转认的是复数 `images`，不能一起改。 */
            if ("image".equals(kind) && isArkHost(provider)) {
                Object imgs = body.remove("images");
                if (imgs != null) {
                    body.put("image", imgs);
                }
                body.put("watermark", false);
            }
        }
        String endpoint = base + path;
        String providerName = nz(provider.getName());
        String modelCode = nz(model.getModelCode());
        String upstreamModel = effectiveModel(model);
        Map<String, String> headers = buildProviderHeaders(provider);
        /* [v131] DashScope 视频需要异步头 X-DashScope-Async:enable */
        if (dsVideo) {
            headers.put("X-DashScope-Async", "enable");
        }
        String bodyJson = write(body);
        String key = nz(provider.getApiKey());
        long started = System.currentTimeMillis();
        try {
            HttpResponse<String> res = KeyGate.run(key.isBlank() ? providerName : key,
                    () -> postUnchecked(endpoint, headers, bodyJson, EXTERNAL_TIMEOUT_SEC));
            if (res.statusCode() == 429) {
                int retryAfter = parseRetryAfter(res.headers().firstValue("retry-after").orElse(null));
                try {
                    Thread.sleep(5000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                res = KeyGate.run(key.isBlank() ? providerName : key,
                        () -> postUnchecked(endpoint, headers, bodyJson, EXTERNAL_TIMEOUT_SEC));
                if (res.statusCode() == 429) {
                    String reason = "HTTP 429" + briefBody(res.body());
                    logThirdParty(userId, nodeName, providerName, modelCode, upstreamModel, endpoint, "POST",
                            body, res.statusCode(), truncateJson(res.body()), reason, "",
                            (int) (System.currentTimeMillis() - started));
                    return new GenHttp(false, 429, reason, null, null, "UPSTREAM_RATE_LIMITED", retryAfter,
                            (int) (System.currentTimeMillis() - started));
                }
            }
            String text = res.body() == null ? "" : res.body();
            if (res.statusCode() < 200 || res.statusCode() >= 300) {
                String reason = "HTTP " + res.statusCode() + briefBody(text);
                logThirdParty(userId, nodeName, providerName, modelCode, upstreamModel, endpoint, "POST",
                        body, res.statusCode(), truncateJson(text), reason, "",
                        (int) (System.currentTimeMillis() - started));
                return new GenHttp(false, res.statusCode(), reason, null, null, null, null,
                        (int) (System.currentTimeMillis() - started));
            }
            JsonNode data = tryParse(text);
            String imageUrl = null;
            String taskId = null;
            String reason = null;
            if ("image".equals(kind)) {
                JsonNode arr = data != null && data.get("data") != null && data.get("data").isArray()
                        ? data.get("data") : (data != null && data.isArray() ? data : null);
                if (arr != null && !arr.isEmpty() && arr.get(0) != null) {
                    JsonNode item = arr.get(0);
                    if (item.get("url") != null && item.get("url").isTextual()) {
                        imageUrl = item.get("url").asText();
                    } else if (item.get("b64_json") != null && item.get("b64_json").isTextual()) {
                        imageUrl = item.get("b64_json").asText();
                    }
                }
                if (imageUrl == null || imageUrl.isEmpty()) {
                    reason = "未返回图片地址";
                }
            } else {
                /* [v131] DashScope 原生视频响应：task_id 在 output.task_id */
                if (dsVideo) {
                    JsonNode out = data != null ? data.get("output") : null;
                    taskId = out != null && out.get("task_id") != null && out.get("task_id").isTextual()
                            ? out.get("task_id").asText() : null;
                } else {
                    /* [v141] 火山方舟 Ark 视频响应：id 在顶层（{"id":"...","status":"queued"}），firstText 已覆盖 */
                    taskId = firstText(data, "id", "task_id");
                    /* [v131] 8api 部分模型响应包在 data 层内：{"code":"success","data":{"task_id":"..."}} */
                    if (taskId == null && data != null && data.get("data") != null && data.get("data").isObject()) {
                        JsonNode dd = data.get("data");
                        taskId = firstText(dd, "id", "task_id");
                    }
                }
                if (taskId == null || taskId.isEmpty()) {
                    reason = "未返回任务ID";
                }
            }
            logThirdParty(userId, nodeName, providerName, modelCode, upstreamModel, endpoint, "POST",
                    body, res.statusCode(), truncateJson(text), reason == null ? "" : reason, taskId == null ? "" : taskId,
                    (int) (System.currentTimeMillis() - started));
            return new GenHttp(reason == null, res.statusCode(), reason, imageUrl, taskId, null, null,
                    (int) (System.currentTimeMillis() - started));
        } catch (Exception e) {
            long elapsed = System.currentTimeMillis() - started;
            String msg = String.valueOf(e.getMessage());
            boolean isTimeout = msg.toLowerCase().contains("timeout") || msg.toLowerCase().contains("timed out");
            String reason = isTimeout
                    ? "请求超时（" + EXTERNAL_TIMEOUT_SEC + "s，实际等待 " + elapsed + "ms）"
                    : "网络异常：" + msg;
            logThirdParty(userId, nodeName, providerName, modelCode, upstreamModel, endpoint, "POST",
                    body, null, null, reason, "", (int) elapsed);
            return new GenHttp(false, null, reason, null, null, isTimeout ? "TIMEOUT" : null, null,
                    (int) elapsed);
        }
    }

    /** [v269] 参考视频后缀是否被火山 Ark 接受（mp4 / mov）。无扩展名的签名直链放行，交给上游判。 */
    private static boolean isArkVideoFormat(String url) {
        String ext = videoExtOf(url);
        return ext.isEmpty() || ".mp4".equals(ext) || ".mov".equals(ext);
    }

    /** [v269] 取 URL 后缀（小写，已去掉 `?` 参数）；取不到返回空串。 */
    private static String videoExtOf(String url) {
        String p = url == null ? "" : url.trim();
        int q = p.indexOf('?');
        if (q >= 0) {
            p = p.substring(0, q);
        }
        int slash = p.lastIndexOf('/');
        String name = slash >= 0 ? p.substring(slash + 1) : p;
        int dot = name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot).toLowerCase(java.util.Locale.ROOT);
    }

    private static String firstText(JsonNode root, String... fields) {
        if (root == null) {
            return null;
        }
        for (String f : fields) {
            JsonNode n = root.get(f);
            if (n != null && n.isTextual() && !n.asText().isEmpty()) {
                return n.asText();
            }
        }
        JsonNode d = root.get("data");
        if (d != null && d.isObject()) {
            for (String f : fields) {
                JsonNode n = d.get(f);
                if (n != null && n.isTextual() && !n.asText().isEmpty()) {
                    return n.asText();
                }
            }
        }
        return null;
    }
}
