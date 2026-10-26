-- ============================================================================
-- [v162e-4] 系统配置表 sys_configs
-- 背景（用户反馈）：「后台系统管理有个配置可以配置线程池数量」——
--   原先生图并发度 / 上游 key 并发度都是**代码硬编码常量**，调一次要改代码发版。
--   现落库 + 后台可改 + 改完热生效（SysConfigService 缓存失效即 reload）。
-- 读取规则：表里没这行 → 用 SysConfigService.DEFAULTS 的默认值（运维友好，缺配置不起不来）。
-- 本文件与 docker-deploy/db/upgrade/01_migrations.sql、docker-deploy/db/00_schema.sql 三处同源。
-- ============================================================================
CREATE TABLE IF NOT EXISTS sys_configs (
  config_key   VARCHAR(64)  NOT NULL COMMENT '配置键（业务语义键，如 asset.image.batchSize）',
  config_value VARCHAR(128) NOT NULL DEFAULT '' COMMENT '配置值（统一按字符串存，读取时按需转 int/long）',
  config_group VARCHAR(32)  NOT NULL DEFAULT '' COMMENT '分组：asset/provider/pipeline，后台分页签用',
  value_type   VARCHAR(16)  NOT NULL DEFAULT 'string' COMMENT '值类型：int/long/bool/string，决定后台输入框',
  name         VARCHAR(64)  NOT NULL DEFAULT '' COMMENT '中文名（后台展示，不把 key 甩给管理员）',
  remark       VARCHAR(512) NOT NULL DEFAULT '' COMMENT '说明：这个配置影响什么',
  updated_at   DATETIME(3)  DEFAULT NULL,
  updated_by   VARCHAR(64)  DEFAULT NULL COMMENT '最后修改人',
  PRIMARY KEY (config_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='系统配置（v162e-4，后台可配，热生效）';

-- 初始化并发配置默认行
-- 说明：asset.image.batchSize=20、provider.key.concurrency=10 是本次放开的核心两项；
--       provider.key.minGapMs=0 表示不再人为限速（原硬编码 200ms）。
-- 用 ON DUPLICATE KEY UPDATE 保证重复执行幂等（不覆盖管理员已改过的值）。
INSERT INTO sys_configs (config_key, config_value, config_group, value_type, name, remark, updated_at)
VALUES
  ('asset.image.batchSize', '20', 'asset', 'int', '生图每轮并行张数',
   '一次批量生成时同一轮向上游提交多少张图。调大明显加快出图；若上游返 429/503 需调小或加密钥。', NOW(3)),
  ('asset.image.taskConcurrency', '3', 'asset', 'int', '同时续跑的生成任务数',
   '同一时间允许多少个资产生成任务并行推进，仅同时开多任务时影响。', NOW(3)),
  ('provider.key.concurrency', '10', 'provider', 'int', '单个渠道密钥并发数',
   '同一个上游密钥允许的并发请求数。默认 10。设为 1 会退化成一张一张串行出图（改前即此值，是出图慢主因）。', NOW(3)),
  ('provider.key.minGapMs', '0', 'provider', 'long', '同密钥最小请求间隔(毫秒)',
   '同一密钥两次请求的最小间隔。默认 0 不限速；上游频繁限流可调 200~500 降速。', NOW(3))
ON DUPLICATE KEY UPDATE config_key = config_key;
