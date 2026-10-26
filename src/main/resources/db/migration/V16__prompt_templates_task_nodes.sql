-- [v174-需求9] 把系统里所有「任务级提示词」提取到后台「任务提示词管理」。
--
-- 背景：此前后台只能配「资产图像提示词」（asset_character / asset_location / asset_prop / image），
-- 而真正决定内容质量的这些提示词（剧本 / 分镜 / 镜头 / 视频拆解理解 / 提示词提取与优化 / 风格层 /
-- 资产提示词提取）全部硬编码在 Java 里，后台完全改不到。
--
-- 本迁移为每个任务级提示词插入一条 generate 模板（幂等：NOT EXISTS 只插不删，不覆盖用户已改的内容）。
-- 占位符形如 {script} / {count}，具体可用哪些见每条模板正文里出现的那几个
-- （Java 侧调用点通过 PromptTemplateService.renderCustom(node, vars) 注入）。
--
-- ⚠️ 默认 enabled=0（**停用**）：模板只是「把现有内置文案搬到后台可见可改」，
--    停用状态下调用点使用内置文案，行为与改造前 100% 一致。
--    管理员在后台按需编辑并「启用」后，该节点即由模板接管（效果以模板内容为准）。
-- ⚠️ video_reverse 的 JSON 结构不要改字段名 —— 它与后端解析代码（parseVisionOutput）是契约关系，
--    改字段名会导致拆解结果静默丢字段。

-- 1) 资产提示词提取（自动生成资产时的 LLM 富化指令）
INSERT INTO prompt_templates (id, node, purpose, name, template, enabled, sort_no)
SELECT UUID(), 'asset_extract', 'generate', '资产提示词提取指令',
'你是AI图像提示词专家。根据以下剧本内容，为每个角色、场景、道具生成中文图像提示词。
硬性要求：每条提示词中的人物年龄/身份/职业/服饰、场景的时代与地域、道具的形制材质，都必须与下方【剧本设定】及该资产的【出场片段】一致 —— 宁可写得朴素，也不要给出与剧本世界观无关的通用形象。
要求：严格按照下方每类资产的「输出格式模板」组织内容，把模板里每一个字段都填上该资产在剧本中的实际特征值（字段名与顺序一个都不能少、不能改），贴合剧情。只输出JSON，禁止解释。
（本次待生成：角色 {characters}；场景 {scenes}；道具 {props}）',
0, 10
FROM DUAL WHERE NOT EXISTS (
  SELECT 1 FROM prompt_templates WHERE node = 'asset_extract' AND purpose = 'generate');

-- 2) 剧本生成（大纲 / 续写）
INSERT INTO prompt_templates (id, node, purpose, name, template, enabled, sort_no)
SELECT UUID(), 'script_generate', 'generate', '剧本生成',
'你是专业短剧编剧。{taskDesc}
{background}{taskTail}',
0, 10
FROM DUAL WHERE NOT EXISTS (
  SELECT 1 FROM prompt_templates WHERE node = 'script_generate' AND purpose = 'generate');

-- 3) 角色小传
INSERT INTO prompt_templates (id, node, purpose, name, template, enabled, sort_no)
SELECT UUID(), 'script_character', 'generate', '角色小传',
'你是专业短剧编剧。请通读下面的剧本全文，为角色「{character}」撰写一段合适的角色描述（人物小传）。
要求：
- 结合该角色在剧情中的实际表现（出场场景、台词、行为、冲突），提炼其性格、背景、动机、关系与命运走向；
- 同时给出适合 AI 图像模型的立绘提示词（外形特征、年龄、发型、服装、气质、风格基调）；
- 150 字以内，中文，条理清晰，先人物小传后图像提示词；
- 只输出角色描述本身，禁止解释、禁止 markdown 代码块、禁止引号包裹。

剧本全文：
{script}',
0, 10
FROM DUAL WHERE NOT EXISTS (
  SELECT 1 FROM prompt_templates WHERE node = 'script_character' AND purpose = 'generate');

