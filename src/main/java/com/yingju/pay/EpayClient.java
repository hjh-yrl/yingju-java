package com.yingju.pay;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yingju.entity.PayConfig;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.StringJoiner;

/**
 * [v293] 易支付 V2 接口客户端。
 *
 * <p>四个接口（全部 POST，{@code application/x-www-form-urlencoded}，返回 JSON）：
 * <pre>
 *   /api/pay/create      统一下单
 *   /api/pay/query       订单查询
 *   /api/pay/refund      订单退款
 *   /api/merchant/info   商户信息（零成本验证 pid+私钥是否配对）
 * </pre>
 *
 * <p>⚠️ <b>成功码是 0，不是 1</b>。V1 时代下单是 {@code code=1} 成功，V2 四个接口统一成
 * {@code code=0}。照习惯写 {@code code == 1} 会把每一笔成功单都判成失败。
 *
 * <p>本类只负责「签名 + 发请求 + 解 JSON」，不含任何业务判断；成功/失败由调用方看 {@code code}。
 */
@Slf4j
@Component
public class EpayClient {

    /** 建连超时：平台在香港/国内都有节点，10 秒足够，超时说明网络有问题 */
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);

    /** 单次请求总超时：下单接口偶尔慢（要走真实通道），给到 20 秒 */
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(20);

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(CONNECT_TIMEOUT)
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    private final ObjectMapper om = new ObjectMapper();

    /* ---------------- 业务接口 ---------------- */

    /**
     * 统一下单。
     *
     * @param params 业务参数：method / type / device / out_trade_no / notify_url /
     *               return_url / name / money / clientip
     */
    public JsonNode create(PayConfig cfg, Map<String, String> params) {
        return post(cfg, "/api/pay/create", params);
    }

    /** 订单查询：status 0=未支付 1=已支付 2=已退款 3=已冻结 4=预授权 */
    public JsonNode query(PayConfig cfg, String outTradeNo) {
        Map<String, String> p = new LinkedHashMap<>();
        p.put("out_trade_no", outTradeNo);
        return post(cfg, "/api/pay/query", p);
    }

    /** 订单退款（需先在商户后台开启「订单退款API」开关） */
    public JsonNode refund(PayConfig cfg, String outTradeNo, String money, String outRefundNo) {
        Map<String, String> p = new LinkedHashMap<>();
        p.put("out_trade_no", outTradeNo);
        p.put("money", money);
        if (outRefundNo != null && !outRefundNo.isBlank()) {
            p.put("out_refund_no", outRefundNo);
        }
        return post(cfg, "/api/pay/refund", p);
    }

    /** 商户信息：后台「测试连接」用它，能零成本验证 pid + 私钥是否配对 */
    public JsonNode merchantInfo(PayConfig cfg) {
        return post(cfg, "/api/merchant/info", new LinkedHashMap<>());
    }

    /* ---------------- 传输层 ---------------- */

    private JsonNode post(PayConfig cfg, String path, Map<String, String> business) {
        String gateway = cfg.getGateway() == null ? "" : cfg.getGateway().trim();
        if (gateway.isEmpty()) {
            throw new IllegalStateException("未配置支付网关地址");
        }
        if (gateway.endsWith("/")) {
            gateway = gateway.substring(0, gateway.length() - 1);
        }
        if (cfg.getPid() == null || cfg.getPid().isBlank()) {
            throw new IllegalStateException("未配置商户 ID（pid）");
        }
        if (cfg.getPrivateKey() == null || cfg.getPrivateKey().isBlank()) {
            throw new IllegalStateException("未配置商户私钥");
        }

        // 协议级参数由客户端统一补，调用方只关心业务字段
        Map<String, String> p = new LinkedHashMap<>(business);
        p.put("pid", cfg.getPid().trim());
        p.put("timestamp", String.valueOf(System.currentTimeMillis() / 1000));
        p.put("sign_type", "RSA");
        // 注意顺序：先算签名再放进去，content() 本来也会剔除 sign/sign_type，这里只是保证语义清晰
        p.put("sign", RsaSign.sign(p, cfg.getPrivateKey()));

        String body = formEncode(p);
        HttpRequest req = HttpRequest.newBuilder(URI.create(gateway + path))
                .timeout(REQUEST_TIMEOUT)
                .header("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();

        HttpResponse<String> resp;
        try {
            resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException("调用支付平台失败（" + path + "）：" + e.getMessage(), e);
        }

        String text = resp.body() == null ? "" : resp.body();
        if (resp.statusCode() / 100 != 2) {
            throw new IllegalStateException("支付平台返回 HTTP " + resp.statusCode() + "："
                    + snippet(text));
        }
        if (text.isBlank()) {
            throw new IllegalStateException("支付平台返回空响应（" + path + "）");
        }

        JsonNode node;
        try {
            node = om.readTree(text);
        } catch (Exception e) {
            throw new IllegalStateException("支付平台返回的不是 JSON（" + path + "）：" + snippet(text), e);
        }

        verifyIfPossible(cfg, node, path);
        return node;
    }

    /**
     * 配了平台公钥就验签，没配就跳过。
     *
     * <p>为什么「没配」允许跳过：用户手上暂时没有平台公钥，而验签是回调/<b>查单</b>结果的可信来源。
     * 这条链路的兜底是：请求走服务器 → 平台的 HTTPS 直连（无浏览器参与，不被中间人劫持的
     * 前提是服务器本身没被攻破）+ 金额二次核对 + 幂等。配置公钥后自动升级为「验不过就拒绝」。
     */
    private void verifyIfPossible(PayConfig cfg, JsonNode node, String path) {
        String pub = cfg.getPlatformPublicKey();
        if (pub == null || pub.isBlank()) {
            return;
        }
        Map<String, String> flat = flatten(node);
        if (!flat.containsKey("sign")) {
            throw new IllegalStateException("支付平台返回缺少 sign（" + path + "），已拒绝该响应");
        }
        if (!RsaSign.verify(flat, pub)) {
            throw new IllegalStateException("支付平台返回验签失败（" + path + "），已拒绝该响应");
        }
    }

    /** 把 JSON 拍平成字符串字段（跳过对象/数组）；数字去掉小数尾巴，避免 0 vs 0.0 签不上 */
    private Map<String, String> flatten(JsonNode node) {
        Map<String, String> m = new LinkedHashMap<>();
        if (node == null || !node.isObject()) {
            return m;
        }
        node.fields().forEachRemaining(e -> {
            JsonNode v = e.getValue();
            if (v == null || v.isNull()) {
                return;
            }
            if (v.isContainerNode()) {
                return;
            }
            if (v.isNumber() && v.isIntegralNumber()) {
                m.put(e.getKey(), v.bigIntegerValue().toString());
            } else {
                m.put(e.getKey(), v.asText());
            }
        });
        return m;
    }

    private static String formEncode(Map<String, String> p) {
        StringJoiner sj = new StringJoiner("&");
        for (Map.Entry<String, String> e : p.entrySet()) {
            sj.add(URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8) + "="
                    + URLEncoder.encode(e.getValue() == null ? "" : e.getValue(), StandardCharsets.UTF_8));
        }
        return sj.toString();
    }

    private static String snippet(String s) {
        String t = s.replaceAll("\\s+", " ").trim();
        return t.length() <= 300 ? t : t.substring(0, 300) + "...";
    }
}
