-- ============================================================
-- V10：新增 generation_pipelines（一键生成流程编排表）+ script_tasks 关联列
--
-- 背景（用户 2026-10-10 需求）：
--   「有一个按钮可以一键生成分镜、生成分镜镜头然后自动选中资产，
--    自动进行视频提示词提取，默认视频生成模型 seedance2.0-mini，分辨率默认 480P」
--   并要求：① 一路跑到视频生成；② 后端后台执行（关页面也继续），支持主动暂停/重新开始；
--   ③ 最终结果全部落库（参考图写 shots.ref_images、提示词写 shots.prompt_video）。
--
-- 为什么需要独立表而不是复用 script_tasks：
--   script_tasks 是「单一动作」的进度（一次 LLM 调用 / 一次批量），而一键流程是
--   **多阶段长链路**（分镜 → 镜头 → 选资产 → 提提示词 → 逐个提交视频 + 后端轮询），
--   需要记录「当前跑到哪个阶段」「阶段内进度」「暂停标志」「阶段产物（分镜/镜头 id 列表）」
--   以便暂停后能从断点续跑，因此单独建表；各阶段自身仍在 script_tasks 里各登记一条子任务，
--   通过 pipeline_id 归组，任务中心即可按流程折叠展示。
--
-- 幂等：MySQL 8 不支持 `ADD COLUMN IF NOT EXISTS` / `CREATE TABLE IF NOT EXISTS` 组合下的
--   部分列增补，统一用 information_schema 判定后动态执行。
-- ⚠️ 本文件已执行后**禁止再改**，后续修正必须另建 V11__*.sql。
-- ============================================================

-- 1) 流程图主表 --------------------------------------------------------------
CREATE TABLE IF NOT EXISTS generation_pipelines (
  id            CHAR(36)     NOT NULL,
  user_id       CHAR(36)     NOT NULL,
  project_id    CHAR(36)     NOT NULL,
  episode_id    CHAR(36)     NULL COMMENT '目标剧集（一键默认当前选中剧集）',
  /** running / paused / done / failed / canceled */
  status        VARCHAR(24)  NOT NULL DEFAULT 'running',
  /** storyboard / lens / asset / prompt / video / done —— 当前阶段 */
  stage         VARCHAR(24)  NOT NULL DEFAULT 'storyboard',
  /** 各阶段完成进度（用于「阶段内 x/y」展示，与 script_tasks 各自的任务进度互补） */
  stage_done    INT          NOT NULL DEFAULT 0,
  stage_total   INT          NOT NULL DEFAULT 0,
  /** 一键参数（JSON）：分镜生成参数 + videoModel + resolution 等，恢复时原样复用 */
  payload       TEXT         NULL,
  video_model   VARCHAR(128) NOT NULL DEFAULT '' COMMENT '视频模型 code（默认 doubao-seedance-2-0-mini-260615）',
  resolution    VARCHAR(16)  NOT NULL DEFAULT '' COMMENT '视频分辨率（默认 480P）',
  /** 已生成的分镜 id 列表（JSON 数组）：暂停后恢复时跳过重复生成 */
  shot_ids      TEXT         NULL,
  /** 已提交视频的分镜 id 列表（JSON 数组）：避免恢复后重复扣费提交 */
  video_shot_ids TEXT        NULL,
  error         TEXT         NULL,
  created_at    DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at    DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  KEY idx_pipelines_user (user_id, updated_at),
  KEY idx_pipelines_project (project_id, status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='一键生成流程编排（分镜→镜头→资产→提示词→视频）';

-- 2) script_tasks 加 pipeline_id（把各阶段任务归到同一流程下） -----------------
SET @col_exists := (
    SELECT COUNT(*) FROM information_schema.COLUMNS
     WHERE TABLE_SCHEMA = DATABASE()
       AND TABLE_NAME = 'script_tasks'
       AND COLUMN_NAME = 'pipeline_id'
);

SET @ddl := IF(@col_exists = 0,
    'ALTER TABLE script_tasks ADD COLUMN pipeline_id CHAR(36) NULL COMMENT ''所属一键生成流程（generation_pipelines.id）；非流程任务为 NULL'' AFTER parent_id',
    'SELECT 1');

PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

-- 3) 按流程查各阶段任务（任务中心折叠分组） -----------------------------------
SET @idx_exists := (
    SELECT COUNT(*) FROM information_schema.STATISTICS
     WHERE TABLE_SCHEMA = DATABASE()
       AND TABLE_NAME = 'script_tasks'
       AND INDEX_NAME = 'idx_script_tasks_pipeline'
);

SET @ddl2 := IF(@idx_exists = 0,
    'CREATE INDEX idx_script_tasks_pipeline ON script_tasks (pipeline_id)',
    'SELECT 1');

PREPARE stmt2 FROM @ddl2;
EXECUTE stmt2;
DEALLOCATE PREPARE stmt2;
