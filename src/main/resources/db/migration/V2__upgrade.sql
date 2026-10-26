-- B1 批增量 DDL（用户中心 + 兑换码 + 视频任务轮询）
-- 说明：追加执行于已建库 yingju；同时已合入 schema_mysql.sql 保证新库一致。

-- 兑换码表（用户核销 / 租户子后台与 admin 生成共用）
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

-- 视频异步任务 ID（8api/new-api 任务查询反查归属；线上隐含列，迁移基线 19 张无此列）
-- [Flyway 幂等改造 2026-10-10] MySQL 无 ADD COLUMN IF NOT EXISTS，先查 information_schema 再决定执行
SET @mg_vti_cnt := (SELECT COUNT(*) FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'shots' AND COLUMN_NAME = 'video_task_id');
SET @mg_vti_ddl := IF(@mg_vti_cnt = 0,
  'ALTER TABLE shots ADD COLUMN video_task_id VARCHAR(128) NULL COMMENT ''视频异步任务ID'' AFTER video_error',
  'SELECT 1');
PREPARE mg_vti_stmt FROM @mg_vti_ddl;
EXECUTE mg_vti_stmt;
DEALLOCATE PREPARE mg_vti_stmt;

-- ============================================================
-- v56 配音全链路：中文音色名 -> MiniMax voice_id 映射 + 语速/情感透传
-- 2026-09-09
-- ============================================================
-- 分镜表新增配音情感列（语速复用 tts_speed，音色复用 tts_voice）
SET @mg_ve_cnt := (SELECT COUNT(*) FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'shots' AND COLUMN_NAME = 'voice_emotion');
SET @mg_ve_ddl := IF(@mg_ve_cnt = 0,
  'ALTER TABLE shots ADD COLUMN voice_emotion VARCHAR(32) NULL DEFAULT NULL COMMENT ''配音情感(v56)'' AFTER voice_url',
  'SELECT 1');
PREPARE mg_ve_stmt FROM @mg_ve_ddl;
EXECUTE mg_ve_stmt;
DEALLOCATE PREPARE mg_ve_stmt;
-- v58c 迁移：任务列表修复（视频任务真实开始时间 + 剧本/分镜任务标题）
-- 背景：
--   1) 视频任务「总耗时」原取 shots.created_at（分镜创建时间）→ 刚提交就显示几十分钟；
--   2) 分镜生成任务标题被硬编码成「剧本生成」（前端把标题塞进了 script_tasks.model_name）。
-- 说明：本脚本已在本地库执行（2026-09-10）。

SET @mg_vsa_cnt := (SELECT COUNT(*) FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'shots' AND COLUMN_NAME = 'video_started_at');
SET @mg_vsa_ddl := IF(@mg_vsa_cnt = 0,
  'ALTER TABLE shots ADD COLUMN video_started_at DATETIME(3) NULL COMMENT ''v58c 视频任务开始时间（任务列表耗时依据）'' AFTER video_task_id',
  'SELECT 1');
PREPARE mg_vsa_stmt FROM @mg_vsa_ddl;
EXECUTE mg_vsa_stmt;
DEALLOCATE PREPARE mg_vsa_stmt;

SET @mg_tl_cnt := (SELECT COUNT(*) FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'script_tasks' AND COLUMN_NAME = 'task_label');
SET @mg_tl_ddl := IF(@mg_tl_cnt = 0,
  'ALTER TABLE script_tasks ADD COLUMN task_label VARCHAR(64) NOT NULL DEFAULT '''' COMMENT ''v58c 任务标题（剧本生成/分镜生成）'' AFTER model_name',
  'SELECT 1');
PREPARE mg_tl_stmt FROM @mg_tl_ddl;
EXECUTE mg_tl_stmt;
DEALLOCATE PREPARE mg_tl_stmt;

-- 历史数据回填
UPDATE shots SET video_started_at = updated_at
  WHERE video_started_at IS NULL AND video_task_id IS NOT NULL AND video_status = 'generating';

UPDATE script_tasks SET task_label = CASE WHEN model_name LIKE '分镜%' THEN model_name ELSE '剧本生成' END
  WHERE task_label = '';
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
-- v59i 剪辑工作台：烧录字幕开关（每集时间线可控制合成时是否把对白烧进画面）
SET @mg_bs_cnt := (SELECT COUNT(*) FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'render_timelines' AND COLUMN_NAME = 'burn_subtitle');
SET @mg_bs_ddl := IF(@mg_bs_cnt = 0,
  'ALTER TABLE render_timelines ADD COLUMN burn_subtitle TINYINT NOT NULL DEFAULT 1 COMMENT ''合成时是否烧录对白字幕''',
  'SELECT 1');
