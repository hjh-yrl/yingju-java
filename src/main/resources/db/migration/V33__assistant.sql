-- [v247] AI 助手（实时对话 + 改项目字段）
--
-- 设计要点：
-- ① 所有 JSON 列一律用 LONGTEXT 而非 MySQL JSON 类型 —— 前者写空串不会让整个事务回滚，
--    后者遇到非法 JSON 会直接 500（scenes 表已踩过这个坑：空串 = 非法 JSON）。
-- ② assistant_tool_calls 单独一张表而不是塞进 messages：写操作要经历
--    「模型提议 → 用户确认 → 执行」三态，中间会跨越两个 HTTP 请求，必须落库才能续上。
-- ③ assistant_usage_ledger 是"结算待办"：助手对话按 token 计费时先预扣、流结束后结算退差；
--    用户中途关页面/进程被 kill 时 finally 跑不到，靠这张表的 status='reserved' 行兜底补偿。
--    （视频生成任务的「进程被 kill 谁收尾」踩过一次，这里不再踩第二次。）

CREATE TABLE IF NOT EXISTS assistant_conversations (
  id VARCHAR(36) NOT NULL,
  user_id VARCHAR(36) NOT NULL,
  tenant_id VARCHAR(36) NULL,
  project_id VARCHAR(36) NULL COMMENT '对话发生时所在项目（上下文来源，可为空）',
  page_context VARCHAR(64) NOT NULL DEFAULT '' COMMENT '页面语义，如「分镜管理」',
  title VARCHAR(200) NOT NULL DEFAULT '' COMMENT '取首条用户消息前 40 字',
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  KEY idx_ac_user (user_id, updated_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='AI 助手会话';

CREATE TABLE IF NOT EXISTS assistant_messages (
  id VARCHAR(36) NOT NULL,
  conversation_id VARCHAR(36) NOT NULL,
  role VARCHAR(16) NOT NULL COMMENT 'user / assistant / tool',
  content LONGTEXT NULL,
  reasoning LONGTEXT NULL COMMENT '模型思考过程（reasoning_content），前端折叠显示',
  tool_calls LONGTEXT NULL COMMENT '模型发起的工具调用数组 JSON（原样存档，便于复现）',
  tool_call_id VARCHAR(80) NULL COMMENT 'role=tool 时对应哪一次调用',
  tokens_in INT NOT NULL DEFAULT 0,
  tokens_out INT NOT NULL DEFAULT 0,
  model_code VARCHAR(64) NOT NULL DEFAULT '',
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  KEY idx_am_conv (conversation_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='AI 助手消息';

CREATE TABLE IF NOT EXISTS assistant_tool_calls (
  id VARCHAR(36) NOT NULL,
  conversation_id VARCHAR(36) NOT NULL,
  user_id VARCHAR(36) NOT NULL,
  tool_name VARCHAR(64) NOT NULL,
  args_json LONGTEXT NULL COMMENT '白名单过滤前的原始参数（留证）',
  applied_json LONGTEXT NULL COMMENT '白名单过滤后真正会执行的参数',
  ignored_keys VARCHAR(500) NOT NULL DEFAULT '' COMMENT '被白名单丢弃的字段名，回报给模型和用户',
  diff_json LONGTEXT NULL COMMENT '改前/改后对比，由后端计算（不听模型描述）',
  result_json LONGTEXT NULL,
  status VARCHAR(16) NOT NULL DEFAULT 'pending' COMMENT 'pending/executed/rejected/failed/auto',
  charge_credits INT NOT NULL DEFAULT 0,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  finished_at DATETIME(3) NULL,
  PRIMARY KEY (id),
  KEY idx_atc_conv (conversation_id, created_at),
  KEY idx_atc_user (user_id, created_at),
  KEY idx_atc_status (status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='AI 助手工具调用（写操作需二次确认）';

CREATE TABLE IF NOT EXISTS assistant_usage_ledger (
  id VARCHAR(36) NOT NULL,
  user_id VARCHAR(36) NOT NULL,
  conversation_id VARCHAR(36) NOT NULL,
  tokens_in INT NOT NULL DEFAULT 0,
  tokens_out INT NOT NULL DEFAULT 0,
  reserved_credits INT NOT NULL DEFAULT 0 COMMENT '请求前预扣',
  settled_credits INT NOT NULL DEFAULT 0 COMMENT '按实际 token 结算（多退少补）',
  status VARCHAR(16) NOT NULL DEFAULT 'reserved' COMMENT 'reserved/settled',
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  settled_at DATETIME(3) NULL,
  PRIMARY KEY (id),
  KEY idx_aul_status (status, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='AI 助手计费台账（结算待办兜底）';
