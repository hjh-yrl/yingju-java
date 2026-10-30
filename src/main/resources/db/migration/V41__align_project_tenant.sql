-- [v274] 多租户兜底：把项目的 tenant_id 对齐到创建者的租户
--
-- 背景：团队共享走的是「项目 tenant_id ∈ 我加入的团队租户」这条路径，
-- 而项目 tenant_id 是创建时从 owner 的 users.tenant_id 抄过来的 —— 一旦历史数据抄错
-- （实测库里有 2 条：项目挂在「平台运营」，owner 却在「星芒传媒」），
-- 按团队放行的路径就会把项目暴露给错误的租户。
--
-- 这条 UPDATE 的语义是「项目归属跟随创建者」：
--   · owner 有租户 → 项目 tenant 改成 owner 的租户
--   · owner 没有租户 → 不动（保持原值，避免把项目塞进 NULL 之后谁都共享不到）
-- 幂等：跑完再跑影响 0 行。Flyway 只会执行一次，这里写 UPDATE 而不是触发器，
-- 是为了让「历史脏数据」一次性收敛，此后由 TeamAccessService.invite 的同租户校验守住新增数据。

update projects p
    join users u on u.id = p.owner_id
set p.tenant_id = u.tenant_id
where u.tenant_id is not null
  and (p.tenant_id is null or p.tenant_id <> u.tenant_id);
