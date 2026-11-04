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
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.StringJoiner;
import java.util.TreeMap;

/**
 * [v296] 易支付 <b>V1</b>（MD5）客户端 —— 与 {@link EpayClient}（V2，RSA）并存。
 *
 * <p>为什么要两套：平台文档 doc/index.html 原文「V2 接口全面使用 RSA 签名算法；<b>V1 接口使用 MD5
 * 签名算法</b>，V1 接口使用 submit.php 和 mapi.php 提交订单」。V1 只要 pid + 商户密钥，
 * 不需要「生成商户RSA密钥对」，适合手上只有一串密钥的商户。new-api 用的
 * {@code Calcium-Ion/go-epay} 也是这条路（{@code sign_type=MD5} + {@code /submit.php}）。
 *
 * <p>🔴 三个和 V2 相反/不同的地方，写错就全是"未支付"或"签名错误"：
 * <ul>
 *   <li><b>成功码是 1，不是 0</b>。V1 全部接口 {@code code=1} 才算成功；V2 是 {@code code=0}。
 *       退款接口更绕：{@code act=refund} 是 <b>code=0</b> 表示成功。</li>
 *   <li><b>签名 = md5(排序串 + 商户密钥)</b>，结果<b>小写</b>，参数值不做 URL 编码。
 *       V2 是 RSA 私钥签名 + Base64。</li>
 *   <li><b>查单靠 api.php 的 key 明文参数</b>（{@code ?act=order&pid=&key=&out_trade_no=}），
 *       不走签名。所以 key 泄露等于账目全裸 —— 只能走 HTTPS。</li>
 * </ul>
 *
 * <p>下单走 {@code mapi.php} 而不是 {@code submit.php}：mapi 返回 JSON（payurl/qrcode/urlscheme），
 * 和现有前端 {@code PayDialog} 的「二维码 / 跳转」两态正好对上；submit.php 是页面跳转，
 * 后端返回 HTML 表单反倒要前端处理 window.open + document.write。
 */
@Slf4j
@Component
public class EpayV1Client {

    /** V1 接口都很快（无 RSA、无签名字段），10 秒超时足够 */
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(20);

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(CONNECT_TIMEOUT)
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    private final ObjectMapper om = new ObjectMapper();

    /* ---------------- 业务接口 ---------------- */

    /**
     * API 下单（mapi.php）。
     *
     * <p>返回字段三选一：{@code payurl}（直接跳转支付页）、{@code qrcode}（渲染二维码）、
     * {@code urlscheme}（微信小程序跳转）。
     */
    public JsonNode create(PayConfig cfg, Map<String, String> business) {
        String key = requireKey(cfg);
        Map<String, String> p = new LinkedHashMap<>(business);
        p.put("pid", cfg.getPid().trim());
        p.put("sign", sign(p, key));
        p.put("sign_type", "MD5");
        return postForm(cfg, "/mapi.php", p);
    }

    /**
     * 查单（api.php?act=order）。
     *
     * <p>这个是<b>钱到底到没到</b>的唯一可信来源：回调只当通知。返回 {@code status=1} 才是已支付。
     */
    public JsonNode query(PayConfig cfg, String outTradeNo) {
        String key = requireKey(cfg);
        String url = base(cfg) + "/api.php?act=order"
                + "&pid=" + enc(cfg.getPid().trim())
                + "&key=" + enc(key)
                + "&out_trade_no=" + enc(outTradeNo);
        return getJson(url);
    }

    /** 商户信息（api.php?act=query）：零成本验证 pid + 密钥是否配对，后台「测试连接」用 */
    public JsonNode merchantInfo(PayConfig cfg) {
        String key = requireKey(cfg);
        String url = base(cfg) + "/api.php?act=query"
                + "&pid=" + enc(cfg.getPid().trim())
                + "&key=" + enc(key);
        return getJson(url);
    }

    /** 退款（api.php?act=refund）。⚠️ 这个接口 code=0 才是成功，和别的不一样 */
    public JsonNode refund(PayConfig cfg, String outTradeNo, String money) {
        String key = requireKey(cfg);
        Map<String, String> p = new LinkedHashMap<>();
        p.put("pid", cfg.getPid().trim());
        p.put("key", key);
        p.put("out_trade_no", outTradeNo);
        if (money != null && !money.isBlank()) {
            p.put("money", money);
        }
        return postForm(cfg, "/api.php?act=refund", p);
    }

    /* ---------------- 签名 ---------------- */

