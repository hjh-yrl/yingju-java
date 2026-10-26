-- ============================================================
-- V9：script_tasks 加 `parent_id` —— 让「分镜镜头生成」作为「分镜生成」的子任务
--
-- 背景（用户 2026-10-10 反馈）：
--   「分镜生成（单集）」在 HTTP 返回后就把任务置为 done，但**镜头（shot_lenses）
--    其实还在后台线程池里逐个生成**（5 个分镜 × 单次 LLM 2~10 分钟）。
--   用户看到任务中心「分镜生成 已完成」，回到工作台却发现大部分分镜没有镜头 →
--   误以为功能坏了。实际每个镜头生成的 LLM 调用要 200~600 秒（deepseek 思考型输出），
--   3 线程串行跑完一整集最坏可达 30~50 分钟。
--
-- 方案：分镜生成成功后，**自动再登记一个「分镜镜头生成」任务**（子任务），
--   parent_id 指向分镜生成任务；前端任务中心据此把子任务折叠在父任务下并显示
--   「分镜镜头 3/5」的实时进度。这样用户一眼就能看出「分镜已好、镜头还在跑」。
--
-- 幂等：MySQL 8 不支持 `ADD COLUMN IF NOT EXISTS`，用 information_schema 判定后动态执行。
-- ⚠️ 本文件已执行后**禁止再改**，后续修正必须另建 V10__*.sql。
-- ============================================================

SET @col_exists := (
    SELECT COUNT(*) FROM information_schema.COLUMNS
     WHERE TABLE_SCHEMA = DATABASE()
       AND TABLE_NAME = 'script_tasks'
       AND COLUMN_NAME = 'parent_id'
);

SET @ddl := IF(@col_exists = 0,
    'ALTER TABLE script_tasks ADD COLUMN parent_id CHAR(36) NULL COMMENT ''父任务 id（子任务如「分镜镜头生成」指向「分镜生成」；顶级任务为 NULL）'' AFTER project_id',
    'SELECT 1');

PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

-- 子任务按父任务查询（任务中心折叠展示）走这个索引
SET @idx_exists := (
    SELECT COUNT(*) FROM information_schema.STATISTICS
     WHERE TABLE_SCHEMA = DATABASE()
       AND TABLE_NAME = 'script_tasks'
       AND INDEX_NAME = 'idx_script_tasks_parent'
);

SET @ddl2 := IF(@idx_exists = 0,
    'CREATE INDEX idx_script_tasks_parent ON script_tasks (parent_id)',
    'SELECT 1');

PREPARE stmt2 FROM @ddl2;
EXECUTE stmt2;
DEALLOCATE PREPARE stmt2;
