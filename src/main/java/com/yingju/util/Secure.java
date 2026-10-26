package com.yingju.util;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Date;
import java.util.HexFormat;
import java.util.UUID;

/**
 * 安全/编码工具（对齐线上 sha256 + salt$hash 密码方案与 64 位 hex token）。
 */
public final class Secure {

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final DateTimeFormatter CN_FMT =
            DateTimeFormatter.ofPattern("yyyy/M/d H:mm:ss").withZone(ZoneId.of("Asia/Shanghai"));

    private Secure() {
    }

    public static String sha256Hex(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** salt(8位随机hex)$sha256(salt+pwd) */
    public static String hashPassword(String pwd) {
        String salt = hex(RANDOM, 4);
        return salt + "$" + sha256Hex(salt + pwd);
    }

    public static boolean verifyPassword(String pwd, String stored) {
        if (stored == null || !stored.contains("$")) {
            return false;
        }
        String salt = stored.split("\\$")[0];
        return stored.equals(salt + "$" + sha256Hex(salt + pwd));
    }

    /** 64 位 hex 登录 token（对应线上两个去横线 UUID 拼接） */
    public static String newToken() {
        return UUID.randomUUID().toString().replace("-", "")
                + UUID.randomUUID().toString().replace("-", "");
    }

    public static String uuid() {
        return UUID.randomUUID().toString();
    }

    /** 6 位数字验证码 */
    public static String smsCode() {
        return String.valueOf(100000 + RANDOM.nextInt(900000));
    }

    /** zh-CN 风格时间串，用于 createdAt/updatedAt DTO 输出 */
    public static String fmtCn(Date date) {
        return date == null ? "" : CN_FMT.format(Instant.ofEpochMilli(date.getTime()));
    }

    private static String hex(SecureRandom rnd, int bytes) {
        byte[] buf = new byte[bytes];
        rnd.nextBytes(buf);
        return HexFormat.of().formatHex(buf);
    }
}
