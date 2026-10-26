package com.yingju.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.yingju.entity.StorageConfig;
import org.apache.ibatis.annotations.Mapper;

/** 对象存储配置表（[v120] 后台可配置 MinIO / 本地） */
@Mapper
public interface StorageConfigMapper extends BaseMapper<StorageConfig> {
}
