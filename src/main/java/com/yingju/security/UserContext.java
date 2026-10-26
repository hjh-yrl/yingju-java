package com.yingju.security;

/**
 * 线程级用户上下文（请求级），使用后必须 clear。
 */
public final class UserContext {

    private static final ThreadLocal<LoginUser> HOLDER = new ThreadLocal<>();

    private UserContext() {
    }

    public static void set(LoginUser user) {
        HOLDER.set(user);
    }

    /** 取当前用户；未登录/被拦截器放行的匿名请求会返回 null */
    public static LoginUser get() {
        return HOLDER.get();
    }

    public static void clear() {
        HOLDER.remove();
    }
}
