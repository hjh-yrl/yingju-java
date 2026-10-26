package com.yingju.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.math.BigDecimal;

/** 计费配置表 billing_configs（节点级倍率 + 画幅/清晰度系数 + 类型倍率） */
@Data
@TableName("billing_configs")
public class BillingConfig {

    /** 主键为业务键 node_id（script/assets/storyboard/image/video/voice/subtitle/export） */
    @TableId(value = "node_id", type = IdType.INPUT)
    private String nodeId;

    private String nodeName;
    private BigDecimal tokenMultiplier;
    private BigDecimal tokenToCredit;
    private Integer alertThreshold;
    /** json 对象 {"9:16":1.0,...} */
    private String aspectMultipliers;
    /** json 对象 {"720P":1.0,"480P":0.6} */
    private String resolutionMultipliers;
    /** json 对象 */
    private String typeMultipliers;
}
