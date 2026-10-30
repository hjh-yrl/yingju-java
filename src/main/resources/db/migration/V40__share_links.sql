-- [v274] 成片分享链接
--
-- 需求：把做好的成片发出去，对方不用注册也能播放 / 下载。
-- 设计取舍：
--   1) 链接用**随机 code**（不是项目 id）—— 链接本身就是凭证，不能让人靠改 id 遍历别人的成片；
--   2) enabled 开关而不是直接删行：关掉分享后旧链接立刻失效，但「谁在什么时候分享过」留有痕迹；
--   3) expires_at 可空（永不过期），前端默认给 7 天，避免链接被贴到群里永久生效；
--   4) view_count 只做粗统计（不做去重），用来判断链接有没有真的被打开过。

create table if not exists share_links (
    id          varchar(24)  not null primary key,   -- 公开访问码（随机 16 位，前端路由 /s/:code）
    project_id  char(36)     not null,
    output_id   varchar(64)           default null,  -- null = 分享整个项目的全部成片
    title       varchar(120) not null default '',
    created_by  char(36)              default null,
    enabled     tinyint(1)   not null default 1,
    expires_at  datetime(3)           default null,
    view_count  int          not null default 0,
    created_at  datetime(3)  not null default current_timestamp(3),
    key idx_share_project (project_id),
    key idx_share_output (output_id)
) engine = InnoDB default charset = utf8mb4;