-- 4) 剧集重写
INSERT INTO prompt_templates (id, node, purpose, name, template, enabled, sort_no)
SELECT UUID(), 'script_rewrite', 'generate', '剧集重写',
'你是专业短剧编剧。这是一部竖屏短剧，现在需要【重写】第 {episodeNo} 集{episodeTitlePart}。
{background}{context}要求：
- 保持人物关系、世界观、核心冲突与前后剧情一致，只重写第 {episodeNo} 集；
- 换个角度或更强的冲突重新演绎这一集，不要与相邻集内容重复；
- 严格只返回一个 JSON 对象，禁止任何额外文字或 markdown 代码块标记，结构：{schema}；
- 必须恰好生成 1 集（episodeNo 为 {episodeNo}），3-5 幕。',
0, 10
FROM DUAL WHERE NOT EXISTS (
  SELECT 1 FROM prompt_templates WHERE node = 'script_rewrite' AND purpose = 'generate');

-- 5) 分镜生成（剧本 → 分镜）
INSERT INTO prompt_templates (id, node, purpose, name, template, enabled, sort_no)
SELECT UUID(), 'storyboard', 'generate', '分镜生成',
'你是专业短剧分镜师。请将以下剧集内容拆分为分镜脚本（逐镜头）。
剧集：《{episodeTitle}》
场景内容：
{sceneCtx}

参数要求：
- 分镜数由「对白句数」决定（每分镜 3-4 句），不按总时长反算（共 {sceneCount} 幕，逐幕分配，不要每幕都用同一个数量）
- 每个分镜时长目标 {shotAvg} 秒、最大 {shotMax} 秒
- 每个镜头时长目标 {lensAvg} 秒、最大 {lensMax} 秒（durationSec 取 0.5 的倍数，不超 {lensMax}）
{countHint}- title 必须是语义化的画面标题（如「林深闯入密室」「镜墟拒绝指令」），严禁「全景·固定」「镜头1」这类机位/序号拼接
- 剧本里每一行「【旁白】…」和每一行「角色：台词」都必须分派到某个分镜，一条都不许遗漏、不许改写或缩写
  · 对白 + 旁白统一写入 dialogue，以换行分隔。角色台词保留原格式，旁白加（旁白）前缀
- 对白按语速 {dialogueSpeed}x 控制长度（每分镜对白不超过 {dialogueMaxChars} 字）
{extraPromptPart}- 每镜头标注出场角色的起始状态(startCharacterState)与终止状态(endCharacterState)，格式如「林晚晚：平静→愤怒」或空串

严格只返回一个 JSON 对象，禁止任何额外文字或 markdown 代码块标记，结构：
{"shots":[{"title":"语义化画面标题","shotSize":"景别","cameraMovement":"运镜","visualDescription":"画面描述","motionDescription":"运动描述","characterAction":"人物动作","dialogue":"角色：台词（旁白用（旁白）前缀）","durationSec":2.0,"startCharacterState":"角色起始状态","endCharacterState":"角色终止状态"}]}',
0, 10
FROM DUAL WHERE NOT EXISTS (
  SELECT 1 FROM prompt_templates WHERE node = 'storyboard' AND purpose = 'generate');

-- 6) 分镜镜头生成（分镜 → 镜头）
INSERT INTO prompt_templates (id, node, purpose, name, template, enabled, sort_no)
SELECT UUID(), 'lens_generate', 'generate', '分镜镜头生成',
'你是专业短剧摄影指导。请把这一个分镜拆解成 {count} 个镜头（机位/运镜层面的拆分）。

本分镜对应的剧本原文（唯一内容来源，镜头的动作/对白/旁白必须严格取自这里）：
{segment}

当前分镜已有信息（与上段剧本同源，可参考对齐）
分镜标题：{shotTitle}
景别：{shotSize}
运镜：{cameraMovement}
画面描述：{visualDescription}
运动描述：{motionDescription}
人物动作：{characterAction}
原文对白（含旁白）：{dialogue}

核心要求
- 镜头总数必须为 {count} 个
- 各镜头时长之和约 {shotDuration} 秒；单镜目标 {lensAvg} 秒、最大 {lensMax} 秒（durationSec 取 0.5 的倍数）
- 机位/景别要有变化与节奏，不要每个镜头都一样
- title 必须是语义化的画面标题，严禁「全景·固定」「镜头1」这类机位/序号拼接
- 只允许使用上面「本分镜对应的剧本原文」里的内容，严禁引入该片段之外的情节、人物、场景或台词
- 剧本原文中的每一条对白与每一条旁白都必须分派到某个镜头，一条都不许遗漏、不许改写、不许缩写
- 同一条台词（含同一句旁白）只能出现在一个镜头的 originalDialogue 里，严禁在多个镜头重复出现
  · 镜头数与台词条数不相等时：没有台词的镜头 originalDialogue 必须留空字符串 ""
