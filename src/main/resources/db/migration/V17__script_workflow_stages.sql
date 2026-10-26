-- [v184-剧本五阶段工作流] 《爆款短剧 AI 编剧五阶段工作流》接入剧本生成。
--
-- 背景（用户需求原文）：
--   「我就想全部引用我刚才复制的那个技能，然后结合我们系统的真实情况，做一个后台可配置化工作流，
--     不需要画布那些，这样做出来的东西效果才会好啊」
--
-- 改造实质：剧本生成从「一次 LLM 调用出全部集」变成「五步串行、每步独立 LLM 调用」：
--   Step0 脑洞重构（定基调）→ Step1 故事大纲（搭骨架）→ Step2 分集规划（切集）
--   → Step3 单集初稿（填血肉，逐集）→ Step4 剧本精修（除冗余，逐集）
--
-- 本迁移建两张「逻辑表」：
--   1) script_workflow_stages —— 阶段清单（顺序/开关/步骤名/挂哪个模型/是否按集循环）。
--      ⚠️ 这张表同时是**总开关**：全部 enabled=0 或表为空时，后端自动回退旧的「单次调用生成剧本」，
--         行为与改造前 100% 一致（这是本次大改动的天然回退入口，运维可随时切回）。
--   2) 4 个新提示词节点，继续落在 prompt_templates（**不内联**，避免同一份提示词存两处对不上）：
--      script_brainstorm / script_outline / script_beat_sheet / script_draft / script_polish
--
-- ⚠️ 默认 enabled=0（停用）：模板只是把「内置文案」搬到后台可见可改；
--    停用状态下调用点用内置文案，行为与改造前一致。管理员编辑并启用后该节点由模板接管。
-- ⚠️ 计费不改配置：五阶段全走 billing_configs.node_id='script'（1.2x），
--    「按 token 实收」由五阶段各自真实 token 累加自然实现（约等于改造前的 2 倍）。
-- ⚠️ 幂等：NOT EXISTS 只插不删，不覆盖用户已改内容。

-- 0) 单飞闸门表：同一项目同一时刻只允许一个剧本生成任务在跑。
--
-- 为什么必须用表而不是内存 Map / 先读后判：
--   ① 「入口守卫 + 长耗时调用」= 并发必穿透（先读后判在并发下两个请求都读到「没有」→ 都放行）；
--   ② 进程内 Map 是**进程级**的，同机双实例会被穿透（第二个实例自己的 Map 里没这个 key → 放行）。
--   用 project_id 做主键，靠 INSERT 的唯一约束抢占：**抢不到就说明已有任务在跑**，天然原子、零猜测。
--   五阶段是异步长任务（10 集约 6 分钟），用户连点两次提交就是双倍扣费 + 重复落库，必须拦住。
CREATE TABLE IF NOT EXISTS script_gen_locks (
  project_id VARCHAR(36)  NOT NULL COMMENT '项目 id（锁主体：一个项目同时只能有一个剧本生成在跑）',
  task_id    VARCHAR(36)  DEFAULT NULL COMMENT '持有锁的任务 id（便于排查是谁占着）',
  user_id    VARCHAR(36)  DEFAULT NULL COMMENT '发起人',
  created_at DATETIME     DEFAULT NULL COMMENT '抢锁时间',
  PRIMARY KEY (project_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='[v184] 剧本生成单飞闸门（INSERT 抢占/跑完释放）';

-- 1) 阶段清单表
CREATE TABLE IF NOT EXISTS script_workflow_stages (
  id           VARCHAR(36)  NOT NULL COMMENT '主键 uuid',
  stage_code   VARCHAR(32)  NOT NULL COMMENT '阶段编码 brainstorm/outline/beat_sheet/draft/polish',
  stage_name   VARCHAR(64)  NOT NULL COMMENT '后台显示的步骤名（可改）',
  prompt_node  VARCHAR(32)  NOT NULL COMMENT '对应 prompt_templates.node（可改，但要与占位符契约一致）',
  stage_desc   VARCHAR(255) DEFAULT NULL COMMENT '一句话说明（后台列表副标题）',
  sort_no      INT          NOT NULL DEFAULT 0 COMMENT '执行顺序，升序',
  enabled      TINYINT      NOT NULL DEFAULT 1 COMMENT '1=启用 0=跳过该步',
  model_code   VARCHAR(64)  DEFAULT NULL COMMENT '该步指定模型 code；空=跟随 script 节点默认',
  per_episode  TINYINT      NOT NULL DEFAULT 0 COMMENT '1=按集循环调用（Step3/Step4），0=整项目一次',
  created_at   DATETIME     DEFAULT NULL,
  updated_at   DATETIME     DEFAULT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_stage_code (stage_code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='[v184] 剧本生成五阶段工作流配置（全部停用=回退旧单次调用）';

-- 2) 五个阶段默认定义（enabled=1：本次改造默认启用五阶段）
INSERT INTO script_workflow_stages
  (id, stage_code, stage_name, prompt_node, stage_desc, sort_no, enabled, model_code, per_episode)
SELECT UUID(), 'brainstorm', '脑洞重构', 'script_brainstorm',
       '定基调：把原始脑洞重构为核心概念 + 3 个差异化走向，回写项目一句话概括与背景', 1, 1, NULL, 0
FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM script_workflow_stages WHERE stage_code = 'brainstorm');

INSERT INTO script_workflow_stages
  (id, stage_code, stage_name, prompt_node, stage_desc, sort_no, enabled, model_code, per_episode)
SELECT UUID(), 'outline', '故事大纲', 'script_outline',
       '搭骨架：产出四幕结构大纲与钩子链，写入剧本快照 outline', 2, 1, NULL, 0
FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM script_workflow_stages WHERE stage_code = 'outline');

