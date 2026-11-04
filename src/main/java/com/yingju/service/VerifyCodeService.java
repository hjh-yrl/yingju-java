package com.yingju.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.yingju.common.ApiException;
import com.yingju.dto.Dtos;
import com.yingju.entity.VerifyCode;
import com.yingju.mail.EmailSender;
import com.yingju.mapper.VerifyCodeMapper;
import com.yingju.sms.SmsProperties;
import com.yingju.util.Secure;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Date;
import java.util.regex.Pattern;

/**
 * [v292] 通用验证码服务：发码（限流 + 入库 + 下发）与核销。
 *
 * <p>限流口径**直接复用 {@link SmsProperties}** 已调好的那几个数值（60s 冷却 / 单目标日限 10 /
 * IP 日限 50 / 5 分钟有效 / 最多 5 次失败），不另立一套配置：
 * 两份参数各自演进的结果一定是「短信调紧了、邮箱还是松的」，这种漂移比多写一个配置类危险得多。
 * 名字里带 sms 只是历史命名，这些语义本身与渠道无关。
 *
 * <p>分层：本类只管「发得合理、验得严格」，**业务前提**（例如「该邮箱是否已注册」）
 * 交给调用方 AuthService 判断 —— 否则这里迟早要为 register/reset/login 三种场景写三段 if。
 */
@Slf4j
@Service
public class VerifyCodeService {

    public static final String CHANNEL_EMAIL = "email";

    /**
     * 邮箱格式：宽松匹配。
     *
     * <p>不在正则上卡太死 —— 邮箱真正的合法性由「能不能收到验证码」证明，
     * 正则过严只会把少数少见但合法的地址挡在门外（这是业内反复踩过的坑）。
     */
    private static final Pattern EMAIL = Pattern.compile("^[A-Za-z0-9._%+\\-]+@[A-Za-z0-9.\\-]+\\.[A-Za-z]{2,}$");
    private static final int MAX_EMAIL_LEN = 128;

    private final VerifyCodeMapper mapper;
    private final VerifyAttemptRecorder recorder;
    private final EmailSender emailSender;
    private final SmsProperties props;

    public VerifyCodeService(VerifyCodeMapper mapper, VerifyAttemptRecorder recorder,
                             EmailSender emailSender, SmsProperties props) {
        this.mapper = mapper;
        this.recorder = recorder;
        this.emailSender = emailSender;
        this.props = props;
    }

    /** 是否是合法邮箱（供 AuthService 复用，避免同一个正则写两份） */
    public static boolean isEmail(String s) {
        return s != null && s.length() <= MAX_EMAIL_LEN && EMAIL.matcher(s.trim()).matches();
    }

    /** 统一归一化：去空格 + 转小写（同一邮箱大小写不同视为同一个账号） */
    public static String normalizeEmail(String s) {
        return s == null ? "" : s.trim().toLowerCase();
    }

