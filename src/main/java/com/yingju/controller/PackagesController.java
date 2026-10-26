package com.yingju.controller;

import com.yingju.common.ApiException;
import com.yingju.dto.Dtos;
import com.yingju.security.LoginUser;
import com.yingju.security.UserContext;
import com.yingju.service.PackagesService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** 套餐与会员等级（B1 批）：GET /packages、POST /packages/order、GET /member-levels（列表未登录可看） */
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

    @PostMapping("/packages/order")
    public Dtos.OrderResp order(@RequestBody Dtos.OrderReq req) {
        return packagesService.order(user(), req.packageId());
    }

    @GetMapping("/member-levels")
    public Dtos.MemberLevelsResp memberLevels() {
        return packagesService.memberLevels();
    }

    private LoginUser user() {
        LoginUser u = UserContext.get();
        if (u == null) {
            throw ApiException.authExpired();
        }
        return u;
    }
}
