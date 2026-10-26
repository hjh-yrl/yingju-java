-- [v79] 提示词模板按资产类型拆分（角色/场地/道具）+ 提取(expand)/生成(generate)双用途
-- 1) prompt_templates 加 purpose 列（幂等）
-- 2) 预置三类 generate 模板（生成链路骨架拼接）
-- 3) 预置三类 expand 模板（提示词提取的输出格式骨架，字段固定、值由 LLM 按资产生成）
-- 4) assets 加 name_en 列（资产英文名，幂等）
-- 幂等：purpose/name_en 列存在检查 + asset_* 节点先删后插

SET @col_exists = (SELECT COUNT(*) FROM information_schema.columns
                   WHERE table_schema = DATABASE() AND table_name = 'prompt_templates' AND column_name = 'purpose');
SET @sql = IF(@col_exists = 0,
  'ALTER TABLE prompt_templates ADD COLUMN purpose VARCHAR(16) NOT NULL DEFAULT ''generate'' COMMENT ''用途: generate=生成拼接 / expand=提取输出格式'' AFTER node',
  'SELECT 1');
PREPARE stmt FROM @sql;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @col2 = (SELECT COUNT(*) FROM information_schema.columns
             WHERE table_schema = DATABASE() AND table_name = 'assets' AND column_name = 'name_en');
SET @sql2 = IF(@col2 = 0,
  'ALTER TABLE assets ADD COLUMN name_en VARCHAR(128) NULL DEFAULT NULL COMMENT ''[v79] 资产英文名（生成提示词名称文字用）'' AFTER name',
  'SELECT 1');
PREPARE stmt2 FROM @sql2;
EXECUTE stmt2;
DEALLOCATE PREPARE stmt2;

-- 2) generate 骨架模板（三类）：字段固定，值来自 {content}（资产生成时的描述）与固定尾部段落
DELETE FROM prompt_templates WHERE node IN ('asset_character','asset_location','asset_prop') AND purpose = 'generate';
INSERT INTO prompt_templates (id, node, purpose, name, template, enabled, sort_no) VALUES
(UUID(), 'asset_character', 'generate', '角色资产生成模板', '{kind}：{content}{style}

请在图像左上角放置两行角色名称文字：第一行中文「{name}」，第二行英文「{enName}」（若上方英文名为空，请将该名称翻译成标准英文填在第二行，**禁止把中文原名抄到第二行**）；中文字号较大，英文字号为中文约80%，两行文字清晰可读。

生成人物不同角度的多个视图，从左至右依次为正面全身站姿、正面头部特写、侧面向全身站姿、背面全身站姿视图，纯白色背景。

比例协调，站姿标准笔直，全身像，身体结构对称，无透视变形，纯白背景，无阴影无杂物。', 1, 1),
(UUID(), 'asset_location', 'generate', '场地资产生成模板', '{content}

【画面约束】本图为**纯环境空镜**：画面中**不得出现任何人物、人形、人群、背影、剪影、雕像或人体部位**（"无人"是硬性要求，保证该图可直接复用为场景背景）。
负面元素（禁止出现）：people, human, person, crowd, silhouette, figure, portrait, statue.

请在图像左上角放置两行场地名称文字：第一行中文「{name}」，第二行英文「{enName}」（若上方英文名为空，请将该名称翻译成标准英文填在第二行，**禁止把中文原名抄到第二行**）；中文字号较大，英文字号为中文约80%，两行文字清晰可读。
{style}', 1, 2),
(UUID(), 'asset_prop', 'generate', '道具资产生成模板', '{content}

【画面约束】本图为**道具单独展示**（产品级静物特写）：画面中**不得出现任何人物、人形、手部、人群、剪影等无关元素**（"无人"是硬性要求，保证该图可直接复用为道具素材），背景干净简洁。
负面元素（禁止出现）：people, human, person, hands, crowd, silhouette, clutter.

请在图像左上角放置两行道具名称文字：第一行中文「{name}」，第二行英文「{enName}」（若上方英文名为空，请将该名称翻译成标准英文填在第二行，**禁止把中文原名抄到第二行**）；中文字号较大，英文字号为中文约80%，两行文字清晰可读。
{style}', 1, 3);

-- 3) expand 提取输出格式骨架模板（三类）：字段名固定，值留空由 LLM 按资产信息填写
DELETE FROM prompt_templates WHERE node IN ('asset_character','asset_location','asset_prop') AND purpose = 'expand';
INSERT INTO prompt_templates (id, node, purpose, name, template, enabled, sort_no) VALUES
(UUID(), 'asset_character', 'expand', '角色提示词提取模板', '族裔：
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

比例协调，站姿标准笔直，全身像，身体结构对称，无透视变形，纯白背景，无阴影无杂物。', 1, 1),
(UUID(), 'asset_location', 'expand', '场地提示词提取模板', '"shot": ""
"subject": ""
"environment": ""
"lighting": ""
"camera": ""
"color grade": ""
"style": ""
"quality": ""
"negatives": "people, human, person, crowd, silhouette, figure, portrait, statue"

【画面约束】本图为**纯环境空镜**：画面中不得出现任何人物、人形、人群、背影、剪影、雕像或人体部位（"无人"是硬性要求）。
请在图像左上角放置两行场地名称文字：第一行中文「{name}」，第二行英文「{enName}」（若上方英文名为空，请将该名称翻译成标准英文填在第二行，**禁止把中文原名抄到第二行**）；中文字号较大，英文字号为中文约80%，两行文字清晰可读。', 1, 2),
(UUID(), 'asset_prop', 'expand', '道具提示词提取模板', 'shot: 
subject: 
background: 
lighting: 
style: 
quality: 
negatives: people, human, person, hands, crowd, silhouette, clutter

【画面约束】本图为**道具单独展示**：画面中不得出现任何人物、人形、手部、人群等无关元素（"无人"是硬性要求），背景干净简洁。
请在图像左上角放置两行道具名称文字：第一行中文「{name}」，第二行英文「{enName}」（若上方英文名为空，请将该名称翻译成标准英文填在第二行，**禁止把中文原名抄到第二行**）；中文字号较大，英文字号为中文约80%，两行文字清晰可读。', 1, 3);
