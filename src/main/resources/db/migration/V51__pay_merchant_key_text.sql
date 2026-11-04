-- [v297] merchant_key 扩宽：VARCHAR(128) 装不下真实的粘贴内容。
--
-- 事故：管理员把超过 128 字符的内容贴进「商户密钥」，MySQL 直接抛
--   Data truncation: Data too long for column 'merchant_key'
-- 整条 UPDATE 失败，前端只看到一坨 JDBC 堆栈。
--
-- 改 TEXT 的理由：各易支付平台的密钥长度不统一（常见 32 / 64 位，也有长串 token），
-- 128 字符是拍脑袋定的，配不上「用户会原样粘贴」这个事实。校验交给代码做，
-- 数据库只负责不截断 —— 截断比报错更危险（签名会静默算错，只回「签名错误」）。

ALTER TABLE sys_pay_config
    MODIFY COLUMN merchant_key TEXT NULL
        COMMENT '商户密钥（V1/MD5 加盐用；与 V2 的私钥互不相干）；回传一律掩码';
