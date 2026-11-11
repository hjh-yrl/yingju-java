-- [v308] 形象换装：预置单品库 + 换装记录。
--
-- 需求（用户原话）：「能上传一张照片，然后识别出人脸，给服饰、鞋子、发型换上就可以了，
--                    然后保存到自己的形象库，最后可以 3D 预览」。
--
-- 🔴 为什么新建两张表，不往 assets 里加：
--   assets 挂着 project_id / role_id / 审核流，是「剧本资产」体系；形象换装只服务
--   「我的形象 → 口播数字人」这条线，塞进 assets 会污染资产树。
--   这与 V52 portrait_library 独立建表是同一条理由。
--
-- 🔴 为什么不改 portrait_library 加列：
--   换装成品**最终确实要进** portrait_library（source='figure'），但那只是「结果」；
--   这里要记的是「过程」（用哪张原图 + 挑了哪三件单品 + 用的哪个模型），
--   过程与「一张可用的脸」是两种生命周期，混在一张表里会让 portrait_library 长出一堆
--   与口播无关的列，且原图换装失败时不该在「我的形象」里留一条废记录。

-- ---------------------------------------------------------------- 预置单品库
-- 一件「可换的东西」：一条裤子 / 一个发型 / 一双鞋。
-- 图必须是**透明底 PNG**（用 AssetGenService.generateReverseLookImage 那套产出），
-- 否则换装时白底会被模型当成画面内容一起贴上去。
CREATE TABLE IF NOT EXISTS look_item (
    id          VARCHAR(36)  NOT NULL PRIMARY KEY,
    -- 类目：服饰 / 发型 / 鞋子（与 AssetGenService.REVERSE_LOOK_CATEGORIES 同口径）
    category    VARCHAR(16)  NOT NULL COMMENT '服饰/发型/鞋子',
    name        VARCHAR(120) NOT NULL DEFAULT '',
    -- 本地对象存储路径（透明底单品图）。**必须转存**，与 portrait_library 同一条铁律：
    -- 上游返回的 URL 带签名会过期，存 URL = 整库图过一阵全裂。
    image_url   VARCHAR(512) NOT NULL,
    -- 风格分组。🔴 混搭不同风格（写实 + 二次元）会拼出「贴纸感」，
    -- 前端按这列过滤，一次只能选同一组（见开发计划「风险」一节）。
    style_tag   VARCHAR(32)  NOT NULL DEFAULT '',
    -- all / male / female，用于按用户照片性别过滤（校验阶段已知性别时）
    gender      VARCHAR(8)   NOT NULL DEFAULT 'all',
    tags        JSON         NULL,
    -- 下架不删：已保存的换装记录还引用着它的图片
    enabled     TINYINT(1)   NOT NULL DEFAULT 1,
    sort_no     INT          NOT NULL DEFAULT 0,
    -- NULL=平台预置（所有人可见）；非空=某用户自己传的
    user_id     CHAR(36)     NULL,
    created_at  DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at  DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    KEY idx_li_cat (category, enabled, sort_no),
    KEY idx_li_user (user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='形象换装-预置单品库（服饰/发型/鞋子）';

-- ---------------------------------------------------------------- 换装记录
-- 一次「选好三件点生成」= 一行。
--
-- 🔴 status 是并发闸门，不是展示字段：
--   扣费前必须靠 `UPDATE figure_outfit SET status='running' WHERE id=? AND status='pending'`
--   且 affected==1 才算抢到，禁止「先查 status 再判断」（两个请求都读到 pending → 双倍扣费）。
CREATE TABLE IF NOT EXISTS figure_outfit (
    id             VARCHAR(36)  NOT NULL PRIMARY KEY,
    user_id        CHAR(36)     NOT NULL,
    -- 用户上传的原照片（已转存本地）。换装时作为**第一张参考图**下发，顺序不能变：
    -- 图1=人物照，图2+=单品，模型靠这个顺序知道谁是「本人」。
    base_image_url VARCHAR(512) NOT NULL,
    outfit_id      VARCHAR(36)  NULL COMMENT 'look_item.id（category=服饰）',
    hair_id        VARCHAR(36)  NULL COMMENT 'look_item.id（category=发型）',
    shoes_id       VARCHAR(36)  NULL COMMENT 'look_item.id（category=鞋子）',
    -- 换装成品图（本地转存）。s2v 要求宽高 300~6000px，落库前必须验
    result_url     VARCHAR(512) NULL,
    -- 成品存入 portrait_library 后的 id；NULL=还没保存到形象库
    portrait_id    VARCHAR(36)  NULL,
    model_code     VARCHAR(64)  NOT NULL DEFAULT '',
    status         VARCHAR(16)  NOT NULL DEFAULT 'pending' COMMENT 'pending/running/done/failed',
    -- 失败原因（给用户看的人话，不是堆栈）
    error_reason   VARCHAR(500) NOT NULL DEFAULT '',
    -- 本次实际扣掉的积分（失败已退款时置 0，便于对账）
    credits_cost   INT          NOT NULL DEFAULT 0,
    created_at     DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at     DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    KEY idx_fo_user (user_id, created_at),
    KEY idx_fo_status (status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='形象换装-换装记录';
