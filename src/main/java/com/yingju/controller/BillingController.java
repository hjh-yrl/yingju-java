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

    @PostMapping("/points/recharge")
    public Dtos.RechargeResp recharge(@RequestBody Dtos.RechargeReq req) {
        return billingService.recharge(user().id(), req.credits());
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
