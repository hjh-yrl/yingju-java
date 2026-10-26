-- ============================================================
-- V13：补齐「只存在于本地库、仓库里没有任何 DDL」的 4 个列
--
-- 🔴 事故背景（2026-10-12，生产报障根因）：
--   用户报「生产环境上，在分镜镜头里单独生成镜头 → 报错『服务端不可用』」，
--   并补充「本地环境正常，放到生产就不行」。
--
--   根因：以下 4 个列**只在开发机本地库里存在**，但仓库中
--   （V1__baseline.sql / V2__upgrade.sql / sql/schema_mysql.sql /
--     docker-deploy/db/00_schema.sql / docker-deploy/db/upgrade/01_migrations.sql）
--   **没有任何 CREATE/ALTER 定义它们**，属 v154 开发期直连数据库手工加列后未回写迁移。
--   症状链：
--     实体有该字段 → MyBatis-Plus 生成含该列的 SQL
--     → 生产库缺列 → SQLSyntaxErrorException(1054 Unknown column)
--     → BadSqlGrammarException（属 DataAccessException）
--     → GlobalExceptionHandler.handleDb → **HTTP 503「服务暂不可用，请稍后重试」**
--     （用户口述为「服务端不可用」）
--
--   为什么「本地正常、生产不行」：本地库是手工加过列的「超集」，线上/全新库没有。
--   影响面（一次性解释了当天的多个报障）：
--     1) shot_lenses.axis/beat/sound_design 缺失
--        → 分镜镜头**列表打不开**（selectList 含这三列）→ 后端 503
--        → 单镜头「生成」报 503（用户报障 F）
--        → 一键流程阶段 2「镜头生成」失败 → 后续阶段读不到镜头 → 分镜镜头为空、
--          运镜不显示（用户报障 C/D）
--     2) shot_video_history.cover_url 缺失
--        → 视频历史列表 503、抽首帧写历史失败、重新合成后封面图丢失
--        → 「日志成功但内容没写回去」的观感（用户报障 C）
--
-- 验证方式：全新空库跑完 V1..V13 后，与本地可用库做 information_schema 列级 diff，应无差异。
--
-- 幂等：MySQL 8 无 `ADD COLUMN IF NOT EXISTS` → information_schema 判定 + PREPARE/EXECUTE。
-- ⚠️ 本文件已执行后**禁止再改**，后续修正必须另建 V14__*.sql。
-- ============================================================

-- ---------- 1) shot_lenses：[v154 导演表] 轴线 / 节拍 / 声音设计 ----------
-- 与实体 com.yingju.entity.ShotLens 的 axis / beat / soundDesign 一一对应；
-- 也被 DirectorRuleValidator（R01-R12 规则）与 ShotGenService 提示词组装读取。
SET @col_exists := (
    SELECT COUNT(*) FROM information_schema.COLUMNS
     WHERE TABLE_SCHEMA = DATABASE()
       AND TABLE_NAME = 'shot_lenses'
       AND COLUMN_NAME = 'axis'
);
SET @ddl := IF(@col_exists = 0,
    'ALTER TABLE shot_lenses ADD COLUMN axis VARCHAR(16) NOT NULL DEFAULT '''' COMMENT ''轴线 LR/RL/-'' AFTER camera_position',
    'SELECT 1');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @col_exists := (
    SELECT COUNT(*) FROM information_schema.COLUMNS
     WHERE TABLE_SCHEMA = DATABASE()
       AND TABLE_NAME = 'shot_lenses'
       AND COLUMN_NAME = 'beat'
);
SET @ddl := IF(@col_exists = 0,
    'ALTER TABLE shot_lenses ADD COLUMN beat VARCHAR(16) NOT NULL DEFAULT '''' COMMENT ''节拍 铺垫/推进/冲突/爆发/回落'' AFTER axis',
    'SELECT 1');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

SET @col_exists := (
    SELECT COUNT(*) FROM information_schema.COLUMNS
     WHERE TABLE_SCHEMA = DATABASE()
       AND TABLE_NAME = 'shot_lenses'
       AND COLUMN_NAME = 'sound_design'
);
SET @ddl := IF(@col_exists = 0,
    'ALTER TABLE shot_lenses ADD COLUMN sound_design VARCHAR(64) NOT NULL DEFAULT '''' COMMENT ''声音 环境声/音效为主/静场/无'' AFTER beat',
    'SELECT 1');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;

-- 存量行回填：枚举列有语义默认值（与 ShotLensService.create() 的默认值一致），
-- 避免老数据在导演表校验里被判为「空值违规」。
UPDATE shot_lenses SET axis = '-'          WHERE axis IS NULL OR axis = '';
UPDATE shot_lenses SET beat = '推进'        WHERE beat IS NULL OR beat = '';
UPDATE shot_lenses SET sound_design = '环境声' WHERE sound_design IS NULL OR sound_design = '';

-- ---------- 2) shot_video_history：[v114] 视频首帧封面图 ----------
-- 与实体 com.yingju.entity.ShotVideoHistory.coverUrl 对应；
-- 由 ShotGenService 在视频 done 后用 ffmpeg 抽首帧写入，历史列表缩略图优先用它。
SET @col_exists := (
    SELECT COUNT(*) FROM information_schema.COLUMNS
     WHERE TABLE_SCHEMA = DATABASE()
       AND TABLE_NAME = 'shot_video_history'
       AND COLUMN_NAME = 'cover_url'
);
SET @ddl := IF(@col_exists = 0,
    'ALTER TABLE shot_video_history ADD COLUMN cover_url VARCHAR(500) DEFAULT '''' COMMENT ''视频首帧封面图 URL（ffmpeg 抽取）'' AFTER video_url',
    'SELECT 1');
PREPARE stmt FROM @ddl; EXECUTE stmt; DEALLOCATE PREPARE stmt;
