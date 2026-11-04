package com.yingju.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.math.BigDecimal;
import java.util.Date;

/**
 * [v293] 支付配置表 sys_pay_config（后台「系统设置 → 支付服务」可改）。
 *
 * <p>单行生效：id 固定为 1。与 {@code sys_mail_config}（[v292]）、{@code sys_storage_config}（[v120]）
 * 同一套模式 —— 参数不写死在 application.yml，管理员改完即刷新，不用重启服务。
 *
 * <p>provider=off 时前端渠道显示「暂未开通」，不会出现点不动的按钮。
 * provider=epay 且 enabled=1 且 pid/私钥非空，才算具备真实收款条件（见 {@code PayConfigService#ready}）。
 */
@Data
@TableName("sys_pay_config")
public class PayConfig {

    @TableId(type = IdType.INPUT)
    private Long id;

    /** off=关闭支付 / epay=易支付 V2（RSA） / epay_v1=易支付 V1（MD5） */
    private String provider;

    /** 总开关 */
    private Integer enabled;

    /** 网关根地址，如 https://pay.powcloud.cn（不带结尾斜杠） */
    private String gateway;

    /** 商户 ID */
    private String pid;

    /**
     * [v296] 商户密钥：<b>只有 V1(MD5) 用</b>，作为 MD5 加盐的 KEY，同时也用于 api.php 查单。
     * 与下面的 {@link #privateKey}（V2 的 RSA 私钥）互不相干，两套协议各有各的凭据。
     */
    private String merchantKey;

    /** 商户私钥（PKCS#8 或 PKCS#1，代码自动适配）。后台回传一律掩码。只有 V2 用 */
    private String privateKey;

    /** 平台公钥，用于验签回调；留空时回调只当通知、以主动查单结果为准 */
    private String platformPublicKey;

    /** 后端对外根地址（含反代前缀，如 https://api.example.com/api），用于拼 notify_url */
    private String notifyBase;

    /** 前端访问根地址（如 https://app.example.com），用于拼 return_url */
    private String frontBase;

    /** 自定义金额兑换汇率：1 元 = 多少积分 */
    private BigDecimal creditRate;

    /** 自定义金额最低支付金额（元） */
    private BigDecimal minAmount;

    private Date updatedAt;
    private String updatedBy;
}
