-- v81 迁移：镜头视频历史审核状态（shot_video_history.review_status）
-- 背景：
--   1) 分镜制作工作台预览区要参考资产生成记录布局：左浮历史缩略图 + 右上候选/批准/拒绝审核按钮组；
--   2) 每条视频历史需要一个审核状态字段（candidate / approved / rejected），批准后回写 shots.video_url。
-- 说明：本脚本需执行（2026-09-17）。已有数据默认补 'candidate'（done 的历史可作为候选审核）。

ALTER TABLE shot_video_history
  ADD COLUMN review_status VARCHAR(24) NOT NULL DEFAULT '' COMMENT '审核状态：candidate/approved/rejected（v81）' AFTER error;

-- 已完成的旧历史默认视为候选，可参与审核
UPDATE shot_video_history SET review_status = 'candidate' WHERE video_status = 'done' AND review_status = '';
