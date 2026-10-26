package com.yingju.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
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
import com.yingju.util.Secure;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.Date;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 认证/会话服务。语义对齐线上 /auth/* 全部端点：
 *  - 短信 60s 冷却 / 5min 有效 / 一次性核销；devCode 直接回传便于本地联调
 *  - token = 64hex；有效期 30 天（拦截器内滑动续期）
 *  - 注册赠送 1000 积分并写 recharge 流水（node 注册赠送）
 */
@Slf4j
@Service
public class AuthService {

    private static final Pattern PHONE = Pattern.compile("^1[3-9]\\d{9}$");
    // [BUG修复] 原 int 存 30*86400_000=2.592e9ms 超过 Integer.MAX_VALUE 溢出为负(~-19.7天) → 会话立即过期；改 long
    private static final long SESSION_TTL_MS = 30L * 86400_000;
    private static final int SMS_TTL_MS = 5 * 60_000;
    private static final String DEFAULT_TENANT = "星芒传媒";

    private final UserMapper userMapper;
    private final TenantMapper tenantMapper;
    private final SessionMapper sessionMapper;
    private final SmsCodeMapper smsCodeMapper;
    private final PointsTransactionMapper pointsTransactionMapper;

    public AuthService(UserMapper userMapper, TenantMapper tenantMapper, SessionMapper sessionMapper,
                       SmsCodeMapper smsCodeMapper, PointsTransactionMapper pointsTransactionMapper) {
        this.userMapper = userMapper;
        this.tenantMapper = tenantMapper;
        this.sessionMapper = sessionMapper;
        this.smsCodeMapper = smsCodeMapper;
        this.pointsTransactionMapper = pointsTransactionMapper;
    }

    /* ---------------- 短信 ---------------- */

    public Dtos.SendSmsResp sendSmsCode(String phone, String scene) {
        String phoneNo = phone == null ? "" : phone.trim();
        if (!PHONE.matcher(phoneNo).matches()) {
            throw ApiException.badRequest("请输入正确的手机号");
        }
        if ("reset".equals(scene)) {
            if (userMapper.selectOne(new LambdaQueryWrapper<User>().eq(User::getPhone, phoneNo)) == null) {
                throw ApiException.notFound("该手机号尚未注册");
            }
        }
        // 60s 冷却
        SmsCode recent = smsCodeMapper.selectOne(new LambdaQueryWrapper<SmsCode>()
                .eq(SmsCode::getPhone, phoneNo)
                .ge(SmsCode::getCreatedAt, new Date(System.currentTimeMillis() - 60_000))
                .orderByDesc(SmsCode::getCreatedAt)
                .last("limit 1"));
        if (recent != null) {
            throw new ApiException(429, "验证码发送过于频繁，请 60 秒后再试");
        }
        String code = Secure.smsCode();
        SmsCode row = new SmsCode();
        row.setPhone(phoneNo);
        row.setCode(code);
        row.setExpireAt(new Date(System.currentTimeMillis() + SMS_TTL_MS));
        row.setUsed(false);
        smsCodeMapper.insert(row);
        // 真实短信通道未接入：开发环境直接返回验证码便于联调（与线上一致）
        log.info("[SMS] phone={} scene={} code={}", phoneNo, scene == null ? "register" : scene, code);
        return new Dtos.SendSmsResp(true, phoneNo, code, 300);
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
        User user = new User();
        user.setId(Secure.uuid());
        user.setUsername(username);
        user.setPasswordHash(hash);
        user.setNickname(nickname);
        user.setPhone(phone);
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
        if (sms == null || !sms.getCode().equals(code)) {
            throw ApiException.badRequest("验证码错误或已过期");
        }
        return sms;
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
