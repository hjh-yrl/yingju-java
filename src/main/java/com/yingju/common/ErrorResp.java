package com.yingju.common;

/**
 * 错误响应体：{ error, code, retryAfter }（与线上顶层 catch 完全一致）
 */
public record ErrorResp(String error, String code, Integer retryAfter) {
}
