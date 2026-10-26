package com.yingju.security;

/**
 * 当前登录用户（由 AuthInterceptor 填充），字段对应线上 authUser 返回的 users 行。
 */
public record LoginUser(
        String id,
        String username,
        String nickname,
        String tenantId,
        String role,
        Integer credits,
        String memberLevel,
        String status
) {
    public boolean isAdmin() {
        return "admin".equals(role);
    }
}
