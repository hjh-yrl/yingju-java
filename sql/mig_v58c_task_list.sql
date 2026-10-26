-- v58c 迁移：任务列表修复（视频任务真实开始时间 + 剧本/分镜任务标题）
-- 背景：
--   1) 视频任务「总耗时」原取 shots.created_at（分镜创建时间）→ 刚提交就显示几十分钟；
--   2) 分镜生成任务标题被硬编码成「剧本生成」（前端把标题塞进了 script_tasks.model_name）。
-- 说明：本脚本已在本地库执行（2026-09-10）。

ALTER TABLE shots ADD COLUMN video_started_at DATETIME(3) NULL COMMENT 'v58c 视频任务开始时间（任务列表耗时依据）' AFTER video_task_id;
ALTER TABLE script_tasks ADD COLUMN task_label VARCHAR(64) NOT NULL DEFAULT '' COMMENT 'v58c 任务标题（剧本生成/分镜生成）' AFTER model_name;

-- 历史数据回填
UPDATE shots SET video_started_at = updated_at
  WHERE video_started_at IS NULL AND video_task_id IS NOT NULL AND video_status = 'generating';

UPDATE script_tasks SET task_label = CASE WHEN model_name LIKE '分镜%' THEN model_name ELSE '剧本生成' END
  WHERE task_label = '';
