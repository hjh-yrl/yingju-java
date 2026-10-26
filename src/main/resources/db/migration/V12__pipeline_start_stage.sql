-- ============================================================
-- V12：一键流程「从哪一步开始」——起点阶段
--
-- 背景（用户 2026-10-10 追加需求 1）：
--   「一键视频生成的时候，只能从头到尾去生成，而不能选择从哪一步开始，比如我已经生成好分镜和分镜镜头了，
--    我想一键自动匹配资产和生成提示词提取和视频生成到合成，这个不行」
--   即需要「起点阶段」概念：用户选定起点后，流程**跳过前面所有阶段**，从该阶段开始跑。
--
-- 与 V11 last_stage 的关系（两者互补，共同构成「区间」）：
--   start_stage = 从哪开始（配置态，创建后不变）
--   last_stage  = 到哪结束（配置态，创建后不变）
--   例：start=asset + last=video → 只跑「选资产 → 提提示词 → 提交视频」，不重跑分镜/镜头。
--
-- 取值：storyboard / lens / asset / prompt / video / compose（默认 storyboard = 全跑，保持旧行为）
--
-- ⚠️ 起点晚于 storyboard 时，`create()` 必须把**已有的分镜 id 预填**进 shot_ids：
--   `run()` 的阶段 1 判断是「stage==storyboard 或 shot_ids 为空」→ 若 shot_ids 为空会误判成
--   「分镜还没生成」而重跑阶段 1（多跑一次 LLM 分镜、白扣一次钱）。预填即避开该误判。
--
-- 幂等：MySQL 8 无 `ADD COLUMN IF NOT EXISTS` → information_schema 判定 + PREPARE/EXECUTE。
-- ⚠️ 本文件已执行后**禁止再改**，后续修正必须另建 V13__*.sql。
-- ============================================================

-- start_stage：起点阶段
SET @col_exists := (
    SELECT COUNT(*) FROM information_schema.COLUMNS
     WHERE TABLE_SCHEMA = DATABASE()
       AND TABLE_NAME = 'generation_pipelines'
       AND COLUMN_NAME = 'start_stage'
);
SET @ddl := IF(@col_exists = 0,
    'ALTER TABLE generation_pipelines ADD COLUMN start_stage VARCHAR(24) NOT NULL DEFAULT ''storyboard'' COMMENT ''起点阶段：storyboard/lens/asset/prompt/video；从该阶段开始跑，前面阶段全部跳过'' AFTER stage',
    'SELECT 1');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;