- 景别必须克制且服务于叙事：对话/陈述类镜头优先用 中景 / 中近景 / 近景；特写配额 = {closeUpQuota} 个
- 禁止把「特写」当成默认景别；禁止连续两个镜头用同一个景别
- 【导演表】以下字段必须严格从给定值域中选取，禁止自创、禁止加修饰词
- 每个镜头的字段都要填写完整，禁止留空串：title / shotSize / cameraPosition / cameraMovement / mood / cameraDescription / characterAction / axis / beat / soundDesign
{extraPart}
严格只返回一个 JSON 对象，禁止任何额外文字或 markdown 代码块标记，结构：
{"lenses":[{"title":"语义化画面标题","shotSize":"景别","cameraPosition":"机位角度","cameraMovement":"运镜类型","mood":"镜头情绪","cameraDescription":"运镜描述","characterAction":"人物动作","originalDialogue":"角色：台词（有旁白时加 （旁白）内容）","durationSec":3.0,"axis":"LR或RL或-","beat":"节拍","soundDesign":"声音设计"}]}
{fixHintPart}',
0, 10
FROM DUAL WHERE NOT EXISTS (
  SELECT 1 FROM prompt_templates WHERE node = 'lens_generate' AND purpose = 'generate');

-- 7) 视频拆解：视觉理解指令
INSERT INTO prompt_templates (id, node, purpose, name, template, enabled, sort_no)
SELECT UUID(), 'video_reverse', 'generate', '视频拆解视觉理解指令',
'{head}【平台元数据】
标题: {title}
作者: {author}
时长: {durationMs} 毫秒

请完成三件事，并只输出一个 JSON 对象（不要 markdown 代码块、不要任何解释文字）：

1. 判断视频形态：是「剧情短剧 / 单镜头展示 / 口播讲解 / 其他」，是否有对白或旁白。
{structRule}{timingRule}4. 反推提示词：为每条条目写可直接用于文生视频的中文提示词；为出现的人物/场地/道具写可直接用于文生图的中文提示词。

关于对白/旁白：只填你确实听到的内容；你若无法获取音轨，就把 has_dialogue/has_narration 置 false 且 dialogue/narration 留空，绝对不要根据画面猜测或编造台词。

严格按此 JSON 结构输出：
{
  "video_type": "剧情短剧|单镜头展示|口播讲解|其他",
  "has_dialogue": false,
  "has_narration": false,
  "summary": "一句话概括这条视频在讲什么",
  "visual_style": "整体画面风格",
  "script": {
    "title": "标题",
    "logline": "一句话故事梗概",
    "episodes": [
      {"episodeNo": 1, "title": "集标题", "scenes": [
        {"sceneNo": "1", "title": "幕标题", "content": "这一幕发生了什么（含动作/对白/旁白，供后续拆分镜）",
          "characters": ["出场人物名"], "props": ["出现道具名"],
          "dayNight": "day|night", "indoorOutdoor": "indoor|outdoor"}}
      ]}
    ]
  },
  "shots": [
    {"shotNo": 1, "sceneNo": "1", "groupNo": 1, "startSec": 0, "durationSec": 5,
      "title": "语义化标题（禁止用机位/序号拼凑）",
      "shotSize": "远景|全景|中景|近景|特写",
      "cameraAngle": "平视|俯视|仰视|侧面|斜侧",
      "cameraMovement": "固定|推|拉|摇|移|跟|升降|环绕",
      "visualDescription": "这个条目画面里发生了什么",
      "motionDescription": "画面内主体的运动",
      "characterAction": "人物动作",
      "promptImage": "该条关键帧的文生图提示词",
      "promptVideo": "可直接用于文生视频的中文提示词，含主体动作、场景、光线、镜头、风格、画质",
      "dialogue": "对白原文，没有则为空字符串",
      "narration": "旁白原文，没有则为空字符串"}
  ],
  "assets": [
    {"kind": "character|location|prop", "name": "名称",
      "description": "外观与特征的详细描述（供后续生成资产图使用，50-120字）",
      "promptImage": "可直接用于文生图的中文提示词"}
  ]
}',
0, 10
FROM DUAL WHERE NOT EXISTS (
  SELECT 1 FROM prompt_templates WHERE node = 'video_reverse' AND purpose = 'generate');

