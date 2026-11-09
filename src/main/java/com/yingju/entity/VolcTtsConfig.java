package com.yingju.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

/**
 * [v293] 火山语音合成凭证 volc_tts_config（单行，id=1）。
 *
 * <p><b>🔴 别和 {@link VolcAssetConfig} 混用 —— 两套完全不同的鉴权：</b>
 * <ul>
 *   <li>Ark 素材（CreateAsset/GetAsset）：AccessKeyId + SecretAccessKey，走 V4 签名</li>
 *   <li>语音合成 v1（{@code /api/v1/tts}）：AppID + AccessToken，
 *       请求头是 {@code Authorization: Bearer; <token>}（<b>分号</b>分隔，火山的历史写法）</li>
 *   <li>语音合成 v3（{@code /api/v3/tts/*}）：单个 {@code X-Api-Key}</li>
 * </ul>
 * 本表同时留着两套字段：{@code apiKey} 非空时走 v3，否则回退 v1。
 * 这样日后从 v1 迁到 v3 只改实现，不动表结构。
 */
@Data
@TableName("volc_tts_config")
public class VolcTtsConfig {

    @TableId(type = IdType.INPUT)
    private Long id;

    /** 火山语音应用 AppID（v1 鉴权） */
    private String appId;

    /** 火山语音 AccessToken（v1 鉴权；请求头 Bearer;token） */
    private String accessToken;

    /** 业务集群，大模型语音合成固定 volcano_tts */
    private String cluster;

    /** v3 鉴权用的单个 API Key；非空时优先走 v3 */
    private String apiKey;

    /**
     * [v294] v3 的 {@code X-Api-Resource-Id}。**必填头，不是可选项**。
     *
     * <p>它同时决定两件容易被忽略的事：
     * <ul>
     *   <li><b>能用哪些音色</b>：{@code seed-tts-2.0} 只能配 2.0 音色（形如 {@code *_bigtts}），
     *       {@code seed-tts-1.0} 只能配 1.0 音色（如 {@code zh_female_qingxin}）。
     *       配错不是音质差，而是直接报错。</li>
     *   <li><b>按哪个商品计费</b>：seed-tts-2.0 / seed-tts-1.0 / seed-tts-1.0-concurr 是三套价格。</li>
     * </ul>
     */
    private String apiKeyResourceId;

    /** 默认音色 voice_type（如 zh_female_qingxin） */
    private String defaultVoice;

    /** 是否启用（0/1）—— 未启用时数字人功能直接报「未配置」而不是静默出静音 */
    private Integer enabled;

    private Date updatedAt;

    private String updatedBy;
}
