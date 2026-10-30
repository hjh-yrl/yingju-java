-- [v274] 剧本 / 分镜 版本历史与回滚
--
-- 为什么快照不存 scripts.content：那一列只是「目录摘要」（集标题 + 幕数），
-- 真正的正文在 episodes + scenes（含 dialogues JSON），分镜在 shots + shot_lenses。
-- 拿 scripts.content 当快照，回滚会把正文全丢了。
--
-- 为什么不在每次保存时自动落版本：剧本页几乎每个输入框都实时落库，
-- 自动快照一天能堆几千条，表会被撑爆且列表没法看。
-- 落版本只在「明确的重量级动作」上：生成完成 / 剧集重写 / 导入 / 手动保存 / 回滚前。
create table if not exists content_versions (
    id          char(36)    not null primary key,
    project_id  char(36)    not null,
    /* script = 剧本（episodes + scenes）；storyboard = 分镜（shots + shot_lenses） */
    kind        varchar(16) not null,
    /* 同一项目同一 kind 内递增，从 1 开始；不因删除而重排（历史编号必须稳定） */
    version_no  int         not null,
    /* 完整快照 JSON。mediumtext 是为了 77 幕级剧本（实测正文 JSON 约 300~600KB） */
    snapshot    mediumtext  not null,
    /* 集数（剧本）或镜头数（分镜），列表页展示用，避免为了显示条数去解析快照 */
    item_count  int         not null default 0,
    /* 人话摘要：「3 集 12 幕 64 条对白」 */
    summary     varchar(255) not null default '',
    /* manual / generate / rewrite / import / rollback */
    source      varchar(32) not null default 'manual',
    created_by  char(36)             default null,
    created_at  datetime(3) not null default current_timestamp(3),
    unique key uk_cv_proj_kind_ver (project_id, kind, version_no),
    key idx_cv_proj_kind (project_id, kind, created_at)
) engine = InnoDB default charset = utf8mb4;
