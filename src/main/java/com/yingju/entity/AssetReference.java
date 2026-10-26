package com.yingju.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

/** 资产引用表 asset_references（同资产+同镜头去重） */
@Data
@TableName("asset_references")
public class AssetReference {

    @TableId(type = IdType.INPUT)
    private String id;

    private String assetId;
    private String projectId;
    private String sceneId;
    private String shotId;
    private String userId;
    private Date createdAt;
}
