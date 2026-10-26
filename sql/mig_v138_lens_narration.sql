-- ============================================================================
-- [v138] 镜头（shot_lenses）新增「旁白」字段
--   背景：分镜生成联动镜头生成后，镜头内容不贴合剧本。
--         根因之一：剧本 scene.content 里的「【旁白】xxx」行在镜头层无处承载
--         （shot_lenses 只有 original_dialogue），导致旁白丢失、镜头信息不完整。
--   动作：shot_lenses 增加 narration，承载该镜头对应的旁白/画外音原文。
--   幂等：列已存在则跳过（用 information_schema 判断），可重复执行。
-- ============================================================================

SET @col_exists := (
  SELECT COUNT(*) FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'shot_lenses' AND COLUMN_NAME = 'narration'
);
SET @ddl := IF(@col_exists = 0,
  'ALTER TABLE shot_lenses ADD COLUMN narration TEXT DEFAULT NULL COMMENT ''旁白/画外音原文（v138）'' AFTER character_action',
  'SELECT 1');
PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

-- 存量镜头补默认空串（避免 NULL 进入前端受控输入框）
UPDATE shot_lenses SET narration = '' WHERE narration IS NULL;
