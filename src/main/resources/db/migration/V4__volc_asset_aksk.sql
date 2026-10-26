-- V4: 火山虚拟人像库同步改造为「火山官方 Ark」通道（AK/SK 鉴权）
--   背景：V3 走的是七牛云 Modelink 代理（api.qnaigc.com + 单值 API Key），
--         现改为直连火山官方 OpenAPI（ark.cn-beijing.volcengineapi.com），需 AK/SK 双凭据。
--   变更：
--     ① volc_asset_config 新增 access_key / secret_key（V4 签名双凭据）
--     ② 移除 modelink_api_key（Modelink 代理通道已弃用）
--     ③ project_name 空值回填为 default（官方 Ark 默认项目名）

-- ① 新增 AccessKeyId（幂等）
SET @v4_c1 := (SELECT COUNT(*) FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'volc_asset_config' AND COLUMN_NAME = 'access_key');
SET @v4_d1 := IF(@v4_c1 = 0,
  'ALTER TABLE volc_asset_config ADD COLUMN access_key VARCHAR(256) NOT NULL DEFAULT '''' COMMENT ''火山 AccessKeyId（AKLT 开头）'' AFTER id',
  'SELECT 1');
PREPARE v4_s1 FROM @v4_d1;
EXECUTE v4_s1;
DEALLOCATE PREPARE v4_s1;

-- ② 新增 SecretAccessKey（幂等）
SET @v4_c2 := (SELECT COUNT(*) FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'volc_asset_config' AND COLUMN_NAME = 'secret_key');
SET @v4_d2 := IF(@v4_c2 = 0,
  'ALTER TABLE volc_asset_config ADD COLUMN secret_key VARCHAR(256) NOT NULL DEFAULT '''' COMMENT ''火山 SecretAccessKey'' AFTER access_key',
  'SELECT 1');
PREPARE v4_s2 FROM @v4_d2;
EXECUTE v4_s2;
DEALLOCATE PREPARE v4_s2;

-- ③ 清理 Modelink 代理通道遗留列（已弃用；列无索引/无外键，可安全删除）
SET @v4_c3 := (SELECT COUNT(*) FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'volc_asset_config' AND COLUMN_NAME = 'modelink_api_key');
SET @v4_d3 := IF(@v4_c3 = 1,
  'ALTER TABLE volc_asset_config DROP COLUMN modelink_api_key',
  'SELECT 1');
PREPARE v4_s3 FROM @v4_d3;
EXECUTE v4_s3;
DEALLOCATE PREPARE v4_s3;

-- ④ project_name 空值回填（官方 Ark 的默认项目名就是 default）
UPDATE volc_asset_config SET project_name = 'default' WHERE project_name IS NULL OR project_name = '';
