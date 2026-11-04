package com.yingju.controller;

import com.yingju.common.ApiException;
import com.yingju.dto.Dtos;
import com.yingju.security.LoginUser;
import com.yingju.security.UserContext;
import com.yingju.service.BillingService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** 用户中心积分/兑换码（B1 批）：/points*、/credits* */
@RestController
public class BillingController {

    private final BillingService billingService;

    public BillingController(BillingService billingService) {
        this.billingService = billingService;
    }

    @GetMapping("/points")
    public Dtos.PointsResp points() {
        return billingService.listPoints(user().id());
    }

    /**
     * [v293] ⚠️ 仅管理员可调。原来这里是「传多少 credits 就白加多少」——
     * 任何登录用户（含刚注册的小号）POST 一个 {"credits":999999} 就能拿到无限积分，
     * 而积分背后是火山的真实调用成本。普通用户充值必须走 {@code POST /pay/create} 真实付款。
     *
     * <p>保留此接口是给管理员自测/补账用；对外不再暴露。
     */
    @PostMapping("/points/recharge")
    public Dtos.RechargeResp recharge(@RequestBody Dtos.RechargeReq req) {
        LoginUser u = user();
        if (!u.isAdmin()) {
            throw ApiException.forbidden("充值请通过支付页面完成");
        }
        return billingService.recharge(u.id(), req.credits());
    }

    @PostMapping("/points/consume")
    public Dtos.ConsumeResp consume(@RequestBody Dtos.ConsumeReq req) {
        return billingService.consume(user(), req);
    }

    @PostMapping("/credits/redeem")
    public Dtos.RedeemResp redeem(@RequestBody Dtos.RedeemReq req) {
        return billingService.redeem(user().id(), req.code());
    }

    @GetMapping("/credits/redeem-history")
    public Dtos.RedeemHistoryResp redeemHistory() {
        return billingService.redeemHistory(user().id());
    }

    private LoginUser user() {
        LoginUser u = UserContext.get();
        if (u == null) {
            throw ApiException.authExpired();
        }
        return u;
    }
}
