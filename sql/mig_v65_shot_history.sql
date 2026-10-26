-- v65 迁移：镜头视频生成历史记录（shot_video_history）
-- 背景：
--   1) 视频工作台「合并预览」只能看每个镜头最新一条 video_url（shots.video_url 单值，重新生成即覆盖）；
--   2) 用户希望保留每个镜头每次生成完成的历史，可在合并预览区回看/切换。
-- 说明：本脚本需执行（2026-09-14）。

CREATE TABLE IF NOT EXISTS shot_video_history (
  id             VARCHAR(64)  NOT NULL COMMENT '主键',
  shot_id        VARCHAR(64)  NOT NULL COMMENT '分镜 id',
  project_id     VARCHAR(64)  NOT NULL COMMENT '项目 id',
  user_id        VARCHAR(64)  DEFAULT NULL COMMENT '触发用户',
  video_url      VARCHAR(512) NOT NULL DEFAULT '' COMMENT '本次生成的视频地址',
  video_status   VARCHAR(24)  NOT NULL DEFAULT 'done' COMMENT 'done/failed',
  model_code     VARCHAR(128) NOT NULL DEFAULT '' COMMENT '视频模型',
  aspect_ratio   VARCHAR(16)  NOT NULL DEFAULT '' COMMENT '宽高比',
  resolution     VARCHAR(16)  NOT NULL DEFAULT '' COMMENT '分辨率',
  duration_sec   DECIMAL(6,1) NOT NULL DEFAULT 0.0 COMMENT '生成时长(秒)',
  prompt         TEXT         DEFAULT NULL COMMENT '本次使用的视频提示词',
  error          VARCHAR(512) DEFAULT NULL COMMENT '失败原因',
  created_at     DATETIME(3)  DEFAULT NULL COMMENT '生成完成时间',
  PRIMARY KEY (id),
  KEY idx_svh_shot (shot_id, created_at),
  KEY idx_svh_proj (project_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='镜头视频生成历史（v65）';
