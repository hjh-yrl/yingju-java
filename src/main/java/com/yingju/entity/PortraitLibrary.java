package com.yingju.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

/**
 * [v292] 本地虚拟人像库（portrait_library）。
 *
 * <p><b>为什么独立于 {@link Asset}：</b>人像库选完直接生成口播视频，不参与剧本资产体系；
 * assets 挂着 project_id / role_id / 审核流，塞进去会污染资产树。详见 V52 迁移的注释。
 *
 * <p>🔴 {@code imageUrl} 必须是**已转存到本地对象存储**的地址。
 * 火山 {@code GetAsset} 返回的 URL 带 {@code X-Tos-Expires} 签名（实测约 11.5 小时），
 * 过期即 403 —— 直接存火山 URL 会让整库的图在半天后全部裂掉。
 */
@Data
@TableName("portrait_library")
public class PortraitLibrary {

    @TableId(type = IdType.INPUT)
    private String id;

    /** 形象名（用户可改） */
    private String name;

    /** volc_preset=火山预置人像库 / volc_private=自己火山素材组 / upload=本地上传 */
    private String source;

    /** 火山素材 ID（source=volc_* 时必填）；唯一索引防重复入库 */
    private String volcAssetId;

    /** 本地对象存储地址（唯一可信图地址，非火山签名 URL） */
    private String imageUrl;

    /** 图片宽高（s2v 要求 300~6000px） */
    private Integer width;
    private Integer height;

    /** JSON 数组，如 ["female","young","写实"] */
    private String tags;

    /** 是否启用；下架不删，避免已引用它的任务找不到图 */
    private Integer enabled;

    /** 排序权重（小在前） */
    private Integer sortNo;

    /** NULL=平台公共；非空=某用户私有 */
    private String userId;

    private Date createdAt;
    private Date updatedAt;
}