PREPARE mg_bs_stmt FROM @mg_bs_ddl;
EXECUTE mg_bs_stmt;
DEALLOCATE PREPARE mg_bs_stmt;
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

-- ============================================================
-- v133f 模型目录视频子类型（2026-09-23）
-- 背景：模型目录「视频生成」类型需细分生成模式（文生/图生/参考生），
--       前端模型筛选框改为读 DB 的 video_sub_type，不再按 code 后缀硬编码。
-- 说明：已同步进 00_schema.sql（全新库直接建出该列）。
-- ============================================================
SET @mg_vst_cnt := (SELECT COUNT(*) FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'model_catalog' AND COLUMN_NAME = 'video_sub_type');
SET @mg_vst_ddl := IF(@mg_vst_cnt = 0,
  'ALTER TABLE model_catalog ADD COLUMN video_sub_type VARCHAR(24) NULL COMMENT ''v133f 视频生成子类型(text2video/image2video/reference2video)，仅 model_type=video 时有值'' AFTER upstream_model',
  'SELECT 1');
PREPARE mg_vst_stmt FROM @mg_vst_ddl;
EXECUTE mg_vst_stmt;
DEALLOCATE PREPARE mg_vst_stmt;

-- 回填存量视频模型（按 model_code 后缀判定；与前端 isR2vCode/isI2vCode 口径一致）
UPDATE model_catalog SET video_sub_type = 'reference2video'
  WHERE model_type = 'video' AND model_code LIKE '%-r2v%' AND video_sub_type IS NULL;
UPDATE model_catalog SET video_sub_type = 'image2video'
  WHERE model_type = 'video' AND model_code LIKE '%-i2v%' AND video_sub_type IS NULL;
UPDATE model_catalog SET video_sub_type = 'text2video'
  WHERE model_type = 'video' AND video_sub_type IS NULL
    AND model_code NOT LIKE '%-r2v%' AND model_code NOT LIKE '%-i2v%';

-- ============================================================
-- [v145] 模型目录视频最大时长上限（2026-09-29）
-- 背景：视频时长钳制此前硬编码 [4,15]（Seedance 2.0 系列官方 4~15s）。
--       未来接入 Seedance 2.5（官方 [2,30]s）需要按模型可配置最大时长，
--       避免再次出现「15s 被截成 12s」类问题。
-- 设计：max_duration INT NULL，仅 model_type='video' 时有值，
--       NULL 表示「未配置，按模型族回退」（code 含 2.5/2-5 → 30；其余 → 15）。
-- 说明：已同步进 00_schema.sql（全新库直接建出该列）。
-- ============================================================
SET @mg_md_cnt := (SELECT COUNT(*) FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'model_catalog' AND COLUMN_NAME = 'max_duration');
SET @mg_md_ddl := IF(@mg_md_cnt = 0,
  'ALTER TABLE model_catalog ADD COLUMN max_duration INT NULL COMMENT ''v145 视频最大时长上限(秒)，仅 video 类型有值，NULL=按模型族回退'' AFTER video_sub_type',
  'SELECT 1');
PREPARE mg_md_stmt FROM @mg_md_ddl;
EXECUTE mg_md_stmt;
DEALLOCATE PREPARE mg_md_stmt;

-- 回填存量视频模型默认上限（幂等，只处理 NULL）：
--   Seedance 2.5 系列 / sora 2.5 系列：30s（官方 [2,30]）
UPDATE model_catalog SET max_duration = 30
  WHERE model_type = 'video' AND max_duration IS NULL
    AND (model_code LIKE '%2.5%' OR model_code LIKE '%2-5%'
         OR model_code LIKE '%seedance%2.5%' OR model_code LIKE '%sora%2.5%');
--   其余视频模型（Seedance 2.0 mini / happyhorse / vidu / wan / Kling / sora-2.0 / omni 等）：15s
UPDATE model_catalog SET max_duration = 15
  WHERE model_type = 'video' AND max_duration IS NULL;

