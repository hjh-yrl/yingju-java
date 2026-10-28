-- [v268] 跳舞复刻：标准 / 增强两档提示词模板（各一条独立节点）
--
-- 背景（用户原话）：
--   「1、标准 / 增强，落到提示词层面，并且管理员后台要有配置模板」
--   「2、生成的提示词严格保持参考图中人物的长相、发型与服装，完整复刻参考视频里的舞蹈动作、
--      镜头运动与节奏，不要改变背景与画幅。没有使用@符号引用参考图片」
--
-- 两条一起解决：
--   · 档位不再只是前端装饰 —— 之前这两个开关一个字节都没发给后端（后端 grep standard/enhance 零命中），
--     现在每档一条模板，由 NarrationService.replicaPrompt() 走 applyOrDefault 渲染；
--   · 提示词补上 @Image{refIndex}，模型才知道要「保持哪张图里的人」。
--
-- ⚠️ 为什么两档是两个独立 node 而不是一个 node 加占位符分支：
--   `applyOrDefault` 的语义是「库里有启用模板就整体替换内置文案」，同一 node 取首个启用模板，
--   共用 = 后台改「标准」会连「增强」一起改掉，两档就没区别了（与 narration_prompt_15/30 同一口径）。
--
-- 幂等：INSERT ... SELECT ... WHERE NOT EXISTS，重复执行不会插出第二行。

SET NAMES utf8mb4;

INSERT INTO prompt_templates (id, node, purpose, name, template, enabled, sort_no, created_at, updated_at)
SELECT 'pt-replica-prompt-standard', 'replica_prompt_standard', 'generate', '跳舞复刻提示词·标准模式',
       '严格保持 @Image{refIndex} 中人物的长相、发型与服装，完整复刻参考视频里的舞蹈动作、镜头运动与节奏，不要改变背景与画幅。',
       1, 10, NOW(3), NOW(3)
FROM DUAL
WHERE NOT EXISTS (SELECT 1 FROM prompt_templates WHERE node = 'replica_prompt_standard');

INSERT INTO prompt_templates (id, node, purpose, name, template, enabled, sort_no, created_at, updated_at)
SELECT 'pt-replica-prompt-enhance', 'replica_prompt_enhance', 'generate', '跳舞复刻提示词·增强模式',
       '严格保持 @Image{refIndex} 中人物的长相、发型与服装（五官、发型、服装款式与配饰逐帧一致，不得替换或简化），完整复刻参考视频里的舞蹈动作、镜头运动与节奏（动作幅度、发力顺序、卡点与运镜速度逐拍对齐，不得自由发挥、不得增删动作），不要改变背景与画幅。',
       1, 20, NOW(3), NOW(3)
FROM DUAL
WHERE NOT EXISTS (SELECT 1 FROM prompt_templates WHERE node = 'replica_prompt_enhance');
