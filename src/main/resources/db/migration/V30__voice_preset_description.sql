-- [v236c-2] 音色库补回「音色描述」字段。
--
-- 背景：V29 把音色库瘦身成「名字 + 音频」时，把 description 一起删了 ——
-- 当时判断它是 TTS 时代的冗余字段。但后台维护音色时「一句话描述」（如「低厚温润的中年男声」）
-- 是给选音色的人看的关键信息，用户明确要求补回来，并在资产年龄段选音色时展示。
--
-- 注意：这个描述只用于**展示**，不写进视频提示词。
-- 写进提示词的是另一个东西 —— `assets.voice_desc`（挂在年龄段资产上，见 V25），两者不要混。
ALTER TABLE voice_presets
  ADD COLUMN description VARCHAR(255) NULL COMMENT '音色描述（一句话，给选音色的人看）' AFTER audio_url;
