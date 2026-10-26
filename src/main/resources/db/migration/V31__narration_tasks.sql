-- [v237] 口播视频生成（项目列表 → 口播视频生成）
--
-- 背景：用户需求 —— 在项目列表「导入视频」左侧新增「口播视频生成」入口。
-- 流程：上传/粘贴源视频（可裁剪）+ 参考图（≤9 张）→ 选 15s / 30s 分段档位
--      → 点「生成提示词」关窗、后台异步跑 → 生成完自动弹窗看结果 → 下一步填项目信息
--      → 按「片段N」拆成 N 个分镜（提示词写 prompt_video，参考图写 ref_images）。
--
-- 为什么单独建表，不复用 script_tasks / asset_generation_tasks：
--   1. `script_tasks.project_id` 是 NOT NULL，而本流程**在项目创建之前**就要跑任务
--      （用户明确：先生成提示词，之后才填项目名称），塞不进去；
--   2. 任务语义不同：本表只承载「提示词生成」这一件事，不需要 episodes/shots 的 total/done 计数。
--
-- 提示词正文来源于 prompt_templates 的两条内置模板（narration_prompt_15 / narration_prompt_30），
-- 后台「提示词模板」页可直接改；本迁移只负责建表和插入初始模板。
CREATE TABLE IF NOT EXISTS narration_tasks (
  id              VARCHAR(36)   NOT NULL COMMENT '主键',
  user_id         VARCHAR(36)   NOT NULL COMMENT '提交用户',
  status          VARCHAR(24)   NOT NULL DEFAULT 'running' COMMENT 'running / done / failed',
  current_step    VARCHAR(64)   NOT NULL DEFAULT '' COMMENT '当前步骤文案（前端进度展示，不弹 toast）',
  segment_seconds INT           NOT NULL DEFAULT 30 COMMENT '分段档位：15 / 30（对应两张模板）',
  source_kind     VARCHAR(16)   NOT NULL DEFAULT 'upload' COMMENT '来源：upload 上传 / link 链接',
  source_url      VARCHAR(1024) NOT NULL DEFAULT '' COMMENT '源视频地址（上传后的对象存储 URL 或解析出的直链）',
  ref_images      JSON          NULL COMMENT '参考图 URL 数组，按上传顺序（最多 9 张，前端编号为图片1-9）',
  result_prompt   LONGTEXT      NULL COMMENT '生成结果全文（含「片段1：」「片段2：」标识，按此拆分镜）',
  fragment_count  INT           NOT NULL DEFAULT 0 COMMENT '解析出的片段数（= 将创建的分镜数）',
  error           TEXT          NULL COMMENT '失败原因（前端内联展示）',
  -- 「下一步」落库后的项目 id：既是结果回填，也是**幂等闸门**
  -- （commit 用 `UPDATE ... WHERE project_id IS NULL` 的 CAS 抢锁，抢到的那个线程才建项目，
  --   否则「点两次下一步」会建出两个项目 + 两份分镜）
  project_id      VARCHAR(36)   NULL COMMENT '落库生成的项目 id（空=尚未落库）',
  created_at      DATETIME(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at      DATETIME(3)   NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  KEY idx_narration_user (user_id, created_at),
  KEY idx_narration_status (status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='口播视频生成任务（后台异步，与项目无关）';

-- ---------------------------------------------------------------------------
-- 两条分段模板（15 秒 / 30 秒）
--
-- 占位符约定（由 NarrationService 注入，单花括号，与 PromptTemplateService.renderCustom 一致）：
--   {segmentSeconds} 分段时长上限（15 / 30）
--   {refCount}       参考图数量
--   {refList}        参考图清单，形如「图片1、图片2、图片3」
--   {videoUrl}       源视频地址（可能为空串）
--
-- ⚠️ 模板正文 = 直接发给大模型的完整提示词，不要在正文里写「请替换 xxx」这类给运营看的说明。
-- ⚠️ 输出格式约定必须是「片段N：」开头 —— 后端按该正则切分镜，改格式会导致分镜数变 1。
-- ---------------------------------------------------------------------------
INSERT INTO prompt_templates (id, node, purpose, name, template, enabled, sort_no)
SELECT UUID(), 'narration_prompt_15', 'generate', '口播提示词·15 秒分段',
'你是短视频口播分镜编剧。请把这次要生成的口播视频拆成若干个片段，每个片段时长不超过 {segmentSeconds} 秒。

本次提供参考图共 {refCount} 张，按上传顺序编号为：{refList}。
写提示词时按顺序一一对应引用（例如「图片1 中的人物」「图片2 中的服装」），同一人物在各片段必须引用同一张图。

输出要求：
1. 严格按下面的格式输出，每个片段以「片段N：」开头（N 从 1 开始连续递增），冒号后面直接跟该片段的提示词正文；不要输出任何其它标题、编号、开场白或解释性文字；
2. 每个片段写一段可直接用于视频生成的完整提示词，包含：画面主体、人物动作、景别、运镜方式、镜头语言、光线与氛围、画面比例要求；
3. 片段之间要有连贯的动作与场景承接，整体像一条完整的口播视频；
4. 每片段提示词控制在 200 字以内，使用中文。', 1, 10;

INSERT INTO prompt_templates (id, node, purpose, name, template, enabled, sort_no)
SELECT UUID(), 'narration_prompt_30', 'generate', '口播提示词·30 秒分段',
'你是短视频口播分镜编剧。请把这次要生成的口播视频拆成若干个片段，每个片段时长不超过 {segmentSeconds} 秒。

本次提供参考图共 {refCount} 张，按上传顺序编号为：{refList}。
写提示词时按顺序一一对应引用（例如「图片1 中的人物」「图片2 中的服装」），同一人物在各片段必须引用同一张图。

输出要求：
1. 严格按下面的格式输出，每个片段以「片段N：」开头（N 从 1 开始连续递增），冒号后面直接跟该片段的提示词正文；不要输出任何其它标题、编号、开场白或解释性文字；
2. 每个片段写一段可直接用于视频生成的完整提示词，包含：画面主体、人物动作、景别、运镜方式、镜头语言、光线与氛围、画面比例要求；
3. 30 秒片段信息量更大，允许在一个片段内包含起承转合的完整叙事；
4. 片段之间要有连贯的动作与场景承接，整体像一条完整的口播视频；
5. 每片段提示词控制在 320 字以内，使用中文。', 1, 20;
