package com.yingju.controller;

import com.yingju.common.ApiException;
import com.yingju.dto.Dtos;
import com.yingju.security.LoginUser;
import com.yingju.security.UserContext;
import com.yingju.service.TenantAdminService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** 租户子后台（B5 批 /tenant*；仅 tenant_admin + tenant_id 隔离） */
@RestController
public class TenantAdminController {

    private final TenantAdminService service;

    public TenantAdminController(TenantAdminService service) {
        this.service = service;
    }

    /* dashboard / statistics */

    @GetMapping("/tenant/dashboard")
    public Dtos.TnDashboardResp dashboard() {
        return service.dashboard(tenantAdmin().tenantId());
    }

    @GetMapping("/tenant/statistics")
    public Dtos.TnStatsResp statistics() {
        return service.statistics(tenantAdmin().tenantId());
    }

    /* users */

    @GetMapping("/tenant/users")
    public Dtos.TnUsersResp listUsers() {
        return service.listUsers(tenantAdmin().tenantId());
    }

    @PostMapping("/tenant/users")
    public Dtos.TnUserResp addUser(@RequestBody Dtos.TnAddUserReq req) {
        return service.addUser(tenantAdmin().tenantId(), req);
    }

    @PutMapping("/tenant/users/{uid}/status")
    public Dtos.OkResp setStatus(@PathVariable("uid") String uid, @RequestBody java.util.Map<String, String> body) {
        return service.setUserStatus(tenantAdmin().tenantId(), uid, body.get("status"));
    }

    @PostMapping("/tenant/users/{uid}/adjust-credits")
    public Dtos.TnAdjustResp adjustCredits(@PathVariable("uid") String uid,
                                           @RequestBody Dtos.TnAdjustCreditsReq req) {
        return service.adjustCredits(tenantAdmin().tenantId(), uid, req);
    }

    @GetMapping("/tenant/users/{uid}")
    public Dtos.TnUserResp userDetail(@PathVariable("uid") String uid) {
        return service.userDetail(tenantAdmin().tenantId(), uid);
    }

    @GetMapping("/tenant/users/{uid}/projects")
    public Dtos.TnProjectsResp userProjects(@PathVariable("uid") String uid) {
        return service.userProjects(tenantAdmin().tenantId(), uid);
    }

    @GetMapping("/tenant/users/{uid}/consumption")
    public Dtos.TnConsumptionResp userConsumption(@PathVariable("uid") String uid) {
        return service.userConsumption(uid);
    }

    /* models */

    @GetMapping("/tenant/models/available")
    public Dtos.AvailableModelsResp platformModels() {
        return service.platformModels();
    }

    @GetMapping("/tenant/models")
    public Dtos.AvailableModelsResp tenantModels() {
        return service.tenantModels(tenantAdmin().tenantId());
    }

    @PostMapping("/tenant/models")
    public Dtos.OkCountResp configureModels(@RequestBody Dtos.TnModelIdsReq req) {
        return service.configureModels(tenantAdmin().tenantId(), req.modelIds());
    }

    /* assets 审核 */

    @GetMapping("/tenant/assets/pending")
    public Dtos.TnPendingAssetsResp pendingAssets() {
        return service.pendingAssets(tenantAdmin().tenantId());
    }

    @PostMapping("/tenant/assets/{aid}/approve")
    public Dtos.OkResp approve(@PathVariable("aid") String aid) {
        return service.approveAsset(tenantAdmin().tenantId(), aid);
    }

    @PostMapping("/tenant/assets/{aid}/reject")
    public Dtos.OkResp reject(@PathVariable("aid") String aid, @RequestBody java.util.Map<String, String> body) {
        return service.rejectAsset(tenantAdmin().tenantId(), aid, body.get("reason"));
    }

    /* redemption-codes */

    @GetMapping("/tenant/redemption-codes")
    public Dtos.TnCodesResp listCodes() {
        return service.listCodes(tenantAdmin().tenantId());
    }

    @PostMapping("/tenant/redemption-codes")
    public Dtos.TnCodeGenResp generateCodes(@RequestBody Dtos.TnCodeGenReq req) {
        LoginUser u = tenantAdmin();
        return service.generateCodes(u.tenantId(), u.id(), req);
    }

    @PostMapping("/tenant/redemption-codes/void")
    public Dtos.TnVoidResp voidCodes(@RequestBody Dtos.TnVoidReq req) {
        return service.voidCodes(tenantAdmin().tenantId(), req.ids());
    }

    @GetMapping("/tenant/redemption-codes/history")
    public Dtos.TnHistoryResp codeHistory() {
        return service.codeHistory(tenantAdmin().tenantId());
    }

    private LoginUser tenantAdmin() {
        LoginUser u = UserContext.get();
        if (u == null) {
            throw ApiException.authExpired();
        }
        TenantAdminService.guardTenantAdmin(u);
        return u;
    }
}
