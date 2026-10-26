-- ============================================================
-- v73 资产图片历史 + 审核状态（草稿/已批准/已拒绝）
-- 2026-09-15
-- 说明：资产可有多张生成图片（生成/重生成/上传各留一条），
--       每张可有审核状态；asset.review_status 为资产整体审核状态，默认草稿。
-- ============================================================

-- 1) 资产图片历史表
CREATE TABLE IF NOT EXISTS asset_images (
  id            CHAR(36)     NOT NULL COMMENT '主键',
  asset_id      CHAR(36)     NOT NULL COMMENT '资产 id',
  user_id       CHAR(36)     NULL COMMENT '产生该图的用户',
  image_url     VARCHAR(512) NOT NULL DEFAULT '' COMMENT '图片地址',
  review_status VARCHAR(16)  NOT NULL DEFAULT 'draft' COMMENT 'draft草稿/approved已批准/rejected已拒绝',
  model_code    VARCHAR(128) NOT NULL DEFAULT '' COMMENT '生成模型',
  prompt        TEXT         NULL COMMENT '生成用提示词',
  source        VARCHAR(16)  NOT NULL DEFAULT 'generate' COMMENT 'generate生成/regenerate重生成/upload上传',
  created_at    DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  KEY idx_asset_images_asset (asset_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='资产图片历史（v73）';

-- 2) assets 增加审核状态（默认草稿）
--    注意：MySQL 5.7 的 ADD COLUMN 不支持 IF NOT EXISTS，重复执行会报 Duplicate column，
--    迁移脚本由应用层按需执行（见 .tools/apply_mig_v73.py 会先检测列是否存在）。
ALTER TABLE assets ADD COLUMN review_status VARCHAR(16) NOT NULL DEFAULT 'draft' COMMENT 'v73 审核状态：draft/approved/rejected';