-- ============================================================
-- [v120 补漏] 对象存储配置表（2026-09-23 镜像化时发现遗漏）
-- 背景：该表原先只在 yingju-java/sql/mig_v120_storage_config.sql 中，
--       未合入 00_schema.sql；已合入。存量库若缺此表，后台
--       「系统设置 → 对象存储」会报 Table doesn't exist。
-- ============================================================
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

INSERT INTO sys_storage_config (id, type, endpoint, access_key, secret_key, bucket, public_base, enabled, updated_at)
VALUES (1, 'local', '', '', '', 'yingju', '', 1, NOW(3))
ON DUPLICATE KEY UPDATE id = id;

-- ============================================================
-- [v133g] scenes 日/夜、内/外 枚举口径归一
-- 契约：day/night + indoor/outdoor（前端 DayNight 联合类型 + RadioPills value，
--       后端 ShotGenService/AssetService 均 equals("day"/"night"/"indoor"/"outdoor")）。
-- 成因：AI 生成剧本时 LLM 按提示词返回「日/夜/内/外」直接落库；
--       表现为编辑页选项不选中、幕列表徽标日↔夜/内↔外显示相反、提示词环境描述失真。
-- 幂等可重复执行；代码侧已同步加固（Mappers.normDayNight/normIndoorOutdoor + ScriptGenService 写归一）。
-- ============================================================
UPDATE scenes SET day_night = 'night' WHERE day_night = '夜';
UPDATE scenes SET day_night = 'day'   WHERE day_night = '日';
UPDATE scenes SET indoor_outdoor = 'indoor'  WHERE indoor_outdoor = '内';
UPDATE scenes SET indoor_outdoor = 'outdoor' WHERE indoor_outdoor = '外';

-- ============================================================
-- [v134] 积分流水：退款类记录的 type 由 recharge 纠正为 refund
-- 契约：type ∈ {consume, recharge, refund}（code 侧与前端 TxItem.type 一致）。
-- 成因：后端所有退款路径（AssetGenService.refund / ShotGenService 失败与取消退款 /
--       ScriptGenService.refund）都误用 recharge 兜底，导致：
--         1) CreditsPage「累计充值」把退款计入 → 虚高；
--         2) 明细行二元判断 (recharge ? 充值 : 消耗) → 退款渲染成「消耗 -xxx」。
-- 说明：只改 type，**不动 credits / balance_after / users.credits**，余额零影响，纯口径纠正。
-- 幂等：WHERE 限定 type='recharge'，可重复执行。
-- 保留 recharge：充值 / 充值·体验套餐 / 注册赠送（按 AuthService「与线上一致」口径）。
-- ============================================================
UPDATE points_transactions
SET type = 'refund'
WHERE type = 'recharge'
  AND (node_name LIKE '%退款%' OR node_name = '测试补回');

-- 回滚：UPDATE points_transactions SET type='recharge' WHERE type='refund';

-- ============================================================
-- [v79 补漏 2026-10-10] prompt_templates.purpose + assets.name_en
-- 背景：这两列原只在 yingju-java/sql/mig_v79_asset_prompt_templates.sql 里，
--       **从未合入 00_schema.sql（V1 基线）**；后续 v135f 段直接 `WHERE purpose = 'generate'`
--       引用 → 全新库执行 V2 时必报 `Unknown column 'purpose' in 'where clause'`（已实测复现）。
-- 说明：本段为 Flyway 化时补齐，保证「全新库 V1+V2 顺序执行」与「存量库单独跑 V2」结果一致。
-- 幂等：先查 information_schema 再决定是否执行 DDL。
-- ============================================================
SET @mg_pt_cnt := (SELECT COUNT(*) FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'prompt_templates' AND COLUMN_NAME = 'purpose');
SET @mg_pt_ddl := IF(@mg_pt_cnt = 0,
  'ALTER TABLE prompt_templates ADD COLUMN purpose VARCHAR(16) NOT NULL DEFAULT ''generate'' COMMENT ''用途: generate=生成拼接 / expand=提取输出格式'' AFTER node',
  'SELECT 1');
PREPARE mg_pt_stmt FROM @mg_pt_ddl;
EXECUTE mg_pt_stmt;
DEALLOCATE PREPARE mg_pt_stmt;

SET @mg_an_cnt := (SELECT COUNT(*) FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'assets' AND COLUMN_NAME = 'name_en');
SET @mg_an_ddl := IF(@mg_an_cnt = 0,
  'ALTER TABLE assets ADD COLUMN name_en VARCHAR(128) NULL DEFAULT NULL COMMENT ''[v79] 资产英文名（生成提示词名称文字用）'' AFTER name',
  'SELECT 1');
