-- ============================================================
-- V11：一键流程「跑到哪一步为止」+「组装成片」终点
--
-- 背景（用户 2026-10-10 追加需求）：
--   ① 「一键生成这里，我需要做一个选择，可以截取生成的步骤，比如
--      我只需要分镜脚本，分镜镜头，不需要生成视频，那我选择对应的一步就可以只跑到那一步」
--   ② 「1、组装成片，也要加上去，最后一个组装成片 2、组装成片的时候默认不勾选混入配音」
--   即需要「终点阶段」概念：用户选定终止阶段后，流程跑到该阶段结束就收尾为 done。
--   终点取值扩展为 storyboard / lens / asset / prompt / video / compose（compose = 最后组装成片）。
--
-- 为什么另建 last_stage 而不是复用 stage：
--   stage = 当前跑到哪个阶段（运行态，会随进度推进而变）
--   last_stage = 用户指定的终点阶段（配置态，创建后不变）
--   两者语义不同，混用会让「断点续跑」判断失去依据。
--
-- 为什么组装成片要单独两列：
--   render_compose   = 是否在视频全部出片后自动组装成片（与 last_stage=compose 同源，冗余存储便于续跑时判定）
--   render_with_voice = 组装时是否混入配音音轨。用户明确要求**默认不勾选**（false），
--                       与成片剪辑工作台里 Switch 默认 true 的行为**故意不同**，因为一键流程是无人值守批量跑，
--                       配音链路（TTS 生成 + 混音）未就绪时容易拖慢/失败，默认关掉更稳。
--
-- 幂等：MySQL 8 无 `ADD COLUMN IF NOT EXISTS` → information_schema 判定 + PREPARE/EXECUTE。
-- ⚠️ 本文件已执行后**禁止再改**，后续修正必须另建 V12__*.sql。
-- ============================================================

-- 1) last_stage：终点阶段
SET @col_exists := (
    SELECT COUNT(*) FROM information_schema.COLUMNS
     WHERE TABLE_SCHEMA = DATABASE()
       AND TABLE_NAME = 'generation_pipelines'
       AND COLUMN_NAME = 'last_stage'
);
SET @ddl := IF(@col_exists = 0,
    'ALTER TABLE generation_pipelines ADD COLUMN last_stage VARCHAR(24) NOT NULL DEFAULT ''video'' COMMENT ''终点阶段：storyboard/lens/asset/prompt/video/compose；跑到该阶段结束即收尾为 done'' AFTER stage',
    'SELECT 1');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- 2) render_compose：视频跑完后是否自动组装成片
SET @col_exists := (
    SELECT COUNT(*) FROM information_schema.COLUMNS
     WHERE TABLE_SCHEMA = DATABASE()
       AND TABLE_NAME = 'generation_pipelines'
       AND COLUMN_NAME = 'render_compose'
);
SET @ddl := IF(@col_exists = 0,
    'ALTER TABLE generation_pipelines ADD COLUMN render_compose TINYINT(1) NOT NULL DEFAULT 0 COMMENT ''视频全部出片后是否自动组装成片（1=组装）'' AFTER last_stage',
    'SELECT 1');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- 3) render_with_voice：组装成片时是否混入配音音轨（一键流程默认 0=不混入）
SET @col_exists := (
    SELECT COUNT(*) FROM information_schema.COLUMNS
     WHERE TABLE_SCHEMA = DATABASE()
       AND TABLE_NAME = 'generation_pipelines'
       AND COLUMN_NAME = 'render_with_voice'
);
SET @ddl := IF(@col_exists = 0,
    'ALTER TABLE generation_pipelines ADD COLUMN render_with_voice TINYINT(1) NOT NULL DEFAULT 0 COMMENT ''组装成片是否混入配音音轨（一键流程默认 0=不混入）'' AFTER render_compose',
    'SELECT 1');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;
