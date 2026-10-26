-- [v211] 新建项目可选「不需剧本」：该模式下跳过剧本环节（顶部导航不出现「剧本管理」，
-- 直接在分镜里手动搭拍摄脚本）。老项目默认 1 = 需要剧本，行为不变。
ALTER TABLE projects ADD COLUMN need_script TINYINT(1) NOT NULL DEFAULT 1 COMMENT '是否需要剧本：1 需要（默认）/ 0 跳过剧本环节';