PREPARE mg_an_stmt FROM @mg_an_ddl;
EXECUTE mg_an_stmt;

DEALLOCATE PREPARE mg_an_stmt;

-- ------------------------------------------------------------
-- [v79 补漏 2026-10-10 追加] 资产提示词模板种子（三类 × generate/expand = 6 条）
-- 背景：这 6 条种子原先只在游离脚本 yingju-java/sql/mig_v79_asset_prompt_templates.sql 里，
--       **从未合入任何迁移** → 全新库 prompt_templates 为空 → 紧接着的 v135f 段 6 条
--       `UPDATE ... WHERE node='asset_*' AND purpose=...` 影响 0 行（静默，不报错）→
--       PromptTemplateService.render() 返回 null → 走调用方内置拼接回退（能跑但质量降级）。
--       存量库不受影响（行本来就在）。此处补齐，保证全新库与存量库口径一致。
-- 幂等：INSERT ... SELECT ... WHERE NOT EXISTS（只插不删，**不会重置用户已改过的模板**）。
-- 注意：必须在下方 v135f 段之前执行。
-- ------------------------------------------------------------
-- 角色资产生成模板
INSERT INTO prompt_templates (id, node, purpose, name, template, enabled, sort_no)
SELECT UUID(), 'asset_character', 'generate', '角色资产生成模板',
'{kind}：{content}{style}

请在图像左上角放置两行角色名称文字：第一行中文「{name}」，第二行英文「{enName}」（若上方英文名为空，请将该名称翻译成标准英文填在第二行，**禁止把中文原名抄到第二行**）；中文字号较大，英文字号为中文约80%，两行文字清晰可读。

生成人物不同角度的多个视图，从左至右依次为正面全身站姿、正面头部特写、侧面向全身站姿、背面全身站姿视图，纯白色背景。

比例协调，站姿标准笔直，全身像，身体结构对称，无透视变形，纯白背景，无阴影无杂物。', 1, 1
FROM DUAL WHERE NOT EXISTS (
  SELECT 1 FROM prompt_templates WHERE node = 'asset_character' AND purpose = 'generate');

-- 场地资产生成模板
INSERT INTO prompt_templates (id, node, purpose, name, template, enabled, sort_no)
SELECT UUID(), 'asset_location', 'generate', '场地资产生成模板',
'{content}

【画面约束】本图为**纯环境空镜**：画面中**不得出现任何人物、人形、人群、背影、剪影、雕像或人体部位**（"无人"是硬性要求，保证该图可直接复用为场景背景）。
负面元素（禁止出现）：people, human, person, crowd, silhouette, figure, portrait, statue.

请在图像左上角放置两行场地名称文字：第一行中文「{name}」，第二行英文「{enName}」（若上方英文名为空，请将该名称翻译成标准英文填在第二行，**禁止把中文原名抄到第二行**）；中文字号较大，英文字号为中文约80%，两行文字清晰可读。
{style}', 1, 2
FROM DUAL WHERE NOT EXISTS (
  SELECT 1 FROM prompt_templates WHERE node = 'asset_location' AND purpose = 'generate');

-- 道具资产生成模板
INSERT INTO prompt_templates (id, node, purpose, name, template, enabled, sort_no)
SELECT UUID(), 'asset_prop', 'generate', '道具资产生成模板',
'{content}

【画面约束】本图为**道具单独展示**（产品级静物特写）：画面中**不得出现任何人物、人形、手部、人群、剪影等无关元素**（"无人"是硬性要求，保证该图可直接复用为道具素材），背景干净简洁。
负面元素（禁止出现）：people, human, person, hands, crowd, silhouette, clutter.

请在图像左上角放置两行道具名称文字：第一行中文「{name}」，第二行英文「{enName}」（若上方英文名为空，请将该名称翻译成标准英文填在第二行，**禁止把中文原名抄到第二行**）；中文字号较大，英文字号为中文约80%，两行文字清晰可读。
{style}', 1, 3
FROM DUAL WHERE NOT EXISTS (
  SELECT 1 FROM prompt_templates WHERE node = 'asset_prop' AND purpose = 'generate');

-- 角色提示词提取模板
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

-- 场地提示词提取模板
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

