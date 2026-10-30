-- [v283] 渲染任务调度权入库：从「进程内 Set 去重」改为「DB 认领 + 心跳 + 孤儿回收」
-- 原实现 renderInFlight 是 ConcurrentHashMap.newKeySet()：
--   ① 重启即清空 → render_outputs 里 status='rendering' 的行永久卡死，没人再碰它；
--   ② 多实例各自持有一份，A 实例不知道 B 实例在跑，同一集会并行渲染；
--   ③ 进程被 kill 时无法判断任务是真的在跑还是已经死了。
-- 改为：pending → CAS 认领 → rendering（带 owner/heartbeat）→ done/failed，
--   心跳超时视为孤儿，可被重新认领（retry_count 限次防死循环）。

ALTER TABLE render_outputs
  ADD COLUMN owner VARCHAR(96) NULL COMMENT '认领该任务的实例标识（hostname:pid:rand），重启后必然变化',
  ADD COLUMN heartbeat_at DATETIME(3) NULL COMMENT '最后一次心跳时间，超时视为孤儿',
  ADD COLUMN started_at DATETIME(3) NULL COMMENT '本次认领开始时间',
  ADD COLUMN retry_count INT NOT NULL DEFAULT 0 COMMENT '被回收后重新认领的次数，超上限置 failed',
  ADD COLUMN burn_subtitle TINYINT(1) NOT NULL DEFAULT 1 COMMENT '是否烧录字幕；恢复任务时必须知道原始参数，否则重跑结果不一致';

-- 孤儿扫描：status='rendering' AND heartbeat_at < 阈值
CREATE INDEX idx_render_outputs_status_heartbeat ON render_outputs (status, heartbeat_at);
-- 同项目同集查重（提交时判断是否已有在跑的任务）
CREATE INDEX idx_render_outputs_proj_ep_status ON render_outputs (project_id, episode_no, status);
