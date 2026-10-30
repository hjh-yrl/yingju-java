-- [v276] 剧本 AI 识别结果缓存。
--
-- 为什么必须有这张表：AI 识别是「按 token 预扣 + 真实用量结算」，钱在**预览阶段**就扣了。
-- 但预览是个长请求（大剧本 1~3 分钟），用户等不及刷新/关页面 → 服务端已经扣费、
-- 客户端却没拿到结果 → 重试一次再扣一次。2026-10-29 实测同一份剧本被扣了 3 次（43+39+40）。
--
-- 有了缓存：同一项目 + 同一文件内容（md5）在有效期内重复识别，直接返回上次结果、**不再扣费**。
-- 这也是「用户重试」与「前端超时重发」的兜底。
--
-- 为什么不复用 content_versions：那张表存的是**已落库的剧本版本**（可回滚语义），
-- 这里的缓存是「还没确认落库的候选解析结果」，语义不同，混在一起会让版本历史出现幻觉版本。
CREATE TABLE IF NOT EXISTS script_parse_cache (
    id          varchar(36)  NOT NULL,
    project_id  varchar(64)  NOT NULL,
    file_hash   char(32)     NOT NULL COMMENT '原文 md5，同内容才命中',
    engine      varchar(16)  NOT NULL COMMENT 'regex / ai',
    body_json   mediumtext   NOT NULL COMMENT 'ScriptBodyDto 的 JSON',
    tokens      int          NOT NULL DEFAULT 0,
    created_at  datetime(3)  NOT NULL,
    PRIMARY KEY (id),
    KEY idx_parse_cache_lookup (project_id, file_hash, created_at)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4;
