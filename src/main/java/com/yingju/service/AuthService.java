package com.yingju.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.yingju.common.ApiException;
import com.yingju.dto.Dtos;
import com.yingju.dto.Mappers;
import com.yingju.entity.PointsTransaction;
import com.yingju.entity.Session;
import com.yingju.entity.SmsCode;
import com.yingju.entity.Tenant;
import com.yingju.entity.User;
import com.yingju.mapper.PointsTransactionMapper;
import com.yingju.mapper.SessionMapper;
import com.yingju.mapper.SmsCodeMapper;
import com.yingju.mapper.TenantMapper;
import com.yingju.mapper.UserMapper;
import com.yingju.security.LoginUser;
import com.yingju.sms.SmsAttemptRecorder;
import com.yingju.sms.SmsProperties;
import com.yingju.sms.SmsSender;
import com.yingju.util.Secure;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Date;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 认证/会话服务。语义对齐线上 /auth/* 全部端点：
 *  - 短信由 SmsSender 下发（[v281] 真实通道 aliyun / 日志通道 log）；60s 冷却 / 5min 有效 / 一次性核销 /
 *    手机号+IP 双日限 / 失败 5 次作废
 *  - token = 64hex；有效期 30 天（拦截器内滑动续期）
 *  - 注册赠送 1000 积分并写 recharge 流水（node 注册赠送）
 */
@Slf4j
@Service
public class AuthService {

    private static final Pattern PHONE = Pattern.compile("^1[3-9]\\d{9}$");
    // [BUG修复] 原 int 存 30*86400_000=2.592e9ms 超过 Integer.MAX_VALUE 溢出为负(~-19.7天) → 会话立即过期；改 long
    private static final long SESSION_TTL_MS = 30L * 86400_000;
    private static final String DEFAULT_TENANT = "星芒传媒";

    private final UserMapper userMapper;
    private final TenantMapper tenantMapper;
    private final SessionMapper sessionMapper;
    private final SmsCodeMapper smsCodeMapper;
    private final PointsTransactionMapper pointsTransactionMapper;
    private final SmsSender smsSender;
    private final SmsProperties smsProps;
    private final SmsAttemptRecorder attemptRecorder;
    /** [v292] 邮箱验证码（发码/核销/限流都在它里面，与短信那套口径一致） */
    private final VerifyCodeService verifyCodeService;

    public AuthService(UserMapper userMapper, TenantMapper tenantMapper, SessionMapper sessionMapper,
                       SmsCodeMapper smsCodeMapper, PointsTransactionMapper pointsTransactionMapper,
                       SmsSender smsSender, SmsProperties smsProps, SmsAttemptRecorder attemptRecorder,
                       VerifyCodeService verifyCodeService) {
        this.userMapper = userMapper;
        this.tenantMapper = tenantMapper;
        this.sessionMapper = sessionMapper;
        this.smsCodeMapper = smsCodeMapper;
        this.pointsTransactionMapper = pointsTransactionMapper;
        this.smsSender = smsSender;
        this.smsProps = smsProps;
        this.attemptRecorder = attemptRecorder;
        this.verifyCodeService = verifyCodeService;
    }

    /* ---------------- 短信 ---------------- */

