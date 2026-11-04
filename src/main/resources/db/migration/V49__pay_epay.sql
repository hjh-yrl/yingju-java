-- [v293] 接入真实支付（易支付 epay V2 接口）
--
-- 背景：
--   此前「充值」是假的 —— POST /points/recharge 传多少 credits 就白加多少，
--   POST /packages/order 也是直接写 status='paid' 并加积分，两条路都不收钱。
--   而积分背后是火山（Seedance/图像/配音）的真实调用成本，等于敞开门送钱。
--
-- 本次改动只做「收钱」这一层，不动积分扣费逻辑：
--   1. 充值订单补齐支付所需字段；status 默认值从 'paid' 改为 'pending'（见下方 ⚠️）。
--   2. 新增 sys_pay_config 单行表，密钥/网关后台可配，改完即时生效
--      —— 与 sys_mail_config（[v292]）、sys_storage_config（[v120]）同一套模式。
--
-- ⚠️ 为什么必须改 status 默认值：
--   原来是 DEFAULT 'paid'，任何忘了显式传 status 的 insert 都会直接生成「已支付」订单。
--   接支付后这类订单意味着「没收到钱但积分已到账」，默认值必须是 pending。
--
-- ⚠️ 历史订单如何区分：
--   存量 recharge_orders 的 status 全是 'paid'，那些是「白送单」不是真实收款。
--   这里统一打上 pay_channel='legacy' 标记，对账时只看 pay_channel='epay' 的才是真钱。
--   不修改 status，避免影响任何按 status 统计的现有查询。

SET NAMES utf8mb4;

/* ---------------- 1. recharge_orders 补支付字段 ---------------- */

ALTER TABLE recharge_orders
    MODIFY COLUMN status VARCHAR(16) NOT NULL DEFAULT 'pending'
        COMMENT 'pending=待支付 / paid=已支付 / closed=已关闭 / refunded=已退款';

ALTER TABLE recharge_orders
    ADD COLUMN out_trade_no VARCHAR(64) NULL
        COMMENT '提交给支付平台的商户订单号（对平台、对账、排障都以它为准）' AFTER id;

ALTER TABLE recharge_orders
    ADD COLUMN pay_channel VARCHAR(16) NOT NULL DEFAULT ''
        COMMENT 'epay=易支付 / legacy=历史白送单 / admin=后台手工调账' AFTER status;

ALTER TABLE recharge_orders
    ADD COLUMN transaction_id VARCHAR(64) NULL
        COMMENT '支付平台订单号 trade_no' AFTER pay_channel;

ALTER TABLE recharge_orders
    ADD COLUMN api_trade_no VARCHAR(64) NULL
        COMMENT '第三方（微信/支付宝）订单号 api_trade_no，退款和对账用' AFTER transaction_id;

ALTER TABLE recharge_orders
    ADD COLUMN pay_type VARCHAR(16) NULL
        COMMENT '平台返回的发起支付类型：qrcode / jump / html' AFTER api_trade_no;

ALTER TABLE recharge_orders
    ADD COLUMN paid_at DATETIME(3) NULL COMMENT '支付成功时间（由查单/回调确认，不是创建时间）';

ALTER TABLE recharge_orders
    ADD COLUMN expired_at DATETIME(3) NULL COMMENT '订单过期时间，过期后不再轮询查单';

ALTER TABLE recharge_orders
    ADD COLUMN notify_payload TEXT NULL
        COMMENT '原始回调/查单报文，出问题时唯一能查的证据';

-- MySQL 唯一索引允许多个 NULL，历史订单 out_trade_no 全为 NULL 不冲突
ALTER TABLE recharge_orders
    ADD UNIQUE KEY uk_orders_out_trade_no (out_trade_no);

-- 兜底查单任务按「状态 + 创建时间」扫，没这个索引会全表扫
ALTER TABLE recharge_orders
    ADD KEY idx_orders_status_created (status, created_at);

-- 存量订单标记为 legacy（白送单），与真实收款区分
UPDATE recharge_orders SET pay_channel = 'legacy' WHERE pay_channel = '';

/* ---------------- 2. 支付配置（单行生效） ---------------- */

CREATE TABLE sys_pay_config (
    id                  BIGINT       NOT NULL COMMENT '固定为 1（单行生效）',
    provider            VARCHAR(16)  NOT NULL DEFAULT 'off'
        COMMENT 'off=关闭支付（前端显示「暂未开通」）/ epay=易支付V2',
    enabled             TINYINT(1)   NOT NULL DEFAULT 0 COMMENT '总开关',
    gateway             VARCHAR(255) NOT NULL DEFAULT 'https://pay.powcloud.cn'
        COMMENT '网关根地址，不带结尾斜杠；接口路径由代码拼接',
    pid                 VARCHAR(64)  NOT NULL DEFAULT '' COMMENT '商户ID',
    private_key         TEXT         NULL COMMENT '商户私钥（PKCS#8 或 PKCS#1，代码自动适配）；回传一律掩码',
    platform_public_key TEXT         NULL
        COMMENT '平台公钥，用于验签回调；留空时回调只当通知、以主动查单结果为准',
    notify_base         VARCHAR(255) NOT NULL DEFAULT ''
        COMMENT '后端对外根地址（含反代前缀，如 https://api.example.com/api），用于拼 notify_url',
    front_base          VARCHAR(255) NOT NULL DEFAULT ''
        COMMENT '前端访问根地址，如 https://app.example.com；用于拼 return_url（支付完跳回哪个页面）',
    credit_rate         DECIMAL(10,2) NOT NULL DEFAULT 50.00
        COMMENT '自定义金额兑换汇率：1 元 = 多少积分',
    min_amount          DECIMAL(10,2) NOT NULL DEFAULT 1.00 COMMENT '自定义金额最低支付金额（元）',
    updated_at          DATETIME(3)  NULL,
    updated_by          CHAR(36)     NULL COMMENT '最后修改的管理员 user id',
    PRIMARY KEY (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT '支付配置（后台系统设置可改，单行 id=1）';

-- 预置一行：provider=off，即「支付未开通」。
-- 这样发布后前端不会出现点不动的按钮，管理员填完密钥再把开关打开。
INSERT INTO sys_pay_config (id, provider, enabled, gateway, pid, private_key, platform_public_key,
                            notify_base, front_base, credit_rate, min_amount, updated_at)
VALUES (1, 'off', 0, 'https://pay.powcloud.cn', '1000', NULL, NULL, '', '', 50.00, 1.00, NOW(3));
