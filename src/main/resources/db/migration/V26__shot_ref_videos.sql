-- [v221] 分镜「视频参考」：Seedance 2.0 多模态参考生视频支持最多 3 段参考视频
--   （官方 doc/6492/2595411：单段 [2,15]s、最多 3 段、总时长 ≤15s、单个 ≤200MB、仅 mp4/mov）
-- 旧列 ref_video_url 只存单值且前端只写过 blob: 临时地址，本次改为 JSON 数组承载，
-- 旧值一次性搬进数组，避免历史数据丢失。
ALTER TABLE shots ADD COLUMN ref_video_urls JSON NULL COMMENT '参考视频URL列表(≤3段, Seedance 参考生视频)';

UPDATE shots
SET ref_video_urls = JSON_ARRAY(ref_video_url)
WHERE ref_video_url IS NOT NULL AND ref_video_url <> '';
