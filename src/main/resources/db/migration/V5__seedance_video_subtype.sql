-- ============================================================
-- V5：Seedance 系列视频工作模式补齐 reference2video（B6-需求3 收口）
--
-- 背景：Seedance 2.0 / 2.5 系列支持三种场景 ——
--   图生视频-首帧 / 图生视频-首尾帧 / 多模态参考生视频。
--   后者（reference2video）是**唯一能用私域人像素材 `asset://` 出片的场景**
--   （Seedance 2.0 禁止直接上传含真人人脸的参考图，只能用已入库素材引用）。
--
-- 历史遗留：V2__upgrade.sql 的 [v151] 回填语句把条件写成了
--   `AND video_sub_type = 'reference2video'`
--   但库里这些模型的 video_sub_type 实际是 `text2video` → **条件永不成立，回填从未生效**。
--   结果：除手工改过的 doubao-seedance-2-0-mini 外，其余 Seedance 模型的
--   video_sub_type 都停留在 `text2video`，前端模型下拉里选不到「参考生视频」场景。
--
-- 本次按「官方能力表」显式赋值：
--   · Seedance 2.0 / 2.5 系列：image2video,image2video_firstlast,reference2video
--   · Seedance 1.5 Pro（1.0 Pro 同档）：image2video,image2video_firstlast
--     （1.0/1.5 官方不支持多模态参考生视频，故不给 reference2video）
--
-- 说明：只覆盖「明显错配」的行（当前为 text2video 或 NULL 的那些），
--       不动已在后台被人工配置过的多值行（如 2-0-mini）。
-- 幂等：条件 UPDATE，重复执行无副作用。
-- ⚠️ 本文件已执行，**禁止再改**（Flyway validate-on-migrate 会校验 checksum）。
--    任何后续修正必须另建 V6__*.sql。
-- ============================================================

-- ① Seedance 2.0 / 2.5 系列 → 三模态全开
UPDATE model_catalog
   SET video_sub_type = 'image2video,image2video_firstlast,reference2video'
 WHERE model_type = 'video'
   AND model_code LIKE 'doubao-seedance-2-0%'
   AND (video_sub_type IS NULL OR video_sub_type = 'text2video');

UPDATE model_catalog
   SET video_sub_type = 'image2video,image2video_firstlast,reference2video'
 WHERE model_type = 'video'
   AND model_code LIKE 'doubao-seedance-2-5%'
   AND (video_sub_type IS NULL OR video_sub_type = 'text2video');

-- ② Seedance 1.5 Pro / 1.0 Pro（含 Fast）→ 支持图生视频两档，但不支持参考生
UPDATE model_catalog
   SET video_sub_type = 'image2video,image2video_firstlast'
 WHERE model_type = 'video'
   AND model_code LIKE 'doubao-seedance-1-%'
   AND (video_sub_type IS NULL OR video_sub_type = 'text2video');

-- ③ Seedance 1.0 Lite 的 t2v 版本保持纯文生（官方该型号仅文生）
--    这里不改动，仅作说明留痕。
