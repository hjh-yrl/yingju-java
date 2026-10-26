-- [v236c] 音色库瘦身：一个音色 = 一个名字 + 一段参考音频。
--
-- 病根（v236b 做错的地方）：V28 把音色库建成了「TTS voice_id 表」——
-- 带 voice_id / provider / gender / age_group / description，服务端拿 voice_id 去调 MiniMax TTS。
-- 但产品的真实消费端不是 TTS 配音，而是**资产管理 → 角色 → 年龄段 → 音色**：
--   那张表里的 assets.voice_url 存的是一段**参考音频文件 URL**，
--   最终以 Seedance `reference_audio` 的形式喂给上游（只给音色/声线，不给台词）。
-- 也就是说音色的载体是音频文件本身，voice_id 在这个链路里没有任何用处。
--
-- 因此本迁移：
--   ① 删掉 voice_id / provider / gender / age_group / description 五个字段；
--   ② sample_url 改名 audio_url（它不再是「试听样本」，而是这个音色本身）；
--   ③ 清空 V28 播下的 8 条种子数据 —— 它们只有 voice_id、没有音频，
--      在「音色 = 音频」的语义下是不可用的空壳，留着只会让资产弹窗里多出 8 个点不动的选项。
--      （这 8 条是本次会话内由 V28 自动插入的，不含任何用户数据。）
--
-- 注意：MySQL 5.7 的 DROP COLUMN 不支持 IF NOT EXISTS，Flyway 保证本文件只跑一次，故直接写。

ALTER TABLE voice_presets
  DROP COLUMN voice_id,
  DROP COLUMN provider,
  DROP COLUMN gender,
  DROP COLUMN age_group,
  DROP COLUMN description;

ALTER TABLE voice_presets
  DROP COLUMN sample_url;

ALTER TABLE voice_presets
  ADD COLUMN audio_url VARCHAR(512) NULL COMMENT '音色参考音频 URL（写入 assets.voice_url 后进 Seedance reference_audio）' AFTER name;

DELETE FROM voice_presets;

ALTER TABLE voice_presets
  COMMENT = '系统音色库（后台维护：名字 + 参考音频；用户端只读选择）';
