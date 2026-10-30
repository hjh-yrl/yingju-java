-- [v280] 两件事：
--   ① 风格库细化：视觉风格加「分类」（真人 / 3D / 2D），供前后台按分类筛选；
--   ② 剧本标签：项目加 tags（JSON 数组），由「剧本生成」和「导入剧本识别」写入，用户可自行增删。

-- ============ ① 风格分类 ============
-- 为什么默认空串而不是「真人」：默认填「真人」会把 3D/2D 风格全部误标成真人，
-- 用户按分类筛选时看到的是一堆错误归类，比「未分类」更糟。空串 = 未分类，筛选时归入「全部」。
ALTER TABLE visual_styles
    ADD COLUMN style_category varchar(16) NOT NULL DEFAULT ''
        COMMENT '风格分类：真人 / 3D / 2D；空串=未分类（后台可改）' AFTER scope;

-- 现有 7 个系统预设按语义归类（用户自建风格保持未分类，由用户自己在管理端选）
UPDATE visual_styles SET style_category = '3D' WHERE id IN ('vs-sys-3dfantasy', 'vs-sys-3dcn');
UPDATE visual_styles SET style_category = '2D' WHERE id IN ('vs-sys-2danime', 'vs-sys-aiart');
UPDATE visual_styles SET style_category = '真人'
 WHERE id IN ('vs-sys-photoreal', 'vs-sys-realistic', 'vs-sys-retro');

-- 列表接口按 scope + category 过滤，走这条联合索引
ALTER TABLE visual_styles ADD INDEX idx_visual_styles_scope_cat (scope, style_category);

-- ============ ② 剧本标签 ============
-- 为什么存 json 而不是逗号分隔字符串：标签是用户自由输入的短词，可能含逗号/斜杠，
-- 拼字符串再 split 一定会把「复仇, 逆袭」切成两个标签；JSON 数组没有这个歧义。
-- 为什么挂在 projects 而不是 scripts：标签要在「剧本还没生成/清空」时也能手动维护，
-- scripts 行可能不存在；且剧本信息面板本来就在编辑项目级字段（名称/类型/梗概）。
ALTER TABLE projects
    ADD COLUMN tags json DEFAULT NULL
        COMMENT '剧本标签（JSON 字符串数组）：AI 生成/识别写入，用户可增删；建议 3~7 个' AFTER background_original;
