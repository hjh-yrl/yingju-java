package com.yingju.controller;

import com.yingju.dto.Dtos;
import com.yingju.security.LoginUser;
import com.yingju.security.UserContext;
import com.yingju.service.AuthService;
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

    public AuthController(AuthService authService) {
        this.authService = authService;
    }

    @PostMapping("/auth/send-sms-code")
    public Dtos.SendSmsResp sendSms(@RequestBody Dtos.SmsSendReq req) {
        return authService.sendSmsCode(req.phone(), req.scene());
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