    public Dtos.SendSmsResp sendSmsCode(String phone, String scene, String ip) {
        String phoneNo = phone == null ? "" : phone.trim();
        if (!PHONE.matcher(phoneNo).matches()) {
            throw ApiException.badRequest("请输入正确的手机号");
        }
        if ("reset".equals(scene)) {
            if (userMapper.selectOne(new LambdaQueryWrapper<User>().eq(User::getPhone, phoneNo)) == null) {
                throw ApiException.notFound("该手机号尚未注册");
            }
        }
        long nowMs = System.currentTimeMillis();
        int cooldown = smsProps.getCooldownSeconds();

        // 冷却：同一手机号 N 秒内只允许一条
        SmsCode recent = smsCodeMapper.selectOne(new LambdaQueryWrapper<SmsCode>()
                .eq(SmsCode::getPhone, phoneNo)
                .ge(SmsCode::getCreatedAt, new Date(nowMs - cooldown * 1000L))
                .orderByDesc(SmsCode::getCreatedAt)
                .last("limit 1"));
        if (recent != null) {
            throw new ApiException(429, "验证码发送过于频繁，请 " + cooldown + " 秒后再试");
        }

        /* [v281] 双日限：缺了这两道，一个脚本就能把短信费刷穿（阿里云 0.045 元/条，10 万条 4500 元）。
           手机号级防单号轰炸，IP 级防同一出口批量刷。 */
        Date dayStart = startOfToday();
        Long phoneToday = smsCodeMapper.selectCount(new LambdaQueryWrapper<SmsCode>()
                .eq(SmsCode::getPhone, phoneNo)
                .ge(SmsCode::getCreatedAt, dayStart));
        if (phoneToday != null && phoneToday >= smsProps.getDailyLimitPerPhone()) {
            log.warn("[SMS] 手机号日限命中 phone={} count={}", maskPhone(phoneNo), phoneToday);
            throw new ApiException(429, "该手机号今日发送次数已达上限，请明天再试");
        }
        if (ip != null && !ip.isBlank()) {
            Long ipToday = smsCodeMapper.selectCount(new LambdaQueryWrapper<SmsCode>()
                    .eq(SmsCode::getIp, ip)
                    .ge(SmsCode::getCreatedAt, dayStart));
            if (ipToday != null && ipToday >= smsProps.getDailyLimitPerIp()) {
                log.warn("[SMS] IP 日限命中 ip={} count={}", ip, ipToday);
                throw new ApiException(429, "当前网络发送过于频繁，请稍后再试");
            }
        }

        String code = Secure.smsCode();
        SmsCode row = new SmsCode();
        row.setPhone(phoneNo);
        row.setCode(code);
        row.setExpireAt(new Date(nowMs + smsProps.getCodeTtlSeconds() * 1000L));
        row.setUsed(false);
        row.setIp(ip);
        row.setAttempts(0);
        smsCodeMapper.insert(row);

        try {
            smsSender.sendCode(phoneNo, code, scene);
        } catch (RuntimeException e) {
            /* [v281] 发不出去必须立刻作废这条码：否则用户收不到码、还要被 60s 冷却 + 日限继续拦住，
               等于一次上游抖动就把这个号码锁死。 */
            smsCodeMapper.update(null, new LambdaUpdateWrapper<SmsCode>()
                    .set(SmsCode::getUsed, true)
                    .eq(SmsCode::getId, row.getId()));
            throw e;
        }

        log.info("[SMS] 验证码已生成 phone={} scene={} provider={}", maskPhone(phoneNo),
                scene == null || scene.isBlank() ? "register" : scene, smsProps.getProvider());
        String devCode = smsSender.logOnly() ? code : null;
        return new Dtos.SendSmsResp(true, phoneNo, devCode, smsProps.getCodeTtlSeconds());
    }

    /* ---------------- 注册 ---------------- */

    @Transactional
    public Dtos.AuthResp registerByPhone(String phone, String code, String password) {
        String phoneNo = phone == null ? "" : phone.trim();
        if (!PHONE.matcher(phoneNo).matches()) {
            throw ApiException.badRequest("请输入正确的手机号");
        }
        if (code == null || code.isBlank()) {
            throw ApiException.badRequest("请输入短信验证码");
        }
        if (password == null || password.length() < 6) {
            throw ApiException.badRequest("密码至少 6 位");
        }
        if (userMapper.selectOne(new LambdaQueryWrapper<User>().eq(User::getPhone, phoneNo)) != null) {
            throw ApiException.badRequest("该手机号已注册，请直接登录");
        }
        // 核销验证码：最新一条未使用且未过期
        SmsCode sms = latestValidCode(phoneNo, code);
        sms.setUsed(true);
        smsCodeMapper.updateById(sms);

        String suffix = phoneNo.substring(phoneNo.length() - 4);
        String username = "u_" + suffix + "_" + randomAlnum(4);
        User user = newUser(username, Secure.hashPassword(password), "用户" + suffix, phoneNo);
        return issueSessionAndResp(user);
    }

