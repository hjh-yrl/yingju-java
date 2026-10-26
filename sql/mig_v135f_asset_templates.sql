-- [v135f] 资产提示词模板修正（用户实测反馈两项）
--   ① 生成图左上角「第二行英文」实际是中文——根因：英文名（assets.name_en）为空时，
--      模板把中文名填进了英文位（代码侧 enNameOf/enNameFallback 曾回退中文名）。
--      修正：代码侧不再回退中文（留空），模板侧 instruct 图像模型"为空则自行翻译标准英文，禁止抄中文"。
--   ② 场地/道具资产图中出现人物等杂物 → 加"无人"硬性约束 + negatives 默认值。
--   角色模板同样补英文名翻译指令（角色图上同样出现第二行中文）。
-- 幂等：按 node + purpose 定位已有行做 UPDATE，不动 name/enabled/sort_no（后台可能已手工调整）。
-- 注意：本脚本只更新**已存在**的模板行；全新库请先跑 mig_v78 + mig_v79 建种子，再跑本脚本。

-- 1) 角色：generate
UPDATE prompt_templates SET template = '{kind}：{content}{style}

请在图像左上角放置两行角色名称文字：第一行中文「{name}」，第二行英文「{enName}」（若上方英文名为空，请将该名称翻译成标准英文填在第二行，**禁止把中文原名抄到第二行**）；中文字号较大，英文字号为中文约80%，两行文字清晰可读。

生成人物不同角度的多个视图，从左至右依次为正面全身站姿、正面头部特写、侧面向全身站姿、背面全身站姿视图，纯白色背景。

比例协调，站姿标准笔直，全身像，身体结构对称，无透视变形，纯白背景，无阴影无杂物。'
WHERE node = 'asset_character' AND purpose = 'generate';

-- 1b) 角色：expand
UPDATE prompt_templates SET template = '族裔：
性别：
年龄：
五官外形：
表情:
发型:
穿着:
身材:
几头身:

请在图像左上角放置两行角色名称文字：第一行中文「{name}」，第二行英文「{enName}」（若上方英文名为空，请将该名称翻译成标准英文填在第二行，**禁止把中文原名抄到第二行**）；中文字号较大，英文字号为中文约80%，两行文字清晰可读。

生成人物不同角度的多个视图，从左至右依次为正面全身站姿、正面头部特写、侧面向全身站姿、背面全身站姿视图，纯白色背景。

比例协调，站姿标准笔直，全身像，身体结构对称，无透视变形，纯白背景，无阴影无杂物。'
WHERE node = 'asset_character' AND purpose = 'expand';

-- 2) 场地：generate（加"无人"约束 + 英文名翻译指令）
UPDATE prompt_templates SET template = '{content}

【画面约束】本图为**纯环境空镜**：画面中**不得出现任何人物、人形、人群、背影、剪影、雕像或人体部位**（"无人"是硬性要求，保证该图可直接复用为场景背景）。
负面元素（禁止出现）：people, human, person, crowd, silhouette, figure, portrait, statue.

请在图像左上角放置两行场地名称文字：第一行中文「{name}」，第二行英文「{enName}」（若上方英文名为空，请将该名称翻译成标准英文填在第二行，**禁止把中文原名抄到第二行**）；中文字号较大，英文字号为中文约80%，两行文字清晰可读。
{style}'
WHERE node = 'asset_location' AND purpose = 'generate';

-- 3) 道具：generate（加"无人"约束 + 英文名翻译指令）
UPDATE prompt_templates SET template = '{content}

【画面约束】本图为**道具单独展示**（产品级静物特写）：画面中**不得出现任何人物、人形、手部、人群、剪影等无关元素**（"无人"是硬性要求，保证该图可直接复用为道具素材），背景干净简洁。
负面元素（禁止出现）：people, human, person, hands, crowd, silhouette, clutter.

请在图像左上角放置两行道具名称文字：第一行中文「{name}」，第二行英文「{enName}」（若上方英文名为空，请将该名称翻译成标准英文填在第二行，**禁止把中文原名抄到第二行**）；中文字号较大，英文字号为中文约80%，两行文字清晰可读。
{style}'
WHERE node = 'asset_prop' AND purpose = 'generate';

-- 4) 场地：expand（提取骨架的 negatives 预填"无人"关键词）
UPDATE prompt_templates SET template = '"shot": ""
"subject": ""
"environment": ""
"lighting": ""
"camera": ""
"color grade": ""
"style": ""
"quality": ""
"negatives": "people, human, person, crowd, silhouette, figure, portrait, statue"

【画面约束】本图为**纯环境空镜**：画面中不得出现任何人物、人形、人群、背影、剪影、雕像或人体部位（"无人"是硬性要求）。
请在图像左上角放置两行场地名称文字：第一行中文「{name}」，第二行英文「{enName}」（若上方英文名为空，请将该名称翻译成标准英文填在第二行，**禁止把中文原名抄到第二行**）；中文字号较大，英文字号为中文约80%，两行文字清晰可读。'
WHERE node = 'asset_location' AND purpose = 'expand';

-- 5) 道具：expand
UPDATE prompt_templates SET template = 'shot: 
subject: 
background: 
lighting: 
style: 
quality: 
negatives: people, human, person, hands, crowd, silhouette, clutter

【画面约束】本图为**道具单独展示**：画面中不得出现任何人物、人形、手部、人群等无关元素（"无人"是硬性要求），背景干净简洁。
请在图像左上角放置两行道具名称文字：第一行中文「{name}」，第二行英文「{enName}」（若上方英文名为空，请将该名称翻译成标准英文填在第二行，**禁止把中文原名抄到第二行**）；中文字号较大，英文字号为中文约80%，两行文字清晰可读。'
WHERE node = 'asset_prop' AND purpose = 'expand';
