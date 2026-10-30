-- [v274] 团队成员与权限（编剧 / 审片 / 只读）+ 团队级项目共享
--
-- 为什么是「显式邀请制」而不是「同租户自动可见」：
-- 线上 tenants 里「星芒传媒」名下挂了 16 个用户，其中 15 个是各自注册的普通账号
-- （u_8874_ftsw / u_0010_lpp3 …），彼此并不是同事。若直接按 tenant_id 放开，
-- 用户8874 的 24 个项目会立刻对另外 14 个人可见可改。所以共享必须由人主动建立：
-- 有 team_members 行 = 加入团队；没有 = 行为完全不变（只能看自己创建的）。
--
-- 角色（role）语义，从高到低：
--   owner    —— 团队创建者：可管理成员、可见可改团队内全部项目
--   writer   —— 编剧：可见，可改剧本/分镜/资产，可触发生成（花积分）
--   reviewer —— 审片：可见 + 可审核（通过/驳回资产图、分镜），不可改文字、不可触发生成
--   viewer   —— 只读：可见、可导出/下载，不可任何写操作
create table if not exists team_members (
    id          char(36)    not null primary key,
    tenant_id   char(36)    not null,
    user_id     char(36)    not null,
    role        varchar(16) not null default 'writer',
    status      varchar(16) not null default 'active',
    invited_by  char(36)             default null,
    created_at  datetime(3) not null default current_timestamp(3),
    updated_at  datetime(3) not null default current_timestamp(3) on update current_timestamp(3),
    unique key uk_team_user (tenant_id, user_id),
    key idx_team_user (user_id),
    key idx_team_tenant (tenant_id)
) engine = InnoDB default charset = utf8mb4;

-- 不做任何数据回填：
-- 回填会把「同租户的陌生注册用户」直接变成互相可见的团队成员，
-- 等于在用户没点过任何按钮的情况下放宽了 24 个项目的可见范围。
-- 团队从空开始，由 owner / 租户管理员显式邀请。