    /* ---------------- [v292] 邮箱验证码 / 邮箱注册 / 统一登录 / 改绑邮箱 ---------------- */

    /**
     * 发邮箱验证码。
     *
     * <p>两个场景各自先挡掉一种无效请求，避免「白跑一趟 + 白占一次发信配额」：
     * <ul>
     *   <li>register：邮箱已注册 → 直接让他去登录；</li>
     *   <li>reset：邮箱没注册 → 告诉他还没注册（口径与手机号找回一致）。</li>
     * </ul>
     */
    public Dtos.SendCodeResp sendEmailCode(String email, String scene, String ip) {
        String mail = VerifyCodeService.normalizeEmail(email);
        if (!VerifyCodeService.isEmail(mail)) {
            throw ApiException.badRequest("请输入正确的邮箱地址");
        }
        String sc = scene == null || scene.isBlank() ? "register" : scene.trim();
        boolean exists = userMapper.selectOne(new LambdaQueryWrapper<User>().eq(User::getEmail, mail)) != null;
        if ("register".equals(sc) && exists) {
            throw ApiException.badRequest("该邮箱已注册，请直接登录");
        }
        if ("reset".equals(sc) && !exists) {
            throw ApiException.notFound("该邮箱尚未注册");
        }
        return verifyCodeService.issueEmail(mail, sc, ip);
    }

    /**
     * [v292] 邮箱找回密码。
     *
     * <p>注册已改成邮箱验证码、短信通道只剩这一个用途，所以找回密码也一并改到邮箱 ——
     * 否则「注册收邮件、找回收短信」对用户是两套心智，而短信通道多半还没配真实 provider。
     */
    @Transactional
    public void resetPasswordByEmail(String email, String code, String newPassword) {
        String mail = VerifyCodeService.normalizeEmail(email);
        if (!VerifyCodeService.isEmail(mail)) {
            throw ApiException.badRequest("请输入正确的邮箱地址");
        }
        User user = userMapper.selectOne(new LambdaQueryWrapper<User>().eq(User::getEmail, mail));
        if (user == null) {
            throw ApiException.notFound("该邮箱尚未注册");
        }
        if (newPassword == null || newPassword.length() < 6) {
            throw ApiException.badRequest("新密码至少 6 位");
        }
        verifyCodeService.markUsed(verifyCodeService.consumeEmail(mail, code));
        user.setPasswordHash(Secure.hashPassword(newPassword));
        userMapper.updateById(user);
        /* 密码都换了，旧登录态必须立刻失效 —— 否则拿到旧 token 的人依然能用这个账号 */
        killSessions(user.getId());
        log.info("[v292] 用户通过邮箱重置密码 userId={}", user.getId());
    }

    /** 把某用户的全部会话清掉（改密/重置密码后调用） */
    private void killSessions(String userId) {
        sessionMapper.delete(new LambdaQueryWrapper<Session>().eq(Session::getUserId, userId));
    }

    /**
     * [v292] 邮箱注册：手机号 + 邮箱 + 邮箱验证码 + 密码。
     *
     * <p>手机号与邮箱都必填且各自唯一 —— 用户要求「可以用手机号登录，也可以用邮箱登录」，
     * 少填任何一个都会让其中一种登录方式用不了。
     */
    @Transactional
    public Dtos.AuthResp registerByEmail(String phone, String email, String code, String password) {
        String phoneNo = phone == null ? "" : phone.trim();
        String mail = VerifyCodeService.normalizeEmail(email);
        if (!PHONE.matcher(phoneNo).matches()) {
            throw ApiException.badRequest("请输入正确的手机号");
        }
        if (!VerifyCodeService.isEmail(mail)) {
            throw ApiException.badRequest("请输入正确的邮箱地址");
        }
        if (code == null || code.isBlank()) {
            throw ApiException.badRequest("请输入邮箱验证码");
        }
        if (password == null || password.length() < 6) {
            throw ApiException.badRequest("密码至少 6 位");
        }
        if (userMapper.selectOne(new LambdaQueryWrapper<User>().eq(User::getPhone, phoneNo)) != null) {
            throw ApiException.badRequest("该手机号已注册，请直接登录");
        }
        if (userMapper.selectOne(new LambdaQueryWrapper<User>().eq(User::getEmail, mail)) != null) {
            throw ApiException.badRequest("该邮箱已注册，请直接登录");
        }
        // 核销验证码（consumeEmail 内部已做失败计数，达上限会作废）
        verifyCodeService.markUsed(verifyCodeService.consumeEmail(mail, code));

        String suffix = phoneNo.substring(phoneNo.length() - 4);
        String username = "u_" + suffix + "_" + randomAlnum(4);
        User user = newUser(username, Secure.hashPassword(password), "用户" + suffix, phoneNo, mail, 1);
        return issueSessionAndResp(user);
    }

