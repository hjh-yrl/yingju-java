package com.yingju.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.math.BigDecimal;
import java.util.Date;

/**
 * 充值订单表 recharge_orders
 *
 * <p>[v293] 接真实支付后补齐支付字段。状态机：
 * <pre>
 *   pending ──(查单 status=1)──&gt; paid ──(退款)──&gt; refunded
 *      └────(超时未支付)────&gt; closed
 * </pre>
 * 只有 {@code paid} 才允许加积分，且加积分必须用 {@code UPDATE ... WHERE status='pending'}
 * 的影响行数做幂等 —— 平台回调会重复推送。
 */
@Data
@TableName("recharge_orders")
public class RechargeOrder {

    @TableId(type = IdType.INPUT)
    private String id;

    /** 提交给支付平台的商户订单号；历史白送单为 NULL */
    private String outTradeNo;

    private String userId;
    private String packageId;
    private BigDecimal originalPrice;
    private BigDecimal actualPrice;
    private Integer credits;
    private Integer bonusCredits;

    /** pending / paid / closed / refunded */
    private String status;

    /** epay / legacy / admin */
    private String payChannel;

    /** 支付平台订单号 trade_no */
    private String transactionId;

    /** 第三方（微信/支付宝）订单号 api_trade_no */
    private String apiTradeNo;

    /** 平台返回的发起支付类型：qrcode / jump / html */
    private String payType;

    /** 支付成功时间（查单确认的时间，不是下单时间） */
    private Date paidAt;

    /** 订单过期时间，过期后不再轮询查单 */
    private Date expiredAt;

    /** 原始回调/查单报文，排障时唯一能查的证据 */
    private String notifyPayload;

    private Date createdAt;
}
