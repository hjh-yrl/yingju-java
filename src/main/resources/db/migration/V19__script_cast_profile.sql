-- [v185-需求：剧本生成并行产出人物角色描述] 工作流新增**第 6 步：角色描绘（cast_profile）**。
--
-- 背景（用户需求原文）：
--   「1、剧本生成的时候，把该剧本的人物角色描述也一起并行生成了，描述需要贴合剧本，
--     这样生成资产的时候才能准确
--    2、需要在你的那个工作流加上这个第六步
--    3、同时要在角色描述这边要加个男主角、女主角的标签，根据剧本设定」
--   步骤命名（用户后续明确）：「第六步的名称就叫角色描绘」。
--
-- 改造实质：
--   ① 剧本生成时**额外并行**跑一步「角色描绘」，产出每个角色的外形/气质描述（可直接当立绘提示词）；
--   ② 该步作为工作流第 6 个阶段落库（enabled=1），后台可停用/换模型/改步骤名；
--   ③ 产物写进已有的 scripts.content.characterDescriptions（角色名 → 描述，v69 老字段，
--      资产侧本来就读它当出图提示词），并新增 characterRoles（角色名 → 男主角/女主角/男配/女配）。
--
-- ⚠️ 命名口径：提示词节点名沿用 prompt_templates 既有的 **0 起编号**（Step0 脑洞重构 … Step4 剧本精修），
--    因此本步的节点名是「Step5 角色描绘」；但它在工作流里的顺序是**第 6 个**阶段（sort_no=6）。
--    任务中心/进度文案一律用「第 6 步」，两处不要互相推导。
--
-- 为什么复用 characterDescriptions 而不是新建字段：
--   AssetService / AssetGenService 出图时已经在读 scripts.content.characterDescriptions[name] 当提示词
--   （v69/v118 就打通了）。复用同一字段 ⇒ 本步产物**无需改资产链路**就能立刻生效。
--
-- 为什么 role 只留四个值：
--   用户只要求「男主角、女主角」两个标签，但「只给两个值」会让配角无处可归；
--   留 男配/女配 兜底，前端只对 男主角/女主角 做高亮标签，其余按普通配角显示。
--
-- ⚠️ 默认 enabled=0（提示词模板停用）：模板只是把「内置文案」搬到后台可见可改；
--    停用状态下调用点用代码内置文案，行为与不建这条记录一致（沿用 V17 的口径）。
-- ⚠️ 幂等：NOT EXISTS 只插不删，不覆盖用户已改内容。

-- 1) 第 6 个阶段定义（sort_no=6 → 排在「剧本精修」之后；per_episode=0 → 整项目调一次）
INSERT INTO script_workflow_stages
  (id, stage_code, stage_name, prompt_node, stage_desc, sort_no, enabled, model_code, per_episode)
SELECT UUID(), 'cast_profile', '角色描绘', 'script_cast_profile',
       '角色描绘：按剧本设定产出每个角色的外形/气质描述 + 男主角/女主角标签，供资产生图直接当提示词（与逐集生成并行）',
       6, 1, NULL, 0
FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM script_workflow_stages WHERE stage_code = 'cast_profile');

-- 2) 第 6 步提示词节点（默认停用，内置文案兜底；启用后由模板接管）
-- ⚠️ 输出走 JSON：后端按 JSON 解析后写 scripts.content.characterDescriptions / characterRoles，
--    name 必须与剧本里的角色名逐字一致，否则资产侧按名字匹配不到（配不上就等于没生成）。
INSERT INTO prompt_templates (id, node, purpose, name, template, enabled, sort_no)
SELECT UUID(), 'script_cast_profile', 'generate', 'Step5 角色描绘',
'你是短剧的角色描绘师。请为下面这部短剧做一份**角色描绘表**，它将直接作为角色立绘与资产出图的提示词。
【项目设定】
一句话概括：{logline}
项目背景/世界观：{background}

【脑洞重构结论】（人物底色必须与此一致）
{brainstorm}

【故事大纲】（含人物关系表，角色名以此为准）
{outline}

【分集规划】（各角色在剧中的戏份与变化）
{beats}

请为剧中**所有有名字的角色**各写一条设定，字段如下：
- name：角色名 —— 必须与大纲/分集规划里出现的名字**逐字一致**，严禁改名、严禁写「男主」「她」这类代称；
- role：本角色在全剧中的定位，**只能取这四个值之一**：男主角 / 女主角 / 男配 / 女配
        （全剧最多一个男主角、最多一个女主角；戏份最重的男女各一位，其余按性别归入男配/女配）；
- gender：男 / 女；
- age：年龄段（如「22-26 岁」），必须与剧情设定相符（学生不能写 40 岁）；
- description：一段 60-120 字的**外形与气质描述**，要能直接当立绘提示词用。必须写清：
        年龄段与身份 / 发型发色 / 五官特征 / 体型 / 服装（款式 + 颜色 + 材质）/ 气质神态 /
        一件标志性物件或特征（用于多张图之间保持人物一致性）。
        必须贴合本剧的时代与题材（古装 / 现代 / 民国 …），写具体的、能画出来的细节。

【硬约束】
- 只写剧中真实出现过的角色，不要凭空添加人物；
- 严禁 AI 套话（「眼神深邃」「气质出众」「命运的齿轮」「复杂的人性」），一律换成可画的细节；
- 每条的 description 都要具体到「同一个人换一张图还能画成同一个人」的程度；
- 主角（男主角/女主角）的描述要更详细，因为他们的资产图会反复复用；
- 严格只返回一个 JSON 对象，禁止任何额外文字或 markdown 代码块标记，结构：{schema}',
0, 10
FROM DUAL WHERE NOT EXISTS (
  SELECT 1 FROM prompt_templates WHERE node = 'script_cast_profile' AND purpose = 'generate');
