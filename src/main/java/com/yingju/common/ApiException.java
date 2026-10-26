package com.yingju.common;

import lombok.Getter;

/**
 * 业务异常：与线上 Edge Function HttpError 语义一致
 * status=HTTP 状态码；code=业务码（如 AUTH_EXPIRED）；retryAfter=上游 429 建议等待秒数
 */
@Getter
public class ApiException extends RuntimeException {

    private final int status;
    private final String code;
    private final Integer retryAfter;

    public ApiException(int status, String message) {
        this(status, message, null, null);
    }

    public ApiException(int status, String message, String code) {
        this(status, message, code, null);
    }

    public ApiException(int status, String message, String code, Integer retryAfter) {
        super(message);
        this.status = status;
        this.code = code;
        this.retryAfter = retryAfter;
    }

    public static ApiException badRequest(String msg) {
        return new ApiException(400, msg);
    }

    public static ApiException unauthorized(String msg) {
        return new ApiException(401, msg);
    }

    /** 前端仅凭 AUTH_EXPIRED 判定登录失效并清除 token（避免 DB 偶发 5xx 误登出） */
    public static ApiException authExpired() {
        return new ApiException(401, "登录已过期，请重新登录", "AUTH_EXPIRED");
    }

    public static ApiException forbidden(String msg) {
        return new ApiException(403, msg);
    }

    public static ApiException notFound(String msg) {
        return new ApiException(404, msg);
    }

    public static ApiException tooMany(String msg) {
        return new ApiException(429, msg);
    }

    /** DB/服务暂不可用：返回 503，前端不触发登出逻辑 */
    public static ApiException serviceUnavailable() {
        return new ApiException(503, "服务暂不可用，请稍后重试");
    }

    public static ApiException serverError(String msg) {
        return new ApiException(500, msg);
    }
}
