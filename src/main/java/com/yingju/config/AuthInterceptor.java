package com.yingju.config;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yingju.common.ApiException;
import com.yingju.entity.Session;
import com.yingju.entity.User;
import com.yingju.mapper.SessionMapper;
import com.yingju.mapper.UserMapper;
import com.yingju.security.LoginUser;
import com.yingju.security.UserContext;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Date;

/**
 * 会话鉴权（对齐线上 authUser/requireUser 语义）：
 *  - token 缺失/过期 -> 401 + code=AUTH_EXPIRED（前端据此清 token）
 *  - 剩余有效期 < slideThresholdDays 时静默滑动至 ttlDays
 *  - 用户被禁用 -> 403；DB 异常交给全局处理器转 503（避免误登出）
 */
@Component
public class AuthInterceptor implements HandlerInterceptor {

    private final SessionMapper sessionMapper;
    private final UserMapper userMapper;
    private final int ttlDays;
    private final int slideThresholdDays;

    public AuthInterceptor(SessionMapper sessionMapper,
                           UserMapper userMapper,
                           @Value("${yingju.session.ttl-days:30}") int ttlDays,
                           @Value("${yingju.session.slide-threshold-days:15}") int slideThresholdDays) {
        this.sessionMapper = sessionMapper;
        this.userMapper = userMapper;
        this.ttlDays = ttlDays;
        this.slideThresholdDays = slideThresholdDays;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        if ("OPTIONS".equalsIgnoreCase(request.getMethod())) {
            return true;
        }
        String header = request.getHeader("Authorization");
        String token = header != null && header.startsWith("Bearer ") ? header.substring(7) : null;
        if (token == null || token.isBlank()) {
            throw ApiException.authExpired();
        }
        Session session = sessionMapper.selectById(token);
        if (session == null) {
            throw ApiException.authExpired();
        }
        LocalDateTime expires = session.getExpiresAt().toInstant().atZone(ZoneId.systemDefault()).toLocalDateTime();
        if (expires.isBefore(LocalDateTime.now())) {
            throw ApiException.authExpired();
        }
        // 滑动续期（静默失败不阻塞本次请求）
        if (Duration.between(LocalDateTime.now(), expires).toDays() < slideThresholdDays) {
            try {
                Session update = new Session();
                update.setToken(token);
                update.setExpiresAt(new Date(System.currentTimeMillis() + ttlDays * 86400_000L));
                sessionMapper.updateById(update);
            } catch (Exception ignored) {
                // 续期失败忽略
            }
        }
        User user = userMapper.selectById(session.getUserId());
        if (user == null) {
            throw ApiException.authExpired();
        }
        if (!"active".equals(user.getStatus())) {
            throw new ApiException(403, "账号已被禁用");
        }
        UserContext.set(new LoginUser(
                user.getId(), user.getUsername(), user.getNickname(), user.getTenantId(),
                user.getRole(), user.getCredits(), user.getMemberLevel(), user.getStatus()));
        return true;
    }

    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler, Exception ex) {
        UserContext.clear();
    }
}
