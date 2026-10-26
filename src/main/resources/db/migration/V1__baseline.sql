-- ============================================================================
-- 映剧AI 后端 MySQL Schema（由秒哒 19 个 Postgres migration 累计翻译而来）
-- 目标：MySQL 5.7.31+ / 8.x，utf8mb4，InnoDB
-- 翻译约定（相对 Postgres 原版）：
--   1) 去除全部 RLS / POLICY（MySQL 无此概念）；鉴权改为应用层 Token（sessions 表）+ 拦截器
--   2) uuid 列统一 char(36)，主键由应用层生成（JDK UUID），不使用 DB 默认值
--   3) jsonb -> json（MySQL 5.7 的 json 列不支持 DEFAULT，全部置 NULL，由应用层写入）
--   4) timestamptz -> datetime(3)；bool -> tinyint(1)
--   5) 涉及供应商/模型的存量转换 SQL（原 lateral join / on conflict）改写为静态种子
-- 执行：mysql -uroot -p < schema_mysql.sql （先 CREATE DATABASE yingju CHARACTER SET utf8mb4）
-- ============================================================================

SET NAMES utf8mb4;

-- 1. 租户表 --------------------------------------------------------------
CREATE TABLE tenants (
  id            CHAR(36)     NOT NULL COMMENT 'uuid',
  name          VARCHAR(64)  NOT NULL COMMENT '租户名(唯一)',
  status        VARCHAR(16)  NOT NULL DEFAULT 'enabled',
  quota         INT          NOT NULL DEFAULT 100000,
  used_quota    INT          NOT NULL DEFAULT 0,
  user_count    INT          NOT NULL DEFAULT 1,
  project_count INT          NOT NULL DEFAULT 0,
  permissions   JSON         NULL COMMENT '权限数组',
  created_at    DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  UNIQUE KEY uk_tenants_name (name)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='租户';

-- 2. 用户表 --------------------------------------------------------------
CREATE TABLE users (
  id           CHAR(36)     NOT NULL,
  username     VARCHAR(64)  NOT NULL COMMENT '登录名(唯一)',
  password_hash VARCHAR(128) NOT NULL COMMENT 'salt$sha256(salt+pwd)',
  nickname     VARCHAR(64)  NULL,
  phone        VARCHAR(20)  NULL COMMENT '手机号(注册/登录用，可为空)',
  tenant_id    CHAR(36)     NULL,
  role         VARCHAR(24)  NOT NULL DEFAULT 'user' COMMENT 'user/tenant_admin/admin',
  credits      INT          NOT NULL DEFAULT 0 COMMENT '积分余额',
  member_level VARCHAR(8)   NOT NULL DEFAULT 'L1',
  status       VARCHAR(16)  NOT NULL DEFAULT 'active',
  created_at   DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  UNIQUE KEY uk_users_username (username),
  UNIQUE KEY uk_users_phone (phone),
  KEY idx_users_tenant (tenant_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='用户';

-- 3. 会话表（登录 token，滑动续期） -----------------------------------------
CREATE TABLE sessions (
  token      VARCHAR(64) NOT NULL COMMENT '64位hex token',
  user_id    CHAR(36)    NOT NULL,
  expires_at DATETIME(3) NOT NULL,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (token),
  KEY idx_sessions_user (user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='会话';

-- 4. 短信验证码表（send-sms-code / register-by-phone / reset-password） ----
CREATE TABLE sms_codes (
  id         BIGINT      NOT NULL AUTO_INCREMENT,
  phone      VARCHAR(20) NOT NULL,
  code       VARCHAR(6)  NOT NULL,
  expire_at  DATETIME(3) NOT NULL,
  used       TINYINT(1)  NOT NULL DEFAULT 0,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  KEY idx_sms_phone_created (phone, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='短信验证码';

-- 5. 项目表（四层结构顶层 + 视频参数化） ------------------------------------
CREATE TABLE projects (
  id              CHAR(36)    NOT NULL,
  name            VARCHAR(120) NOT NULL,
  type            VARCHAR(24) NOT NULL DEFAULT '短剧' COMMENT '短剧/漫剧',
  status          VARCHAR(24) NOT NULL DEFAULT 'draft',
  current_node    VARCHAR(24) NOT NULL DEFAULT 'script',
  tenant_id       CHAR(36)    NULL,
  owner_id        CHAR(36)    NOT NULL,
  subtitles       JSON        NULL DEFAULT NULL,
  export_progress INT         NOT NULL DEFAULT 0,
  export_url      VARCHAR(512) NULL,
  total_episodes  INT         NOT NULL DEFAULT 3 COMMENT '计划总集数(CRUD上限10，生成上限99)',
  aspect_ratio    VARCHAR(8)  NOT NULL DEFAULT '9:16' COMMENT '9:16/16:9/4:3/3:4/1:1',
  video_resolution VARCHAR(8) NOT NULL DEFAULT '720P' COMMENT '720P/480P',
  created_at      DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at      DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  KEY idx_projects_owner (owner_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='项目';

-- 6. 剧本表（整存整取 JSON + 集数统计） --------------------------------------
CREATE TABLE scripts (
  project_id      CHAR(36) NOT NULL,
  content         JSON     NULL,
  total_episodes  INT      NULL COMMENT '计划集数(00004)',
  actual_episodes INT      NULL COMMENT '实际生成集数(00004)',
  updated_at      DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (project_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='剧本(整存整取)';

-- 7. 集表（episode） --------------------------------------------------------
CREATE TABLE episodes (
  id            CHAR(36)    NOT NULL,
  project_id    CHAR(36)    NOT NULL,
  episode_no    INT         NOT NULL DEFAULT 1,
  title         VARCHAR(120) NOT NULL DEFAULT '',
  logline       TEXT        NULL,
  core_conflict TEXT        NULL,
  positioning   TEXT        NULL,
  created_at    DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at    DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  KEY idx_episodes_project (project_id, episode_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='集';

-- 8. 幕表（scene） ----------------------------------------------------------
CREATE TABLE scenes (
  id             CHAR(36)    NOT NULL,
  episode_id     CHAR(36)    NOT NULL,
  scene_no       INT         NOT NULL DEFAULT 1,
  title          VARCHAR(120) NOT NULL DEFAULT '',
  day_night      VARCHAR(8)  NOT NULL DEFAULT 'day' COMMENT 'day/night',
  indoor_outdoor VARCHAR(8)  NOT NULL DEFAULT 'indoor' COMMENT 'indoor/outdoor',
  summary        TEXT        NULL,
  characters     JSON        NULL COMMENT '[]',
  props          JSON        NULL COMMENT '[]',
  dialogues      JSON        NULL COMMENT '[] (00014)',
  content        TEXT        NULL,
  end_state      TEXT        NULL,
  shoot_notes    TEXT        NULL,
  created_at     DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at     DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  KEY idx_scenes_episode (episode_id, scene_no),
  KEY idx_scenes_episode_id (episode_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='幕';

-- 9. 分镜表（shot）----------------------------------------------------------
CREATE TABLE shots (
  id                CHAR(36)    NOT NULL,
  project_id        CHAR(36)    NOT NULL,
  scene_id          CHAR(36)    NULL,
  user_id           CHAR(36)    NULL COMMENT '所属用户(线上隐含列：视频任务列表/退款归属)',
  scene_no          VARCHAR(24) NOT NULL DEFAULT '',
  shot_no           INT         NOT NULL DEFAULT 1,
  shot_size         VARCHAR(32) NOT NULL DEFAULT '',
  camera_movement   VARCHAR(64) NOT NULL DEFAULT '',
  prompt_image      TEXT        NULL,
  prompt_video      TEXT        NULL,
  dialogue          TEXT        NULL,
  narration         TEXT        NULL,
  subtitle_text     TEXT        NULL,
  tts_voice         VARCHAR(64) NOT NULL DEFAULT '',
  tts_speed         DECIMAL(4,2) NOT NULL DEFAULT 1.00,
  duration_sec      DECIMAL(6,1) NOT NULL DEFAULT 5.0 COMMENT 'numeric(6,1) 支持小数(v41)',
  status            VARCHAR(24) NOT NULL DEFAULT 'pending',
  asset_map         JSON        NULL,
  ref_frame_asset_id CHAR(36)   NULL,
  image_url         VARCHAR(512) NOT NULL DEFAULT '',
  video_status      VARCHAR(24) NOT NULL DEFAULT 'pending',
  voice_status      VARCHAR(24) NOT NULL DEFAULT 'pending',
  video_url         VARCHAR(512) NOT NULL DEFAULT '',
  voice_url         VARCHAR(512) NULL DEFAULT NULL COMMENT 'v54 配音音频 URL',
  voice_emotion     VARCHAR(32)  NULL DEFAULT NULL COMMENT 'v56 配音情感',
  title             VARCHAR(120) NOT NULL DEFAULT '',
  visual_description TEXT       NULL,
  motion_description TEXT       NULL,
  camera_movement_description TEXT NULL,
  character_action  TEXT        NULL,
  original_dialogue TEXT        NULL,
  ref_images        JSON        NULL,
  ref_video_url     VARCHAR(512) NOT NULL DEFAULT '',
  linked_assets     JSON        NULL,
  generation_params JSON        NULL,
  first_frame_url   VARCHAR(512) NOT NULL DEFAULT '',
  last_frame_url    VARCHAR(512) NOT NULL DEFAULT '' COMMENT 'v151 图生视频尾帧图(首尾帧模式用)，与 first_frame_url 配对',
  video_progress    INT         NOT NULL DEFAULT 0,
  video_error       TEXT        NULL,
  start_character_state TEXT    NULL,
  end_character_state   TEXT    NULL,
  created_at        DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at        DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  KEY idx_shots_scene (scene_id, shot_no),
  KEY idx_shots_project (project_id),
  KEY idx_shots_project_id (project_id),
  KEY idx_shots_scene_id (scene_id),
  KEY idx_shots_user_status (user_id, video_status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='分镜';

-- 10. 传统整存整取分镜表（旧兼容）-------------------------------------------
CREATE TABLE storyboards (
  project_id CHAR(36) NOT NULL,
  content    JSON     NULL,
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (project_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='旧版分镜(整存整取)';

-- 11. 资产表（个人/公共，审核制）---------------------------------------------
CREATE TABLE assets (
  id            CHAR(36)     NOT NULL,
  project_id    CHAR(36)     NULL COMMENT '00003 后可空(个人资产)',
  kind          VARCHAR(24)  NOT NULL DEFAULT '道具',
  name          VARCHAR(120) NOT NULL DEFAULT '',
  name_en       VARCHAR(128) NULL DEFAULT NULL COMMENT '[v79 补漏 2026-10-10] 资产英文名（生成提示词名称文字用）',
  description   TEXT         NULL,
  image_url     VARCHAR(512) NOT NULL DEFAULT '',
  status        VARCHAR(24)  NOT NULL DEFAULT 'pending',
  user_id       CHAR(36)     NULL,
  tags          JSON         NULL,
  visibility    VARCHAR(16)  NOT NULL DEFAULT 'private',
  public_status VARCHAR(16)  NOT NULL DEFAULT 'private' COMMENT 'pending/approved/rejected',
  reject_reason TEXT         NULL,
  review_status VARCHAR(16)  NOT NULL DEFAULT 'draft' COMMENT 'v73 审核状态：draft草稿/approved已批准/rejected已拒绝',
  role_id       VARCHAR(64)  NULL COMMENT 'v76g 父角色资产 id（年龄变体归属；根角色为 null）',
  age_code      VARCHAR(16)  NULL COMMENT 'v76g 年龄代码（如 45）',
  age_name      VARCHAR(32)  NULL COMMENT 'v76g 年龄名称（如 中年）',
  created_at    DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  KEY idx_assets_project (project_id),
  KEY idx_assets_user (user_id),
  KEY idx_assets_visibility (visibility, public_status),
  KEY idx_assets_role (role_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='资产';

-- 11b. 资产图片历史表（v73）---------------------------------------------------
CREATE TABLE IF NOT EXISTS asset_images (
  id            CHAR(36)     NOT NULL COMMENT '主键',
  asset_id      CHAR(36)     NOT NULL COMMENT '资产 id',
  user_id       CHAR(36)     NULL COMMENT '产生该图的用户',
  image_url     VARCHAR(512) NOT NULL DEFAULT '' COMMENT '图片地址',
  review_status VARCHAR(16)  NOT NULL DEFAULT 'draft' COMMENT 'draft草稿/approved已批准/rejected已拒绝',
  model_code    VARCHAR(128) NOT NULL DEFAULT '' COMMENT '生成模型',
  prompt        TEXT         NULL COMMENT '生成用提示词',
  source        VARCHAR(16)  NOT NULL DEFAULT 'generate' COMMENT 'generate生成/regenerate重生成/upload上传',
  created_at    DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  KEY idx_asset_images_asset (asset_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='资产图片历史（v73）';

-- 12. 资产引用表 ------------------------------------------------------------
CREATE TABLE asset_references (
  id         CHAR(36) NOT NULL,
  asset_id   CHAR(36) NOT NULL,
  project_id CHAR(36) NULL,
  scene_id   CHAR(36) NULL,
  shot_id    CHAR(36) NULL,
  user_id    CHAR(36) NOT NULL,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  KEY idx_asset_refs_asset (asset_id),
  KEY idx_asset_refs_project (project_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='资产引用';

-- 13. 充值套餐表 ------------------------------------------------------------
CREATE TABLE packages (
  id            CHAR(36)    NOT NULL,
  name          VARCHAR(64) NOT NULL,
  price         DECIMAL(10,2) NOT NULL DEFAULT 0,
  credits       INT         NOT NULL DEFAULT 0,
  bonus_credits INT         NOT NULL DEFAULT 0,
  is_limited    TINYINT(1)  NOT NULL DEFAULT 0,
  discount      DECIMAL(4,2) NOT NULL DEFAULT 1.00,
  status        VARCHAR(16) NOT NULL DEFAULT 'enabled',
  sales_count   INT         NOT NULL DEFAULT 0,
  created_at    DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='充值套餐';

-- 14. 会员等级表 ------------------------------------------------------------
CREATE TABLE member_levels (
  id       CHAR(36)    NOT NULL,
  level    VARCHAR(8)  NOT NULL,
  name     VARCHAR(32) NOT NULL,
  discount DECIMAL(4,2) NOT NULL DEFAULT 1.00,
  benefits TEXT        NULL,
  status   VARCHAR(16) NOT NULL DEFAULT 'enabled',
  PRIMARY KEY (id),
  UNIQUE KEY uk_levels_level (level)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='会员等级';

-- 15. 充值订单表 ------------------------------------------------------------
CREATE TABLE recharge_orders (
  id             CHAR(36)     NOT NULL,
  user_id        CHAR(36)     NOT NULL,
  package_id     CHAR(36)     NULL,
  original_price DECIMAL(10,2) NOT NULL DEFAULT 0,
  actual_price   DECIMAL(10,2) NOT NULL DEFAULT 0,
  credits        INT          NOT NULL DEFAULT 0,
  bonus_credits  INT          NOT NULL DEFAULT 0,
  status         VARCHAR(16)  NOT NULL DEFAULT 'paid',
  created_at     DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  KEY idx_orders_user (user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='充值订单';

-- 16. 积分流水表（支持小数，如 75.6）-----------------------------------------
CREATE TABLE points_transactions (
  id            CHAR(36)      NOT NULL,
  user_id       CHAR(36)      NOT NULL,
  type          VARCHAR(16)   NOT NULL DEFAULT 'consume' COMMENT 'consume/recharge/refund/anomaly...',
  credits       DECIMAL(12,2) NOT NULL DEFAULT 0,
  project_id    VARCHAR(64)   NOT NULL DEFAULT '-',
  node_name     VARCHAR(64)   NOT NULL DEFAULT '-',
  model_name    VARCHAR(64)   NOT NULL DEFAULT '-',
  tokens        INT           NOT NULL DEFAULT 0,
  balance_after DECIMAL(12,2) NOT NULL DEFAULT 0,
  status        VARCHAR(16)   NOT NULL DEFAULT 'success',
  created_at    DATETIME(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  KEY idx_tx_user (user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='积分流水';

-- 17. 模型供应商表（自有 Token 平台/中转网关能力）-----------------------------
CREATE TABLE model_providers (
  id            CHAR(36)     NOT NULL,
  name          VARCHAR(64)  NOT NULL,
  type          VARCHAR(24)  NOT NULL DEFAULT 'llm',
  api_url       VARCHAR(512) NOT NULL DEFAULT '',
  models        JSON         NULL COMMENT '存量模型名数组',
  status        VARCHAR(16)  NOT NULL DEFAULT 'active',
  latency       INT          NOT NULL DEFAULT 0,
  api_key       VARCHAR(256) NOT NULL DEFAULT '',
  auth_type     VARCHAR(24)  NOT NULL DEFAULT 'bearer',
  custom_headers JSON        NULL,
  protocol      VARCHAR(24)  NOT NULL DEFAULT 'openai',
  remark        VARCHAR(256) NOT NULL DEFAULT '',
  test_status   VARCHAR(16)  NOT NULL DEFAULT 'untested',
  timeout       INT          NOT NULL DEFAULT 60,
  retries       INT          NOT NULL DEFAULT 2,
  created_at    DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='模型供应商';

-- 18. 模型目录表（供应商 -> 模型条目，类型细分 11 类）------------------------
CREATE TABLE model_catalog (
  id           CHAR(36)     NOT NULL,
  provider_id  CHAR(36)     NOT NULL,
  model_code   VARCHAR(128) NOT NULL,
  model_name   VARCHAR(128) NOT NULL,
  model_type   VARCHAR(24)  NOT NULL DEFAULT 'chat' COMMENT 'chat/image/video/tts/...',
  is_default   TINYINT(1)   NOT NULL DEFAULT 0,
  status       VARCHAR(16)  NOT NULL DEFAULT 'enabled',
  price_rate   DECIMAL(6,2) NOT NULL DEFAULT 1.00,
  upstream_model VARCHAR(128) NULL COMMENT '模型提交名(与目录解耦,v00011)',
  video_sub_type VARCHAR(128) NULL COMMENT 'v151 视频工作模式(可多选,逗号分隔: text2video/image2video/reference2video)，仅 model_type=video 时有值',
  max_duration  INT           NULL COMMENT 'v145 视频最大时长上限(秒)，仅 video 类型有值，NULL=按模型族回退',
  created_at   DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at   DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  UNIQUE KEY uq_model_catalog_provider_code (provider_id, model_code),
  KEY idx_model_catalog_provider (provider_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='模型目录';

-- 19. 租户可用模型表（租户模型池）--------------------------------------------
CREATE TABLE tenant_models (
  id        CHAR(36) NOT NULL,
  tenant_id CHAR(36) NOT NULL,
  model_id  CHAR(36) NOT NULL,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  UNIQUE KEY uq_tenant_model (tenant_id, model_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='租户模型池';

-- 20. 模型渠道表（1 模型 : N 渠道，故障转移）---------------------------------
CREATE TABLE model_channels (
  id              CHAR(36)    NOT NULL,
  model_catalog_id CHAR(36)   NOT NULL,
  provider_id     CHAR(36)    NOT NULL,
  priority        INT         NOT NULL DEFAULT 1,
  weight          INT         NOT NULL DEFAULT 1,
  enabled         TINYINT(1)  NOT NULL DEFAULT 1,
  last_status     VARCHAR(16) NOT NULL DEFAULT 'unknown',
  last_error      VARCHAR(256) NOT NULL DEFAULT '',
  timeout         INT         NULL,
  retries         INT         NULL,
  remark          VARCHAR(256) NOT NULL DEFAULT '',
  created_at      DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at      DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  KEY idx_model_channels_model (model_catalog_id, priority),
  KEY idx_model_channels_provider (provider_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='模型渠道';

-- 21. 模型类型选项表（管理员可配置下拉，预置 11 类）---------------------------
CREATE TABLE model_type_options (
  id         CHAR(36)    NOT NULL,
  type_code  VARCHAR(32) NOT NULL,
  type_name  VARCHAR(32) NOT NULL,
  icon       VARCHAR(64) NOT NULL DEFAULT '',
  sort_order INT         NOT NULL DEFAULT 0,
  status     VARCHAR(16) NOT NULL DEFAULT 'enabled',
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  UNIQUE KEY uk_type_options_code (type_code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='模型类型选项';

-- 22. 计费配置表（节点级倍率 + 画幅/清晰度系数 + 类型倍率）---------------------
CREATE TABLE billing_configs (
  node_id             VARCHAR(24)  NOT NULL,
  node_name           VARCHAR(32)  NOT NULL,
  token_multiplier    DECIMAL(8,4) NOT NULL DEFAULT 1.0000,
  token_to_credit     DECIMAL(12,6) NOT NULL DEFAULT 0.001000,
  alert_threshold     INT          NOT NULL DEFAULT 5000,
  aspect_multipliers  JSON         NULL COMMENT '{"9:16":1.0,...}',
  resolution_multipliers JSON      NULL COMMENT '{"720P":1.0,"480P":0.6}',
  type_multipliers    JSON         NULL,
  PRIMARY KEY (node_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='计费配置';

-- 23. 节点模型配置表（每用户每节点一行，绑定供应商/模型/key）-------------------
CREATE TABLE node_model_configs (
  id          CHAR(36)     NOT NULL,
  user_id     CHAR(36)     NOT NULL,
  node_id     VARCHAR(24)  NOT NULL,
  provider_id CHAR(36)     NULL,
  model_id    VARCHAR(128) NOT NULL DEFAULT '',
  api_key     VARCHAR(256) NOT NULL DEFAULT '',
  timeout     INT          NOT NULL DEFAULT 60,
  retries     INT          NOT NULL DEFAULT 2,
  PRIMARY KEY (id),
  UNIQUE KEY uk_node_cfg_user_node (user_id, node_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='节点模型配置';

-- 24. 调用日志表（含渠道命中与故障转移扩展）----------------------------------
CREATE TABLE api_call_logs (
  id          CHAR(36)     NOT NULL,
  user_id     CHAR(36)     NOT NULL,
  node_id     VARCHAR(24)  NOT NULL,
  node_name   VARCHAR(64)  NOT NULL DEFAULT '',
  provider_name VARCHAR(64) NOT NULL DEFAULT '',
  model_name  VARCHAR(128) NOT NULL DEFAULT '',
  status      VARCHAR(24)  NOT NULL DEFAULT 'success',
  duration    INT          NOT NULL DEFAULT 0,
  tokens      INT          NOT NULL DEFAULT 0,
  credits     DECIMAL(12,2) NOT NULL DEFAULT 0,
  retry_count INT          NOT NULL DEFAULT 0,
  error       TEXT         NULL,
  provider_id CHAR(36)     NULL,
  channel_id  CHAR(36)     NULL,
  attempted_channels JSON  NULL,
  failover    TINYINT(1)   NOT NULL DEFAULT 0,
  created_at  DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  KEY idx_logs_user (user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='调用日志';

-- 25. 第三方请求日志表（v00011：原始请求/响应留痕）-----------------------------
CREATE TABLE third_party_call_logs (
  id            CHAR(36)     NOT NULL,
  user_id       CHAR(36)     NULL,
  node_name     VARCHAR(64)  NOT NULL DEFAULT '',
  provider_name VARCHAR(64)  NOT NULL DEFAULT '',
  model_code    VARCHAR(128) NOT NULL DEFAULT '',
  upstream_model VARCHAR(128) NOT NULL DEFAULT '',
  endpoint      VARCHAR(512) NOT NULL DEFAULT '',
  method        VARCHAR(8)   NOT NULL DEFAULT 'POST',
  request_params JSON        NULL,
  status_code   INT          NULL,
  response_body LONGTEXT     NULL,
  error         TEXT         NULL,
  task_id       VARCHAR(64)  NOT NULL DEFAULT '',
  duration_ms   INT          NOT NULL DEFAULT 0,
  created_at    DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  KEY idx_third_party_logs_created_at (created_at),
  KEY idx_third_party_logs_provider_created (provider_name, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='第三方请求日志';

-- 26. 异常扣费记录表 ----------------------------------------------------------
CREATE TABLE anomalies (
  id          CHAR(36)     NOT NULL,
  user_id     CHAR(36)     NULL,
  tenant_name VARCHAR(64)  NOT NULL DEFAULT '',
  username    VARCHAR(64)  NOT NULL DEFAULT '',
  node_name   VARCHAR(64)  NOT NULL DEFAULT '',
  model_name  VARCHAR(128) NOT NULL DEFAULT '',
  credits     DECIMAL(12,2) NOT NULL DEFAULT 0,
  reason      VARCHAR(512) NOT NULL DEFAULT '',
  resolved    TINYINT(1)   NOT NULL DEFAULT 0,
  created_at  DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='异常扣费';

-- 27. 资产生成任务表（v00014 + v39/v40 节流字段）-------------------------------
CREATE TABLE asset_generation_tasks (
  id             CHAR(36)    NOT NULL,
  user_id        CHAR(36)    NOT NULL,
  project_id     CHAR(36)    NULL,
  model_code     VARCHAR(128) NOT NULL DEFAULT '',
  model_name     VARCHAR(128) NOT NULL DEFAULT '',
  asset_types    VARCHAR(128) NOT NULL DEFAULT 'character,location,prop',
  total          INT         NOT NULL DEFAULT 0,
  done           INT         NOT NULL DEFAULT 0,
  failed         INT         NOT NULL DEFAULT 0,
  status         VARCHAR(24) NOT NULL DEFAULT 'running',
  error          TEXT        NULL,
  credits_total  INT         NOT NULL DEFAULT 0,
  resume_attempts INT        NOT NULL DEFAULT 0,
  next_resume_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  created_at     DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at     DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  KEY idx_asset_gen_tasks_user (user_id, updated_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='资产生成任务';

CREATE TABLE asset_generation_task_items (
  id         CHAR(36)     NOT NULL,
  task_id    CHAR(36)     NOT NULL,
  asset_id   CHAR(36)     NULL,
  kind       VARCHAR(24)  NOT NULL,
  name       VARCHAR(128) NOT NULL,
  desc_hint  TEXT         NULL,
  status     VARCHAR(24)  NOT NULL DEFAULT 'pending',
  image_url  VARCHAR(512) NOT NULL DEFAULT '',
  error      TEXT         NULL,
  created_at DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  KEY idx_asset_gen_items_task (task_id),
  KEY idx_asset_gen_items_status (task_id, status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='资产生成任务明细';

-- 28. 剧本生成任务表（v00019，全局任务侧栏）----------------------------------
CREATE TABLE script_tasks (
  id           CHAR(36)     NOT NULL,
  user_id      CHAR(36)     NOT NULL,
  project_id   CHAR(36)     NOT NULL,
  model_name   VARCHAR(128) NOT NULL DEFAULT '',
  task_label   VARCHAR(64)  NOT NULL DEFAULT '' COMMENT 'v58c 任务标题（剧本生成/分镜生成）',
  total        INT          NOT NULL DEFAULT 0,
  done         INT          NOT NULL DEFAULT 0,
  current_step VARCHAR(64)  NOT NULL DEFAULT '',
  status       VARCHAR(24)  NOT NULL DEFAULT 'running',
  error        TEXT         NULL,
  created_at   DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at   DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  KEY idx_script_tasks_user (user_id, updated_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='剧本生成任务';

-- ============================================================================
-- 种子数据（与线上 00001 种子保持一致语义；密码哈希沿用 salt$sha256 方案）
-- admin/admin123（'yjadmin$'+sha256('yjadminadmin123')）
-- creator/123456（'yjseed$'+sha256('yjseed123456')）
-- ============================================================================

INSERT INTO tenants (id, name, status, quota, used_quota, user_count, project_count, permissions, created_at) VALUES
('e0000000-0000-4000-8000-000000000000','平台运营','enabled',9999999,321000,5,12,JSON_ARRAY('全部权限','租户管理','计费配置','供应商管理','数据统计'),DATE_SUB(NOW(3), INTERVAL 365 DAY)),
('e0000000-0000-4000-8000-000000000001','星芒传媒','enabled',500000,128600,24,38,JSON_ARRAY('短剧创作','漫剧创作','模型配置','积分管理'),DATE_SUB(NOW(3), INTERVAL 180 DAY)),
('e0000000-0000-4000-8000-000000000002','七彩糖文化','enabled',300000,96400,12,21,JSON_ARRAY('短剧创作','漫剧创作','积分管理'),DATE_SUB(NOW(3), INTERVAL 120 DAY)),
('e0000000-0000-4000-8000-000000000003','夜光影视工作室','disabled',100000,88200,6,9,JSON_ARRAY('短剧创作'),DATE_SUB(NOW(3), INTERVAL 60 DAY));

INSERT INTO users (id, username, password_hash, nickname, phone, tenant_id, role, credits, member_level, status, created_at) VALUES
('a0000000-0000-4000-8000-000000000000','admin','yjadmin$c450c790bfdab73587f6aa61c395c4eeb990eff165dad0be2cf83c68dce42925','平台管理员',NULL,'e0000000-0000-4000-8000-000000000000','admin',999999,'L5','active',DATE_SUB(NOW(3), INTERVAL 365 DAY)),
('a0000000-0000-4000-8000-000000000001','creator','yjseed$1eb2b7db7b3e676d156e3887d1829f38287fb4ed2b69727c3935d6066b0a784c','创作达人',NULL,'e0000000-0000-4000-8000-000000000001','user',12800,'L3','active',DATE_SUB(NOW(3), INTERVAL 90 DAY));

INSERT INTO model_providers (id, name, type, api_url, models, status, latency, api_key, auth_type, custom_headers, protocol, remark, test_status, timeout, retries, created_at) VALUES
('c0000000-0000-4000-8000-000000000001','文心大模型','llm','https://aip.baidubce.com/v1/chat/completions',JSON_ARRAY('ERNIE-4.5-Turbo','ERNIE-4.0','ERNIE-Speed'),'active',420,'','bearer',NULL,'openai','','untested',60,2,DATE_SUB(NOW(3), INTERVAL 200 DAY)),
('c0000000-0000-4000-8000-000000000002','MiniMax 开放平台','llm','https://api.minimax.chat/v1/chat/completions',JSON_ARRAY('MiniMax-M2.5','MiniMax-Text-01'),'active',560,'','bearer',NULL,'openai','','untested',60,2,DATE_SUB(NOW(3), INTERVAL 200 DAY)),
('c0000000-0000-4000-8000-000000000003','Miaoda ImageGen','image','https://api.miaoda.com/v1/images/generations',JSON_ARRAY('Miaoda-ImageGen-Super','ImageGen-Std'),'active',3200,'','bearer',NULL,'openai','','untested',60,2,DATE_SUB(NOW(3), INTERVAL 190 DAY)),
('c0000000-0000-4000-8000-000000000004','Miaoda VedioGen','video','https://api.miaoda.com/v1/videos/generations',JSON_ARRAY('VedioGen-Advance','VedioGen-Std'),'active',12000,'','bearer',NULL,'openai','','untested',60,2,DATE_SUB(NOW(3), INTERVAL 190 DAY)),
('c0000000-0000-4000-8000-000000000005','MiniMax 语音合成','audio','https://api.minimax.chat/v1/t2a_v2',JSON_ARRAY('speech-02-hd','speech-01-turbo'),'active',1800,'','bearer',NULL,'openai','','untested',60,2,DATE_SUB(NOW(3), INTERVAL 180 DAY)),
('c0000000-0000-4000-8000-000000000006','Azure OpenAI','llm','https://xxx.openai.azure.com/openai/deployments',JSON_ARRAY('gpt-4o','gpt-4o-mini'),'inactive',0,'','bearer',NULL,'openai','','untested',60,2,DATE_SUB(NOW(3), INTERVAL 150 DAY));

INSERT INTO billing_configs (node_id, node_name, token_multiplier, token_to_credit, alert_threshold, aspect_multipliers, resolution_multipliers) VALUES
('script','剧本',1.2,0.001,5000,JSON_OBJECT('9:16',1.0,'16:9',1.0,'4:3',0.9,'3:4',0.9,'1:1',0.85),JSON_OBJECT('720P',1.0,'480P',0.6)),
('assets','素材资产',1.5,0.001,3000,JSON_OBJECT('9:16',1.0,'16:9',1.0,'4:3',0.9,'3:4',0.9,'1:1',0.85),JSON_OBJECT('720P',1.0,'480P',0.6)),
('storyboard','分镜脚本',1.2,0.001,5000,JSON_OBJECT('9:16',1.0,'16:9',1.0,'4:3',0.9,'3:4',0.9,'1:1',0.85),JSON_OBJECT('720P',1.0,'480P',0.6)),
('image','图片渲染',2.0,0.001,3000,JSON_OBJECT('9:16',1.0,'16:9',1.0,'4:3',0.9,'3:4',0.9,'1:1',0.85),JSON_OBJECT('720P',1.0,'480P',0.6)),
('video','视频生成',3.0,0.001,8000,JSON_OBJECT('9:16',1.0,'16:9',1.0,'4:3',0.9,'3:4',0.9,'1:1',0.85),JSON_OBJECT('720P',1.0,'480P',0.6)),
('voice','配音生成',1.8,0.001,2000,JSON_OBJECT('9:16',1.0,'16:9',1.0,'4:3',0.9,'3:4',0.9,'1:1',0.85),JSON_OBJECT('720P',1.0,'480P',0.6)),
('subtitle','字幕生成',1.0,0.001,2000,JSON_OBJECT('9:16',1.0,'16:9',1.0,'4:3',0.9,'3:4',0.9,'1:1',0.85),JSON_OBJECT('720P',1.0,'480P',0.6)),
('export','合成导出',2.5,0.001,10000,JSON_OBJECT('9:16',1.0,'16:9',1.0,'4:3',0.9,'3:4',0.9,'1:1',0.85),JSON_OBJECT('720P',1.0,'480P',0.6));

INSERT INTO packages (id, name, price, credits, bonus_credits, is_limited, discount, status, sales_count, created_at) VALUES
('d0000000-0000-4000-8000-000000000001','体验套餐',9.9,100,10,0,1.0,'enabled',1286,DATE_SUB(NOW(3), INTERVAL 120 DAY)),
('d0000000-0000-4000-8000-000000000002','进阶套餐',45,500,50,1,0.95,'enabled',864,DATE_SUB(NOW(3), INTERVAL 90 DAY)),
('d0000000-0000-4000-8000-000000000003','专业套餐',85,1000,150,1,0.9,'enabled',523,DATE_SUB(NOW(3), INTERVAL 60 DAY)),
('d0000000-0000-4000-8000-000000000004','旗舰套餐',398,5000,1000,0,0.85,'enabled',187,DATE_SUB(NOW(3), INTERVAL 30 DAY));

INSERT INTO member_levels (id, level, name, discount, benefits, status) VALUES
('f0000000-0000-4000-8000-000000000001','L1','普通会员',1.0,'注册即享，充值无折扣优惠','enabled'),
('f0000000-0000-4000-8000-000000000002','L2','青铜会员',0.98,'累计充值满 100 元解锁，充值享 98 折','enabled'),
('f0000000-0000-4000-8000-000000000003','L3','白银会员',0.95,'累计充值满 500 元解锁，充值享 95 折，专属客服','enabled'),
('f0000000-0000-4000-8000-000000000004','L4','黄金会员',0.9,'累计充值满 2000 元解锁，充值享 9 折，优先渲染队列','enabled'),
('f0000000-0000-4000-8000-000000000005','L5','钻石会员',0.8,'累计充值满 10000 元解锁，充值享 8 折，专属客户成功经理','enabled');

INSERT INTO node_model_configs (id, user_id, node_id, provider_id, model_id, api_key, timeout, retries) VALUES
('d1000000-0000-4000-8000-000000000001','a0000000-0000-4000-8000-000000000001','script','c0000000-0000-4000-8000-000000000001','ERNIE-4.5-Turbo','bce-****-****-4f2a',60,3),
('d1000000-0000-4000-8000-000000000002','a0000000-0000-4000-8000-000000000001','assets','c0000000-0000-4000-8000-000000000003','Miaoda-ImageGen-Super','myd-****-****-9c1e',120,2),
('d1000000-0000-4000-8000-000000000003','a0000000-0000-4000-8000-000000000001','storyboard','c0000000-0000-4000-8000-000000000002','MiniMax-M2.5','mmx-****-****-7b30',60,3),
('d1000000-0000-4000-8000-000000000004','a0000000-0000-4000-8000-000000000001','image','c0000000-0000-4000-8000-000000000003','Miaoda-ImageGen-Super','myd-****-****-9c1e',180,2),
('d1000000-0000-4000-8000-000000000005','a0000000-0000-4000-8000-000000000001','video','c0000000-0000-4000-8000-000000000004','VedioGen-Advance','myd-****-****-d802',600,1),
('d1000000-0000-4000-8000-000000000006','a0000000-0000-4000-8000-000000000001','voice','c0000000-0000-4000-8000-000000000005','speech-02-hd','mmx-****-****-a55f',120,3),
('d1000000-0000-4000-8000-000000000007','a0000000-0000-4000-8000-000000000001','subtitle','c0000000-0000-4000-8000-000000000001','ERNIE-Speed','bce-****-****-4f2a',30,2),
('d1000000-0000-4000-8000-000000000008','a0000000-0000-4000-8000-000000000001','export','c0000000-0000-4000-8000-000000000004','VedioGen-Advance','myd-****-****-d802',900,1);

INSERT INTO model_type_options (id, type_code, type_name, icon, sort_order, status) VALUES
('c1000000-0000-4000-8000-000000000001','chat','文本对话','message-square',1,'enabled'),
('c1000000-0000-4000-8000-000000000002','completion','文本生成','type',2,'enabled'),
('c1000000-0000-4000-8000-000000000003','image','图像生成','image',3,'enabled'),
('c1000000-0000-4000-8000-000000000004','video','视频生成','video',4,'enabled'),
('c1000000-0000-4000-8000-000000000005','tts','语音合成','audio-lines',5,'enabled'),
('c1000000-0000-4000-8000-000000000006','asr','语音识别','mic',6,'enabled'),
('c1000000-0000-4000-8000-000000000007','audio','音频生成','music',7,'enabled'),
('c1000000-0000-4000-8000-000000000008','embedding','嵌入向量','vector-polyline',8,'enabled'),
('c1000000-0000-4000-8000-000000000009','vision','图像理解/多模态','eye',9,'enabled'),
('c1000000-0000-4000-8000-000000000010','reasoning','推理模型','brain',10,'enabled'),
('c1000000-0000-4000-8000-000000000011','3d','文生3D','box',11,'enabled');

-- 模型目录（由 providers.models 展开：llm->chat / audio->tts，等价 00005+00007）
INSERT INTO model_catalog (id, provider_id, model_code, model_name, model_type, is_default, status, price_rate) VALUES
('c2000000-0000-4000-8000-000000000001','c0000000-0000-4000-8000-000000000001','ERNIE-4.5-Turbo','ERNIE-4.5-Turbo','chat',0,'enabled',1.0),
('c2000000-0000-4000-8000-000000000002','c0000000-0000-4000-8000-000000000001','ERNIE-4.0','ERNIE-4.0','chat',0,'enabled',1.0),
('c2000000-0000-4000-8000-000000000003','c0000000-0000-4000-8000-000000000001','ERNIE-Speed','ERNIE-Speed','chat',0,'enabled',1.0),
('c2000000-0000-4000-8000-000000000004','c0000000-0000-4000-8000-000000000002','MiniMax-M2.5','MiniMax-M2.5','chat',0,'enabled',1.0),
('c2000000-0000-4000-8000-000000000005','c0000000-0000-4000-8000-000000000002','MiniMax-Text-01','MiniMax-Text-01','chat',0,'enabled',1.0),
('c2000000-0000-4000-8000-000000000006','c0000000-0000-4000-8000-000000000003','Miaoda-ImageGen-Super','Miaoda-ImageGen-Super','image',0,'enabled',1.0),
('c2000000-0000-4000-8000-000000000007','c0000000-0000-4000-8000-000000000003','ImageGen-Std','ImageGen-Std','image',0,'enabled',1.0),
('c2000000-0000-4000-8000-000000000008','c0000000-0000-4000-8000-000000000004','VedioGen-Advance','VedioGen-Advance','video',0,'enabled',1.0),
('c2000000-0000-4000-8000-000000000009','c0000000-0000-4000-8000-000000000004','VedioGen-Std','VedioGen-Std','video',0,'enabled',1.0),
('c2000000-0000-4000-8000-000000000010','c0000000-0000-4000-8000-000000000005','speech-02-hd','speech-02-hd','tts',0,'enabled',1.0),
('c2000000-0000-4000-8000-000000000011','c0000000-0000-4000-8000-000000000005','speech-01-turbo','speech-01-turbo','tts',0,'enabled',1.0),
('c2000000-0000-4000-8000-000000000012','c0000000-0000-4000-8000-000000000006','gpt-4o','gpt-4o','chat',0,'disabled',1.0),
('c2000000-0000-4000-8000-000000000013','c0000000-0000-4000-8000-000000000006','gpt-4o-mini','gpt-4o-mini','chat',0,'disabled',1.0);

-- 默认渠道（每模型 -> 自身供应商 1 条，priority=1）
-- [MySQL迁移修正] 原 CONCAT('c3000000-…', LPAD(HEX(mc.id),8,'0'))：HEX(uuid) 长 72 位，超 CHAR(36) 且同前缀 → 主键截断重复
-- 改为 c3 + 目录id去掉首字符（等长 36 位、唯一），语义与 Postgres 原版"每模型一条默认渠道"一致
INSERT INTO model_channels (id, model_catalog_id, provider_id, priority, weight, enabled, last_status)
SELECT CONCAT('c3', SUBSTRING(mc.id, 3, 34)), mc.id, mc.provider_id, 1, 1, 1, 'unknown'
FROM model_catalog mc;

-- 演示项目（creator 名下 3 个，结构与线上一致）
INSERT INTO projects (id, name, type, status, current_node, tenant_id, owner_id, total_episodes, aspect_ratio, video_resolution, created_at, updated_at) VALUES
('b0000000-0000-4000-8000-000000000001','都市逆袭：豪门弃少','短剧','producing','video','e0000000-0000-4000-8000-000000000001','a0000000-0000-4000-8000-000000000001',10,'9:16','720P',DATE_SUB(NOW(3), INTERVAL 6 DAY),DATE_SUB(NOW(3), INTERVAL 1 DAY)),
('b0000000-0000-4000-8000-000000000002','甜宠漫剧：总裁的小娇妻','漫剧','draft','script','e0000000-0000-4000-8000-000000000001','a0000000-0000-4000-8000-000000000001',10,'9:16','720P',DATE_SUB(NOW(3), INTERVAL 2 DAY),DATE_SUB(NOW(3), INTERVAL 2 DAY)),
('b0000000-0000-4000-8000-000000000003','古风漫剧：长安幻夜','漫剧','completed','export','e0000000-0000-4000-8000-000000000001','a0000000-0000-4000-8000-000000000001',10,'9:16','720P',DATE_SUB(NOW(3), INTERVAL 15 DAY),DATE_SUB(NOW(3), INTERVAL 3 DAY));

INSERT INTO scripts (project_id, content, total_episodes, actual_episodes, updated_at) VALUES
('b0000000-0000-4000-8000-000000000001', JSON_OBJECT('title','都市逆袭：豪门弃少','logline','被豪门驱逐的弃少陆沉，凭借神秘戒指中的传承，在都市中崛起复仇。','scenes', JSON_ARRAY(JSON_OBJECT('id','sc1','scene','第一幕','location','雨夜·陆家大宅门前','characters',JSON_ARRAY('陆沉','陆老爷子'),'content','暴雨如注。陆沉跪在陆家大宅门前的石阶上。\n陆老爷子：「从今天起，你不再姓陆。」'))), 10, 10, DATE_SUB(NOW(3), INTERVAL 5 DAY));

INSERT INTO assets (id, project_id, kind, name, description, image_url, status, user_id, tags, visibility, public_status, created_at) VALUES
('a1000000-0000-4000-8000-000000000001','b0000000-0000-4000-8000-000000000001','场地','雨夜大宅','中式豪门大宅门前，暴雨倾盆，青石台阶，冷色调氛围','https://miaoda-site-img.cdn.bcebos.com/images/baidu_image_search_26ba400b-5f8a-4d30-b2e6-0fa2073b7d19.jpg','done','a0000000-0000-4000-8000-000000000001',JSON_ARRAY(),'private','private',DATE_SUB(NOW(3), INTERVAL 5 DAY)),
('a1000000-0000-4000-8000-000000000002','b0000000-0000-4000-8000-000000000001','人物','陆沉（男主）','25岁，剑眉星目，身形挺拔，黑色湿透衬衫，眼神坚毅不屈','https://miaoda-image.bj.bcebos.com/pexel_round1/01/pexels_805882_4281921.jpg','done','a0000000-0000-4000-8000-000000000001',JSON_ARRAY(),'private','private',DATE_SUB(NOW(3), INTERVAL 5 DAY));

INSERT INTO storyboards (project_id, content, updated_at) VALUES
('b0000000-0000-4000-8000-000000000001', JSON_ARRAY(JSON_OBJECT('id','sb1','shot',1,'scene','第一幕·雨夜大宅','description','全景：暴雨中的陆家大宅','dialogue','（雨声，无对白）','duration','4s','videoStatus','done')), DATE_SUB(NOW(3), INTERVAL 4 DAY));

-- 积分流水 + 调用日志 + 异常样例（creator）
INSERT INTO points_transactions (id, user_id, type, credits, project_id, node_name, model_name, tokens, balance_after, status, created_at) VALUES
('c4000000-0000-4000-8000-000000000001','a0000000-0000-4000-8000-000000000001','consume',375,'b0000000-0000-4000-8000-000000000001','视频生成','VedioGen-Advance',125000,12800,'success',DATE_SUB(NOW(3), INTERVAL 1 DAY)),
('c4000000-0000-4000-8000-000000000002','a0000000-0000-4000-8000-000000000001','consume',21.6,'b0000000-0000-4000-8000-000000000002','剧本','ERNIE-4.5-Turbo',18000,13423,'success',DATE_SUB(NOW(3), INTERVAL 2 DAY)),
('c4000000-0000-4000-8000-000000000003','a0000000-0000-4000-8000-000000000001','recharge',5000,'-','充值','-',0,13445,'success',DATE_SUB(NOW(3), INTERVAL 3 DAY)),
('c4000000-0000-4000-8000-000000000004','a0000000-0000-4000-8000-000000000001','consume',1860,'b0000000-0000-4000-8000-000000000003','视频生成','VedioGen-Advance',620000,8445,'anomaly',DATE_SUB(NOW(3), INTERVAL 3 DAY));

INSERT INTO api_call_logs (id, user_id, node_id, node_name, provider_name, model_name, status, duration, tokens, credits, retry_count, error, created_at) VALUES
('c5000000-0000-4000-8000-000000000001','a0000000-0000-4000-8000-000000000001','video','视频生成','Miaoda VedioGen','VedioGen-Advance','success',11800,125000,375,0,NULL,DATE_SUB(NOW(3), INTERVAL 1 DAY)),
('c5000000-0000-4000-8000-000000000002','a0000000-0000-4000-8000-000000000001','script','剧本','文心大模型','ERNIE-4.5-Turbo','success',380,18000,21.6,0,NULL,DATE_SUB(NOW(3), INTERVAL 3 DAY)),
('c5000000-0000-4000-8000-000000000003','a0000000-0000-4000-8000-000000000001','video','视频生成','Miaoda VedioGen','VedioGen-Advance','failed',2400,0,0,2,'API 密钥鉴权失败 (401)',DATE_SUB(NOW(3), INTERVAL 4 DAY));

INSERT INTO anomalies (id, user_id, tenant_name, username, node_name, model_name, credits, reason, resolved, created_at) VALUES
('c6000000-0000-4000-8000-000000000001','a0000000-0000-4000-8000-000000000001','星芒传媒','creator','视频生成','VedioGen-Advance',1860,'单次扣费超过阈值 8000 积分限额的告警线',0,DATE_SUB(NOW(3), INTERVAL 3 DAY));

-- B1 增量：兑换码表 + shots.video_task_id（已上库；新库直接建出）
CREATE TABLE IF NOT EXISTS redemption_codes (
  id         CHAR(36)     NOT NULL,
  code       VARCHAR(32)  NOT NULL,
  tenant_id  CHAR(36)     NULL,
  credits    INT          NOT NULL DEFAULT 0,
  status     TINYINT      NOT NULL DEFAULT 0 COMMENT '0未使用/1已使用/2作废',
  used_by    CHAR(36)     NULL,
  used_at    DATETIME(3)  NULL,
  expire_at  DATETIME(3)  NULL,
  created_by CHAR(36)     NULL,
  remark     VARCHAR(256) NULL,
  created_at DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  UNIQUE KEY uk_rc_code (code),
  KEY idx_rc_used (used_by),
  KEY idx_rc_tenant (tenant_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='兑换码';
ALTER TABLE shots ADD COLUMN video_task_id VARCHAR(128) NULL COMMENT '视频异步任务ID' AFTER video_error;

-- v58c 增量：①视频任务真实开始时间（任务列表「总耗时」依据，原用 shots.created_at 导致显示几十分钟）
--            ②script_tasks.task_label 任务标题（剧本生成/分镜生成，原前端把标题塞在 model_name）
-- [docker] task_label 已在 script_tasks 建表语句中包含，此处不再重复 ALTER（否则全新库 Duplicate column）
ALTER TABLE shots ADD COLUMN video_started_at DATETIME(3) NULL COMMENT 'v58c 视频任务开始时间' AFTER video_task_id;
-- 历史数据回填：起过视频任务的按 updated_at 兜底；任务标题按旧 model_name 推断
UPDATE shots SET video_started_at = updated_at
  WHERE video_started_at IS NULL AND video_task_id IS NOT NULL AND video_status = 'generating';

-- ============ v59 成片剪辑工作台：时间线 + 成片记录 ============
-- 时间线：每（项目,集）一条，clips 为 JSON：[{shotId,in,out,muted}]（秒）
CREATE TABLE IF NOT EXISTS render_timelines (
  id             VARCHAR(64)  NOT NULL COMMENT '主键',
  project_id     VARCHAR(64)  NOT NULL COMMENT '项目 id',
  episode_no     INT          NOT NULL COMMENT '集号',
  clips          MEDIUMTEXT   DEFAULT NULL COMMENT '时间线片段 JSON',
  with_voice     TINYINT      NOT NULL DEFAULT 1 COMMENT '合成时是否混入配音',
  burn_subtitle  TINYINT      NOT NULL DEFAULT 1 COMMENT 'v59i 合成时是否烧录对白字幕',
  updated_at     DATETIME(3)  DEFAULT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_rt_proj_ep (project_id, episode_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='成片剪辑时间线（v59）';

-- 成片记录：每次「组装成片」留一条（可多版本对比/下载/删除）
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
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='成片合成记录（v59）';

-- 镜头视频生成历史：每次生成完成留一条（v65，可回看/切换历史版本）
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
  review_status  VARCHAR(24)  NOT NULL DEFAULT '' COMMENT 'v81 审核状态：candidate/approved/rejected',
  created_at     DATETIME(3)  DEFAULT NULL COMMENT '生成完成时间',
  PRIMARY KEY (id),
  KEY idx_svh_shot (shot_id, created_at),
  KEY idx_svh_proj (project_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='镜头视频生成历史（v65）';

-- ================= [v77/v78] 视觉风格 + 任务提示词模板 =================

-- 视觉风格表（v77）：scope=system 系统预设（user_id 空，所有用户可见）| scope=user 用户自建
CREATE TABLE IF NOT EXISTS visual_styles (
  id          VARCHAR(64)  NOT NULL COMMENT '主键',
  user_id     VARCHAR(64)  DEFAULT NULL COMMENT '自建归属用户（scope=system 时为空）',
  scope       VARCHAR(16)  NOT NULL DEFAULT 'user' COMMENT 'system=系统预设 | user=用户自建',
  name        VARCHAR(64)  NOT NULL COMMENT '风格名称',
  definition  TEXT         DEFAULT NULL COMMENT '风格定义（生成时拼进提示词）',
  image_url   VARCHAR(512) DEFAULT NULL COMMENT '封面图',
  sort_no     INT          NOT NULL DEFAULT 0 COMMENT '排序',
  created_at  DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',
  updated_at  DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '更新时间',
  PRIMARY KEY (id),
  KEY idx_vs_scope (scope, sort_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='视觉风格（v77）';

-- 视觉风格选择表（v77）：每个项目各自一份；project_id='' 表示个人资产库
CREATE TABLE IF NOT EXISTS visual_style_selections (
  id          VARCHAR(64) NOT NULL COMMENT '主键',
  user_id     VARCHAR(64) NOT NULL COMMENT '用户',
  project_id  VARCHAR(64) NOT NULL DEFAULT '' COMMENT "项目 id（''=个人资产库）",
  style_id    VARCHAR(64) NOT NULL DEFAULT '' COMMENT '当前选中风格（空=未选）',
  created_at  DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',
  updated_at  DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '更新时间',
  PRIMARY KEY (id),
  UNIQUE KEY uk_vss_user_proj (user_id, project_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='视觉风格选择（v77）';

-- 任务提示词模板表（v78/v79）：管理员后台维护，生成链路按模板渲染
CREATE TABLE IF NOT EXISTS prompt_templates (
  id         VARCHAR(64) NOT NULL COMMENT '主键',
  node       VARCHAR(32) NOT NULL COMMENT '任务节点: image=资产生图 / video=视频生成 / script=剧本生成 / storyboard=分镜生成 / prompt_expand=提示词扩写 / voice=配音',
  purpose    VARCHAR(16) NOT NULL DEFAULT 'generate' COMMENT '[v79 补漏 2026-10-10] 用途: generate=生成拼接 / expand=提取输出格式',
  name       VARCHAR(64) NOT NULL COMMENT '模板名称',
  template   TEXT        NOT NULL COMMENT '模板内容（{kind}{name}{content}{style} 占位符）',
  enabled    TINYINT     NOT NULL DEFAULT 1 COMMENT '1=启用 0=停用',
  sort_no    INT         NOT NULL DEFAULT 0 COMMENT '排序',
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '更新时间',
  PRIMARY KEY (id),
  KEY idx_pt_node (node)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='任务提示词模板（v78）';

-- [v79/v135f 种子 2026-10-10 补入基线] 资产提示词模板 6 条（三类 × generate/expand）
-- 原只在游离脚本 sql/mig_v78_prompt_templates.sql + mig_v79_asset_prompt_templates.sql，从未合入基线。
-- 文本即 v135f（2026-09-28）修正后的最终版，故 V2 的 v135f UPDATE 再执行时不需要改值。
-- 幂等：NOT EXISTS 只插不删。
INSERT INTO prompt_templates (id, node, purpose, name, template, enabled, sort_no)
SELECT UUID(), 'asset_character', 'generate', '角色资产生成模板',
'{kind}：{content}{style}

请在图像左上角放置两行角色名称文字：第一行中文「{name}」，第二行英文「{enName}」（若上方英文名为空，请将该名称翻译成标准英文填在第二行，**禁止把中文原名抄到第二行**）；中文字号较大，英文字号为中文约80%，两行文字清晰可读。

生成人物不同角度的多个视图，从左至右依次为正面全身站姿、正面头部特写、侧面向全身站姿、背面全身站姿视图，纯白色背景。

比例协调，站姿标准笔直，全身像，身体结构对称，无透视变形，纯白背景，无阴影无杂物。', 1, 1
FROM DUAL WHERE NOT EXISTS (
  SELECT 1 FROM prompt_templates WHERE node = 'asset_character' AND purpose = 'generate');
INSERT INTO prompt_templates (id, node, purpose, name, template, enabled, sort_no)
SELECT UUID(), 'asset_location', 'generate', '场地资产生成模板',
'{content}

【画面约束】本图为**纯环境空镜**：画面中**不得出现任何人物、人形、人群、背影、剪影、雕像或人体部位**（"无人"是硬性要求，保证该图可直接复用为场景背景）。
负面元素（禁止出现）：people, human, person, crowd, silhouette, figure, portrait, statue.

请在图像左上角放置两行场地名称文字：第一行中文「{name}」，第二行英文「{enName}」（若上方英文名为空，请将该名称翻译成标准英文填在第二行，**禁止把中文原名抄到第二行**）；中文字号较大，英文字号为中文约80%，两行文字清晰可读。
{style}', 1, 2
FROM DUAL WHERE NOT EXISTS (
  SELECT 1 FROM prompt_templates WHERE node = 'asset_location' AND purpose = 'generate');
INSERT INTO prompt_templates (id, node, purpose, name, template, enabled, sort_no)
SELECT UUID(), 'asset_prop', 'generate', '道具资产生成模板',
'{content}

【画面约束】本图为**道具单独展示**（产品级静物特写）：画面中**不得出现任何人物、人形、手部、人群、剪影等无关元素**（"无人"是硬性要求，保证该图可直接复用为道具素材），背景干净简洁。
负面元素（禁止出现）：people, human, person, hands, crowd, silhouette, clutter.

请在图像左上角放置两行道具名称文字：第一行中文「{name}」，第二行英文「{enName}」（若上方英文名为空，请将该名称翻译成标准英文填在第二行，**禁止把中文原名抄到第二行**）；中文字号较大，英文字号为中文约80%，两行文字清晰可读。
{style}', 1, 3
FROM DUAL WHERE NOT EXISTS (
  SELECT 1 FROM prompt_templates WHERE node = 'asset_prop' AND purpose = 'generate');
INSERT INTO prompt_templates (id, node, purpose, name, template, enabled, sort_no)
SELECT UUID(), 'asset_character', 'expand', '角色提示词提取模板',
'族裔：
性别：
年龄：
五官外形：
表情:
发型:
穿着:
身材:
几头身:

请在图像左上角放置两行角色名称文字：第一行中文「{name}」，第二行英文「{enName}」（若上方英文名为空，请将该名称翻译成标准英文填在第二行，**禁止把中文原名抄到第二行**）；中文字号较大，英文字号为中文约80%，两行文字清晰可读。

生成人物不同角度的多个视图，从左至右依次为正面全身站姿、正面头部特写、侧面向全身站姿、背面全身站姿视图，纯白色背景。

比例协调，站姿标准笔直，全身像，身体结构对称，无透视变形，纯白背景，无阴影无杂物。', 1, 1
FROM DUAL WHERE NOT EXISTS (
  SELECT 1 FROM prompt_templates WHERE node = 'asset_character' AND purpose = 'expand');
INSERT INTO prompt_templates (id, node, purpose, name, template, enabled, sort_no)
SELECT UUID(), 'asset_location', 'expand', '场地提示词提取模板',
'"shot": ""
"subject": ""
"environment": ""
"lighting": ""
"camera": ""
"color grade": ""
"style": ""
"quality": ""
"negatives": "people, human, person, crowd, silhouette, figure, portrait, statue"

【画面约束】本图为**纯环境空镜**：画面中不得出现任何人物、人形、人群、背影、剪影、雕像或人体部位（"无人"是硬性要求）。
请在图像左上角放置两行场地名称文字：第一行中文「{name}」，第二行英文「{enName}」（若上方英文名为空，请将该名称翻译成标准英文填在第二行，**禁止把中文原名抄到第二行**）；中文字号较大，英文字号为中文约80%，两行文字清晰可读。', 1, 2
FROM DUAL WHERE NOT EXISTS (
  SELECT 1 FROM prompt_templates WHERE node = 'asset_location' AND purpose = 'expand');
INSERT INTO prompt_templates (id, node, purpose, name, template, enabled, sort_no)
SELECT UUID(), 'asset_prop', 'expand', '道具提示词提取模板',
'shot: 
subject: 
background: 
lighting: 
style: 
quality: 
negatives: people, human, person, hands, crowd, silhouette, clutter

【画面约束】本图为**道具单独展示**：画面中不得出现任何人物、人形、手部、人群等无关元素（"无人"是硬性要求），背景干净简洁。
请在图像左上角放置两行道具名称文字：第一行中文「{name}」，第二行英文「{enName}」（若上方英文名为空，请将该名称翻译成标准英文填在第二行，**禁止把中文原名抄到第二行**）；中文字号较大，英文字号为中文约80%，两行文字清晰可读。', 1, 3
FROM DUAL WHERE NOT EXISTS (
  SELECT 1 FROM prompt_templates WHERE node = 'asset_prop' AND purpose = 'expand');


-- ================= [v89] 分镜镜头（一个分镜拆多个镜头） =================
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
  narration           TEXT         DEFAULT NULL COMMENT '旁白/画外音原文（v138）',
  original_dialogue   TEXT         DEFAULT NULL COMMENT '原文对白',
  duration_sec        DECIMAL(6,1) NOT NULL DEFAULT 0.0 COMMENT '时长（秒）',
  created_at          DATETIME(3)  DEFAULT NULL,
  updated_at          DATETIME(3)  DEFAULT NULL,
  PRIMARY KEY (id),
  KEY idx_sl_shot (shot_id, lens_no),
  KEY idx_sl_proj (project_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='分镜镜头（v89，一个分镜拆多个镜头）';

-- ============================================================================
-- [v120 补漏] 对象存储配置表（后台「系统设置 → 对象存储」读写）
-- ⚠️ 本表原先只存在于 yingju-java/sql/mig_v120_storage_config.sql，
--    未合并进本全量脚本 → 全新库部署后该表缺失，导致：
--      DynamicStorageService 读配置抛 BadSqlGrammarException 并回退 yml；
--      后台「系统设置 → 对象存储」保存/读取直接报错，无法切换存储。
-- 单行配置：id=1 为当前生效配置；type=local|minio；minio 参数仅在 type=minio 时使用。
-- secret_key 明文存储（内网管理后台使用，与 model_providers.api_key 一致口径）。
-- ============================================================================
CREATE TABLE IF NOT EXISTS sys_storage_config (
  id            BIGINT       NOT NULL COMMENT '配置主键（固定 1）',
  type          VARCHAR(16)  NOT NULL DEFAULT 'local' COMMENT '存储类型：local=本地磁盘 / minio=MinIO 对象存储',
  endpoint      VARCHAR(255) NOT NULL DEFAULT '' COMMENT 'MinIO 服务地址（如 http://localhost:9000）',
  access_key    VARCHAR(128) NOT NULL DEFAULT '' COMMENT 'MinIO Access Key',
  secret_key    VARCHAR(128) NOT NULL DEFAULT '' COMMENT 'MinIO Secret Key',
  bucket        VARCHAR(128) NOT NULL DEFAULT 'yingju' COMMENT 'MinIO Bucket 名',
  public_base   VARCHAR(255) NOT NULL DEFAULT '' COMMENT 'MinIO 对象公网访问前缀（模型 API 可下载）',
  enabled       TINYINT      NOT NULL DEFAULT 1 COMMENT '是否启用该配置（1=生效）',
  updated_at    DATETIME(3)  DEFAULT NULL,
  updated_by    VARCHAR(64)  DEFAULT NULL COMMENT '最后修改人',
  PRIMARY KEY (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='对象存储配置（v120，后台可配置）';

-- 初始化默认行（local，与 yml 兜底一致）
INSERT INTO sys_storage_config (id, type, endpoint, access_key, secret_key, bucket, public_base, enabled, updated_at)
VALUES (1, 'local', '', '', '', 'yingju', '', 1, NOW(3))
ON DUPLICATE KEY UPDATE id = id;
