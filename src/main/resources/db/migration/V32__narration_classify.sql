-- [v240] 口播流程新增「先分类」阶段：上传参考图 → 模型分类 → 用户确认 → 才生成提示词
--
-- 为什么不复用 narration_tasks：那是「提示词生成」的状态机（带 project_id 落库闸门、
-- 会出现在右侧任务栏）。分类是**前置一次性动作**，进任务栏只会让用户困惑
-- （列表里出现两条互不相干的口播卡），所以单独一张轻表，不进任务中心。
--
-- 为什么存两份图片地址：分类用**缩略图**（长边 1024，省 token），生成提示词仍用原图（质量优先）。
-- thumb_images 为空时回退用 ref_images（兼容前端没传缩略图的旧调用）。
CREATE TABLE IF NOT EXISTS narration_classifies (
  id VARCHAR(36) NOT NULL,
  user_id VARCHAR(36) NOT NULL,
  status VARCHAR(24) NOT NULL DEFAULT 'running' COMMENT 'running/done/failed',
  current_step VARCHAR(64) NOT NULL DEFAULT '',
  ref_images JSON NULL COMMENT '原图地址，按上传顺序（图片1…图片9）',
  thumb_images JSON NULL COMMENT '缩略图地址（分类用），与 ref_images 一一对应',
  result_json LONGTEXT NULL COMMENT '归一化后的分类结果 JSON 数组 [{index,kind,name,confidence,evidence}]',
  error TEXT NULL,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  KEY idx_nc_user (user_id, created_at),
  KEY idx_nc_status (status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='口播参考图分类任务（前置阶段，不进任务中心）';

-- 用户确认过的分类结果要跟着「提示词生成」一起进异步线程（提交和生成不在同一个请求里），
-- 所以必须落库，不能只留在内存。
ALTER TABLE narration_tasks
  ADD COLUMN ref_kinds JSON NULL COMMENT '[v240] 用户确认后的每张图类目 [{index,kind,name}]，生成提示词时注入正文';

