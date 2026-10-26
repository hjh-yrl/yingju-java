-- [v151] 两部分改造（同一条链路）：
--   A. model_catalog.video_sub_type 由「单值」改「多值」（逗号分隔）——后台可多选工作模式。
--      背景：Seedance（doubao-seedance-2-0-mini-260615）单个模型同时支持「首尾帧图生视频」与
--            「多模态参考生视频」两种工作模式；单值存法只能二选一，导致其在某个模式的下拉里消失。
--      设计：列扩宽 VARCHAR(24) → VARCHAR(128)，值形如 'image2video,reference2video'。
--            读取侧一律按「拆逗号 + contains」判定，向后兼容单值老数据。
--   B. shots 新增 last_frame_url —— 首尾帧模式需要单独存尾帧图。
--      背景：原只有 first_frame_url（v41 图生视频遗留），尾帧此前只在前端 state 里，刷新即丢。
-- 幂等：MySQL 5.7 不支持 ADD COLUMN IF NOT EXISTS / MODIFY IF EXISTS，先查 information_schema。

-- ---------- A. video_sub_type 扩宽为多值 ----------
SET @col_len = (
  SELECT CHARACTER_MAXIMUM_LENGTH FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'model_catalog' AND COLUMN_NAME = 'video_sub_type'
);
SET @ddl = IF(@col_len IS NOT NULL AND @col_len < 128,
  'ALTER TABLE model_catalog MODIFY COLUMN video_sub_type VARCHAR(128) NULL COMMENT ''v151 视频工作模式(可多选,逗号分隔: text2video/image2video/reference2video)，仅 model_type=video 时有值''',
  'SELECT 1');
PREPARE s FROM @ddl;
EXECUTE s;
DEALLOCATE PREPARE s;

-- 回填：Seedance 2.0 系列同时支持首尾帧（image2video）与多模态参考（reference2video）。
-- 幂等：仅当当前值为单值 'reference2video' 时才补，避免重复执行把已多选的值再拼一遍。
UPDATE model_catalog SET video_sub_type = 'image2video,reference2video'
  WHERE model_type = 'video' AND model_code LIKE 'doubao-seedance%'
    AND video_sub_type = 'reference2video';

-- ---------- B. shots 新增 last_frame_url ----------
SET @has_col = (
  SELECT COUNT(*) FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'shots' AND COLUMN_NAME = 'last_frame_url'
);
SET @ddl = IF(@has_col = 0,
  'ALTER TABLE shots ADD COLUMN last_frame_url VARCHAR(512) NOT NULL DEFAULT '''' COMMENT ''v151 图生视频尾帧图(首尾帧模式用)，与 first_frame_url 配对'' AFTER first_frame_url',
  'SELECT 1');
PREPARE s FROM @ddl;
EXECUTE s;
DEALLOCATE PREPARE s;
