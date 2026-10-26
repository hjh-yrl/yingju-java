package com.yingju.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.math.BigDecimal;
import java.util.Date;

/** [v89] 分镜镜头 shot_lenses：一个分镜（shots 行 = SB01）拆成多个镜头（SH01/SH02/...）。
 *  用户口径：「SB01 相当于一个分镜，SH01 是 SB01 的分镜镜头」，镜头生成 = 针对该分镜生成其镜头列表。 */
@Data
@TableName("shot_lenses")
public class ShotLens {

    @TableId(type = IdType.INPUT)
    private String id;

    /** 所属分镜 id（shots.id） */
    private String shotId;
    /** 项目 id */
    private String projectId;
    /** 镜头序号（SH01/SH02...） */
    private Integer lensNo;
    /** 镜头标题 */
    private String title;
    /** 景别 */
    private String shotSize;
    /** 机位角度（[v154] 由自由句改为枚举：平视/俯拍/仰拍/过肩/主观POV/侧拍） */
    private String cameraPosition;
    /** 运镜类型（[v154] 取值收敛为 DirectorDict.MOVEMENT） */
    private String cameraMovement;
    /** 镜头情绪 */
    private String mood;
    /** 运镜描述 */
    private String cameraDescription;
    /** 人物动作 */
    private String characterAction;
    /** [v138] 旁白/画外音原文（剧本中「【旁白】xxx」行） */
    private String narration;
    /** 原文对白 */
    private String originalDialogue;
    /** 时长（秒） */
    private BigDecimal durationSec;

    /** [v162] 在所属分镜内的起始秒（视频拆解按「分镜→镜头」两级落库时用） */
    private BigDecimal startSec;

    /** [v154 导演表] 轴线：LR / RL / -（正反打锁轴用） */
    private String axis;
    /** [v154 导演表] 情绪节拍：铺垫/推进/冲突/爆发/回落 */
    private String beat;
    /** [v154 导演表] 声音设计：环境声/音效为主/静场/无 */
    private String soundDesign;

    private Date createdAt;
    private Date updatedAt;
}
