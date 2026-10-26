package com.yingju.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

/**
 * [B6-需求3] 火山虚拟人像库配置表 volc_asset_config（单行，id=1）。
 *
 * <p>v4 改造：由「Modelink 代理 + 单值 API Key」改为「火山官方 Ark + AK/SK 双凭据」。
 * 存储 AccessKeyId / SecretAccessKey / ProjectName(默认 default) / 素材组 GroupId。
 * 素材组由用户在火山控制台自行创建，本系统只负责往指定组插入素材。
 */
@Data
@TableName("volc_asset_config")
public class VolcAssetConfig {

    @TableId(type = IdType.AUTO)
    private Long id;

    /** 火山 AccessKeyId（AKLT 开头），V4 签名用 */
    private String accessKey;

    /** 火山 SecretAccessKey，V4 签名用 */
    private String secretKey;

    /** 火山项目名，默认 default（素材组与其素材必须用同一值） */
    private String projectName;

    /** 虚拟人像素材组 Id（group-...）—— 由用户在火山控制台创建后填入 */
    private String assetGroupId;

    /** 是否启用同步（0/1） */
    private Integer enabled;

    private Date updatedAt;

    private String updatedBy;
}
