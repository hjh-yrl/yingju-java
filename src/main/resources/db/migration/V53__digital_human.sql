-- [v293] 数字人口播：一句台词 → TTS 合成音频 → 火山「单图音频驱动」出说话视频。
--
-- 先说清一个容易搞错的前提（这不是实现选择，而是火山接口的客观形状）：
--   火山 s2v（声音驱动）接口里**没有「输入文本」这个字段**。
--   `prompt` 只控制动作/表情/风格（如「微笑、轻微点头」），
--   **说什么话完全由 audio_url 决定**。
--   所以「数字人说这句台词」= 必须在服务端先把文本合成音频，再拿音频去驱动嘴巴。
--   本迁移里的 dialogue 列就是那句台词的原始文本（落库是为了重试/审计/前端回显）。
--
-- 为什么建任务表而不是同步返回：
--   形象创建 + 视频生成 都是**异步任务**（CVSubmitTask → CVGetResult 轮询），
--   一次 15s 视频实测要几十秒到几分钟，HTTP 同步等不起，必须落任务行再轮询。

CREATE TABLE IF NOT EXISTS digital_human_task (
    id                CHAR(36)      NOT NULL PRIMARY KEY,
    user_id           CHAR(36)      NOT NULL,
    -- 用哪张形象（人像库里的图；存快照 URL，人像被下架也不影响已发起任务）
    portrait_id       CHAR(36)      NULL,
    image_url         VARCHAR(512)  NOT NULL,
    -- 台词原文（TTS 的输入；也是「数字人说什么」的唯一来源）
    dialogue          TEXT          NOT NULL,
    -- TTS 参数
    voice_type        VARCHAR(64)   NOT NULL DEFAULT '',
    -- 合成出的音频地址（自有存储，稳定可回源）
    audio_url         VARCHAR(512)  NULL,
    audio_seconds     DECIMAL(8,2)  NULL,
    -- 动作/表情提示词（火山 prompt 字段，**不决定台词**）
    prompt            TEXT          NULL,
    -- 生成参数
    resolution        VARCHAR(16)   NOT NULL DEFAULT '1080',
    -- 状态机：pending → tts（合成音频）→ creating（形象创建）→ generating → done / failed / cancelled
    --  [v293] creating/generating 分开，是为了失败时能定位到底卡在形象还是视频，退款口径也不一样
    status            VARCHAR(16)   NOT NULL DEFAULT 'pending',
    current_step      VARCHAR(64)   NOT NULL DEFAULT '',
    -- 火山任务标识
    volc_avatar_id    VARCHAR(128)  NULL,
    volc_avatar_task  VARCHAR(128)  NULL,
    volc_video_task   VARCHAR(128)  NULL,
    -- 产物
    video_url         VARCHAR(512)  NULL,
    -- 失败原因（给用户看的人话，不塞上游报文）
    error             VARCHAR(512)  NULL,
    -- 计费：预扣积分，失败按「已扣 - 应扣」退
    credits_cost      INT           NOT NULL DEFAULT 0,
    credits_refunded  INT           NOT NULL DEFAULT 0,
    -- 幂等键：同一用户 + 同一形象 + 同一台词 + 同一音频 5 分钟内不重复建任务
    --  （用户连点两次不该扣两次钱；用 md5 是因为 dialogue 可能很长）
    dedupe_key        CHAR(32)      NULL,
    created_at        DATETIME(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at        DATETIME(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    KEY idx_user_created (user_id, created_at),
    KEY idx_status (status),
    KEY idx_dedupe (dedupe_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='数字人口播任务（台词→TTS→s2v）';

-- 火山 TTS 配置。
--
-- 🔴 凭证和 Ark 那套**不是一回事**，别复用 volc_asset_config：
--   · Ark 素材（CreateAsset/GetAsset）：AccessKeyId + SecretAccessKey，走 V4 签名
--   · 语音合成 v1（api/v1/tts）：AppID + AccessToken，走 `Authorization: Bearer; <token>`
--     （注意是**分号**分隔，不是空格；这是火山自己的历史写法）
--   · 语音合成 v3（api/v3/tts/*）：单个 X-Api-Key
--   这里按 v1 存 AppID/Token/Cluster；若日后换 v3，只需改实现不动表结构（api_key 列先留好）。
CREATE TABLE IF NOT EXISTS volc_tts_config (
    id            BIGINT       NOT NULL PRIMARY KEY,
    -- v1 鉴权三件套
    app_id        VARCHAR(64)  NOT NULL DEFAULT '',
    access_token  VARCHAR(512) NOT NULL DEFAULT '',
    cluster       VARCHAR(64)  NOT NULL DEFAULT 'volcano_tts',
    -- v3 鉴权（X-Api-Key）；与上面二选一，非空时优先用 v3
    api_key       VARCHAR(512) NOT NULL DEFAULT '',
    -- 默认音色（火山 voice_type，如 zh_female_qingxin）
    default_voice VARCHAR(64)  NOT NULL DEFAULT 'zh_female_qingxin',
    enabled       TINYINT(1)   NOT NULL DEFAULT 0,
    updated_at    DATETIME(3)  NULL,
    updated_by    VARCHAR(64)  NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='火山语音合成凭证（数字人口播用）';

-- 单行配置表，规则同 volc_asset_config（id 恒为 1）
INSERT INTO volc_tts_config (id, app_id, access_token, cluster, api_key, default_voice, enabled)
SELECT 1, '', '', 'volcano_tts', '', 'zh_female_qingxin', 0
WHERE NOT EXISTS (SELECT 1 FROM volc_tts_config WHERE id = 1);
