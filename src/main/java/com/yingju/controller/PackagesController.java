package com.yingju.controller;

import com.yingju.dto.Dtos;
import com.yingju.service.PackagesService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 套餐与会员等级（B1 批）：GET /packages、GET /member-levels（列表未登录可看）。
 *
 * <p>[v293] 原来的 {@code POST /packages/order} 已删除 —— 它是「点一下就白送积分」的第二个入口
 * （直接写 status=paid 并加积分，根本不收钱）。买套餐统一走 {@code POST /pay/create}，
 * 传 {@code packageId} 即可，下单后由支付回调 / 主动查单确认到账。
 */
@RestController
public class PackagesController {

    private final PackagesService packagesService;

    public PackagesController(PackagesService packagesService) {
        this.packagesService = packagesService;
    }

    @GetMapping("/packages")
    public Dtos.PackagesResp packages() {
        return packagesService.listPackages();
    }

    @GetMapping("/member-levels")
    public Dtos.MemberLevelsResp memberLevels() {
        return packagesService.memberLevels();
    }
}
