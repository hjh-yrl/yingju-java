-- [v301] 音色槽位占用表：把「平台买的音色槽位」当成可分配的资源池。
--
-- 为什么需要这张表，而不是「用 user_voice 里有没有这个 speaker_id」来判断：
--   两个用户同时点「开始复刻」时，会同时查到同一个空闲槽位，然后都去训练 →
--   一个槽位被两个人覆盖，后者把前者的声音干掉。主键冲突是这里唯一可靠的闸门：
--   INSERT 成功 = 抢到，Duplicate entry = 已被别人抢走，换下一个。
--
-- 释放时机：用户删掉那个音色时删掉本行（槽位回到池子里）。
CREATE TABLE IF NOT EXISTS voice_slot_claim (
  speaker_id    VARCHAR(64) NOT NULL COMMENT '火山音色槽位 ID，如 S_JOVHLOkk2',
  user_id       VARCHAR(64) NOT NULL COMMENT '占用者',
  user_voice_id VARCHAR(64) NOT NULL COMMENT '落在 user_voice 的那一行',
  created_at    DATETIME    NOT NULL,
  PRIMARY KEY (speaker_id),
  KEY idx_vsc_user_voice (user_voice_id),
  KEY idx_vsc_user (user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='[v301] 音色槽位占用（一槽位一占用者）';
