-- [v271] 引入 skill 库（第 18 条）+ 分镜补齐 skill 要求的字段
--
-- 设计要点：
-- ① **不另起一套提示词体系**。skill 库与 prompt_templates 共用同一套渲染与回退语义
--    （enabled=0 时调用方回退内置文案），只是多了「多版本 + 可绑定到项目」。
-- ② `body` 用 LONGTEXT 而非 JSON 类型 —— 与 V33 同一口径：非法 JSON 会让整个事务回滚。
-- ③ `tenant_id` 用 NOT NULL DEFAULT '' 而不是 NULL：MySQL 唯一索引里 NULL 互不相等，
--    用 NULL 会导致同一 code 能在同一 scope 下重复插入，唯一约束形同虚设。
-- ④ 唯一键是 (scope, tenant_id, code)：官方 skill 全局一份，租户可以自建同 code 的私有版。
-- ⑤ 版本历史单独一张表。skill 改坏了要能退回上一版，且历史分镜要能追溯当时用的是哪一版。
-- ⑥ shots 补 5 列，对应 ClipShot-MANJU 要求的 构图/光影色调/漫画特效/转场/备注。
--    不补的话模型返回的这 5 个字段会被静默丢弃（最容易「以为做了其实没做」的地方）。

CREATE TABLE IF NOT EXISTS ai_skills (
  id          VARCHAR(36)  NOT NULL,
  code        VARCHAR(64)  NOT NULL COMMENT '唯一标识，如 clipshot-manju',
  name        VARCHAR(120) NOT NULL COMMENT '显示名，如 ClipShot-MANJU 漫剧分镜',
  description VARCHAR(500) NULL COMMENT '给模型看的一行描述（来自 md 的 frontmatter）',
  body        LONGTEXT     NULL COMMENT 'SKILL.md 正文',
  node        VARCHAR(64)  NOT NULL DEFAULT '' COMMENT '绑定节点，取值见 PromptTemplateService.NODE_*',
  version     VARCHAR(24)  NOT NULL DEFAULT '' COMMENT '当前版本号，如 v1.3',
  source      VARCHAR(24)  NOT NULL DEFAULT 'upload' COMMENT 'builtin / upload',
  enabled     TINYINT      NOT NULL DEFAULT 0 COMMENT '0=停用 1=启用；停用时调用方回退内置文案',
  scope       VARCHAR(16)  NOT NULL DEFAULT 'global' COMMENT 'global / tenant',
  tenant_id   VARCHAR(36)  NOT NULL DEFAULT '' COMMENT 'scope=tenant 时必填；global 时为空串',
  priority    INT          NOT NULL DEFAULT 100 COMMENT '同节点多个 skill 时的拼接顺序，小的在前',
  char_count  INT          NOT NULL DEFAULT 0 COMMENT '正文长度（保存时算好，用于 token 预算校验）',
  created_at  DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at  DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  UNIQUE KEY uk_scope_tenant_code (scope, tenant_id, code),
  KEY idx_skills_node (node, enabled, priority)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='skill 库（v268）';

CREATE TABLE IF NOT EXISTS ai_skill_versions (
  id         VARCHAR(36)  NOT NULL,
  skill_id   VARCHAR(36)  NOT NULL,
  code       VARCHAR(64)  NOT NULL DEFAULT '' COMMENT '冗余存一份，skill 被删后历史仍可读',
  version    VARCHAR(24)  NOT NULL DEFAULT '',
  body       LONGTEXT     NULL,
  name       VARCHAR(120) NOT NULL DEFAULT '',
  node       VARCHAR(64)  NOT NULL DEFAULT '',
  note       VARCHAR(500) NOT NULL DEFAULT '' COMMENT '本次改动备注',
  created_at DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  KEY idx_skillver_skill (skill_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='skill 版本历史（回滚用）';

CREATE TABLE IF NOT EXISTS project_skills (
  project_id VARCHAR(36) NOT NULL,
  skill_id   VARCHAR(36) NOT NULL,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (project_id, skill_id),
  KEY idx_psk_skill (skill_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='项目级 skill 绑定：同一项目风格不漂（v268）';

-- ========== shots 补 skill 要求的 5 列 ==========
-- 一律 NOT NULL DEFAULT ''：与 shot_size / camera_movement 保持一致，
-- 避免前端读到 null 再各处兜底（NullPointerException 的常见来源）。
ALTER TABLE shots
  ADD COLUMN composition    VARCHAR(32)  NOT NULL DEFAULT '' COMMENT 'v268 构图：三分/中心/框架/对角线/上下分割',
  ADD COLUMN lighting_tone  VARCHAR(32)  NOT NULL DEFAULT '' COMMENT 'v268 光影色调：冷调悬疑/暖调治愈/...',
  ADD COLUMN comic_effect   VARCHAR(32)  NOT NULL DEFAULT '' COMMENT 'v268 漫画特效：速度线/冲击线/...；无则「无」',
  ADD COLUMN transition     VARCHAR(32)  NOT NULL DEFAULT '' COMMENT 'v268 转场：硬切/淡入淡出/...',
  ADD COLUMN remark         VARCHAR(200) NOT NULL DEFAULT '' COMMENT 'v268 备注标记：钩子镜头/反应镜/定格悬念/...';
