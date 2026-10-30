package com.yingju.sms;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yingju.common.ApiException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

/**
 * [v281] 阿里云短信（dysmsapi 2017-05-25，RPC 风格签名）。
 * 不引官方 SDK：只用 JDK17 自带 HttpClient + 手写 HMAC-SHA1 签名，避免为一个接口拉一串依赖。
 *
 * 报备要求（不满足会报 isv.SMS_SIGNATURE_ILLEGAL / isv.SMS_TEMPLATE_ILLEGAL）：
 *  - SignName 必须与控制台报备的签名逐字一致
 *  - TemplateCode 必须是「验证码类」模板，模板内容含 ${code} 占位符
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "yingju.sms.provider", havingValue = "aliyun")
public class AliyunSmsSender implements SmsSender {

    private static final String API_VERSION = "2017-05-25";
    private static final ObjectMapper OM = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    private final SmsProperties props;

    public AliyunSmsSender(SmsProperties props) {
        this.props = props;
        if (!props.aliyunReady()) {
            // 启动即失败，不允许「配了真实通道却缺 AK/签名/模板」→ 上线后才发现发不出去
            throw new IllegalStateException("yingju.sms.provider=aliyun 但 access-key-id / access-key-secret / "
                    + "sign-name / template-code 未配全，请检查 application.yml 或环境变量");
        }
    }

    @Override
    public void sendCode(String phone, String code, String scene) {
        Map<String, String> params = new TreeMap<>();
        params.put("AccessKeyId", props.getAccessKeyId().trim());
        params.put("Action", "SendSms");
        params.put("Format", "JSON");
        params.put("RegionId", props.getRegionId());
        params.put("SignatureMethod", "HMAC-SHA1");
        params.put("SignatureNonce", UUID.randomUUID().toString());
        params.put("SignatureVersion", "1.0");
        params.put("Timestamp", Instant.now().truncatedTo(ChronoUnit.SECONDS).toString());
        params.put("Version", API_VERSION);
        params.put("PhoneNumbers", phone);
        params.put("SignName", props.getSignName());
        params.put("TemplateCode", props.getTemplateCode());
        params.put("TemplateParam", "{\"code\":\"" + code + "\"}");

        String body;
        try {
            String canonical = canonicalQuery(params);
            String stringToSign = "POST" + "&" + enc("/") + "&" + enc(canonical);
            String signature = hmacSha1(props.getAccessKeySecret().trim() + "&", stringToSign);

            StringBuilder form = new StringBuilder(canonical);
            form.append('&').append(enc("Signature")).append('=').append(enc(signature));
            body = form.toString();
        } catch (Exception e) {
            log.error("[SMS] 签名计算失败 phone={} scene={}", phone, scene, e);
            throw ApiException.serverError("短信发送失败，请稍后重试");
        }

        HttpRequest req = HttpRequest.newBuilder(URI.create(props.getEndpoint()))
                .timeout(Duration.ofSeconds(8))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();

        String resp;
        try {
            resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)).body();
        } catch (Exception e) {
            log.error("[SMS] 调用阿里云失败 phone={} scene={} err={}", phone, scene, e.toString());
            throw ApiException.serverError("短信发送失败，请稍后重试");
        }

        JsonNode node;
        try {
            node = OM.readTree(resp);
        } catch (Exception e) {
            log.error("[SMS] 响应非 JSON phone={} resp={}", phone, resp);
            throw ApiException.serverError("短信发送失败，请稍后重试");
        }
        String ok = node.path("Code").asText("");
        if (!"OK".equals(ok)) {
            // 上游错误码只进日志（含 AK 泄露风险的信息不外抛），用户侧给统一文案
            log.error("[SMS] 发送被拒 phone={} scene={} code={} message={} requestId={}",
                    phone, scene, ok, node.path("Message").asText(""), node.path("RequestId").asText(""));
            throw ApiException.serverError("短信发送失败，请稍后重试");
        }
        log.info("[SMS] 已下发 phone={} scene={} bizId={}", phone,
                scene == null || scene.isBlank() ? "register" : scene, node.path("BizId").asText(""));
    }

    @Override
    public boolean logOnly() {
        return false;
    }

    /** 按 key 字典序拼 k=v（RFC3986 编码），阿里云签名的 canonicalizedQueryString */
    private static String canonicalQuery(Map<String, String> params) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : params.entrySet()) {
            if (sb.length() > 0) {
                sb.append('&');
            }
            sb.append(enc(e.getKey())).append('=').append(enc(e.getValue()));
        }
        return sb.toString();
    }

    /** RFC3986：URLEncoder 的 + * ~ 三个字符与阿里云要求不一致，必须后处理 */
    private static String enc(String s) {
        return URLEncoder.encode(s == null ? "" : s, StandardCharsets.UTF_8)
                .replace("+", "%20")
                .replace("*", "%2A")
                .replace("%7E", "~");
    }

    private static String hmacSha1(String key, String data) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA1");
        mac.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA1"));
        return Base64.getEncoder().encodeToString(mac.doFinal(data.getBytes(StandardCharsets.UTF_8)));
    }
}