    /**
     * [v292] 统一登录：一个输入框同时接受 邮箱 / 手机号 / 用户名。
     *
     * <p>判别规则就三条，不做花哨猜测：
     * 含 {@code @} → 邮箱；11 位合法手机号 → 手机号；其余 → 用户名。
     * 这样老用户（只有手机号）、新用户（有邮箱）、还有当年用用户名注册的账号，
     * 在同一个登录框里都能进，不必让用户先去想「我这个号当初是用什么注册的」。
     */
    public Dtos.AuthResp loginByAccount(String account, String password) {
        String acc = account == null ? "" : account.trim();
        if (acc.isEmpty() || password == null || password.isEmpty()) {
            throw new ApiException(401, "账号或密码错误");
        }
        LambdaQueryWrapper<User> q = new LambdaQueryWrapper<>();
        if (acc.contains("@")) {
            q.eq(User::getEmail, acc.toLowerCase());
        } else if (PHONE.matcher(acc).matches()) {
            q.eq(User::getPhone, acc);
        } else {
            q.eq(User::getUsername, acc);
        }
        User user = userMapper.selectOne(q);
        if (user == null || !Secure.verifyPassword(password, user.getPasswordHash())) {
            /* 统一文案：不区分「账号不存在」和「密码错」，避免被用来枚举哪些邮箱/手机号已注册 */
            throw new ApiException(401, "账号或密码错误");
        }
        return doLogin(user);
    }

    /**
     * [v292] 个人中心改绑邮箱（按用户明确要求：直接保存，不走验证码）。
     *
     * <p>没有验证码这一道，改绑后的邮箱会被标记为「未验证」（email_verified=0）：
     * 现在不影响任何功能，但将来若要收紧「未验证的邮箱不能用于找回密码」，有据可依。
     */
    @Transactional
    public Dtos.UserDto updateEmail(String userId, String email) {
        String mail = VerifyCodeService.normalizeEmail(email);
        if (!VerifyCodeService.isEmail(mail)) {
            throw ApiException.badRequest("请输入正确的邮箱地址");
        }
        User user = userMapper.selectById(userId);
        if (user == null) {
            throw ApiException.authExpired();
        }
        if (mail.equals(VerifyCodeService.normalizeEmail(user.getEmail()))) {
            return tenantDto(user);
        }
        if (userMapper.selectOne(new LambdaQueryWrapper<User>().eq(User::getEmail, mail)) != null) {
            throw ApiException.badRequest("该邮箱已被其他账号使用");
        }
        user.setEmail(mail);
        user.setEmailVerified(0);
        userMapper.updateById(user);
        log.info("[v292] 用户改绑邮箱 userId={} email={}", userId, mail);
        return tenantDto(userMapper.selectById(userId));
    }

    @Transactional
    public Dtos.AuthResp register(String username, String password, String nickname) {
        if (username == null || username.trim().isEmpty() || password == null) {
            throw ApiException.badRequest("用户名和密码不能为空");
        }
        if (password.length() < 6) {
            throw ApiException.badRequest("密码至少 6 位");
        }
        String uname = username.trim();
        if (userMapper.selectOne(new LambdaQueryWrapper<User>().eq(User::getUsername, uname)) != null) {
            throw ApiException.badRequest("用户名已存在");
        }
        User user = newUser(uname, Secure.hashPassword(password),
                nickname == null ? uname : nickname.trim(), null);
        return issueSessionAndResp(user);
    }

