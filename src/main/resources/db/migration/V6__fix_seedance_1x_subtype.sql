-- ============================================================
-- V6：修正 V5 的过度匹配（P0 回归修复）
--
-- 🔴 V5 的问题：第 ② 段条件写成 `model_code LIKE 'doubao-seedance-1-%'`，
--    把**文生视频**型号 `doubao-seedance-1-0-lite-t2v-250428` 也一起改成了
--    `image2video,image2video_firstlast`。
--
--    经核查 ShotGenService 的模态校验：该型号变成纯 i2v 后，
--      · 「无参考图」提交 → 命中 `!anyRef && (isR2v || isI2v)` 直接被拒，
--    **即纯文生能力彻底丧失**（P0）。
--
--    同时 V5 也顺手改变了 Seedance 1.x Pro 系列的原有能力（text2video → 仅图生），
--    属于超出本次需求范围的行为变更，一并回退，避免影响现有用户流程。
--
-- 本次修正口径（把 1.x 恢复为 V5 之前的值）：
--   · doubao-seedance-1-0-lite-t2v-250428  → text2video      （文生视频型号，必须回退）
--   · doubao-seedance-1-0-pro-250528       → text2video
--   · doubao-seedance-1-0-pro-fast-251015  → text2video
--   · doubao-seedance-1-5-pro-251215       → text2video
--   · doubao-seedance-1-0-lite-i2v-250428  → image2video     （V5 未动，此处仅作说明）
--
-- 保留 V5 对 Seedance 2.0 / 2.5 的补齐（`image2video,image2video_firstlast,reference2video`）——
--   这正是本次目标：拿到 reference2video 才能用私域人像素材 asset:// 出片。
--
-- 幂等：条件 UPDATE（先判当前值再改），重复执行无副作用。
-- ============================================================

-- ① 文生视频型号：必须回到 text2video（V5 误伤，P0）
UPDATE model_catalog
   SET video_sub_type = 'text2video'
 WHERE model_type = 'video'
   AND model_code = 'doubao-seedance-1-0-lite-t2v-250428'
   AND video_sub_type = 'image2video,image2video_firstlast';

-- ② Seedance 1.x Pro 系列：回退到 V5 之前的值（超出需求范围的变更）
UPDATE model_catalog
   SET video_sub_type = 'text2video'
 WHERE model_type = 'video'
   AND model_code IN (
        'doubao-seedance-1-0-pro-250528',
        'doubao-seedance-1-0-pro-fast-251015',
        'doubao-seedance-1-5-pro-251215')
   AND video_sub_type = 'image2video,image2video_firstlast';
