package com.yingju.service;

import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.yingju.entity.VerifyCode;
import com.yingju.mapper.VerifyCodeMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * [v292] 验证码失败计数记录器（与 {@code SmsAttemptRecorder} 同一套理由）。
 *
 * 🔴 为什么必须单独一个 Bean + REQUIRES_NEW：
 * 调用方 registerByEmail 标了 @Transactional，校验失败时抛 ApiException
 * → 外层事务回滚 → 若把「attempts+1」和「作废」写在外层事务里，它们会被自己的报错一起回滚，
 * 表现为「错了 5 次 attempts 仍是 0，第 6 次拿正确码照样能注册」——防护完全失效且毫无报错。
 */
@Slf4j
@Service
public class VerifyAttemptRecorder {

    private final VerifyCodeMapper mapper;

    public VerifyAttemptRecorder(VerifyCodeMapper mapper) {
        this.mapper = mapper;
    }

    /**
     * 记一次校验失败；达到上限顺手作废该码。
     *
     * @return 累计失败次数（供调用方决定提示文案）
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public int bump(Long id, int maxAttempts) {
        VerifyCode cur = mapper.selectById(id);
        if (cur == null) {
            return 0;
        }
        int next = (cur.getAttempts() == null ? 0 : cur.getAttempts()) + 1;
        // 运算下沉到 SQL，避免并发下「读旧值写回」丢计数
        mapper.update(null, new LambdaUpdateWrapper<VerifyCode>()
                .setSql("attempts = attempts + 1")
                .eq(VerifyCode::getId, id));
        if (next >= maxAttempts) {
            mapper.update(null, new LambdaUpdateWrapper<VerifyCode>()
                    .set(VerifyCode::getUsed, true)
                    .eq(VerifyCode::getId, id));
            log.warn("[VERIFY] 验证码错误次数达上限已作废 id={} attempts={}", id, next);
        }
        return next;
    }
}
