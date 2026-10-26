package com.yingju.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

/**
 * 资产图片历史 asset_images（v73）。
 * 一个资产可有多张生成图片（生成/重生成/上传各留一条），逐张可审核（draft/approved/rejected）。
 */
@Data
@TableName("asset_images")
public class AssetImage {

    @TableId(type = IdType.INPUT)
    private String id;

    private String assetId;
    /** 产生该图的用户 */
    private String userId;
    private String imageUrl;
    /** draft 草稿（默认） / approved 已批准 / rejected 已拒绝 */
    private String reviewStatus;
    private String modelCode;
    /** 生成用提示词 */
    private String prompt;
    /** generate 生成 / regenerate 重生成 / upload 上传 */
    private String source;
    private Date createdAt;
}
