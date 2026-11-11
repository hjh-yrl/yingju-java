package com.yingju.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

/**
 * [v308] 形象换装-换装记录（figure_outfit）。
 *
 * <p>一次「选好三件点生成」= 一行。记录的是**过程**（用哪张原图 + 挑了哪三件 + 哪个模型），
 * 成品最终另存进 {@link PortraitLibrary}（source='figure'）——过程与「一张可用的脸」生命周期不同。
 *
 * <p>🔴 {@code status} 是**并发闸门**，不是展示字段：
 * 扣费前必须靠 {@code UPDATE ... SET status='running' WHERE id=? AND status='pending'} 且
 * {@code affected==1} 才算抢到。禁止「先查 status 再判断」—— 两个并发请求都会读到 pending，
 * 结果是双倍扣费。
 */
@Data
@TableName("figure_outfit")
public class FigureOutfit {

    public static final String STATUS_PENDING = "pending";
    public static final String STATUS_RUNNING = "running";
    public static final String STATUS_DONE = "done";
    public static final String STATUS_FAILED = "failed";

    @TableId(type = IdType.INPUT)
    private String id;

    private String userId;

    /**
     * 用户上传的原照片（已转存本地）。
     * 🔴 换装时作为**第一张参考图**下发，顺序不能变：图1=人物照，图2+=单品，
     * 模型靠这个顺序区分「本人」与「要穿的东西」。
     */
    private String baseImageUrl;

    /** look_item.id，category=服饰 */
    private String outfitId;
    /** look_item.id，category=发型 */
    private String hairId;
    /** look_item.id，category=鞋子 */
    private String shoesId;

    /** 换装成品图（本地转存；s2v 要求宽高 300~6000px） */
    private String resultUrl;

    /** 成品存入 portrait_library 后的 id；NULL=还没保存到形象库 */
    private String portraitId;

    private String modelCode;

    /** pending / running / done / failed */
    private String status;

    /** 失败原因（给用户看的人话） */
    private String errorReason;

    /** 本次实际扣掉的积分（失败已退款时置 0，便于对账） */
    private Integer creditsCost;

    private Date createdAt;
    private Date updatedAt;
}