-- 道具提示词提取模板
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

-- v135f 段的 UPDATE 需要 prompt_templates 里已有 asset_* 行；全新库在 V1 里没有这些种子行
-- （mig_v78/mig_v79 的种子从未合入 00_schema.sql）→ 用 IF EXISTS 保护，避免 0 行时静默无事。
-- 存量库：行已存在，UPDATE 正常生效；全新库：无行可更新，跳过（后续由 v79 种子补齐，属既有设计）

-- ============================================================
-- [v135f] 资产提示词模板修正（场地/道具"无人"约束 + 第二行英文不再被中文填充）
-- 背景：① 生成图左上角「第二行英文」实际渲染成中文——根因是 assets.name_en 为空时
--          代码把中文名填进英文位；② 场地/道具资产图中出现人物等杂物。
-- 修正：代码侧英文名空值不再回退中文；模板侧 instruct 图像模型"为空则自行翻译标准英文"
--       并对场地/道具加"不得出现人物/人形/人群"硬性约束 + negatives 预填关键词。
-- 幂等：按 node + purpose UPDATE 已有行，不动 name/enabled/sort_no。
-- 前提：prompt_templates 中已存在 asset_character/asset_location/asset_prop 行
--       （由 mig_v78 + mig_v79 建种子）；若为全新库请先执行那两个脚本。
-- ============================================================
UPDATE prompt_templates SET template = '{kind}：{content}{style}

请在图像左上角放置两行角色名称文字：第一行中文「{name}」，第二行英文「{enName}」（若上方英文名为空，请将该名称翻译成标准英文填在第二行，**禁止把中文原名抄到第二行**）；中文字号较大，英文字号为中文约80%，两行文字清晰可读。

生成人物不同角度的多个视图，从左至右依次为正面全身站姿、正面头部特写、侧面向全身站姿、背面全身站姿视图，纯白色背景。

比例协调，站姿标准笔直，全身像，身体结构对称，无透视变形，纯白背景，无阴影无杂物。'
WHERE node = 'asset_character' AND purpose = 'generate';

UPDATE prompt_templates SET template = '族裔：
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

比例协调，站姿标准笔直，全身像，身体结构对称，无透视变形，纯白背景，无阴影无杂物。'
WHERE node = 'asset_character' AND purpose = 'expand';

UPDATE prompt_templates SET template = '{content}

【画面约束】本图为**纯环境空镜**：画面中**不得出现任何人物、人形、人群、背影、剪影、雕像或人体部位**（"无人"是硬性要求，保证该图可直接复用为场景背景）。
负面元素（禁止出现）：people, human, person, crowd, silhouette, figure, portrait, statue.

请在图像左上角放置两行场地名称文字：第一行中文「{name}」，第二行英文「{enName}」（若上方英文名为空，请将该名称翻译成标准英文填在第二行，**禁止把中文原名抄到第二行**）；中文字号较大，英文字号为中文约80%，两行文字清晰可读。
{style}'
WHERE node = 'asset_location' AND purpose = 'generate';

UPDATE prompt_templates SET template = '{content}

【画面约束】本图为**道具单独展示**（产品级静物特写）：画面中**不得出现任何人物、人形、手部、人群、剪影等无关元素**（"无人"是硬性要求，保证该图可直接复用为道具素材），背景干净简洁。
负面元素（禁止出现）：people, human, person, hands, crowd, silhouette, clutter.

请在图像左上角放置两行道具名称文字：第一行中文「{name}」，第二行英文「{enName}」（若上方英文名为空，请将该名称翻译成标准英文填在第二行，**禁止把中文原名抄到第二行**）；中文字号较大，英文字号为中文约80%，两行文字清晰可读。
{style}'
WHERE node = 'asset_prop' AND purpose = 'generate';

UPDATE prompt_templates SET template = '"shot": ""
"subject": ""
"environment": ""
"lighting": ""
"camera": ""
"color grade": ""
"style": ""
"quality": ""
"negatives": "people, human, person, crowd, silhouette, figure, portrait, statue"

【画面约束】本图为**纯环境空镜**：画面中不得出现任何人物、人形、人群、背影、剪影、雕像或人体部位（"无人"是硬性要求）。
请在图像左上角放置两行场地名称文字：第一行中文「{name}」，第二行英文「{enName}」（若上方英文名为空，请将该名称翻译成标准英文填在第二行，**禁止把中文原名抄到第二行**）；中文字号较大，英文字号为中文约80%，两行文字清晰可读。'
WHERE node = 'asset_location' AND purpose = 'expand';

