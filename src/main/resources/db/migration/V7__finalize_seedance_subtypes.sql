-- ============================================================
-- V7：按火山官方能力表**定稿** Seedance 全系列 video_sub_type
--
-- 背景：V5 把「当前为 text2video 的行」直接覆盖成图生能力，导致
--   **Seedance 2.0 / 2.5 系列原本的文生视频能力被替换掉**（而非叠加）。
--   官方能力表（https://docs.volcengine.com/docs/82379/1366799）明确：
--     型号                          文生  首帧  首尾帧  参考生
--     Seedance 2.5                 ✓    ✓    ✓      ✓
--     Seedance 2.0 / fast / mini   ✓    ✓    ✓      ✓
--     Seedance 1.5 Pro             ✓    ✓    ✓      ✗
--     Seedance 1.0 Pro             ✓    ✓    ✓      ✗
--     Seedance 1.0 Pro Fast        ✓    ✓    ✗      ✗
--     Seedance 1.0 Lite t2v        ✓    ✗    ✗      ✗
--     Seedance 1.0 Lite i2v        ✗    ✓    ✗      ✗
--   V6 又把 1.x Pro 回退成了纯 text2video → 同样丢掉图生能力（2.0 系列则是丢文生）。
--
-- 本脚本用**显式全量赋值**定稿（不依赖当前值、幂等），一次到位：
--   · 2.0 / 2.5 系列 → text2video,image2video,image2video_firstlast,reference2video
--   · 1.5 Pro        → text2video,image2video,image2video_firstlast
--   · 1.0 Pro 系列    → text2video,image2video
--   · 1.0 Lite 两型号 → 各按官方单模态赋值
--
-- 注意：前端 `modelSupportsMode` / 后端 `hasSubType` 均按「拆逗号 + includes」判定，
--       四种模态同时出现不会互相干扰（v152 已修 firstLast 收紧为显式 imageSubMode）。
-- 幂等：无条件全量 UPDATE（按 model_code 精确匹配）。
-- ⚠️ 本文件已执行后**禁止再改**，后续修正必须另建 V8__*.sql。
-- ============================================================

-- ① Seedance 2.0 / 2.5 系列：四种能力全开（参考生是 asset:// 私域人像素材的唯一落点）
UPDATE model_catalog
   SET video_sub_type = 'text2video,image2video,image2video_firstlast,reference2video'
 WHERE model_type = 'video'
   AND model_code IN (
        'doubao-seedance-2-0-260128',
        'doubao-seedance-2-0-fast-260128',
        'doubao-seedance-2-0-mini-260615',
        'doubao-seedance-2-5-260628');

-- ② Seedance 1.5 Pro：文生 + 首帧 + 首尾帧（无参考生）
UPDATE model_catalog
   SET video_sub_type = 'text2video,image2video,image2video_firstlast'
 WHERE model_type = 'video'
   AND model_code = 'doubao-seedance-1-5-pro-251215';

-- ③ Seedance 1.0 Pro / Pro Fast：文生 + 首帧（**无首尾帧**，官方表 ✗）
UPDATE model_catalog
   SET video_sub_type = 'text2video,image2video'
 WHERE model_type = 'video'
   AND model_code IN (
        'doubao-seedance-1-0-pro-250528',
        'doubao-seedance-1-0-pro-fast-251015');

-- ④ Seedance 1.0 Lite：官方按用途拆成两个型号，各自单模态
UPDATE model_catalog
   SET video_sub_type = 'text2video'
 WHERE model_type = 'video'
   AND model_code = 'doubao-seedance-1-0-lite-t2v-250428';

UPDATE model_catalog
   SET video_sub_type = 'image2video'
 WHERE model_type = 'video'
   AND model_code = 'doubao-seedance-1-0-lite-i2v-250428';
