-- [v301] 我的音色：用户级音色库（user_voice）
--
-- 解决的真问题：数字人口播的音色原先写死在 DigitalHumanController.VOICES 里
-- （6 个常量），改一个要发版；用户也没地方放自己在火山复刻出来的音色。
--
-- 三层语义靠 user_id + source 区分：
--   user_id IS NULL        → 系统池（所有人可见，只读模板，新增音色由迁移/运维补）
--   user_id = 某人         → 该用户自己的列表，可改名/排序/上下架/删除
--   source = builtin       → 首次使用时从系统池「播种」过来的副本（改成自己的名字不影响别人）
--   source = added         → 后来从系统池里手动添加的
--   source = bound         → 用户把控制台里已复刻好的音色 ID 粘进来（不训练、零成本）
--   source = cloned        → 在本站上传录音复刻出来的（要调火山 mega_tts，按音色计费）
--
-- 🔴 resource_id 必须跟着音色一起存：seed-tts-2.0 只能配 *_bigtts 系统音色，
--    复刻音色必须用 seed-icl-2.0，配错不是「音质差一点」而是直接 55000000 报错。
--    所以别在合成时「按当前配置猜」，要按音色自己记的版本走。

CREATE TABLE IF NOT EXISTS user_voice (
    id                  VARCHAR(36)  NOT NULL PRIMARY KEY,
    user_id             VARCHAR(36)  NULL COMMENT 'NULL=系统池（只读模板）；非空=某用户私有',
    name                VARCHAR(64)  NOT NULL COMMENT '显示名（用户可改）',
    voice_type          VARCHAR(128) NOT NULL COMMENT '火山音色 ID：*_bigtts / S_xxx（复刻）',
    resource_id         VARCHAR(64)  NOT NULL DEFAULT 'seed-tts-2.0' COMMENT '合成时配套的 X-Api-Resource-Id',
    source              VARCHAR(16)  NOT NULL DEFAULT 'builtin' COMMENT 'builtin/added/bound/cloned',
    status              VARCHAR(16)  NOT NULL DEFAULT 'ready' COMMENT 'ready=可用 / training=复刻训练中 / failed=训练失败',
    fail_reason         VARCHAR(255) NULL COMMENT '训练失败原因（原文 + 已翻译的行动建议）',
    demo_audio_url      VARCHAR(512) NULL COMMENT '试听音频（复刻返回的示例音，或首次试听缓存）',
    sample_audio_url    VARCHAR(512) NULL COMMENT '复刻用的样本录音（已转存本地，便于复查）',
    sample_text         VARCHAR(1000) NULL COMMENT '样本录音对应的文本（复刻必需，WER 校验用）',
    provider_speaker_id VARCHAR(128) NULL COMMENT '提交给火山的 speaker_id（S_xxx）',
    language            INT          NOT NULL DEFAULT 0 COMMENT '0=中文 1=英文…（复刻时透传）',
    enabled             TINYINT      NOT NULL DEFAULT 1,
    sort_no             INT          NOT NULL DEFAULT 0,
    created_at          DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at          DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    KEY idx_user_voice_user (user_id, enabled),
    KEY idx_user_voice_type (voice_type)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT '我的音色';

-- 系统池：与 v294c 实测可用的 2.0 音色一致（该账号只开通了 TTS 2.0，
-- 列 1.0 音色等于每个都点不通 —— 见 DigitalHumanController.VOICES 的历史注释）。
INSERT INTO user_voice (id, user_id, name, voice_type, resource_id, source, status, enabled, sort_no)
SELECT * FROM (
    SELECT UUID() AS id, NULL AS user_id, '清亮女声' AS name, 'zh_female_vv_uranus_bigtts' AS voice_type,
           'seed-tts-2.0' AS resource_id, 'builtin' AS source, 'ready' AS status, 1 AS enabled, 10 AS sort_no
    UNION ALL SELECT UUID(), NULL, '甜美女声', 'zh_female_cancan_uranus_bigtts', 'seed-tts-2.0', 'builtin', 'ready', 1, 20
    UNION ALL SELECT UUID(), NULL, '温柔女声', 'zh_female_xiaohe_uranus_bigtts', 'seed-tts-2.0', 'builtin', 'ready', 1, 30
    UNION ALL SELECT UUID(), NULL, '磁性男声', 'zh_male_liufei_uranus_bigtts', 'seed-tts-2.0', 'builtin', 'ready', 1, 40
    UNION ALL SELECT UUID(), NULL, '沉稳男声', 'zh_male_taocheng_uranus_bigtts', 'seed-tts-2.0', 'builtin', 'ready', 1, 50
    UNION ALL SELECT UUID(), NULL, '少年音', 'zh_male_naiqimengwa_uranus_bigtts', 'seed-tts-2.0', 'builtin', 'ready', 1, 60
) t
WHERE NOT EXISTS (SELECT 1 FROM user_voice WHERE user_id IS NULL);

-- 任务表补一列：把「这条任务用的是哪个资源版本」记下来。
-- 合成发生在后台线程，靠「当前用户当前音色」现查会在音色被删/改名后失配；
-- 任务自包含才可重试、可追溯（和 audio_url / voice_type 落库同一个道理）。
ALTER TABLE digital_human_task
    ADD COLUMN voice_resource_id VARCHAR(64) NULL COMMENT '合成时用的资源版本（seed-tts-2.0 / seed-icl-2.0）' AFTER voice_type;
