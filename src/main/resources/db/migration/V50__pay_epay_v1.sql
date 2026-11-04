-- [v296] 易支付 V1（MD5）通道支持。
--
-- 背景：平台文档 doc/index.html 明确「V1 接口使用 MD5 签名算法，用 submit.php / mapi.php 提交订单」，
-- 与 V2 的 RSA 是两套协议。V1 只需要 pid + 商户密钥（MD5 盐），不涉及公私钥，
-- 适合手上没有点「生成商户RSA密钥对」的商户。
--
-- provider 取值扩展为：off / epay（V2，RSA）/ epay_v1（V1，MD5）

ALTER TABLE sys_pay_config
    ADD COLUMN merchant_key VARCHAR(128) NULL
        COMMENT '商户密钥（V1/MD5 加盐用；与 V2 的私钥互不相干）；回传一律掩码';

ALTER TABLE sys_pay_config
    MODIFY COLUMN provider VARCHAR(16) NOT NULL DEFAULT 'off'
        COMMENT 'off=关闭支付 / epay=易支付V2(RSA) / epay_v1=易支付V1(MD5)';

-- 历史订单的 pay_channel 只写过 epay（V2）。V1 下单会写 epay_v1，
-- 补单任务按 pay_channel 过滤，这里加个索引避免扫全表。
ALTER TABLE recharge_orders
    ADD KEY idx_orders_channel_status (pay_channel, status, created_at);
