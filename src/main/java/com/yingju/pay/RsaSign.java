package com.yingju.pay;

import lombok.extern.slf4j.Slf4j;

import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.Map;
import java.util.StringJoiner;
import java.util.TreeMap;

/**
 * [v293] 易支付 V2 的 SHA256withRSA 签名 / 验签。
 *
 * <p>规则出自 {@code https://pay.powcloud.cn/doc/sign_note.html}，原文四条：
 * <ol>
 *   <li>取所有<b>非空</b>请求参数，剔除 <b>sign</b>、<b>sign_type</b>，按参数名 ASCII 升序排序；</li>
 *   <li>拼成 {@code k1=v1&k2=v2}，<b>参数值不做 URL 编码</b>；</li>
 *   <li>用<b>商户私钥</b>对待签名字符串做 SHA256withRSA 签名，结果 Base64；</li>
 *   <li>验签用<b>平台公钥</b>，同样先还原待签名字符串。</li>
 * </ol>
 *
 * <p>⚠️ 三个必须踩对的地方：
 * <ul>
 *   <li><b>编码必须显式 UTF-8</b>。商品名是中文（"积分套餐·标准版"），
 *       依赖平台默认编码在容器里是 UTF-8(Linux) 没事，本地 Windows 跑就是 GBK，签名对不上。</li>
 *   <li><b>空值真的不参与</b>。不能传 {@code return_url=} 空串，要么整个 key 都不放进去。</li>
 *   <li><b>密钥格式</b>。Java 的 {@code PKCS8EncodedKeySpec} 只吃 PKCS#8，
 *       平台后台若给的是 {@code -----BEGIN RSA PRIVATE KEY-----}（PKCS#1）会直接抛
 *       {@code InvalidKeySpecException} —— 这里做了自动包装，两种格式都能用。</li>
 * </ul>
 */
@Slf4j
public final class RsaSign {

    private static final String ALG = "SHA256withRSA";

    private RsaSign() {
    }

