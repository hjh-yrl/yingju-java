package com.yingju.controller;

import com.yingju.common.ApiException;
import com.yingju.dto.Dtos;
import com.yingju.security.LoginUser;
import com.yingju.security.UserContext;
import com.yingju.service.MyCenterService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** 用户中心只读（B1 批）：GET /call-logs、GET /my-tenant */
@RestController
public class MyCenterController {

    private final MyCenterService myCenterService;

    public MyCenterController(MyCenterService myCenterService) {
        this.myCenterService = myCenterService;
    }

    @GetMapping("/call-logs")
    public Dtos.CallLogsResp callLogs() {
        return myCenterService.callLogs(user().id());
    }

    @GetMapping("/my-tenant")
    public Dtos.MyTenantResp myTenant() {
        return myCenterService.myTenant(user().tenantId());
    }

    private LoginUser user() {
        LoginUser u = UserContext.get();
        if (u == null) {
            throw ApiException.authExpired();
        }
        return u;
    }
}
