-- [v294] 火山语音合成配置：补 v3 所需的 ResourceId 字段
--
-- 背景：新版控制台只发 API Key，必须走 v3（/api/v3/tts/unidirectional）。
-- 而 v3 的 X-Api-Resource-Id 是**必填头**，且它同时决定两件事：
--   1) 哪些音色能用（seed-tts-2.0 只能配 2.0 音色，seed-tts-1.0 只能配 1.0 音色）
--   2) 按哪个计费商品扣费
-- 之前把它硬编码在代码里，用户换音色版本时无法适配 → 抽成配置项。
--
-- 默认值选 seed-tts-1.0 而不是 2.0：与默认音色 zh_female_qingxin（1.0 音色）配套。
-- 若默认填 2.0，用户不改音色直接试音就会报「音色与资源版本不匹配」。

ALTER TABLE volc_tts_config
    ADD COLUMN api_key_resource_id VARCHAR(64) NOT NULL DEFAULT 'seed-tts-1.0'
        COMMENT 'v3 用的 X-Api-Resource-Id，决定音色版本与计费商品' AFTER api_key;
