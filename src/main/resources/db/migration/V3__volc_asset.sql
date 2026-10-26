-- V3: 火山虚拟人像库同步（B6-需求3）
--   · assets 表加 volc_asset_id 列（记录火山侧素材 ID）
--   · volc_asset_config 单行配置表（Modelink API Key / ProjectName / GroupId）

-- ① assets 列（幂等）
SET @vav_cnt := (SELECT COUNT(*) FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'assets' AND COLUMN_NAME = 'volc_asset_id');
SET @vav_ddl := IF(@vav_cnt = 0,
  'ALTER TABLE assets ADD COLUMN volc_asset_id VARCHAR(128) NULL COMMENT ''火山素材 ID（asset-...）'' AFTER image_url',
  'SELECT 1');
PREPARE vav_stmt FROM @vav_ddl;
EXECUTE vav_stmt;
DEALLOCATE PREPARE vav_stmt;

-- ② volc_asset_config 表
CREATE TABLE IF NOT EXISTS volc_asset_config (
  id               BIGINT       NOT NULL AUTO_INCREMENT,
  modelink_api_key VARCHAR(256) NOT NULL DEFAULT '' COMMENT 'Modelink API Key（同时作为 AK 和签名密钥）',
  project_name     VARCHAR(64)  NOT NULL DEFAULT '' COMMENT '火山项目名（cv1-xxxxx）',
  asset_group_id   VARCHAR(128) NOT NULL DEFAULT '' COMMENT '虚拟人像素材组 GroupId',
  enabled          TINYINT      NOT NULL DEFAULT 1 COMMENT '是否启用同步',
  updated_at       DATETIME(3)  NULL,
  updated_by       VARCHAR(64)  NULL,
  PRIMARY KEY (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='火山虚拟人像配置（单行）';

-- ③ 默认插入一行（单行配置模式）
INSERT IGNORE INTO volc_asset_config (id, modelink_api_key, project_name, asset_group_id, enabled)
VALUES (1, '', '', 'group-20261010120035-728jj', 1);