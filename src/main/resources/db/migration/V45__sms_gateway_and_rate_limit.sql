-- [v281] 短信通道真实化：补 IP 级限流来源与验证码错误次数（防刷费用 + 防爆破）
-- 说明：原表只有 phone/code/expire_at/used，既无法按 IP 限流（被刷一天能烧掉上千元短信费），
--       也无法限制验证码校验失败次数（6 位码 5 分钟内可无限试）。
ALTER TABLE sms_codes ADD COLUMN ip VARCHAR(64) NULL COMMENT '请求来源 IP（IP 级日限用），历史行为 NULL';
ALTER TABLE sms_codes ADD COLUMN attempts INT NOT NULL DEFAULT 0 COMMENT '已校验失败次数，达到上限即作废';

-- IP 日限统计走 (ip, created_at)，避免全表扫
CREATE INDEX idx_sms_codes_ip_created ON sms_codes (ip, created_at);
