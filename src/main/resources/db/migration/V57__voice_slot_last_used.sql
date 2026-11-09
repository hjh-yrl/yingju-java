-- [v302] 槽位「最后使用时间」：LRU 回收的判据。
--
-- 背景：火山账号下只有 22 个音色槽位，全平台共享。若某人复刻后一直不用、
-- 也不删，槽位就被永久占着，新人来了只能被拒。产品决策是**满了回收最久未用的那一个**
-- 把位置让出来，所以必须有「这个音色多久没被用过」这个时间。
--
-- NULL 表示「建好了但一次都没合用过」—— 排序时用 created_at 兜底，
-- 让它优先于真正被用过的音色被回收（没用过的损失最小）。
ALTER TABLE voice_slot_claim
  ADD COLUMN last_used_at DATETIME NULL
    COMMENT '最近一次被用于合成的时间；NULL=建好后还没用过',
  ADD KEY idx_vsc_last_used (last_used_at);
