-- ============================================================
-- V20：scenes 加 `place`（场景地点）—— 让「场地资产」有真正的地名来源
--
-- 背景（用户 2026-10-16 讨论后决定）：
--   用户原话「目前这个剧本生成的场地，你们是怎么得出来的，先别动代码，讨论一下」，
--   讨论后确认采纳方案：**新增显式的 place（地点）字段**。
--
-- 为什么必须新加列（不能继续用 title 凑）：
--   现状「场地」有三条口径，其中两条都把 `scenes.title` 当地名用：
--     ① 剧本生成后自动出图（AssetGenService.extractCandidates）：
--        场地名 = 幕标题 title，且**拿 title 本身当出图提示词**；
--     ② 资产页/流水线（AssetService.autoCandidates → extractCandidates）：
--        优先本项目已有 kind='场地' 资产名，一条都没有才回落 title。
--   但 title 是**叙事标题**，不是地名。实测「彩运照人心」77 幕的 title 是：
--     「领奖日她不问钱只问账」「四年转账换分手」「锁进铁盒谎称失业」「夜路上的创可贴」…
--   拿它当前提词，出的是「这句话的画面」而不是「这个地方」；
--   同一个真实地点在不同幕里会得到完全不同的 title → 77 幕出 77 个「场地」，
--   同地点多变体（面馆涨价风波 / 盒饭摊抢客 / 良心与生意），锁不住一致性。
--
-- 为什么不做历史数据迁移：
--   用户明确「历史那些项目就不管了，现在只要新的项目能生成正确」。
--   已存在的幕 place 保持 NULL，读取侧统一按「place 为空 → 回落 title」兼容
--   （见 Mappers.toSceneDto / AssetService.extractCandidates），
--   所以老项目行为不变、新项目自动拿到真地名。
--
-- 幂等：MySQL 8 不支持 ADD COLUMN IF NOT EXISTS，用 information_schema 判定后动态执行。
-- ⚠️ 本文件已执行后**禁止再改**，后续修正必须另建 V21__*.sql。
-- ============================================================

SET @col_exists := (
    SELECT COUNT(*) FROM information_schema.COLUMNS
     WHERE TABLE_SCHEMA = DATABASE()
       AND TABLE_NAME = 'scenes'
       AND COLUMN_NAME = 'place'
);

SET @ddl := IF(@col_exists = 0,
    'ALTER TABLE scenes ADD COLUMN place VARCHAR(60) NULL COMMENT ''场景地点（真地名，如「城中村出租屋」「老街当铺」）。同一地点在不同幕里必须写同一个名字，用于场地资产去重出图；NULL = 老数据，读取侧回落 title'' AFTER title',
    'SELECT 1');

PREPARE stmt FROM @ddl;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;