    /**
     * 发一条邮箱验证码。
     *
     * @param rawEmail 收件邮箱
     * @param scene    register / reset / bind
     * @param ip       请求来源 IP（IP 级日限用，可为空）
     */
    public Dtos.SendCodeResp issueEmail(String rawEmail, String scene, String ip) {
        String email = normalizeEmail(rawEmail);
        if (!isEmail(email)) {
            throw ApiException.badRequest("请输入正确的邮箱地址");
        }
        String sc = scene == null || scene.isBlank() ? "register" : scene.trim();
        long nowMs = System.currentTimeMillis();
        int cooldown = props.getCooldownSeconds();

        // 冷却：同一邮箱 N 秒内只允许一条
        VerifyCode recent = mapper.selectOne(new LambdaQueryWrapper<VerifyCode>()
                .eq(VerifyCode::getChannel, CHANNEL_EMAIL)
                .eq(VerifyCode::getTarget, email)
                .ge(VerifyCode::getCreatedAt, new Date(nowMs - cooldown * 1000L))
                .orderByDesc(VerifyCode::getCreatedAt)
                .last("limit 1"));
        if (recent != null) {
            throw ApiException.tooMany("验证码发送过于频繁，请 " + cooldown + " 秒后再试");
        }

        /* 双日限：缺了这两道，一个脚本就能把邮箱通道刷爆
           —— 个人邮箱（QQ/163）日配额只有几十到几百封，被刷穿等于整个注册功能瘫痪。 */
        Date dayStart = startOfToday();
        Long targetToday = mapper.selectCount(new LambdaQueryWrapper<VerifyCode>()
                .eq(VerifyCode::getChannel, CHANNEL_EMAIL)
                .eq(VerifyCode::getTarget, email)
                .ge(VerifyCode::getCreatedAt, dayStart));
        if (targetToday != null && targetToday >= props.getDailyLimitPerPhone()) {
            log.warn("[VERIFY] 邮箱日限命中 email={} count={}", maskEmail(email), targetToday);
            throw ApiException.tooMany("该邮箱今日发送次数已达上限，请明天再试");
        }
        if (ip != null && !ip.isBlank()) {
            Long ipToday = mapper.selectCount(new LambdaQueryWrapper<VerifyCode>()
                    .eq(VerifyCode::getIp, ip)
                    .ge(VerifyCode::getCreatedAt, dayStart));
            if (ipToday != null && ipToday >= props.getDailyLimitPerIp()) {
                log.warn("[VERIFY] IP 日限命中 ip={} count={}", ip, ipToday);
                throw ApiException.tooMany("当前网络发送过于频繁，请稍后再试");
            }
        }

        String code = Secure.smsCode();
        VerifyCode row = new VerifyCode();
        row.setChannel(CHANNEL_EMAIL);
        row.setTarget(email);
        row.setCode(code);
        row.setScene(sc);
        row.setExpireAt(new Date(nowMs + props.getCodeTtlSeconds() * 1000L));
        row.setUsed(false);
        row.setIp(ip);
        row.setAttempts(0);
        mapper.insert(row);

        try {
            emailSender.sendCode(email, code, sc);
        } catch (RuntimeException e) {
            /* 发不出去必须立刻作废这条码：否则用户收不到码、还要被 60s 冷却 + 日限继续拦住，
               等于一次上游抖动就把这个邮箱锁死。 */
            mapper.update(null, new LambdaUpdateWrapper<VerifyCode>()
                    .set(VerifyCode::getUsed, true)
                    .eq(VerifyCode::getId, row.getId()));
            throw e;
        }

        log.info("[VERIFY] 邮箱验证码已生成 email={} scene={} channel={}", maskEmail(email), sc,
                emailSender.realChannel() ? "smtp" : "log");
        String devCode = emailSender.realChannel() ? null : code;
        return new Dtos.SendCodeResp(true, email, devCode, props.getCodeTtlSeconds());
    }

    /**
     * 校验并返回这条码（**不置 used**：由调用方在同一事务里核销）。
     *
     * <p>失败计数走 {@link VerifyAttemptRecorder} 的独立事务，外层回滚不会把它抹掉。
     */
    public VerifyCode consumeEmail(String rawEmail, String code) {
        String email = normalizeEmail(rawEmail);
        VerifyCode row = mapper.selectOne(new LambdaQueryWrapper<VerifyCode>()
                .eq(VerifyCode::getChannel, CHANNEL_EMAIL)
                .eq(VerifyCode::getTarget, email)
                .eq(VerifyCode::getUsed, false)
                .ge(VerifyCode::getExpireAt, new Date())
                .orderByDesc(VerifyCode::getCreatedAt)
                .last("limit 1"));
        if (row == null) {
            throw ApiException.badRequest("验证码错误或已过期");
        }
        if (code != null && row.getCode().equals(code.trim())) {
            return row;
        }
        int next = recorder.bump(row.getId(), props.getMaxVerifyAttempts());
        if (next >= props.getMaxVerifyAttempts()) {
            throw ApiException.badRequest("验证码错误次数过多，请重新获取");
        }
        throw ApiException.badRequest("验证码错误或已过期");
    }

    /**
     * 核销一条已校验通过的验证码（一次性）。
     *
     * <p>单独开方法而不是让调用方自己拿 mapper 改：核销是这条链路上唯一「必须写成 used=1」的地方，
     * 收口在这里，将来要加「核销后写审计日志」只改一处。
     */
    public void markUsed(VerifyCode row) {
        if (row == null || row.getId() == null) {
            return;
        }
        mapper.update(null, new LambdaUpdateWrapper<VerifyCode>()
                .set(VerifyCode::getUsed, true)
                .eq(VerifyCode::getId, row.getId()));
    }

    private static Date startOfToday() {
        return Date.from(LocalDate.now().atStartOfDay(ZoneId.systemDefault()).toInstant());
    }

    /** 日志里不打完整邮箱：保留前 2 位与域名 */
    private static String maskEmail(String email) {
        if (email == null) {
            return "";
        }
        int at = email.indexOf('@');
        if (at <= 2) {
            return "***" + (at >= 0 ? email.substring(at) : "");
        }
        return email.substring(0, 2) + "***" + email.substring(at);
    }
}
