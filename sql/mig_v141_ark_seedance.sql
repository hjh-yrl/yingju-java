-- [v141] 火山方舟 Ark 官方 Seedance 视频模型接入（只写配置，不做任何真实 API 调用）
-- 供应商 protocol = 'ark-video' → 后端网关走 /contents/generations/tasks（多模态创作）协议
-- 模型: doubao-seedance-2-0-mini-260615（火山方舟 Model ID，支持文生/图生视频，4-15s）

-- 供应商：火山方舟 Ark（视频）
INSERT INTO model_providers
  (id, name, type, api_url, models, status, latency, api_key, auth_type, custom_headers, protocol, remark, test_status, timeout, retries, created_at)
VALUES
  ('a0000000-0000-4000-8000-00000000000a', '火山方舟 Ark 视频', 'video',
   'https://ark.cn-beijing.volces.com/api/v3', '["doubao-seedance-2-0-mini-260615"]',
   'active', 0, 'ark-9f0ef288-1691-4163-b28b-f22e1b0663f2-64c2b', 'bearer', NULL,
   'ark-video', '火山方舟官方 Ark API（多模态创作协议）；Model ID 见模型目录', 'untested', 300, 2, NOW(3))
ON DUPLICATE KEY UPDATE
  name = VALUES(name), type = VALUES(type), api_url = VALUES(api_url), status = VALUES(status),
  auth_type = VALUES(auth_type), protocol = VALUES(protocol), remark = VALUES(remark), timeout = VALUES(timeout);

-- 模型目录：doubao-seedance-2-0-mini-260615（文生视频）
INSERT INTO model_catalog
  (id, provider_id, model_code, model_name, model_type, video_sub_type, is_default, status, price_rate, upstream_model, created_at, updated_at)
VALUES
  ('a0000000-0000-4000-8000-00000000000b', 'a0000000-0000-4000-8000-00000000000a',
   'doubao-seedance-2-0-mini-260615', 'Doubao-Seedance-2.0-mini', 'video', 'text2video', 0, 'enabled', 1.00,
   'doubao-seedance-2-0-mini-260615', NOW(3), NOW(3))
ON DUPLICATE KEY UPDATE
  provider_id = VALUES(provider_id), model_name = VALUES(model_name), model_type = VALUES(model_type),
  video_sub_type = VALUES(video_sub_type), status = VALUES(status), upstream_model = VALUES(upstream_model);

-- 渠道：该模型 → 该供应商（priority 1, weight 1, enabled）
INSERT INTO model_channels
  (id, model_catalog_id, provider_id, priority, weight, enabled, last_status, last_error, timeout, retries, remark, created_at, updated_at)
VALUES
  ('a0000000-0000-4000-8000-00000000000c', 'a0000000-0000-4000-8000-00000000000b',
   'a0000000-0000-4000-8000-00000000000a', 1, 1, 1, 'unknown', '', NULL, 2, '火山方舟 Ark 官方（Seedance 2.0 mini）', NOW(3), NOW(3))
ON DUPLICATE KEY UPDATE
  provider_id = VALUES(provider_id), priority = VALUES(priority), enabled = VALUES(enabled), remark = VALUES(remark);
