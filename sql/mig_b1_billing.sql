-- B1 批增量 DDL（用户中心 + 兑换码 + 视频任务轮询）
-- 说明：追加执行于已建库 yingju；同时已合入 schema_mysql.sql 保证新库一致。

-- 兑换码表（用户核销 / 租户子后台与 admin 生成共用）
CREATE TABLE IF NOT EXISTS redemption_codes (
  id         CHAR(36)     NOT NULL,
  code       VARCHAR(32)  NOT NULL,
  tenant_id  CHAR(36)     NULL,
  credits    INT          NOT NULL DEFAULT 0,
  status     TINYINT      NOT NULL DEFAULT 0 COMMENT '0未使用/1已使用/2作废',
  used_by    CHAR(36)     NULL,
  used_at    DATETIME(3)  NULL,
  expire_at  DATETIME(3)  NULL,
  created_by CHAR(36)     NULL,
  remark     VARCHAR(256) NULL,
  created_at DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  UNIQUE KEY uk_rc_code (code),
  KEY idx_rc_used (used_by),
  KEY idx_rc_tenant (tenant_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='兑换码';

-- 视频异步任务 ID（8api/new-api 任务查询反查归属；线上隐含列，迁移基线 19 张无此列）
ALTER TABLE shots ADD COLUMN video_task_id VARCHAR(128) NULL COMMENT '视频异步任务ID' AFTER video_error;

-- ============================================================
-- v56 配音全链路：中文音色名 -> MiniMax voice_id 映射 + 语速/情感透传
-- 2026-09-09
-- ============================================================
-- 分镜表新增配音情感列（语速复用 tts_speed，音色复用 tts_voice）
ALTER TABLE shots
  ADD COLUMN voice_emotion VARCHAR(32) NULL DEFAULT NULL COMMENT '配音情感(v56)' AFTER voice_url;