    /**
     * V1 签名：{@code md5(参数名ASCII升序的 k=v&k=v + 商户密钥)}，小写。
     *
     * <p>文档原文三条：按参数名 ASCII 升序、{@code sign}/{@code sign_type}/空值<b>不参与</b>、
     * 参数值<b>不做 URL 编码</b>、结果与 KEY 直接拼接后 MD5。
     *
     * <p>用 {@link TreeMap} 排序：String 自然序即 UTF-16 code unit 比较，对参数名（纯 ASCII）等价于文档要求。
     */
    public static String sign(Map<String, String> params, String key) {
        TreeMap<String, String> sorted = new TreeMap<>(Comparator.naturalOrder());
        for (Map.Entry<String, String> e : params.entrySet()) {
            String k = e.getKey();
            String v = e.getValue();
            if (k == null || k.isEmpty() || "sign".equals(k) || "sign_type".equals(k)) {
                continue;
            }
            if (v == null || v.isEmpty()) {
                continue;
            }
            sorted.put(k, v);
        }
        StringJoiner sj = new StringJoiner("&");
        for (Map.Entry<String, String> e : sorted.entrySet()) {
            sj.add(e.getKey() + "=" + e.getValue());
        }
        // 文档原话：sign = md5( a=b&c=d + KEY )，KEY 直接拼在末尾，不是参数
        return md5(sj.toString() + (key == null ? "" : key));
    }

    /** 验签：回调/查单返回的参数重算 sign 后与传来的 sign 比对（常量时间比较，防时序侧信道） */
    public static boolean verify(Map<String, String> params, String key) {
        String got = params.get("sign");
        if (got == null || got.isEmpty()) {
            log.warn("[PAY-V1] 验签失败：报文里没有 sign");
            return false;
        }
        String expect = sign(params, key);
        return MessageDigest.isEqual(
                expect.getBytes(StandardCharsets.UTF_8),
                got.toLowerCase().getBytes(StandardCharsets.UTF_8));
    }

    private static String md5(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] d = md.digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(32);
            for (byte b : d) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException("MD5 计算失败（JVM 异常，几乎不可能发生）：" + e.getMessage(), e);
        }
    }

    /* ---------------- 传输层 ---------------- */

    private static String requireKey(PayConfig cfg) {
        String k = cfg.getMerchantKey();
        if (k == null || k.isBlank()) {
            throw new IllegalStateException("未配置商户密钥（V1 用商户密钥做 MD5 加盐，不是 RSA 私钥）");
        }
        return k.trim();
    }

    private static String base(PayConfig cfg) {
        String gateway = cfg.getGateway() == null ? "" : cfg.getGateway().trim();
        if (gateway.isEmpty()) {
            throw new IllegalStateException("未配置支付网关地址");
        }
        while (gateway.endsWith("/")) {
            gateway = gateway.substring(0, gateway.length() - 1);
        }
        if (cfg.getPid() == null || cfg.getPid().isBlank()) {
            throw new IllegalStateException("未配置商户 ID（pid）");
        }
        return gateway;
    }

    private JsonNode postForm(PayConfig cfg, String path, Map<String, String> p) {
        String url = base(cfg) + path;
        String body = formEncode(p);
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .timeout(REQUEST_TIMEOUT)
                .header("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();
        return send(req, path);
    }

    private JsonNode getJson(String url) {
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .timeout(REQUEST_TIMEOUT)
                .header("Accept", "application/json")
                .GET()
                .build();
        // 查单 URL 里带 key，日志不打印完整 URL，只留 act 段
        return send(req, "api.php");
    }

    private JsonNode send(HttpRequest req, String path) {
        HttpResponse<String> resp;
        try {
            resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException("调用支付平台失败（" + path + "）：" + e.getMessage(), e);
        }
        String text = resp.body() == null ? "" : resp.body();
        if (resp.statusCode() / 100 != 2) {
            throw new IllegalStateException("支付平台返回 HTTP " + resp.statusCode() + "：" + snippet(text));
        }
        if (text.isBlank()) {
            throw new IllegalStateException("支付平台返回空响应（" + path + "）");
        }
        try {
            return om.readTree(text);
        } catch (Exception e) {
            // submit/mapi 某些实现失败时返回 HTML 错误页，这里把片段带出去便于定位
            throw new IllegalStateException("支付平台返回的不是 JSON（" + path + "）：" + snippet(text), e);
        }
    }

    private static String formEncode(Map<String, String> p) {
        StringJoiner sj = new StringJoiner("&");
        for (Map.Entry<String, String> e : p.entrySet()) {
            sj.add(enc(e.getKey()) + "=" + enc(e.getValue() == null ? "" : e.getValue()));
        }
        return sj.toString();
    }

    private static String enc(String s) {
        return URLEncoder.encode(s == null ? "" : s, StandardCharsets.UTF_8);
    }

    private static String snippet(String s) {
        String t = s.replaceAll("\\s+", " ").trim();
        return t.length() <= 300 ? t : t.substring(0, 300) + "...";
    }
}
