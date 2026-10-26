-- [v120] 存储配置表：后台「系统设置 → 对象存储」读写（MinIO / 本地）
--   单行配置：id=1 为当前生效配置；type=local|minio；minio 参数仅在 type=minio 时使用。
--   secret_key 明文存储（内网管理后台使用，与 model_providers.api_key 一致口径）。
CREATE TABLE IF NOT EXISTS sys_storage_config (
  id            BIGINT       NOT NULL COMMENT '配置主键（固定 1）',
  type          VARCHAR(16)  NOT NULL DEFAULT 'local' COMMENT '存储类型：local=本地磁盘 / minio=MinIO 对象存储',
  endpoint      VARCHAR(255) NOT NULL DEFAULT '' COMMENT 'MinIO 服务地址（如 http://localhost:9000）',
  access_key    VARCHAR(128) NOT NULL DEFAULT '' COMMENT 'MinIO Access Key',
  secret_key    VARCHAR(128) NOT NULL DEFAULT '' COMMENT 'MinIO Secret Key',
  bucket        VARCHAR(128) NOT NULL DEFAULT 'yingju' COMMENT 'MinIO Bucket 名',
  public_base   VARCHAR(255) NOT NULL DEFAULT '' COMMENT 'MinIO 对象公网访问前缀（模型 API 可下载）',
  enabled       TINYINT      NOT NULL DEFAULT 1 COMMENT '是否启用该配置（1=生效）',
  updated_at    DATETIME(3)  DEFAULT NULL,
  updated_by    VARCHAR(64)  DEFAULT NULL COMMENT '最后修改人',
  PRIMARY KEY (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='对象存储配置（v120，后台可配置）';

-- 初始化默认行（local，与 yml 兜底一致）
INSERT INTO sys_storage_config (id, type, endpoint, access_key, secret_key, bucket, public_base, enabled, updated_at)
VALUES (1, 'local', '', '', '', 'yingju', '', 1, NOW(3))
ON DUPLICATE KEY UPDATE id = id;
