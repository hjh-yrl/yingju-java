-- [v78] 各任务提示词模板表 prompt_templates（v79 需求：管理员后台维护，生成链路按模板渲染）
-- 幂等：先查表是否存在，存在则跳过
SET @exists = (SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = DATABASE() AND table_name = 'prompt_templates');
SET @sql = IF(@exists = 0,
  'CREATE TABLE prompt_templates (
    id VARCHAR(64) NOT NULL COMMENT ''主键'',
    node VARCHAR(32) NOT NULL COMMENT ''任务节点: image=资产生图 / video=视频生成 / script=剧本生成 / storyboard=分镜生成 / prompt_expand=提示词扩写 / voice=配音'',
    name VARCHAR(64) NOT NULL COMMENT ''模板名称'',
    template TEXT NOT NULL COMMENT ''模板内容（{kind}{name}{content}{style} 占位符）'',
    enabled TINYINT NOT NULL DEFAULT 1 COMMENT ''是否启用 1=启用 0=停用'',
    sort_no INT NOT NULL DEFAULT 0 COMMENT ''排序'',
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT ''创建时间'',
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT ''更新时间'',
    PRIMARY KEY (id),
    KEY idx_pt_node (node)
  ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT=''任务提示词模板''',
  'SELECT 1');
PREPARE stmt FROM @sql;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

-- 默认模板（image 资产生图：格式与 v77 视觉风格拼接保持一致）
SET @cnt = (SELECT COUNT(*) FROM prompt_templates WHERE node = 'image');
SET @sql2 = IF(@cnt = 0,
  'INSERT INTO prompt_templates (id, node, name, template, enabled, sort_no) VALUES
    (UUID(), ''image'', ''资产生成默认模板'', ''{kind}资产「{name}」：{content}，竖屏 9:16 构图，高清细节{style}'', 1, 1)',
  'SELECT 1');
PREPARE stmt2 FROM @sql2;
EXECUTE stmt2;
DEALLOCATE PREPARE stmt2;