    private User newUser(String username, String hash, String nickname, String phone) {
        return newUser(username, hash, nickname, phone, null, 0);
    }

    /**
     * [v292] 带邮箱的建号。
     *
     * <p>emailVerified：邮箱注册走验证码 → 1；用户名/手机号注册没有邮箱 → 0。
     */
    private User newUser(String username, String hash, String nickname, String phone,
                         String email, int emailVerified) {
        User user = new User();
        user.setId(Secure.uuid());
        user.setUsername(username);
        user.setPasswordHash(hash);
        user.setNickname(nickname);
        user.setPhone(phone);
        user.setEmail(email);
        user.setEmailVerified(emailVerified);
        Tenant tenant = tenantMapper.selectOne(new LambdaQueryWrapper<Tenant>().eq(Tenant::getName, DEFAULT_TENANT));
        user.setTenantId(tenant == null ? null : tenant.getId());
        user.setRole("user");
        user.setCredits(1000);
        user.setMemberLevel("L1");
        user.setStatus("active");
        userMapper.insert(user);
        // 注册赠送积分流水（与线上一致：type=recharge / node=注册赠送）
        PointsTransaction tx = new PointsTransaction();
        tx.setId(Secure.uuid());
        tx.setUserId(user.getId());
        tx.setType("recharge");
        tx.setCredits(BigDecimal.valueOf(1000));
        tx.setProjectId("-");
        tx.setNodeName("注册赠送");
        tx.setModelName("-");
        tx.setTokens(0);
        tx.setBalanceAfter(BigDecimal.valueOf(1000));
        tx.setStatus("success");
        pointsTransactionMapper.insert(tx);
        return user;
    }

    /** 发会话 token + 回读用户 + DTO */
    private Dtos.AuthResp issueSessionAndResp(User user) {
        /* [v73g] 建会话前先清理该用户已过期的会话，避免 sessions 表随登录次数无限增长 */
        sessionMapper.delete(new LambdaQueryWrapper<Session>()
                .eq(Session::getUserId, user.getId())
                .lt(Session::getExpiresAt, new Date()));
        String token = Secure.newToken();
        Session session = new Session();
        session.setToken(token);
        session.setUserId(user.getId());
        session.setExpiresAt(new Date(System.currentTimeMillis() + SESSION_TTL_MS));
        sessionMapper.insert(session);
        User fresh = userMapper.selectById(user.getId());
        return new Dtos.AuthResp(token, tenantDto(fresh));
    }

    /* ---------------- 登录 ---------------- */

    public Dtos.AuthResp loginByPhone(String phone, String password) {
        User user = userMapper.selectOne(new LambdaQueryWrapper<User>().eq(User::getPhone, String.valueOf(phone).trim()));
        if (user == null || !Secure.verifyPassword(String.valueOf(password), user.getPasswordHash())) {
            throw new ApiException(401, "手机号或密码错误");
        }
        return doLogin(user);
    }

    public Dtos.AuthResp login(String username, String password) {
        User user = userMapper.selectOne(new LambdaQueryWrapper<User>().eq(User::getUsername, String.valueOf(username).trim()));
        if (user == null || !Secure.verifyPassword(String.valueOf(password), user.getPasswordHash())) {
            throw new ApiException(401, "用户名或密码错误");
        }
        return doLogin(user);
    }

    private Dtos.AuthResp doLogin(User user) {
        if (!"active".equals(user.getStatus())) {
            throw new ApiException(403, "账号已被禁用");
        }
        if (user.getTenantId() != null) {
            Tenant t = tenantMapper.selectById(user.getTenantId());
            if (t != null && "disabled".equals(t.getStatus())) {
                throw new ApiException(403, "所属租户已被禁用，请联系管理员");
            }
        }
        /* [v73g] 与注册同口径：复用 issueSessionAndResp（含过期会话清理） */
        return issueSessionAndResp(user);
    }

    /* ---------------- 重置密码 / 修改密码 / 登出 ---------------- */

