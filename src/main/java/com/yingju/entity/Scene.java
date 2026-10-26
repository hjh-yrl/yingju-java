package com.yingju.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

/** 幕表 scenes（四层结构第三层） */
@Data
@TableName("scenes")
public class Scene {

    @TableId(type = IdType.INPUT)
    private String id;

    private String episodeId;
    private Integer sceneNo;
    private String title;
    /** [v193-需求1] 场景地点（真地名，如「城中村出租屋」「老街当铺」）。
     *  <p>与 {@link #title} 的区别：title 是**叙事标题**（「领奖日她不问钱只问账」），
     *  place 是**地点名**，用于场地资产去重出图（同一地点在不同幕里写同一个名字）。
     *  <p>NULL = 本次改动之前的老数据 → 读取侧统一回落 title，老项目行为不变。 */
    private String place;
    /** day / night */
    private String dayNight;
    /** indoor / outdoor */
    private String indoorOutdoor;
    private String summary;
    /** json 数组字符串 */
    private String characters;
    private String props;
    /** json 数组字符串（00014） */
    private String dialogues;
    private String content;
    private String endState;
    private String shootNotes;
    private Date createdAt;
    private Date updatedAt;
}
