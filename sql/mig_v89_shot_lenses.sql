-- [v89] 分镜镜头表：一个分镜（shots 行 = SB01）拆成多个镜头（SH01/SH02/...）
--   用户口径：「SB01 相当于一个分镜，SH01 是 SB01 的分镜镜头」；镜头生成 = 针对该分镜生成其镜头列表。
--   字段对齐参考截图：景别 / 相机位置 / 运镜类型 / 镜头情绪 / 运镜描述 / 人物动作 / 原文对白 + 时长。
CREATE TABLE IF NOT EXISTS shot_lenses (
  id                  VARCHAR(64)  NOT NULL COMMENT '主键',
  shot_id             VARCHAR(64)  NOT NULL COMMENT '所属分镜 id（shots.id）',
  project_id          VARCHAR(64)  NOT NULL COMMENT '项目 id',
  lens_no             INT          NOT NULL DEFAULT 1 COMMENT '镜头序号（SH01/SH02...）',
  title               VARCHAR(120) NOT NULL DEFAULT '' COMMENT '镜头标题',
  shot_size           VARCHAR(32)  NOT NULL DEFAULT '' COMMENT '景别',
  camera_position     VARCHAR(255) NOT NULL DEFAULT '' COMMENT '相机位置',
  camera_movement     VARCHAR(64)  NOT NULL DEFAULT '' COMMENT '运镜类型',
  mood                VARCHAR(255) NOT NULL DEFAULT '' COMMENT '镜头情绪',
  camera_description  TEXT         DEFAULT NULL COMMENT '运镜描述',
  character_action    TEXT         DEFAULT NULL COMMENT '人物动作',
  original_dialogue   TEXT         DEFAULT NULL COMMENT '原文对白',
  duration_sec        DECIMAL(6,1) NOT NULL DEFAULT 0.0 COMMENT '时长（秒）',
  created_at          DATETIME(3)  DEFAULT NULL,
  updated_at          DATETIME(3)  DEFAULT NULL,
  PRIMARY KEY (id),
  KEY idx_sl_shot (shot_id, lens_no),
  KEY idx_sl_proj (project_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='分镜镜头（v89，一个分镜拆多个镜头）';
