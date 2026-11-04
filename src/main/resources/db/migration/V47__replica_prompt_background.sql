-- [v288] 跳舞复刻：提示词补「背景从人物图取」的显式约束
--
-- 背景（用户原话）：
--   「这个舞蹈复刻在生成的时候，因为只上传了原视频生成了深度动捕视频，和一张人物图，
--     没有背景，所以要在提示词那一步，加上一句描述，视频背景以 @图片人物背景 为参考」
--
-- 为什么必须改（真因）：
--   下发给上游的参考视频已经不是原片，而是浏览器算出来的**深度动捕产物**（灰度轮廓图），
--   深度图里天然没有背景。原来那句话是「不要改变背景与画幅」—— 对着一张没有背景的参考视频
--   说「不要改变背景」，等于没有任何约束，模型只能自己编一个背景出来。
--   改成「背景以 @Image{refIndex} 中人物所处的背景为参考」后，背景来源被唯一钉死在那张人物图上。
--
-- ⚠️ 为什么必须连 SQL 一起改（只改 Java 常量没用）：
--   NarrationService.replicaPrompt() 走的是 templates.applyOrDefault(...)，
--   语义是「库里有启用模板就**整体替换**内置文案」。V34 已经把这两条模板插成 enabled=1，
--   所以 Java 常量 DANCE_PROMPT_STANDARD / DANCE_PROMPT_ENHANCE 在本库**根本不会被用到**。
--   两处必须同文，否则后台面板显示的和实际用的是两份不同的文案。
--
-- ⚠️ 这里是无条件 UPDATE（不判「模板是否还是原文」）：这句话是功能刚需（没有它必出错误背景），
--   不能被「管理员曾经改过一个字」挡掉。执行完如需调整，改后台提示词模板即可，本迁移不会重跑。

SET NAMES utf8mb4;

UPDATE prompt_templates
SET template = '严格保持 @Image{refIndex} 中人物的长相、发型与服装，完整复刻参考视频里的舞蹈动作、镜头运动与节奏；视频背景以 @Image{refIndex} 中人物所处的背景为参考（沿用该图的场景、陈设、色调与光影），不要使用参考视频的背景，画幅保持不变。',
    updated_at = NOW(3)
WHERE node = 'replica_prompt_standard'
  AND purpose = 'generate';

UPDATE prompt_templates
SET template = '严格保持 @Image{refIndex} 中人物的长相、发型与服装（五官、发型、服装款式与配饰逐帧一致，不得替换或简化），完整复刻参考视频里的舞蹈动作、镜头运动与节奏（动作幅度、发力顺序、卡点与运镜速度逐拍对齐，不得自由发挥、不得增删动作）；视频背景以 @Image{refIndex} 中人物所处的背景为参考（沿用该图的场景、陈设、色调与光影，不得替换为其他场景），不要使用参考视频的背景，画幅保持不变。',
    updated_at = NOW(3)
WHERE node = 'replica_prompt_enhance'
  AND purpose = 'generate';

-- 兜底：若历史上有人把这两条模板删了（或换成别的 purpose），补回来，保证后台能看见、能改。
-- 与 V34 同一口径：INSERT ... WHERE NOT EXISTS，重复执行不会插第二行。
INSERT INTO prompt_templates (id, node, purpose, name, template, enabled, sort_no, created_at, updated_at)
SELECT 'pt-replica-prompt-standard', 'replica_prompt_standard', 'generate', '跳舞复刻提示词·标准模式',
       '严格保持 @Image{refIndex} 中人物的长相、发型与服装，完整复刻参考视频里的舞蹈动作、镜头运动与节奏；视频背景以 @Image{refIndex} 中人物所处的背景为参考（沿用该图的场景、陈设、色调与光影），不要使用参考视频的背景，画幅保持不变。',
       1, 10, NOW(3), NOW(3)
FROM DUAL
WHERE NOT EXISTS (SELECT 1 FROM prompt_templates WHERE node = 'replica_prompt_standard');

INSERT INTO prompt_templates (id, node, purpose, name, template, enabled, sort_no, created_at, updated_at)
SELECT 'pt-replica-prompt-enhance', 'replica_prompt_enhance', 'generate', '跳舞复刻提示词·增强模式',
       '严格保持 @Image{refIndex} 中人物的长相、发型与服装（五官、发型、服装款式与配饰逐帧一致，不得替换或简化），完整复刻参考视频里的舞蹈动作、镜头运动与节奏（动作幅度、发力顺序、卡点与运镜速度逐拍对齐，不得自由发挥、不得增删动作）；视频背景以 @Image{refIndex} 中人物所处的背景为参考（沿用该图的场景、陈设、色调与光影，不得替换为其他场景），不要使用参考视频的背景，画幅保持不变。',
       1, 20, NOW(3), NOW(3)
FROM DUAL
WHERE NOT EXISTS (SELECT 1 FROM prompt_templates WHERE node = 'replica_prompt_enhance');
