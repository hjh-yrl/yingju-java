-- [v292] 本地虚拟人像库：把火山方舟预置人像搬进自有库，供「口播/数字人」挑选使用。
--
-- 为什么单独建表，不塞进 assets：
--   ① assets 挂着 project_id / role_id / 审核流，是「剧本资产」体系；
--      人像库选完直接生成视频，不参与剧本，塞进去会污染资产树。
--   ② assets.kind 存中文（场地/人物/道具），语义是「剧中的角色」，不是「可复用的脸」。
--   ③ 人像库需要「来源=火山预置」「人脸规格校验」这类它用不上的字段。
--
-- 🔴 关键设计：必须把图**转存到本地对象存储**，不能只存火山返回的 URL。
--   实测火山 GetAsset 返回的 URL 带 X-Tos-Expires=41400（约 11.5 小时）签名，
--   过期即 403。存 URL = 11 小时后整库图全裂。

CREATE TABLE IF NOT EXISTS portrait_library (
    id              CHAR(36)     NOT NULL PRIMARY KEY,
    -- 形象名（用户可改）；来自火山时默认空，由用户起名
    name            VARCHAR(120) NOT NULL DEFAULT '',
    -- 来源：volc_preset=火山方舟预置人像库 / volc_private=自己火山素材组 / upload=本地上传
    source          VARCHAR(24)  NOT NULL DEFAULT 'volc_preset',
    -- 火山素材 ID（source=volc_* 时必填）；同一 ID 只能入库一次，靠唯一索引兜底
    volc_asset_id   VARCHAR(128) NULL,
    -- 本地对象存储路径（转存后的稳定地址，**这是唯一可信的图地址**）
    image_url       VARCHAR(512) NOT NULL,
    -- 图片宽高（s2v 要求 300~6000px，入库时校验并记录）
    width           INT          NULL,
    height          INT          NULL,
    -- 标签：性别/年龄/风格等，JSON 数组，用于前端筛选（如 ["female","young","写实"]）
    tags            JSON         NULL,
    -- 是否启用（下架不删，避免已引用它的任务找不到图）
    enabled         TINYINT(1)   NOT NULL DEFAULT 1,
    -- 排序权重（小的在前）
    sort_no         INT          NOT NULL DEFAULT 0,
    -- 归属：NULL=平台公共（所有人可见）；非空=某个用户私有
    user_id         CHAR(36)     NULL,
    created_at      DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at      DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    -- 同一火山素材只入一次（防重复粘贴同一条）；NULL 不参与唯一约束，故 upload 来源可多条
    UNIQUE KEY uk_volc_asset (volc_asset_id),
    KEY idx_enabled_sort (enabled, sort_no),
    KEY idx_user (user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='本地虚拟人像库（口播/数字人形象池）';
