-- [v303] 形象 ↔ 音色 绑定。
--
-- 需求：一个形象固定配一个音色，选形象时自动带出该音色，省得每次重选。
--
-- 为什么用独立的关联表，而不是给 portrait_library 加一列 voice_type：
--   人像库里的形象分两种 —— 私有（user_id=某人）和**公共**（user_id=NULL，运营导入，所有人共用）。
--   绑在形象行上，A 绑了「温柔女声」，B 再绑就会把 A 的覆盖掉；
--   而「这个形象我习惯用哪个声音」本质是**每个用户自己的偏好**。
--   所以按 (user_id, portrait_id) 建联合主键，一个形象在不同人眼里可以配不同音色。
--
-- 存 voice_type 而不是 user_voice.id：
--   下游（口播/数字人）提交的就是 voice_type，直接可用；
--   存 id 的话每次都要多一次 join 才能拿到真正下发的值。
--   代价是音色被删后这里会留下一个悬空 ID —— 读取时用「该用户当前可用音色」过滤掉即可。
CREATE TABLE IF NOT EXISTS portrait_voice_bind (
  user_id     VARCHAR(36)  NOT NULL COMMENT '绑定归属用户',
  portrait_id VARCHAR(36)  NOT NULL COMMENT 'portrait_library.id',
  voice_type  VARCHAR(128) NOT NULL COMMENT '绑定的音色 ID（user_voice.voice_type）',
  updated_at  DATETIME     NOT NULL,
  PRIMARY KEY (user_id, portrait_id),
  KEY idx_pvb_portrait (portrait_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
