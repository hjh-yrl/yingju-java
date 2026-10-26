-- [v217] 角色年龄段音色：参考音频 + 激活开关
-- 音色挂在「年龄段资产」上（assets.role_id = 根角色），播放/生成时按当前年龄取用
ALTER TABLE assets ADD COLUMN voice_url VARCHAR(512) NULL COMMENT '音色参考音频 URL（年龄段资产上用）';
ALTER TABLE assets ADD COLUMN voice_enabled TINYINT(1) NOT NULL DEFAULT 1 COMMENT '音色激活：1 激活（视频提示词与生成引用）/ 0 关闭';
