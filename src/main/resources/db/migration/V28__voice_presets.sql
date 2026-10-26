-- [v236b] 系统音色库
--
-- 背景：此前音色列表在四处硬编码且互不一致 ——
--   · yingju-web VoiceNode.tsx        6 项
--   · yingju-web RenderStudioPage.tsx 6 项（复制的一份）
--   · yingju-web StoryboardManagePage.tsx 9 项（与上面完全不同）
--   · 后端 VoiceService.VOICE_MAP    8 项（不含前端里的「御姐女声/中年男声/低沉男声」等）
-- 结果：用户在分镜管理选「御姐女声」→ 后端映射不到 → 原样透传给 MiniMax → 报错或回落默认音色。
--
-- 本表把音色变成「后台可维护的数据」，前端三处统一改为读接口。
CREATE TABLE IF NOT EXISTS voice_presets (
  id          VARCHAR(36)  NOT NULL COMMENT '主键',
  name        VARCHAR(64)  NOT NULL COMMENT '音色中文名（前端展示；shots.tts_voice 存量值按此名匹配回 voice_id）',
  voice_id    VARCHAR(128) NOT NULL COMMENT '上游 TTS voice_id',
  provider    VARCHAR(32)  NOT NULL DEFAULT 'minimax' COMMENT '渠道：minimax / openai / ...',
  gender      VARCHAR(8)   NULL COMMENT '性别：女 / 男 / 中性',
  age_group   VARCHAR(16)  NULL COMMENT '年龄段：少年 / 青年 / 中年 / 老年',
  description VARCHAR(255) NULL COMMENT '一句话描述（前端下拉里给用户看）',
  sample_url  VARCHAR(512) NULL COMMENT '试听样本音频 URL',
  sort_no     INT          NOT NULL DEFAULT 0 COMMENT '排序，小的在前',
  status      VARCHAR(16)  NOT NULL DEFAULT 'enabled' COMMENT 'enabled / disabled',
  created_at  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
  updated_at  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (id),
  UNIQUE KEY uk_voice_presets_name (name),
  KEY idx_voice_presets_status_sort (status, sort_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='系统音色库（后台维护，用户端只读选择）';

-- 初始数据：严格照抄原 VoiceService.VOICE_MAP 的映射关系，不臆造 voice_id。
-- 前端硬编码里多出来的「御姐女声/中年男声/中年女声/低沉男声/温柔男声/青年女声」
-- 在后端从来没有映射（选了也只会回落默认），故不入库 —— 统一改造后它们自然消失。
INSERT INTO voice_presets (id, name, voice_id, provider, gender, age_group, description, sort_no, status) VALUES
  ('vp-0001', '清亮女声', 'female-chenxixiaoge', 'minimax', '女', '青年', '清亮年轻的女声', 10, 'enabled'),
  ('vp-0002', '温柔女声', 'female-tianmei',      'minimax', '女', '青年', '甜美温柔的女声', 20, 'enabled'),
  ('vp-0003', '御姐音',   'female-yujie',        'minimax', '女', '青年', '成熟知性的御姐音', 30, 'enabled'),
  ('vp-0004', '磁性男声', 'male-qn-qingse',      'minimax', '男', '青年', '青涩磁性男声',   40, 'enabled'),
  ('vp-0005', '沉稳男声', 'male-chengshu',       'minimax', '男', '中年', '沉稳成熟男声',   50, 'enabled'),
  ('vp-0006', '青年男声', 'male-qn-jingying',    'minimax', '男', '青年', '精英青年男声',   60, 'enabled'),
  ('vp-0007', '少年音',   'male-jianxi',         'minimax', '男', '少年', '少年感男声',     70, 'enabled'),
  ('vp-0008', '童声',     'male-jianxi',         'minimax', '中性', '少年', '儿童音色',     80, 'enabled');