INSERT INTO script_workflow_stages
  (id, stage_code, stage_name, prompt_node, stage_desc, sort_no, enabled, model_code, per_episode)
SELECT UUID(), 'beat_sheet', '分集规划', 'script_beat_sheet',
       '切集：每集情绪走势 + 悬念钩子，写入剧集核心冲突与剧集定位', 3, 1, NULL, 0
FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM script_workflow_stages WHERE stage_code = 'beat_sheet');

INSERT INTO script_workflow_stages
  (id, stage_code, stage_name, prompt_node, stage_desc, sort_no, enabled, model_code, per_episode)
SELECT UUID(), 'draft', '单集初稿', 'script_draft',
       '填血肉：按分集规划逐集写分镜拍摄脚本，写入幕内容（按集循环）', 4, 1, NULL, 1
FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM script_workflow_stages WHERE stage_code = 'draft');

INSERT INTO script_workflow_stages
  (id, stage_code, stage_name, prompt_node, stage_desc, sort_no, enabled, model_code, per_episode)
SELECT UUID(), 'polish', '剧本精修', 'script_polish',
       '剧本医生：删冗余、修 OOC、补钩子，产出分场摘要/场末状态/拍摄提示/对白整理（按集循环）', 5, 1, NULL, 1
FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM script_workflow_stages WHERE stage_code = 'polish');

-- 3) 五个提示词节点（默认停用，内置文案兜底；启用后由模板接管）

-- Step0 脑洞重构
-- ⚠️ 输出走 JSON：方案里 Step0 的「3 个走向二选一」在系统里**没有人工拍板入口**
--    （任务中心子任务行是纯展示、无按钮），因此按用户决策走「全自动」——
--    模型给出 3 个走向并自己标出 recommended，后端取推荐的那个落库。
INSERT INTO prompt_templates (id, node, purpose, name, template, enabled, sort_no)
SELECT UUID(), 'script_brainstorm', 'generate', 'Step0 脑洞重构',
'你是资深短剧策划，擅长把一句平淡的脑洞重构为有爆款潜力的故事内核。
【原始脑洞】
一句话概括：{logline}
项目背景/世界观：{background}

请做三件事：
1. 把上面的脑洞重构成一个更有张力的核心概念（谁、在什么处境、想要什么、被什么阻挡），用一句话说清；
2. 给出 3 个**差异化明显**的故事走向（不是同一走向的三种说法），每个走向含：走向名 / 核心冲突 / 差异化看点 / 受众情绪；并从这 3 个里挑出**最有爆款潜力**的一个，把它的走向名原样填进 recommended；
3. 总结主题内核（这个故事最终要表达什么，一句话）+ 主角的核心欲望 + 主角的最大恐惧。

【硬约束】
- 面向竖屏短剧：前 3 秒必须有钩子，人物关系要简单清晰，冲突要能在对白里直接演出来；
- 不要写成散文或文学评论，不要出现「探讨」「展现」「折射」这类抽象表述；
- 严禁 AI 套话（「复杂的人性」「命运的齿轮」「时代的洪流」等），写具体的、能拍出来的东西；
- 严格只返回一个 JSON 对象，禁止任何额外文字或 markdown 代码块标记，结构：{schema}',
0, 10
FROM DUAL WHERE NOT EXISTS (
  SELECT 1 FROM prompt_templates WHERE node = 'script_brainstorm' AND purpose = 'generate');

-- Step1 故事大纲
INSERT INTO prompt_templates (id, node, purpose, name, template, enabled, sort_no)
SELECT UUID(), 'script_outline', 'generate', 'Step1 故事大纲',
'你是资深短剧编剧。请为这部竖屏短剧写一份完整的故事大纲。
【项目设定】
一句话概括：{logline}
项目背景/世界观：{background}

