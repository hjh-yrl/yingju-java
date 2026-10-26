-- ============================================================
-- [v134] 积分流水：退款类记录 type 由 recharge 纠正为 refund
-- ------------------------------------------------------------
-- 背景：points_transactions.type 的列注释本就写明了
--       'consume/recharge/refund/anomaly...'，前端 types/index.ts 的
--       TxItem.type 也已声明 'recharge' | 'consume' | 'refund'，
--       但后端所有退款路径都误用了 recharge 兜底，导致：
--         1) CreditsPage「累计充值」把退款算进去 → 虚高；
--         2) 明细行按二元判断 (recharge ? 充值 : 消耗) 渲染 →
--            refund 被显示成「消耗 -xxx」，符号与语义双错。
-- 处理：只改 type，**不动 credits / balance_after / users.credits**，
--       余额与账目金额零影响，纯口径纠正。
-- 可逆：UPDATE points_transactions SET type='recharge' WHERE type='refund';
-- 幂等：WHERE 限定 type='recharge'，重复执行无副作用。
-- 保留为 recharge 的：充值 / 充值·体验套餐 / 注册赠送
--       （注册赠送按 AuthService 注释「与线上一致」保持 recharge）
-- ============================================================

UPDATE points_transactions
SET type = 'refund'
WHERE type = 'recharge'
  AND (node_name LIKE '%退款%' OR node_name = '测试补回');