UPDATE prompt_templates SET template = 'shot: 
subject: 
background: 
lighting: 
style: 
quality: 
negatives: people, human, person, hands, crowd, silhouette, clutter

【画面约束】本图为**道具单独展示**：画面中不得出现任何人物、人形、手部、人群等无关元素（"无人"是硬性要求），背景干净简洁。
请在图像左上角放置两行道具名称文字：第一行中文「{name}」，第二行英文「{enName}」（若上方英文名为空，请将该名称翻译成标准英文填在第二行，**禁止把中文原名抄到第二行**）；中文字号较大，英文字号为中文约80%，两行文字清晰可读。'
WHERE node = 'asset_prop' AND purpose = 'expand';

-- ============================================================================
-- [v138] 镜头（shot_lenses）新增「旁白」字段
--   剧本 scene.content 里的「【旁白】xxx」行在镜头层需要有承载字段，
--   否则镜头内容不贴合剧本、旁白丢失、镜头信息不完整。
-- ============================================================================
SET @v138_col_exists := (
  SELECT COUNT(*) FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'shot_lenses' AND COLUMN_NAME = 'narration'
);
SET @v138_ddl := IF(@v138_col_exists = 0,
  'ALTER TABLE shot_lenses ADD COLUMN narration TEXT DEFAULT NULL COMMENT ''旁白/画外音原文（v138）'' AFTER character_action',
  'SELECT 1');
PREPARE v138_stmt FROM @v138_ddl;
EXECUTE v138_stmt;
DEALLOCATE PREPARE v138_stmt;

UPDATE shot_lenses SET narration = '' WHERE narration IS NULL;

-- ============================================================
-- [v151] 视频工作模式多选 + shots 尾帧列（2026-10-08）
--   A. model_catalog.video_sub_type 由「单值」改「多值」（逗号分隔）：
--      背景：Seedance（doubao-seedance-2-0-mini-*）单模型同时支持「首尾帧图生视频」与
--            「多模态参考生视频」，单值存法只能二选一 → 它在某个模式的模型下拉里消失。
--      设计：VARCHAR(24) → VARCHAR(128)，值形如 'image2video,reference2video'；
--            读取侧一律按「拆逗号 + contains」判定，向后兼容单值老数据。
--   B. shots 新增 last_frame_url：首尾帧模式需单独存尾帧图（原仅前端 state，刷新即丢）。
-- 说明：已同步进 00_schema.sql（全新库直接建出）。
-- 幂等：先查 information_schema 再决定是否执行 DDL。
-- ============================================================
SET @v151_len := (
  SELECT CHARACTER_MAXIMUM_LENGTH FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'model_catalog' AND COLUMN_NAME = 'video_sub_type'
);
SET @v151_ddl := IF(@v151_len IS NOT NULL AND @v151_len < 128,
  'ALTER TABLE model_catalog MODIFY COLUMN video_sub_type VARCHAR(128) NULL COMMENT ''v151 视频工作模式(可多选,逗号分隔: text2video/image2video/reference2video)，仅 model_type=video 时有值''',
  'SELECT 1');
PREPARE v151_stmt FROM @v151_ddl;
EXECUTE v151_stmt;
DEALLOCATE PREPARE v151_stmt;

-- 回填：Seedance 同时支持首尾帧（image2video）与多模态参考（reference2video）；仅当当前为单值时才补
UPDATE model_catalog SET video_sub_type = 'image2video,reference2video'
  WHERE model_type = 'video' AND model_code LIKE 'doubao-seedance%'
    AND video_sub_type = 'reference2video';

SET @v151_has_col := (
  SELECT COUNT(*) FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'shots' AND COLUMN_NAME = 'last_frame_url'
);
SET @v151_ddl2 := IF(@v151_has_col = 0,
  'ALTER TABLE shots ADD COLUMN last_frame_url VARCHAR(512) NOT NULL DEFAULT '''' COMMENT ''v151 图生视频尾帧图(首尾帧模式用)，与 first_frame_url 配对'' AFTER first_frame_url',
  'SELECT 1');
PREPARE v151_stmt2 FROM @v151_ddl2;
EXECUTE v151_stmt2;
DEALLOCATE PREPARE v151_stmt2;