【脑洞重构结论】（必须以此为准）
{brainstorm}

大纲要求（按四幕结构，共 {total} 集）：
- 第一幕（建置）：主角处境、核心关系、第一个钩子 —— 约占前 1/4 集数；
- 第二幕（升级）：压力层层加码、新变量不断进入、关系发生变化；
- 第三幕（至暗）：最大危机爆发，主角失去最重要的东西，跌到最低点；
- 第四幕（高潮与收束）：绝地反击、真相揭晓、情感落点与尾钩。
每幕都要写清：这一幕的目标、主要事件链、人物关系变化、以及幕末的大钩子。

另外必须给出：
1. **钩子链**：把全剧串成一串「悬念 → 揭晓 → 新悬念」，逐条列出（至少 {total} 条，对应每一集）；
2. **人物关系表**：主要角色（3-6 人）的姓名、身份、与主角的关系、各自想要什么、会怎么阻碍主角；
3. **情绪曲线**：从第 1 集到第 {total} 集，观众情绪怎么起伏（哪几集是爽点、哪几集是虐点、最高潮在第几集）。

【硬约束】
- 冲突驱动：每一环都必须是「人 vs 人 / 人 vs 自我 / 人 vs 处境」的具体冲突，不要写抽象主题；
- 严禁「从此他们过上了幸福的生活」式收尾，最后一集必须留尾钩；
- 篇幅 1500-3000 字，中文，条理清晰，只输出大纲本身，禁止 markdown 代码块。',
0, 10
FROM DUAL WHERE NOT EXISTS (
  SELECT 1 FROM prompt_templates WHERE node = 'script_outline' AND purpose = 'generate');

-- Step2 分集规划
-- ⚠️ 输出格式必须与后端 parseScriptJson 契约对齐（后端按 JSON 解析，不是按竖线切表）。
--    额外字段 emotion（情绪走势）/ function（本集功能）/ hook（悬念钩子）由后端分别落
--    episodes.positioning / core_conflict / logline，并整份存进 scripts.content.beatSheet 供 Step3 取用。
INSERT INTO prompt_templates (id, node, purpose, name, template, enabled, sort_no)
SELECT UUID(), 'script_beat_sheet', 'generate', 'Step2 分集规划',
'你是短剧分集策划。请把下面的故事大纲切成 {total} 集，做成分集规划表（beat sheet）。
【项目设定】
一句话概括：{logline}
项目背景/世界观：{background}

【故事大纲】
{outline}

对每一集，给出这五个字段：
- title：集标题，8-14 字，要有画面感（如「夜谈无字碑」「手环投影反杀」），严禁「第3集」「测试项目123启动」这类序号/项目名拼接；
- emotion：本集主导情绪走势，用「压抑→小爽」这种箭头写法，标明情绪从哪里到哪里；
- hook：本集结尾留给下一集的具体悬念 —— 必须是一个**能拍出来的信息或事件**（如「她在无字碑下看到自己名字」），不要写抽象情绪；
- coreConflict：本集最重要的一组对抗，必须写清「谁 vs 谁、争什么」（如「林测 vs 张易之：争女皇对谁的信任」）；
- intro：一句话剧情简介（这一集发生了什么，供列表展示用）。

【硬约束】
- 情绪走势要有整体节奏：不能连续多集都是同一情绪，爽点之间必须夹压抑，最高潮放在第 {total} 集附近；
- 每条 hook 都不许重复套路（不要反复用「突然接到一个电话」这类）；推进必须带入新变量（新角色、新信息、新压力）；
- coreConflict 要具体到能直接演出来，禁止「展现人物成长」「探讨人性」这类抽象表述；
- 严格只返回一个 JSON 对象，禁止任何额外文字或 markdown 代码块标记，结构：{schema}
- 必须恰好生成 {total} 集，episodeNo 从 1 到 {total} 连续，不得多不得少。',
0, 10
FROM DUAL WHERE NOT EXISTS (
  SELECT 1 FROM prompt_templates WHERE node = 'script_beat_sheet' AND purpose = 'generate');

-- Step3 单集初稿
-- ⚠️⚠️ 格式契约（下游分镜程序依赖，写错会把分镜搞坏）：
--   下游 ShotLensService.parseScriptLines 把 scene.content 拆成 旁白/对白/动作 三类，
--   判定规则：① 以「角色名：台词」开头（冒号前后无标点且冒号位置 ≤12）→ 对白；
--             ② 以「【旁白】」开头 → 旁白；
--             ③ 其余 → 动作（送去画面，不配音）。
--   ⇒ 动作行若写成「△ [特写]：他推开门」，**冒号会让它被判成对白** → 动作描写被拿去配音、分镜全乱。
--      必须写成「△ [特写] 他推开门」（镜头标注后不写冒号），才会落到 ③ 动作。
--   ⇒ 角色名后必须是冒号（用全角「：」），否则不会被识别为对白。
INSERT INTO prompt_templates (id, node, purpose, name, template, enabled, sort_no)
SELECT UUID(), 'script_draft', 'generate', 'Step3 单集初稿',
'你是竖屏短剧编剧。请写第 {episodeNo} 集的**完整分镜拍摄脚本初稿**。
【项目设定】
一句话概括：{logline}
项目背景/世界观：{background}

