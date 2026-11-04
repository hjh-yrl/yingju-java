-- [v292] 邮箱注册/登录 + 后台可配置邮局
--
-- 背景（用户原话）：
--   「用户注册的时候，我希望加个邮箱，用来获取验证码，同时在个人信息那里支持修改邮箱」
--   「可以用手机号登录，也可以用邮箱登录，但是发验证码用邮箱发」
--   「这个邮局支持后台配置，加到系统设置里面」
--
-- 三个决定：
--   1. 注册要填 手机号 + 邮箱 + 邮箱验证码 + 密码；手机号与邮箱都是账号的强标识，各自唯一。
--   2. 验证码不再走短信（省 0.045 元/条），统一发到邮箱。
--   3. 邮局参数（SMTP 账号/授权码）不写死在 yml，改由后台「系统设置 → 邮件服务」维护，
--      改完即时生效 —— 与 sys_storage_config（[v120] 对象存储后台可配）同一套模式。
--
-- ⚠️ 为什么 email 唯一索引能直接加：MySQL 的唯一索引允许多个 NULL，
--    历史用户 email 全是 NULL，不会互相冲突。老用户补填邮箱后自动受唯一约束。
-- ⚠️ email_verified 的用途：注册走验证码 → 1；个人中心直接改（用户明确要求不验证）→ 0。
--    后面若要收紧「未验证邮箱不允许登录」，有这一列就不必再改表。

SET NAMES utf8mb4;

/* ---------------- 1. users 补邮箱 ---------------- */

ALTER TABLE users
    ADD COLUMN email VARCHAR(128) NULL COMMENT '邮箱(注册/登录用，可为空；历史用户为 NULL)' AFTER phone;

ALTER TABLE users
    ADD COLUMN email_verified TINYINT(1) NOT NULL DEFAULT 0 COMMENT '1=经验证码验证过；0=历史数据或个人中心直接改' AFTER email;

ALTER TABLE users
    ADD UNIQUE KEY uk_users_email (email);

/* ---------------- 2. 验证码表（邮箱/短信共用的通用形态）---------------- */
--
-- 为什么不直接复用 sms_codes：那张表的列名是 phone，往里塞邮箱地址会让后面每处查询都要
-- 「想想这列到底存的是什么」。新建一张口径明确的表，老短信流程（找回密码仍在用）原样不动，
-- 零回归面。

CREATE TABLE verify_codes (
    id         BIGINT       NOT NULL AUTO_INCREMENT,
    channel    VARCHAR(16)  NOT NULL COMMENT '发送渠道：email / sms',
    target     VARCHAR(128) NOT NULL COMMENT '接收方：邮箱地址或手机号',
    code       VARCHAR(12)  NOT NULL COMMENT '验证码（6 位数字）',
    scene      VARCHAR(24)  NOT NULL DEFAULT 'register' COMMENT '场景：register / reset / bind',
    expire_at  DATETIME(3)  NOT NULL COMMENT '过期时间（默认 5 分钟）',
    used       TINYINT(1)   NOT NULL DEFAULT 0 COMMENT '是否已核销（一次性）',
    ip         VARCHAR(64)  NULL COMMENT '请求来源 IP，用于 IP 级日限（防刷发信量与收件人骚扰）',
    attempts   INT          NOT NULL DEFAULT 0 COMMENT '已校验失败次数，达上限即作废（防 6 位码爆破）',
    created_at DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    KEY idx_verify_codes_target (channel, target, created_at),
    KEY idx_verify_codes_ip (ip, created_at)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT '通用验证码表（邮箱/短信）';

/* ---------------- 3. 邮件服务配置（单行生效）---------------- */

CREATE TABLE sys_mail_config (
    id          BIGINT       NOT NULL COMMENT '固定为 1（单行生效）',
    provider    VARCHAR(16)  NOT NULL DEFAULT 'log' COMMENT 'log=只写日志(本地自测) / smtp=真实发信',
    host        VARCHAR(128) NOT NULL DEFAULT '' COMMENT 'SMTP 服务器，如 smtp.qq.com',
    port        INT          NOT NULL DEFAULT 465 COMMENT '465=SSL / 587=STARTTLS / 25=明文',
    username    VARCHAR(128) NOT NULL DEFAULT '' COMMENT 'SMTP 登录账号，通常等于发件邮箱',
    password    VARCHAR(256) NOT NULL DEFAULT '' COMMENT '授权码（QQ/163 邮箱是 16 位授权码，不是登录密码）',
    from_name   VARCHAR(64)  NOT NULL DEFAULT '映剧AI' COMMENT '收件人看到的发件人名称',
    ssl_enabled TINYINT(1)   NOT NULL DEFAULT 1 COMMENT '1=SSL(465) / 0=STARTTLS(587)',
    enabled     TINYINT(1)   NOT NULL DEFAULT 1 COMMENT '总开关；关掉后回落为 log 只写日志，不会卡住注册',
    updated_at  DATETIME(3)  NULL,
    updated_by  CHAR(36)     NULL COMMENT '最后修改的管理员 user id',
    PRIMARY KEY (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT '邮件服务配置（后台系统设置可改，单行 id=1）';

-- 预置一行：provider=log 时验证码只写后端日志，本地能跑通全链路但不真发信。
-- 管理员在后台填好 SMTP 并把 provider 切成 smtp 后即刻真实发信。
INSERT INTO sys_mail_config (id, provider, host, port, username, password, from_name, ssl_enabled, enabled, updated_at)
VALUES (1, 'log', '', 465, '', '', '映剧AI', 1, 1, NOW(3));
