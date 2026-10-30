-- [v275] 剧本「大模型理解」单独一条计费配置。
--
-- 为什么要独立一条、而不是复用 script：
--   剧本导入走 AI 时消耗的是「一次几万 token 的解析」，和「生成 3 集剧本」不是同一种活儿，
--   乘数需要能单独调（解析类任务输出结构化 JSON，价格可以更低）。
--   复用 script 的话，改任何一边都会连带改到另一边。
--
-- 为什么初始值与 script 一致（1.2 / 0.001）：
--   先保持与现有口径齐平，避免上线当天用户感知到「同一个模型价格不一样」；
--   运营要调直接在后台计费规则里改这一行，不动代码。
--
-- ⚠️ 只能新增、不能改已有行：已执行过的迁移文件不可修改（Flyway 校验和会炸）。
--   用 INSERT IGNORE 是为了「万一这行已经被手工插过」时不至于整条迁移失败。
INSERT IGNORE INTO billing_configs (node_id, node_name, token_multiplier, token_to_credit,
                                    alert_threshold, aspect_multipliers, resolution_multipliers)
SELECT 'script_import', '剧本智能识别', token_multiplier, token_to_credit, 5000,
       aspect_multipliers, resolution_multipliers
FROM billing_configs
WHERE node_id = 'script';
