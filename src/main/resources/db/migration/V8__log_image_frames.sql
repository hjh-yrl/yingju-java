-- ============================================================
-- V8：三方调用日志补 `image_frames` 列（多模态调用的图片帧数）
--
-- 背景：视频拆解的视觉理解（多模态）此前**完全不写 third_party_call_logs**，
--   是本项目唯一漏埋点的出站调用。补埋点后需要能一眼看出「这是一次带图调用」，
--   故加一列记录输入图片帧数（普通文本调用为 NULL）。
--
-- ⚠️ 之所以只存帧数而不存图：6 帧 jpeg 的 base64 可达数百 KB，
--   `request_params` 是 MySQL JSON 字段，塞进去会把日志表撑爆。
--   故 `request_params.images` 只记 `{"label":"第 3 秒","bytes":"48723"}` 体积占位。
--
-- 幂等：MySQL 8 不支持 `ADD COLUMN IF NOT EXISTS`，用 information_schema 判定后动态执行。
-- ⚠️ 本文件已执行后**禁止再改**，后续修正必须另建 V9__*.sql。
-- ============================================================

SET @col_exists := (
    SELECT COUNT(*) FROM information_schema.COLUMNS
     WHERE TABLE_SCHEMA = DATABASE()
       AND TABLE_NAME = 'third_party_call_logs'
       AND COLUMN_NAME = 'image_frames'
);

SET @ddl := IF(@col_exists = 0,
    'ALTER TABLE third_party_call_logs ADD COLUMN image_frames INT NULL COMMENT ''输入图片帧数（多模态调用；文本调用为 NULL）'' AFTER duration_ms',
    'SELECT 1');

PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;
