package com.yingju.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

/** 第三方请求日志表 third_party_call_logs（原始请求/响应留痕，含脱敏） */
@Data
@TableName("third_party_call_logs")
public class ThirdPartyCallLog {

    @TableId(type = IdType.INPUT)
    private String id;

    private String userId;
    private String nodeName;
    private String providerName;
    private String modelCode;
    private String upstreamModel;
    private String endpoint;
    private String method;
    /** json（已脱敏 api_key/token/secret -> ****） */
    private String requestParams;
    private Integer statusCode;
    /** json 或字符串（截 2000 容错） */
    private String responseBody;
    private String error;
    private String taskId;
    private Integer durationMs;
    private Date createdAt;
    /** 输入图片帧数（仅多模态调用有值：视频拆解的视觉理解、图像生成等；普通文本调用为 null） */
    private Integer imageFrames;
}
