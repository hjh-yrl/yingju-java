-- [v185] 保留用户原始输入（一句话梗概 / 剧情背景·世界观）
--
-- 背景：Step0 脑洞重构会把 AI 结果回写 projects.logline / projects.background，
--       而背景的拼接是「把当前 background 当原始输入再拼一遍」—— 而当前值已含上一轮结果
--       → 每生成一次就累积一段，4 轮下来 background 里堆了 4 份重复的「【选定走向】…」
--       （实测「测试项目123」从 30 字涨到 1051 字，且 logline 里用户原话被 AI 结果覆盖）。
--
-- 修法：新增两列**只存用户原始输入**，AI 结果一律不进这两列
--       （AI 走向改存 scripts.content.brainstorm，前端在输入框下方以只读区展示）。
--       原有 logline/background 仍保留「用户原话 + AI 走向」供大模型读取 —— 大模型需要
--       世界观细节，而用户需要一个不会被覆盖的原话落点，两者不能共用一列。
--
-- 为什么不用「把 AI 段切出来再还原」：模型输出格式不稳定（换行/标点/字段增减都可能变），
--       按标记切字符串必然误伤用户自己手写的内容 —— 必须靠**独立列**才是可靠落点。
--
-- 兼容性：两列默认空串，老项目首次再生成时自动把「用户原话」沉淀进来（见回填逻辑）。
ALTER TABLE `projects`
    ADD COLUMN `logline_original` VARCHAR(500) NOT NULL DEFAULT ''
        COMMENT '[v185] 用户原始一句话梗概（AI 永不覆盖）' AFTER `logline`,
    ADD COLUMN `background_original` VARCHAR(2000) NOT NULL DEFAULT ''
        COMMENT '[v185] 用户原始剧情背景/世界观（AI 永不覆盖）' AFTER `background`;

-- 回填老数据。
--
-- ⚠️ 实测踩坑：第一版回填用 SUBSTRING_INDEX(background, '\n\n', 1)（按**空行**切段落），
--    但旧实现拼接用户原话时用的是**单换行** append('\n')，全文没有任何 \n\n
--    → 找不到分隔符就返回整串，等于原封不动把 1051 字的垃圾搬进新列（回填失败且静默）。
--    所以这里改用**AI 标记**定位：'【选定走向】' 只由 AI 回写产生，用户手写不会以此开头。
--
-- logline 不回填：它的用户原话已被 AI 结果**整列覆盖**（实测该列现在就是 AI 的
--    「核心概念（走向名）」），原文无任何残留标记可循，任何还原都是编造。
--    留空由「用户下次编辑表单」或「下次生成」自然补齐 —— 编排器对空 original 有回落，
--    且回写是**覆盖写**，不会因此累积。
UPDATE `projects`
SET `background_original` = TRIM(SUBSTRING_INDEX(TRIM(`background`), '【选定走向】', 1))
WHERE (`background_original` = '' OR `background_original` IS NULL)
  AND `background` != ''
  AND TRIM(`background`) NOT LIKE '【%';
