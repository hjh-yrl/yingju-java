package com.yingju.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

/**
 * 对象存储配置表 sys_storage_config（[v120] 后台可配置 MinIO / 本地）。
 * 单行生效：id=1；type=local|minio；minio 参数仅在 type=minio 时使用。
 */
@Data
@TableName("sys_storage_config")
public class StorageConfig {

    @TableId(type = IdType.INPUT)
    private Long id;

    /** local=本地磁盘 / minio=MinIO 对象存储 */
    private String type;

    /** MinIO 服务地址（如 http://localhost:9000） */
    private String endpoint;

    /** MinIO Access Key */
    private String accessKey;

    /** MinIO Secret Key */
    private String secretKey;

    /** MinIO Bucket 名 */
    private String bucket;

    /** MinIO 对象公网访问前缀（模型 API 可下载） */
    private String publicBase;

    /** 是否启用（1=生效） */
    private Integer enabled;

    private Date updatedAt;

    private String updatedBy;
}
