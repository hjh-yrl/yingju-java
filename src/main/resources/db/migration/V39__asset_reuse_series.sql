-- [v274] 资产跨项目复用 + 系列剧分组
--
-- 背景：资产原本严格按 project_id 归属，换一部剧（系列剧的第二季）就要重新生成整套角色图，
-- 既费积分又不保证造型一致。这里加三件事：
--   1) series 表：把多部剧归到一个系列（系列只是分组，不参与权限判定，权限仍走 team_members）；
--   2) projects.series_id：项目属于哪个系列，NULL = 不属于任何系列（保持原有行为）；
--   3) assets.source_asset_id / source_project_id：复用时记下「这份资产是从哪一份拷来的」，
--      便于溯源展示（「来自《XXX》」）。复用是**拷贝**而不是引用 —— 见 AssetReuseService 的注释。

create table if not exists series (
    id          char(36)     not null primary key,
    tenant_id   char(36)              default null,
    name        varchar(80)  not null,
    description varchar(255) not null default '',
    created_by  char(36)              default null,
    created_at  datetime(3)  not null default current_timestamp(3),
    unique key uk_series_tenant_name (tenant_id, name),
    key idx_series_tenant (tenant_id)
) engine = InnoDB default charset = utf8mb4;

-- MySQL 5.7 没有 add column if not exists，靠 Flyway 只执行一次来保证幂等
alter table projects
    add column series_id char(36) default null,
    add key idx_projects_series (series_id);

alter table assets
    add column source_asset_id   char(36) default null,
    add column source_project_id char(36) default null,
    add key idx_assets_source (source_asset_id);
