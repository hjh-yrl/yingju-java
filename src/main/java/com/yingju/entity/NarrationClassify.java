package com.yingju.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

/**
 * [v240] 口播「参考图分类」任务 narration_classifies。
 *
 * <p>流程改动（用户原话：「把图片传给大模型先进行分类，模型分类完成之后，给用户确认，
 * 然后下方的按钮才是生成提示词」）后的**前置阶段**：只做一件事 ——
 * 逐图判断它属于人物 / 场景 / 道具 / 服饰 / 发型 / 鞋 / 待分类，产出结构化数组给用户确认。
 *
 * <p><b>为什么不复用 {@link NarrationTask}</b>：那张表是「提示词生成」的状态机
 * （带 projectId 落库闸门，且会出现在右侧任务栏）。分类是弹窗内的同步等待动作，
 * 进任务栏只会让列表里出现两条互不相干的口播卡 → 独立轻表，不进任务中心。
 *
 * <p>{@code refImages} / {@code thumbImages} / {@code resultJson} 都是 String 存 JSON，
 * MyBatis-Plus 不做 TypeHandler，调用方自行序列化。
 *
 * @see com.yingju.service.NarrationService#submitClassify
 */
@Data
@TableName("narration_classifies")
public class NarrationClassify {

    @TableId(type = IdType.INPUT)
    private String id;

    private String userId;

    /** running / done / failed */
    private String status;

    /** 当前步骤文案（弹窗内按钮旁边显示） */
    private String currentStep;

    /** 原图地址数组（JSON），按上传顺序 */
    private String refImages;

    /** 缩略图地址数组（JSON），与 refImages 一一对应；空则回退用原图 */
    private String thumbImages;

    /** 归一化后的分类结果（JSON 数组字符串） */
    private String resultJson;

    private String error;

    private Date createdAt;

    private Date updatedAt;
}
