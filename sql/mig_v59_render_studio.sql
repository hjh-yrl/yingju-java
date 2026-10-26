-- v59 成片剪辑工作台：时间线 + 成片记录
-- 说明：render_timelines 每（项目,集）一条，clips 为 JSON 数组 [{shotId,in,out,muted}]（秒）
--       render_outputs 每次「组装成片」留一条记录（可播放/下载/删除，支持多版本对比）

CREATE TABLE IF NOT EXISTS render_timelines (
  id             VARCHAR(64)  NOT NULL COMMENT '主键',
  project_id     VARCHAR(64)  NOT NULL COMMENT '项目 id',
  episode_no     INT          NOT NULL COMMENT '集号',
  clips          MEDIUMTEXT   DEFAULT NULL COMMENT '时间线片段 JSON：[{shotId,in,out,muted}]',
  with_voice     TINYINT      NOT NULL DEFAULT 1 COMMENT '合成时是否混入配音',
  updated_at     DATETIME(3)  DEFAULT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_rt_proj_ep (project_id, episode_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='成片剪辑时间线（v59）';

CREATE TABLE IF NOT EXISTS render_outputs (
  id             VARCHAR(64)  NOT NULL COMMENT '主键',
  project_id     VARCHAR(64)  NOT NULL COMMENT '项目 id',
  episode_no     INT          NOT NULL DEFAULT 0 COMMENT '集号（0=整剧）',
  user_id        VARCHAR(64)  DEFAULT NULL COMMENT '触发用户',
  url            VARCHAR(512) DEFAULT NULL COMMENT '成片地址',
  duration_ms    INT          NOT NULL DEFAULT 0 COMMENT '成片时长(ms，ffprobe)',
  clip_count     INT          NOT NULL DEFAULT 0 COMMENT '片段数',
  with_voice     TINYINT      NOT NULL DEFAULT 1 COMMENT '是否混入配音',
  status         VARCHAR(24)  NOT NULL DEFAULT 'rendering' COMMENT 'rendering/done/failed',
  progress       INT          NOT NULL DEFAULT 0 COMMENT '0-100',
  error          VARCHAR(512) DEFAULT NULL,
  created_at     DATETIME(3)  DEFAULT NULL,
  updated_at     DATETIME(3)  DEFAULT NULL,
  PRIMARY KEY (id),
  KEY idx_ro_proj_ep (project_id, episode_no, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='成片合成记录（v59，每次组装一条）';
