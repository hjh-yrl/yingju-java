package com.yingju.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

/**
 * [v308] 形象换装-预置单品库（look_item）。
 *
 * <p>一行 = 一件可换的东西（一条裤子 / 一个发型 / 一双鞋）。
 *
 * <p><b>为什么独立于 {@link Asset}：</b>assets 挂 project_id / role_id / 审核流，是剧本资产；
 * 这里的单品只服务「我的形象 → 口播」这条线。与 V52 portrait_library 独立建表同一条理由。
 *
 * <p>🔴 {@code imageUrl} 必须是**透明底 PNG** 且**已转存本地**：
 * ① 白底会在换装时被模型当成画面内容一起贴上去（v228 造型反推踩过，透明占比实测 54.6%）；
 * ② 上游签名 URL 约 11.5 小时过期，存 URL = 整库图过一阵全裂。
 */
@Data
@TableName("look_item")
public class LookItem {

    @TableId(type = IdType.INPUT)
    private String id;

    /** 服饰 / 发型 / 鞋子（与 AssetGenService.REVERSE_LOOK_CATEGORIES 同口径） */
    private String category;

    private String name;

    /** 本地对象存储路径（透明底单品图） */
    private String imageUrl;

    /**
     * 风格分组（写实 / 二次元 / 商务 / 休闲…）。
     * 前端一次只能选同一组 —— 混搭会拼出「贴纸感」。
     */
    private String styleTag;

    /** all / male / female */
    private String gender;

    /** JSON 数组 */
    private String tags;

    /** 下架不删：已保存的换装记录还引用着这张图 */
    private Integer enabled;

    private Integer sortNo;

    /** NULL=平台预置（所有人可见）；非空=某用户自己传的 */
    private String userId;

    private Date createdAt;
    private Date updatedAt;
}