    @Transactional
    public void resetPasswordByPhone(String phone, String code, String newPassword) {
        String phoneNo = String.valueOf(phone).trim();
        User user = userMapper.selectOne(new LambdaQueryWrapper<User>().eq(User::getPhone, phoneNo));
        if (user == null) {
            throw ApiException.notFound("该手机号尚未注册");
        }
        if (newPassword == null || newPassword.length() < 6) {
            throw ApiException.badRequest("新密码至少 6 位");
        }
        SmsCode sms = latestValidCode(phoneNo, code);
        sms.setUsed(true);
        smsCodeMapper.updateById(sms);
        user.setPasswordHash(Secure.hashPassword(newPassword));
        userMapper.updateById(user);
        /* [v292] 与邮箱找回同一口径：密码换了，旧会话立刻失效 */
        killSessions(user.getId());
    }

    @Transactional
    public void changePassword(LoginUser current, String oldPassword, String newPassword) {
        User full = userMapper.selectById(current.id());
        if (full == null || !Secure.verifyPassword(oldPassword == null ? "" : oldPassword, full.getPasswordHash())) {
            throw ApiException.badRequest("原密码不正确");
        }
        if (newPassword == null || newPassword.length() < 6) {
            throw ApiException.badRequest("新密码至少 6 位");
        }
        full.setPasswordHash(Secure.hashPassword(newPassword));
        userMapper.updateById(full);
    }

    public void logout(String token) {
        if (token != null && !token.isBlank()) {
            sessionMapper.delete(new LambdaQueryWrapper<Session>().eq(Session::getToken, token));
        }
    }

    /* ---------------- 当前用户 ---------------- */

    public Dtos.UserDto me(String userId) {
        User user = userMapper.selectById(userId);
        if (user == null) {
            throw ApiException.authExpired();
        }
        return tenantDto(user);
    }

    /* ---------------- 内部工具 ---------------- */

    private SmsCode latestValidCode(String phoneNo, String code) {
        SmsCode sms = smsCodeMapper.selectOne(new LambdaQueryWrapper<SmsCode>()
                .eq(SmsCode::getPhone, phoneNo)
                .eq(SmsCode::getUsed, false)
                .ge(SmsCode::getExpireAt, new Date())
                .orderByDesc(SmsCode::getCreatedAt)
                .last("limit 1"));
        if (sms == null) {
            throw ApiException.badRequest("验证码错误或已过期");
        }
        if (code != null && sms.getCode().equals(code)) {
            return sms;
        }
        /* [v281] 失败计数：原实现「错就一直错」，6 位码 5 分钟能试上百万次 → 实际可爆破。
           🔴 必须交给 SmsAttemptRecorder（REQUIRES_NEW）：本方法外层是 @Transactional，直接在这里
           写 attempts/used 会被「校验失败抛异常」触发的回滚一起抹掉，防护等于没加。 */
        int next = attemptRecorder.bump(sms.getId(), smsProps.getMaxVerifyAttempts());
        if (next >= smsProps.getMaxVerifyAttempts()) {
            throw ApiException.badRequest("验证码错误次数过多，请重新获取");
        }
        throw ApiException.badRequest("验证码错误或已过期");
    }

    /** [v281] 本地时区当天 00:00，用于日限统计 */
    private static Date startOfToday() {
        return Date.from(LocalDate.now().atStartOfDay(ZoneId.systemDefault()).toInstant());
    }

    /** [v281] 日志里不打完整手机号 */
    private static String maskPhone(String phone) {
        return phone != null && phone.length() == 11
                ? phone.substring(0, 3) + "****" + phone.substring(7)
                : phone;
    }

    private Dtos.UserDto tenantDto(User user) {
        Tenant t = user.getTenantId() == null ? null : tenantMapper.selectById(user.getTenantId());
        return Mappers.toUserDto(user, t == null ? null : t.getName());
    }

    private static String randomAlnum(int len) {
        String chars = "abcdefghijklmnopqrstuvwxyz0123456789";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < len; i++) {
            sb.append(chars.charAt((int) (Math.random() * chars.length())));
        }
        return sb.toString();
    }
}
