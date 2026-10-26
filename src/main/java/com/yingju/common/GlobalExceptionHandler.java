package com.yingju.config;

import com.yingju.common.ApiException;
import com.yingju.common.ErrorResp;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.resource.NoResourceFoundException;

/**
 * 全局异常 -> 与线上一致的错误体 {error, code, retryAfter}
 * 注意：DB/基础设施异常统一 503（对应线上"DB 查询异常≠未登录，返回503防误登出"策略）。
 */
@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {

    @ExceptionHandler(ApiException.class)
    public ResponseEntity<ErrorResp> handleApi(ApiException e) {
        return ResponseEntity.status(e.getStatus())
                .body(new ErrorResp(e.getMessage(), e.getCode(), e.getRetryAfter()));
    }

    @ExceptionHandler(DataAccessException.class)
    public ResponseEntity<ErrorResp> handleDb(DataAccessException e) {
        log.error("DB access error", e);
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(new ErrorResp("服务暂不可用，请稍后重试", null, null));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ErrorResp> handleValidation(MethodArgumentNotValidException e) {
        FieldError fe = e.getBindingResult().getFieldError();
        String msg = fe != null ? fe.getDefaultMessage() : "请求参数不合法";
        return ResponseEntity.badRequest().body(new ErrorResp(msg, null, null));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ErrorResp> handleUnreadable(HttpMessageNotReadableException e) {
        return ResponseEntity.badRequest().body(new ErrorResp("请求参数格式错误", null, null));
    }

    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<ErrorResp> handleNotFound(NoResourceFoundException e) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(new ErrorResp("接口不存在", null, null));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ErrorResp> handleOther(Exception e) {
        log.error("Unhandled error", e);
        return ResponseEntity.internalServerError().body(new ErrorResp("服务内部错误", null, null));
    }
}
