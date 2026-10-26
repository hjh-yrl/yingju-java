-- ============================================================
-- V14：项目基础信息两列 + 分镜镜头起始时间
--
-- 背景（2026-10-13，用户 11 项优化点）：
--
-- ① projects.logline / projects.background
--   用户反馈（优化点10）：「生成剧本需要根据一句话概括和项目背景生成内容」。
--   现状问题：
--     - projects 表**没有**这两列，用户填的「一句话梗概 / 剧情背景」被塞进
--       scripts.content JSON 的 logline 键（ProjectScript.logline）；
--     - 前端 ScriptEditPage「一句话梗概」与「剧情背景/世界观」两个输入框**绑的是同一个
--       script.logline**（后写的覆盖先写的）；
--     - 更严重：ScriptGenService.upsertScript 生成后会写回
--       content.logline = "围绕「themeName」展开的…"，**直接覆盖用户输入**。
--   因此把「一句话概括」与「项目背景」提升为项目级独立列，生成剧本时作为输入喂给大模型。
--
-- ② shot_lenses.start_sec
--   用户反馈（优化点3）：「导入视频 15s 分镜分成三个了，应该要放在分镜镜头里面」。
--   视频拆解结果要按「分镜 → 镜头」两级落库（15s 内 = 1 分镜 + N 镜头；
--   超 15s 由大模型判断分镜/镜头数），镜头需要记录自己在分镜内的起始时间，
--   当前 shot_lenses 只有 duration_sec、**没有 start_sec** → 补上。
--
-- ⚠️ 幂等：MySQL 8 无 `ADD COLUMN IF NOT EXISTS` → information_schema 判定 + PREPARE/EXECUTE。
-- ⚠️ 本文件已执行后禁止再改，后续修正必须另建 V15__*.sql。
-- ============================================================

-- ---------- 1) projects：一句话概括 / 项目背景 ----------
SET @v14_cnt := (
    SELECT COUNT(*) FROM information_schema.COLUMNS
     WHERE TABLE_SCHEMA = DATABASE()
       AND TABLE_NAME = 'projects'
       AND COLUMN_NAME = 'logline'
);
SET @v14_ddl := IF(@v14_cnt = 0,
    'ALTER TABLE projects ADD COLUMN logline VARCHAR(500) NOT NULL DEFAULT '''' COMMENT ''一句话概括（生成剧本的输入）'' AFTER name',
    'SELECT 1');
PREPARE v14_stmt FROM @v14_ddl; EXECUTE v14_stmt; DEALLOCATE PREPARE v14_stmt;

SET @v14_cnt := (
    SELECT COUNT(*) FROM information_schema.COLUMNS
     WHERE TABLE_SCHEMA = DATABASE()
       AND TABLE_NAME = 'projects'
       AND COLUMN_NAME = 'background'
);
SET @v14_ddl := IF(@v14_cnt = 0,
    'ALTER TABLE projects ADD COLUMN background VARCHAR(2000) NOT NULL DEFAULT '''' COMMENT ''项目背景/世界观（生成剧本的输入）'' AFTER logline',
    'SELECT 1');
PREPARE v14_stmt FROM @v14_ddl; EXECUTE v14_stmt; DEALLOCATE PREPARE v14_stmt;

-- 存量回填：把老数据里 scripts.content.logline 的值上提到 projects.logline
-- （仅当 projects.logline 为空且该值为用户手填、非生成器占位文案时才搬；
--   「围绕「xxx」展开的…」是 ScriptGenService 生成的占位，不算用户输入，跳过。）
UPDATE projects p
  JOIN scripts s ON s.project_id = p.id
   SET p.logline = LEFT(JSON_UNQUOTE(JSON_EXTRACT(s.content, '$.logline')), 500)
 WHERE (p.logline IS NULL OR p.logline = '')
   AND s.content IS NOT NULL
   AND JSON_EXTRACT(s.content, '$.logline') IS NOT NULL
   AND JSON_UNQUOTE(JSON_EXTRACT(s.content, '$.logline')) NOT LIKE '围绕「%';

-- ---------- 2) shot_lenses：镜头在分镜内的起始时间 ----------
SET @v14_cnt := (
    SELECT COUNT(*) FROM information_schema.COLUMNS
     WHERE TABLE_SCHEMA = DATABASE()
       AND TABLE_NAME = 'shot_lenses'
       AND COLUMN_NAME = 'start_sec'
);
SET @v14_ddl := IF(@v14_cnt = 0,
    'ALTER TABLE shot_lenses ADD COLUMN start_sec DECIMAL(6,1) NOT NULL DEFAULT 0.0 COMMENT ''在所属分镜内的起始秒（视频拆解用）'' AFTER duration_sec',
    'SELECT 1');
PREPARE v14_stmt FROM @v14_ddl; EXECUTE v14_stmt; DEALLOCATE PREPARE v14_stmt;

-- 存量镜头无 start_sec，保持 0.0 默认（不猜时间码，避免污染已有导演表数据）。
