-- [v194] 剧本任务的「失败集号」持久化列。
--
-- 背景（用户报障 2026-10-16 17:59:57）：20 集剧本生成跑到 Step4 第 20 集时，
-- 上游 HTTP 200 但输出被推理占满预算截断（reasoning_tokens=8779），
-- JSON 缺 2 层闭合括号 → parseEpisodeJson 返回空 → 抛「Step4 第 20/20 集精修无法解析」。
-- 由于一集失败即整单失败，任务被标 failed，用户只能把 20 集**全部重跑**，
-- 已成功的 19 集白花一次钱。
--
-- 本列存「本轮失败的集号」（JSON 数组，如 [20]），供重试接口**只补跑失败的那几集**：
--   · 已成功集的 scenes 保留不动 → 不重跑、不重复扣费；
--   · 失败集若已有 scenes（Step3 成功、Step4 失败）→ 只重跑 Step4 精修；
--     若 scenes 为空（Step3 就失败）→ Step3 + Step4 都跑。
--
-- 为什么用 JSON 数组而不是逗号分隔串：与项目既有惯例一致（scenes.characters/props 均存 JSON），
-- 读取侧统一走 Mappers.parseStringArray / parseJsonArray，无需再写一套分隔符兜底。
ALTER TABLE script_tasks
    ADD COLUMN failed_episodes JSON NULL COMMENT '[v194] 本轮失败的集号数组（如 [20]）；重试据此只补跑失败集';
