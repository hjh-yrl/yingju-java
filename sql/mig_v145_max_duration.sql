-- [v145] model_catalog 增加「视频最大时长上限（秒）」列（可配置化）
-- 背景：视频时长钳制此前硬编码 [4,15]（Seedance 2.0 系列官方 4~15s）。
--       未来接入 Seedance 2.5（官方 [2,30]s）需要按模型可配置最大时长，避免再次出现「15s 被截成 12s」类问题。
-- 设计：
--   - max_duration INT NULL（单位：秒）：仅在 model_type='video' 时有值，NULL 表示「未配置，按模型族回退」。
--   - 后端钳制优先级：模型配置 max_duration > 模型族回退（code 含 2.5/2-5 → 30；其余 → 15）。
--   - 本轮只加列 + 回填存量视频模型的合理默认值，不改任何提交行为（2.0 系列默认仍 15）。
-- 幂等：MySQL 5.7 不支持 ADD COLUMN IF NOT EXISTS，先检测列是否存在。

SET @has_col = (
  SELECT COUNT(*) FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'model_catalog' AND COLUMN_NAME = 'max_duration'
);

SET @ddl = IF(@has_col = 0,
  'ALTER TABLE model_catalog ADD COLUMN max_duration INT NULL COMMENT ''v145 视频最大时长上限(秒)，仅 video 类型有值，NULL=按模型族回退'' AFTER video_sub_type',
  'SELECT 1');
PREPARE s FROM @ddl;
EXECUTE s;
DEALLOCATE PREPARE s;

-- 回填存量视频模型默认上限（幂等，只处理 NULL）：
--   - Seedance 2.5 系列 / sora 2.5 系列：30s（官方 [2,30]）
--   - 其余视频模型（Seedance 2.0 mini / happyhorse / vidu / wan / Kling / sora-2.0 / omni 等）：15s
UPDATE model_catalog SET max_duration = 30
  WHERE model_type = 'video' AND max_duration IS NULL
    AND (model_code LIKE '%2.5%' OR model_code LIKE '%2-5%' OR model_code LIKE '%seedance%2.5%' OR model_code LIKE '%sora%2.5%');
UPDATE model_catalog SET max_duration = 15
  WHERE model_type = 'video' AND max_duration IS NULL;
