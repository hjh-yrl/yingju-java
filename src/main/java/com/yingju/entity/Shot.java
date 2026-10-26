package com.yingju.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.math.BigDecimal;
import java.util.Date;

/** 分镜表 shots（四层结构第四层；v41 起支持小数时长与角色状态） */
@Data
@TableName("shots")
public class Shot {

    @TableId(type = IdType.INPUT)
    private String id;

    private String projectId;
    private String sceneId;
    /** 所属用户：任务列表/失败退款归属（线上隐含列） */
    private String userId;
    private String sceneNo;
    private Integer shotNo;
    /** 景别 */
    private String shotSize;
    /** 运镜 */
    private String cameraMovement;
    private String promptImage;
    private String promptVideo;
    private String dialogue;
    private String narration;
    private String subtitleText;
    private String ttsVoice;
    private BigDecimal ttsSpeed;
    /** numeric(6,1)，支持 2.0 小数 */
    private BigDecimal durationSec;
    private String status;
    /** json（assetId 映射） */
    private String assetMap;
    private String refFrameAssetId;
    private String imageUrl;
    private String videoStatus;
    private String voiceStatus;
    private String videoUrl;
    /** v54: 配音音频 URL（TTS 生成后落库；RenderService 混音用） */
    private String voiceUrl;
    /** v56: 配音情感（前端配音节点选择，仅记录展示；不影响 TTS 请求） */
    private String voiceEmotion;
    private String title;
    private String visualDescription;
    private String motionDescription;
    private String cameraMovementDescription;
    private String characterAction;
    private String originalDialogue;
    /** json 数组 */
    private String refImages;
    private String refVideoUrl;
    /** [v221] json 数组：参考视频 URL（≤3 段，Seedance 2.0 参考生视频）；旧单值列 refVideoUrl 保留兼容 */
    private String refVideoUrls;
    /** json 数组 */
    private String linkedAssets;
    /** json（模型/尺寸/mode 等） */
    private String generationParams;
    private String firstFrameUrl;
    /** [v151] 图生视频尾帧图（首尾帧模式用），与 firstFrameUrl 配对 */
    private String lastFrameUrl;
    private Integer videoProgress;
    private String videoError;
    /** 视频异步任务 ID（8api/new-api 轮询反查；B1 批补齐） */
    private String videoTaskId;
    /** [v58c] 视频任务开始时间（提交时刻）——任务列表「总耗时」以此为准，不用 shot.created_at */
    private Date videoStartedAt;
    private String startCharacterState;
    private String endCharacterState;
    private Date createdAt;
    private Date updatedAt;
}