【全剧大纲摘要】
{outline}

【本集规划】（必须严格按此展开，不得改剧情走向）
{episodePlan}

【人物关系】
{characters}

每一幕都要写成：一行场景标注 + 若干行内容，内容行只有两种写法：

写法 A（对白）：角色名：台词
    · 角色名后面必须是冒号，且角色名与人物关系表里的名字完全一致，严禁写「某人」「她」；
    · 正确：林测：我不是来篡改历史的
    · 错误：林测 我不是来篡改历史的（缺冒号 → 会被当成动作，不配音）

写法 B（动作/画面）：△ [镜头标注] 内容
    · **镜头标注的方括号后不要写冒号**，直接跟内容；
    · 正确：△ [特写] 他攥紧的拳头微微发抖
    · 错误：△ [特写]：他攥紧的拳头微微发抖（方括号后的冒号会让这一行被误判成对白）
    · 镜头标注用：特写 / 近景 / 中景 / 全景 / 俯拍 / 跟拍 / 推镜 等

【硬约束】
- 本集 {sceneCount} 幕（3-5 幕），每幕都要有：明确的场景地点与时段、至少一行动作推进、至少一句有信息量的对白；
- 对白要有性格：每个角色的用词、句长、口头禅必须能区分开，严禁全角色一个腔调；
- 每一幕结尾都要留一个小的悬置感，最后一幕结尾必须把本集规划里的悬念钩子演出来；
- 严禁 AI 套话：「他微笑着说」「她眼中闪过一丝复杂」「空气中弥漫着」「时间仿佛静止了」这类一律不许出现 —— 要写具体动作、具体物件、具体的话；
- 每幕 300-600 字，中文，只输出剧本本身，禁止 markdown 代码块、禁止任何解释。',
0, 10
FROM DUAL WHERE NOT EXISTS (
  SELECT 1 FROM prompt_templates WHERE node = 'script_draft' AND purpose = 'generate');

-- Step4 剧本精修
-- ⚠️ 输出走 JSON（与 Step3 同契约 + 额外四个精修产物字段）。
--    精修后的正文仍然必须遵守 Step3 的两种行写法（对白带冒号 / 动作行镜头标注后不带冒号）——
--    这里特别强调「△ [特写] 内容」不许带冒号，因为模型很容易顺手补个冒号把动作行变成对白。
INSERT INTO prompt_templates (id, node, purpose, name, template, enabled, sort_no)
SELECT UUID(), 'script_polish', 'generate', 'Step4 剧本精修',
'你是剧本医生，职责是给初稿做**外科手术式的精修**，不是重写。
【项目设定】
一句话概括：{logline}
项目背景/世界观：{background}

【本集规划】（剧情走向不得改动）
{episodePlan}

【待精修的本集初稿】
{draft}

请先在心里完成这几件事，再按下方 JSON 结构返回结果：
- 删掉所有冗余：重复的信息、可删的过场、不推进剧情的描写；
- 修掉 OOC：任何与角色性格/动机不符的言行，改成符合他的说法；
- 强化钩子：把本集结尾的悬念改得更狠、更具体；
- 把苍白的地方换成具体动作或具体物件，删掉一切 AI 套话。

⚠️ 精修后的正文（content）必须保持与初稿完全一致的格式，**尤其注意**：
- 对白行写「角色名：台词」（角色名后必须有冒号）；
- 动作行写「△ [镜头标注] 内容」—— **方括号后不要写冒号**，否则会被下游程序误判成对白。

JSON 结构（严格只返回这个对象，字段名与层级不能改）：
{schema}

【硬约束】
- 剧情走向、幕数一律不得改动，你只做「除冗余 / 修 OOC / 补钩子 / 换具体」；
- summary 每幕一句，写这一幕实际发生了什么（信息推进），不要复述画面；
- dialogues 只列本集推动剧情的关键对白（5-10 条），格式「角色名：台词」；
- 中文，禁止 markdown 代码块、禁止解释你改了什么（改动点直接体现在成品里）。',
0, 10
FROM DUAL WHERE NOT EXISTS (
  SELECT 1 FROM prompt_templates WHERE node = 'script_polish' AND purpose = 'generate');
