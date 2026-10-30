package com.yingju.sms;

import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.yingju.entity.SmsCode;
import com.yingju.mapper.SmsCodeMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * [v281] 验证码失败计数记录器。
 *
 * 🔴 为什么必须单独一个 Bean + REQUIRES_NEW：
 * 调用方 registerByPhone / resetPasswordByPhone 都标了 @Transactional，校验失败时抛 ApiException
 * → 外层事务回滚 → 如果把「attempts+1」和「作废」写在外层事务里，它们会被自己的报错一起回滚，
 * 表现为「错了 5 次 attempts 仍是 0，第 6 次拿正确码照样能注册」——防护完全失效且毫无报错。
 * 独立事务提交后不受外层回滚影响。
 */
@Slf4j
@Service
public class SmsAttemptRecorder {

    private final SmsCodeMapper smsCodeMapper;

    public SmsAttemptRecorder(SmsCodeMapper smsCodeMapper) {
        this.smsCodeMapper = smsCodeMapper;
    }

    /**
     * 记一次校验失败；达到上限顺手作废该码。
     *
     * @return 累计失败次数（供调用方决定提示文案）
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public int bump(Long smsId, int maxAttempts) {
        SmsCode cur = smsCodeMapper.selectById(smsId);
        if (cur == null) {
            return 0;
        }
        int next = (cur.getAttempts() == null ? 0 : cur.getAttempts()) + 1;
        // 运算下沉到 SQL，避免并发下「读旧值写回」丢计数
        smsCodeMapper.update(null, new LambdaUpdateWrapper<SmsCode>()
                .setSql("attempts = attempts + 1")
                .eq(SmsCode::getId, smsId));
        if (next >= maxAttempts) {
            smsCodeMapper.update(null, new LambdaUpdateWrapper<SmsCode>()
                    .set(SmsCode::getUsed, true)
                    .eq(SmsCode::getId, smsId));
            log.warn("[SMS] 验证码错误次数达上限已作废 smsId={} attempts={}", smsId, next);
        }
        return next;
    }
}