    /**
     * 待签名字符串：非空参数、剔除 sign/sign_type、ASCII 升序、{@code k=v&k=v}。
     *
     * <p>用 {@link TreeMap} 而不是自己写比较器：String 的自然序就是按 UTF-16 code unit 比较，
     * 对 ASCII 参数名而言与文档要求的"ASCII 码递增"完全一致。
     */
    public static String content(Map<String, String> params) {
        TreeMap<String, String> sorted = new TreeMap<>();
        for (Map.Entry<String, String> e : params.entrySet()) {
            String k = e.getKey();
            String v = e.getValue();
            if (k == null || k.isEmpty()) {
                continue;
            }
            if ("sign".equals(k) || "sign_type".equals(k)) {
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
        return sj.toString();
    }

    /** 用商户私钥签名，返回 Base64 */
    public static String sign(Map<String, String> params, String privateKeyPem) {
        try {
            Signature s = Signature.getInstance(ALG);
            s.initSign(parsePrivateKey(privateKeyPem));
            s.update(content(params).getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(s.sign());
        } catch (Exception e) {
            throw new IllegalStateException("支付签名失败（请检查商户私钥是否完整）：" + e.getMessage(), e);
        }
    }

    /** 用平台公钥验签 */
    public static boolean verify(Map<String, String> params, String publicKeyPem) {
        String sign = params.get("sign");
        if (sign == null || sign.isEmpty()) {
            log.warn("[PAY] 验签失败：报文里没有 sign");
            return false;
        }
        try {
            Signature s = Signature.getInstance(ALG);
            s.initVerify(parsePublicKey(publicKeyPem));
            s.update(content(params).getBytes(StandardCharsets.UTF_8));
            return s.verify(Base64.getDecoder().decode(sign));
        } catch (Exception e) {
            log.warn("[PAY] 验签异常：{}", e.toString());
            return false;
        }
    }

    /* ---------------- 密钥解析（PKCS#8 / PKCS#1 自适应） ---------------- */

    static PrivateKey parsePrivateKey(String pem) {
        byte[] der = clean(pem);
        try {
            return KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(der));
        } catch (Exception pkcs8Failed) {
            try {
                byte[] wrapped = pkcs1ToPkcs8(der);
                return KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(wrapped));
            } catch (Exception e) {
                throw new IllegalStateException(
                        "商户私钥无法解析（既不是 PKCS#8 也不是 PKCS#1）：" + pkcs8Failed.getMessage(), e);
            }
        }
    }

    static PublicKey parsePublicKey(String pem) {
        byte[] der = clean(pem);
        try {
            return KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(der));
        } catch (Exception x509Failed) {
            try {
                byte[] wrapped = pkcs1PubToX509(der);
                return KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(wrapped));
            } catch (Exception e) {
                throw new IllegalStateException(
                        "平台公钥无法解析（既不是 X.509 SubjectPublicKeyInfo 也不是 PKCS#1）："
                                + x509Failed.getMessage(), e);
            }
        }
    }

    /** 去掉 PEM 头尾与所有空白，得到纯 Base64 的 DER 字节 */
    private static byte[] clean(String pem) {
        if (pem == null || pem.isBlank()) {
            throw new IllegalStateException("密钥为空");
        }
        String body = pem
                .replaceAll("-----BEGIN [^-]+-----", "")
                .replaceAll("-----END [^-]+-----", "")
                .replaceAll("\\s+", "");
        return Base64.getDecoder().decode(body);
    }

    /**
     * PKCS#1 RSAPrivateKey → PKCS#8 PrivateKeyInfo。
     *
     * <p>PKCS#8 只是在 PKCS#1 的 DER 前面套一段固定的算法标识（26 字节），
     * 所以不需要引入 BouncyCastle。
     */
    private static byte[] pkcs1ToPkcs8(byte[] pkcs1) {
        int total = pkcs1.length + 26;
        byte[] out = new byte[total];
        int i = 0;
        out[i++] = 0x30;
        out[i++] = (byte) 0x82;
        out[i++] = (byte) ((total - 4) >> 8);
        out[i++] = (byte) (total - 4);
        out[i++] = 0x02;
        out[i++] = 0x01;
        out[i++] = 0x00;
        out[i++] = 0x30;
        out[i++] = 0x0D;
        out[i++] = 0x06;
        out[i++] = 0x09;
        out[i++] = 0x2A;
        out[i++] = (byte) 0x86;
        out[i++] = 0x48;
        out[i++] = (byte) 0x86;
        out[i++] = (byte) 0xF7;
        out[i++] = 0x0D;
        out[i++] = 0x01;
        out[i++] = 0x01;
        out[i++] = 0x01;
        out[i++] = 0x05;
        out[i++] = 0x00;
        out[i++] = 0x04;
        out[i++] = (byte) 0x82;
        out[i++] = (byte) (pkcs1.length >> 8);
        out[i++] = (byte) pkcs1.length;
        System.arraycopy(pkcs1, 0, out, i, pkcs1.length);
        return out;
    }

    /** PKCS#1 RSAPublicKey → X.509 SubjectPublicKeyInfo（前缀固定 24 字节） */
    private static byte[] pkcs1PubToX509(byte[] pkcs1) {
        int total = pkcs1.length + 24;
        byte[] out = new byte[total];
        int i = 0;
        out[i++] = 0x30;
        out[i++] = (byte) 0x82;
        out[i++] = (byte) ((total - 4) >> 8);
        out[i++] = (byte) (total - 4);
        out[i++] = 0x30;
        out[i++] = 0x0D;
        out[i++] = 0x06;
        out[i++] = 0x09;
        out[i++] = 0x2A;
        out[i++] = (byte) 0x86;
        out[i++] = 0x48;
        out[i++] = (byte) 0x86;
        out[i++] = (byte) 0xF7;
        out[i++] = 0x0D;
        out[i++] = 0x01;
        out[i++] = 0x01;
        out[i++] = 0x01;
        out[i++] = 0x05;
        out[i++] = 0x00;
        out[i++] = 0x03;
        out[i++] = (byte) 0x82;
        int bits = pkcs1.length + 1;
        out[i++] = (byte) (bits >> 8);
        out[i++] = (byte) bits;
        out[i++] = 0x00;
        System.arraycopy(pkcs1, 0, out, i, pkcs1.length);
        return out;
    }
}