-- 8) 提示词提取骨架（分镜视频提示词的固定结构）
INSERT INTO prompt_templates (id, node, purpose, name, template, enabled, sort_no)
SELECT UUID(), 'prompt_expand', 'generate', '提示词提取骨架（默认停用）',
'{dialectRules}你是资深短视频导演和 AI 视频提示词专家。请按以下固定模板结构把分镜信息整理成一条完整的视频生成提示词。
要求：
- 严格保留模板骨架与章节标题（【主体与参考定义】【一致性约束】【镜头阶段】【风格层】），不得删改结构
- 【主体与参考定义】按给出的参考图条目逐行保留，不得增删 @Image 编号
- 【一致性约束】逐条保留
- 【镜头阶段】逐镜保留 时间/景别/运镜方式/轴线/节拍/声音设计/人物位置/画面内容与表达/台词或旁白，可以润色文案但不得删改镜头数量与时间
- 【镜头阶段】每个镜头必须保留「时间：」行且数值与下方模板给出的完全一致，禁止省略或改写时间
- 【镜头阶段】中标注「（待补充）」的字段，必须根据上下文、角色关系和场景合理补全为具体内容，不得留空或照抄「（待补充）」
- 已有内容的字段（非「待补充」）保持原样，只做格式整理
- 【风格层】保留全部文字
- 【最高优先级】镜头数量只能以下方模板「【镜头阶段】」里给出的为准，不得参考「当前提示词」里的镜头数量
- 「当前提示词」仅用于参考文风与措辞，其中与下方模板冲突的内容一律以下方模板为唯一依据
- 只输出整理后的提示词本身，禁止解释、禁止 markdown 代码块、禁止引号包裹

分镜信息：
镜头标题：{shotTitle}
画面描述：{visualDescription}
运动描述：{motionDescription}
角色动作：{characterAction}
对白：{dialogue}
当前提示词（仅参考文风措辞；镜头数量与时间轴以下方模板为准，冲突时忽略此处）：{currentPrompt}

===== 请按此结构输出 =====
【主体与参考定义】
{refBlock}
【一致性约束】
- 风格一致
- 角色一致
- 光照统一
- 环境逻辑一致
- 保持180度轴线一致

【镜头阶段】
{lensBlock}
【风格层】
{styleBlock}',
0, 10
FROM DUAL WHERE NOT EXISTS (
  SELECT 1 FROM prompt_templates WHERE node = 'prompt_expand' AND purpose = 'generate');

-- 9) 提示词优化
INSERT INTO prompt_templates (id, node, purpose, name, template, enabled, sort_no)
SELECT UUID(), 'prompt_optimize', 'generate', '提示词优化（默认停用）',
'{dialectRules}你是一个视频提示词优化专家。请根据以下信息优化当前的视频生成提示词。

【项目视觉风格】
{style}

【参考图信息】
{refSummary}

【当前提示词】
{current}

【优化方向】
{direction}

{lensBlock}{lensRules}',
0, 10
FROM DUAL WHERE NOT EXISTS (
  SELECT 1 FROM prompt_templates WHERE node = 'prompt_optimize' AND purpose = 'generate');

-- 10) 画面风格层（兜底风格 + 固定尾段）
INSERT INTO prompt_templates (id, node, purpose, name, template, enabled, sort_no)
SELECT UUID(), 'style_layer', 'generate', '画面风格层（默认停用）',
'{style}，禁止生成 字幕、文字、logo、水印、UI、背景音乐。表演以自然低频微变化为主并允许停顿，避免机械抖动、模板化重复与明显卡顿。禁止增加、丢弃镜头,时长超出最大值时，可以合理压缩每个镜头的时长。',
0, 10
FROM DUAL WHERE NOT EXISTS (
  SELECT 1 FROM prompt_templates WHERE node = 'style_layer' AND purpose = 'generate');
