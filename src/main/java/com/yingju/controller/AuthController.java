package com.yingju.controller;

import com.yingju.dto.Dtos;
import com.yingju.security.LoginUser;
import com.yingju.security.UserContext;
import com.yingju.service.AuthService;
import com.yingju.sms.SmsProperties;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 认证控制器：/auth/* 全部端点 + GET /me。
 * logout / change-password 走鉴权（拦截器放行清单中已排除，仅 6 个公开端点匿名）。
 */
@RestController
public class AuthController {

    private final AuthService authService;
    private final SmsProperties smsProps;

    public AuthController(AuthService authService, SmsProperties smsProps) {
        this.authService = authService;
        this.smsProps = smsProps;
    }

    @PostMapping("/auth/send-sms-code")
    public Dtos.SendSmsResp sendSms(@RequestBody Dtos.SmsSendReq req, HttpServletRequest request) {
        return authService.sendSmsCode(req.phone(), req.scene(), clientIp(request));
    }

    /**
     * [v281] 取客户端 IP 用于短信 IP 级日限。
     * 只有显式开启 yingju.sms.trust-proxy 才读 X-Forwarded-For——XFF 是客户端可伪造的，
     * 无脑信任等于把 IP 限流白送；未启用反代时一律用 remoteAddr。
     */
    private String clientIp(HttpServletRequest request) {
        if (smsProps.isTrustProxy()) {
            String xff = request.getHeader("X-Forwarded-For");
            if (xff != null && !xff.isBlank()) {
                int comma = xff.indexOf(',');
                return (comma > 0 ? xff.substring(0, comma) : xff).trim();
            }
            String realIp = request.getHeader("X-Real-IP");
            if (realIp != null && !realIp.isBlank()) {
                return realIp.trim();
            }
        }
        return request.getRemoteAddr();
    }

    /* ---------------- [v292] 邮箱验证码 / 邮箱注册 / 统一登录 / 改绑邮箱 ---------------- */

    @PostMapping("/auth/send-email-code")
    public Dtos.SendCodeResp sendEmailCode(@RequestBody Dtos.SendCodeReq req, HttpServletRequest request) {
        return authService.sendEmailCode(req.email(), req.scene(), clientIp(request));
    }

    @PostMapping("/auth/register-by-email")
    public Dtos.AuthResp registerByEmail(@RequestBody Dtos.RegisterByEmailReq req) {
        return authService.registerByEmail(req.phone(), req.email(), req.code(), req.password());
    }

    /** 一个输入框吃 邮箱 / 手机号 / 用户名，后端按格式判别 */
    @PostMapping("/auth/login-by-account")
    public Dtos.AuthResp loginByAccount(@RequestBody Dtos.LoginByAccountReq req) {
        return authService.loginByAccount(req.account(), req.password());
    }

    /** [v292] 邮箱找回密码（替代短信找回；短信入口仍保留以兼容旧页面） */
    @PostMapping("/auth/reset-password-by-email")
    public Dtos.OkResp resetPasswordByEmail(@RequestBody Dtos.ResetPwdByEmailReq req) {
        authService.resetPasswordByEmail(req.email(), req.code(), req.newPassword());
        return new Dtos.OkResp(true);
    }

    /** 个人中心改绑邮箱（需登录态，未加入免鉴权白名单） */
    @PostMapping("/auth/update-email")
    public Dtos.UserDto updateEmail(@RequestBody Dtos.UpdateEmailReq req) {
        return authService.updateEmail(current().id(), req.email());
    }

    @PostMapping("/auth/register-by-phone")
    public Dtos.AuthResp registerByPhone(@RequestBody Dtos.RegisterByPhoneReq req) {
        return authService.registerByPhone(req.phone(), req.code(), req.password());
    }

    @PostMapping("/auth/reset-password-by-phone")
    public Dtos.OkResp resetPassword(@RequestBody Dtos.ResetPwdReq req) {
        authService.resetPasswordByPhone(req.phone(), req.code(), req.newPassword());
        return new Dtos.OkResp(true);
    }

    @PostMapping("/auth/login-by-phone")
    public Dtos.AuthResp loginByPhone(@RequestBody Dtos.LoginByPhoneReq req) {
        return authService.loginByPhone(req.phone(), req.password());
    }

    @PostMapping("/auth/register")
    public Dtos.AuthResp register(@RequestBody Dtos.RegisterReq req) {
        return authService.register(req.username(), req.password(), req.nickname());
    }

    @PostMapping("/auth/login")
    public Dtos.AuthResp login(@RequestBody Dtos.LoginReq req) {
        return authService.login(req.username(), req.password());
    }

    @PostMapping("/auth/change-password")
    public Dtos.OkResp changePassword(@RequestBody Dtos.ChangePwdReq req) {
        authService.changePassword(current(), req.oldPassword(), req.newPassword());
        return new Dtos.OkResp(true);
    }

    @PostMapping("/auth/logout")
    public Dtos.OkResp logout(HttpServletRequest request) {
        String header = request.getHeader("Authorization");
        String token = header != null && header.startsWith("Bearer ") ? header.substring(7) : null;
        authService.logout(token);
        return new Dtos.OkResp(true);
    }

    @GetMapping("/me")
    public Dtos.UserDto me() {
        return authService.me(current().id());
    }

    private LoginUser current() {
        LoginUser u = UserContext.get();
        if (u == null) {
            throw com.yingju.common.ApiException.authExpired();
        }
        return u;
    }
}
