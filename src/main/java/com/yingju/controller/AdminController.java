package com.yingju.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.yingju.common.ApiException;
import com.yingju.dto.Dtos;
import com.yingju.security.LoginUser;
import com.yingju.security.UserContext;
import com.yingju.service.AdminCatalogService;
import com.yingju.service.AdminOpsService;
import com.yingju.service.ModelFrontService;
import com.yingju.service.SysConfigService;
import com.yingju.service.VolcAssetService;
import com.yingju.util.KeyGate;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** admin 全后台（B6 批，/admin*；仅 role=admin） */
@RestController
public class AdminController {

    private final AdminCatalogService catalogService;
    private final AdminOpsService opsService;
    private final ModelFrontService modelFrontService;
    /* [B6-需求3] 火山虚拟人像库配置 */
    private final VolcAssetService volcAssetService;
    /* [v162e-4] 系统配置（生图并发度 / 上游密钥并发度，后台可改、热生效） */
    private final SysConfigService sysConfigService;
    /* [v292] 邮件服务配置（注册验证码走邮箱，参数后台可改、热生效） */
    private final com.yingju.mail.MailAdminService mailAdminService;
    /* [v294] 火山语音合成配置（数字人口播依赖它把台词变成音频） */
    private final com.yingju.service.VolcTtsService volcTtsService;
    /* [v302] 音色槽位池：运维需要能手动对账、能看还剩几个位置 */
    private final com.yingju.service.VoiceSlotService voiceSlotService;
    private final com.yingju.service.VoiceSlotReconcileJob voiceSlotReconcile;

    public AdminController(AdminCatalogService catalogService, AdminOpsService opsService,
                           ModelFrontService modelFrontService, VolcAssetService volcAssetService,
                           SysConfigService sysConfigService,
                           com.yingju.mail.MailAdminService mailAdminService,
                           com.yingju.service.VolcTtsService volcTtsService,
                           com.yingju.service.VoiceSlotService voiceSlotService,
                           com.yingju.service.VoiceSlotReconcileJob voiceSlotReconcile) {
        this.catalogService = catalogService;
        this.opsService = opsService;
        this.modelFrontService = modelFrontService;
        this.volcAssetService = volcAssetService;
        this.sysConfigService = sysConfigService;
        this.mailAdminService = mailAdminService;
        this.volcTtsService = volcTtsService;
        this.voiceSlotService = voiceSlotService;
        this.voiceSlotReconcile = voiceSlotReconcile;
    }

    /* ---------------- [v302] 音色槽位池 ---------------- */

    /**
     * 手动跑一次槽位对账。
     *
     * <p>定时任务默认半小时一次。运维在火山控制台删掉几个音色后想让位置立刻可用，
     * 总不能等半小时；排查「明明没人用却提示没位置」时也需要一个「现在就修」的按钮。
     */
    @PostMapping("/admin/voices/slot/reconcile")
    public Map<String, Object> reconcileVoiceSlots() {
        guard();
        try {
            return Map.of("ok", true, "fixed", voiceSlotReconcile.reconcile());
        } catch (Exception e) {
            /* 上游炸了不该回 500：管理页要能看到原因 */
            return Map.of("ok", false, "message", String.valueOf(e.getMessage()));
        }
    }

    /** 槽位池现状：还剩几个可分配。对账前先看这里，才知道有没有泄漏。 */
    @GetMapping("/admin/voices/slot/pool")
    public Map<String, Object> voiceSlotPool() {
        guard();
        return Map.of("free", voiceSlotService.freeCount());
    }

    /* ---------------- tenants ---------------- */

    @GetMapping("/admin/tenants")
    public Map<String, Object> listTenants() {
        guard();
        return opsService.listTenants();
    }

    @PostMapping("/admin/tenants")
    public Map<String, Object> createTenant(@RequestBody JsonNode body) {
        guard();
        return opsService.createTenant(body);
    }

    @PutMapping("/admin/tenants/{tid}")
    public Map<String, Object> updateTenant(@PathVariable("tid") String tid, @RequestBody JsonNode body) {
        guard();
        return opsService.updateTenant(tid, body);
    }

    @PatchMapping("/admin/tenants/{tid}")
    public Map<String, Object> patchTenant(@PathVariable("tid") String tid, @RequestBody JsonNode body) {
        guard();
        return opsService.updateTenant(tid, body);
    }

    @DeleteMapping("/admin/tenants/{tid}")
    public Dtos.OkResp deleteTenant(@PathVariable("tid") String tid) {
        guard();
        return opsService.deleteTenant(tid);
    }

    /* ---------------- redemption-codes ---------------- */

    @GetMapping("/admin/redemption-codes")
    public Map<String, Object> listCodes(@RequestParam(value = "tenantId", required = false) String tenantId) {
        guard();
        return opsService.listCodes(tenantId);
    }

    @PostMapping("/admin/redemption-codes")
    public Map<String, Object> genCodes(@RequestBody JsonNode body) {
        guard();
        return opsService.generateCodes(admin().id(), body);
    }

    @PostMapping("/admin/redemption-codes/void")
    public Dtos.TnVoidResp voidCodes(@RequestBody JsonNode body) {
        guard();
        return opsService.voidCodes(body);
    }

    @GetMapping("/admin/redemption-codes/history")
    public Dtos.TnHistoryResp codeHistory() {
        guard();
        return opsService.codeHistory();
    }

    /* ---------------- providers ---------------- */

    @GetMapping("/admin/providers")
    public Dtos.ProvidersResp listProviders() {
        guard();
        return new Dtos.ProvidersResp(catalogService.listProviders());
    }

    @PostMapping("/admin/providers")
    public Map<String, Object> createProvider(@RequestBody JsonNode body) {
        guard();
        return catalogService.createProvider(body);
    }

    @PostMapping("/admin/providers/{prid}/test")
    public Dtos.ProviderTestResp testProvider(@PathVariable("prid") String prid) {
        guard();
        return modelFrontService.testProvider(prid, admin().id());
    }

    @PostMapping("/admin/providers/{prid}/fetch-models")
    public Map<String, Object> fetchModels(@PathVariable("prid") String prid, @RequestBody(required = false) JsonNode body) {
        guard();
        return catalogService.fetchModels(prid, body);
    }

    @PostMapping("/admin/providers/{prid}/batch-save-models")
    public Map<String, Object> batchSaveModels(@PathVariable("prid") String prid, @RequestBody JsonNode body) {
        guard();
        return catalogService.batchSaveModels(prid, body);
    }

    @PutMapping("/admin/providers/{prid}")
    public Map<String, Object> updateProvider(@PathVariable("prid") String prid, @RequestBody JsonNode body) {
        guard();
        return catalogService.updateProvider(prid, body);
    }

    @PatchMapping("/admin/providers/{prid}")
    public Map<String, Object> patchProvider(@PathVariable("prid") String prid, @RequestBody JsonNode body) {
        guard();
        return catalogService.updateProvider(prid, body);
    }

    @DeleteMapping("/admin/providers/{prid}")
    public Dtos.OkResp deleteProvider(@PathVariable("prid") String prid) {
        guard();
        return catalogService.deleteProvider(prid);
    }

    /* ---------------- models + channels ---------------- */

    @GetMapping("/admin/models")
    public Map<String, Object> listModels() {
        guard();
        return catalogService.listModels();
    }

    @PostMapping("/admin/models")
    public Dtos.OkResp createModel(@RequestBody JsonNode body) {
        guard();
        return catalogService.createModel(body);
    }

    @GetMapping("/admin/models/{mid}/channels")
    public Map<String, Object> modelChannels(@PathVariable("mid") String mid) {
        guard();
        return catalogService.modelChannels(mid);
    }

    @PostMapping("/admin/models/{mid}/channels")
    public Dtos.OkResp addChannel(@PathVariable("mid") String mid, @RequestBody JsonNode body) {
        guard();
        return catalogService.addChannel(mid, body);
    }

    @PutMapping("/admin/models/{mid}")
    public Dtos.OkResp updateModel(@PathVariable("mid") String mid, @RequestBody JsonNode body) {
        guard();
        return catalogService.updateModel(mid, body);
    }

    @PutMapping("/admin/models/{mid}/status")
    public Dtos.OkResp setModelStatus(@PathVariable("mid") String mid, @RequestBody JsonNode body) {
        guard();
        return catalogService.setModelStatus(mid, body);
    }

    @DeleteMapping("/admin/models/{mid}")
    public Dtos.OkResp deleteModel(@PathVariable("mid") String mid) {
        guard();
        return catalogService.deleteModel(mid);
    }

    /* ---------------- model-type-options ---------------- */

    @GetMapping("/admin/model-type-options")
    public Map<String, Object> listTypeOptions() {
        guard();
        return Map.of("options", catalogService.listTypeOptionsAll());
    }

    @PostMapping("/admin/model-type-options")
    public Dtos.OkResp createTypeOption(@RequestBody JsonNode body) {
        guard();
        return catalogService.createTypeOption(body);
    }

    @PutMapping("/admin/model-type-options/{oid}")
    public Dtos.OkResp updateTypeOption(@PathVariable("oid") String oid, @RequestBody JsonNode body) {
        guard();
        return catalogService.updateTypeOption(oid, body);
    }

    @PutMapping("/admin/model-type-options/{oid}/status")
    public Dtos.OkResp setTypeOptionStatus(@PathVariable("oid") String oid, @RequestBody JsonNode body) {
        guard();
        return catalogService.setTypeOptionStatus(oid, body);
    }

    @DeleteMapping("/admin/model-type-options/{oid}")
    public Dtos.OkResp deleteTypeOption(@PathVariable("oid") String oid) {
        guard();
        return catalogService.deleteTypeOption(oid);
    }

    /* ---------------- channels ---------------- */

    @GetMapping("/admin/channels/{chid}/statistics")
    public Map<String, Object> channelStats(@PathVariable("chid") String chid) {
        guard();
        return catalogService.channelStatistics(chid);
    }

    @PutMapping("/admin/channels/{chid}/priority")
    public Dtos.OkResp moveChannel(@PathVariable("chid") String chid, @RequestBody JsonNode body) {
        guard();
        return catalogService.moveChannel(chid, body);
    }

    @PutMapping("/admin/channels/{chid}/status")
    public Dtos.OkResp setChannelStatus(@PathVariable("chid") String chid, @RequestBody JsonNode body) {
        guard();
        return catalogService.setChannelStatus(chid, body);
    }

    @PutMapping("/admin/channels/{chid}/batch-status")
    public Dtos.OkCountResp batchChannelStatus(@PathVariable("chid") String chid, @RequestBody JsonNode body) {
        guard();
        return catalogService.batchChannelStatus(body);
    }

    @PutMapping("/admin/channels/{chid}")
    public Dtos.OkResp updateChannel(@PathVariable("chid") String chid, @RequestBody JsonNode body) {
        guard();
        return catalogService.updateChannel(chid, body);
    }

    @DeleteMapping("/admin/channels/{chid}")
    public Dtos.OkResp deleteChannel(@PathVariable("chid") String chid) {
        guard();
        return catalogService.deleteChannel(chid);
    }

    /* ---------------- assets 审核 ---------------- */

    @GetMapping("/admin/assets/pending")
    public Map<String, Object> pendingAssets() {
        guard();
        return opsService.pendingAssets();
    }

    @PostMapping("/admin/assets/{aid}/approve")
    public Dtos.OkResp approveAsset(@PathVariable("aid") String aid) {
        guard();
        return opsService.approveAsset(aid);
    }

    @PostMapping("/admin/assets/{aid}/reject")
    public Dtos.OkResp rejectAsset(@PathVariable("aid") String aid, @RequestBody JsonNode body) {
        guard();
        return opsService.rejectAsset(aid, body == null ? null : (body.get("reason") == null ? null : body.get("reason").asText()));
    }

    /* ---------------- billing / packages / member-levels ---------------- */

    @GetMapping("/admin/billing")
    public Map<String, Object> billingGet() {
        guard();
        return opsService.billingGet();
    }

    @PutMapping("/admin/billing/type-multipliers")
    public Map<String, Object> setTypeMultipliers(@RequestBody JsonNode body) {
        guard();
        return opsService.setTypeMultipliers(body);
    }

    @PostMapping("/admin/billing/apply-type-rate")
    public Map<String, Object> applyTypeRate(@RequestBody JsonNode body) {
        guard();
        return opsService.applyTypeRate(body);
    }

    @PutMapping("/admin/billing/{nodeId}")
    public Dtos.OkResp updateBilling(@PathVariable("nodeId") String nodeId, @RequestBody JsonNode body) {
        guard();
        return opsService.updateBillingRule(nodeId, body);
    }

    @PostMapping("/admin/packages")
    public Map<String, Object> createPackage(@RequestBody JsonNode body) {
        guard();
        return opsService.createPackage(body);
    }

    @PutMapping("/admin/packages/{pid}")
    public Map<String, Object> updatePackage(@PathVariable("pid") String pid, @RequestBody JsonNode body) {
        guard();
        return opsService.updatePackage(pid, body);
    }

    @DeleteMapping("/admin/packages/{pid}")
    public Dtos.OkResp deletePackage(@PathVariable("pid") String pid) {
        guard();
        return opsService.deletePackage(pid);
    }

    @PutMapping("/admin/member-levels/{id}")
    public Dtos.OkResp updateMemberLevel(@PathVariable("id") String id, @RequestBody JsonNode body) {
        guard();
        return opsService.updateMemberLevel(id, body);
    }

    /* ---------------- anomalies / stats / logs ---------------- */

    @GetMapping("/admin/anomalies")
    public Map<String, Object> listAnomalies() {
        guard();
        return opsService.listAnomalies();
    }

    @PostMapping("/admin/anomalies/{id}/resolve")
    public Dtos.OkResp resolveAnomaly(@PathVariable("id") String id) {
        guard();
        return opsService.resolveAnomaly(id);
    }

    @GetMapping("/admin/stats")
    public Map<String, Object> stats() {
        guard();
        return opsService.stats();
    }

    @GetMapping("/admin/third-party-logs")
    public Map<String, Object> thirdPartyLogs(@RequestParam(value = "provider", required = false) String provider,
                                              @RequestParam(value = "model", required = false) String model,
                                              @RequestParam(value = "status", required = false) String status,
                                              @RequestParam(value = "since", required = false) String since,
                                              @RequestParam(value = "page", defaultValue = "1") int page,
                                              @RequestParam(value = "pageSize", defaultValue = "20") int pageSize) {
        return opsService.thirdPartyLogs(provider, model, status, since, page, pageSize);
    }

    @GetMapping("/admin/third-party-logs/{id}")
    public Map<String, Object> thirdPartyLogDetail(@PathVariable("id") String id) {
        guard();
        return opsService.thirdPartyLogDetail(id);
    }

    /* ---------------- [v120] 对象存储配置 ---------------- */

    @GetMapping("/admin/storage-config")
    public Dtos.StorageConfigGetResp storageConfig() {
        guard();
        return opsService.storageConfig();
    }

    /* ---------------- [v292] 邮件服务配置（后台系统设置 → 邮件服务） ---------------- */

    @GetMapping("/admin/mail-config")
    public Dtos.MailConfigGetResp mailConfig() {
        guard();
        return mailAdminService.get();
    }

    @PutMapping("/admin/mail-config")
    public Dtos.MailConfigSaveResp saveMailConfig(@RequestBody Dtos.MailConfigSaveReq req) {
        LoginUser u = guard();
        return mailAdminService.save(u.id(), req);
    }

    /** 发送自检邮件：唯一能验证「服务器/端口/加密方式/授权码」四项真对得上的手段 */
    @PostMapping("/admin/mail-config/test")
    public Dtos.OkResp testMailConfig(@RequestBody(required = false) Dtos.MailTestReq req) {
        guard();
        return mailAdminService.test(req == null ? null : req.to());
    }

    @PutMapping("/admin/storage-config")
    public Dtos.StorageConfigSaveResp saveStorageConfig(@RequestBody Dtos.StorageConfigSaveReq req) {
        LoginUser u = guard();
        // [v120] LoginUser 为 record，accessor 为 u.id()
        return opsService.saveStorageConfig(u.id(), req);
    }

    /* ---------------- [v120c] 存量存储迁移 ---------------- */

    /** 一键迁移：把存量本地对象（本地 MinIO / localhost 文件）上传到目标公网 MinIO 并替换 DB URL */
    @PostMapping("/admin/storage-migrate")
    public Dtos.StorageMigrateResp migrateStorage(@RequestBody Dtos.StorageMigrateReq req) {
        guard();
        return opsService.migrateStorage(req);
    }

    /* ---------------- [v294] 火山语音合成配置（数字人口播前置） ---------------- */

    /*
     * 🔴 为什么这三条必须单独存在：数字人口播的台词靠 TTS 变成音频才有声音，
     *    而 volc_tts_config 之前只有表、没有后台入口 —— 用户在数字人弹窗里点生成，
     *    只会看到「请到后台填入 AppID / AccessToken」，但后台根本没有那个页面。
     *    提示语指路到不存在的地方，比不提示更糟。
     */

    /** 读取火山语音合成配置（Token/Key 只回「有没有配」，真值不出库） */
    @GetMapping("/admin/volc-tts-config")
    public Dtos.VolcTtsConfigGetResp volcTtsConfig() {
        guard();
        return new Dtos.VolcTtsConfigGetResp(volcTtsService.adminGetConfig());
    }

    /** 保存配置（任一项留空 = 不修改该项） */
    @PutMapping("/admin/volc-tts-config")
    public Dtos.VolcTtsConfigSaveResp saveVolcTtsConfig(@RequestBody Dtos.VolcTtsConfigSaveReq req) {
        LoginUser u = guard();
        return volcTtsService.adminSaveConfig(u.id(), req);
    }

    /** 试音：真调一次合成验凭据（合成成功才计费，失败不扣钱） */
    @PostMapping("/admin/volc-tts-config/test")
    public Dtos.VolcTtsTestResp testVolcTts(@RequestBody(required = false) Dtos.VolcTtsTestReq req) {
        guard();
        return volcTtsService.adminTest(req == null ? null : req.text(),
                req == null ? null : req.voiceType());
    }



    /** 读取火山人像库配置（AK/SK 脱敏回显） */
    @GetMapping("/admin/volc-asset-config")
    public Dtos.VolcAssetConfigGetResp volcAssetConfig() {
        guard();
        return volcAssetService.adminGetConfig();
    }

    /** 保存火山人像库配置（AK/SK 留空不覆盖；素材组 GroupId 需由用户提供，服务不自动建组） */
    @PutMapping("/admin/volc-asset-config")
    public Dtos.VolcAssetConfigSaveResp saveVolcAssetConfig(@RequestBody Dtos.VolcAssetConfigSaveReq req) {
        LoginUser u = guard();
        return volcAssetService.adminSaveConfig(u.id(), req);
    }

    /** 凭据连通性自检：用 AK/SK 调 ListAssetGroups 验证签名是否通过（AK/SK 留空则用已存值） */
    @PostMapping("/admin/volc-asset-config/discover-project")
    public Dtos.VolcProjectDiscoverResp discoverVolcProject(@RequestBody(required = false) Dtos.VolcProjectDiscoverReq req) {
        guard();
        return volcAssetService.adminDiscoverProject(req);
    }

    /** 同步统计：角色资产总数 / 已同步 / 待同步 */
    @GetMapping("/admin/volc-asset-config/stats")
    public Dtos.VolcAssetStatsResp volcAssetStats() {
        guard();
        return volcAssetService.adminStats();
    }

    /** 批量补齐存量：把尚未同步的角色资产排队上传到火山人像库（异步） */
    @PostMapping("/admin/volc-asset-config/sync-pending")
    public Dtos.VolcSyncPendingResp volcSyncPending() {
        guard();
        return volcAssetService.adminSyncPending();
    }

    /**
     * [v175-需求5] 管理员手动重推单条资产到火山。
     * 用法：在资产管理/审核页拿到某条资产 ID，调此接口。已同步过的会先删旧素材再传新图。
     */
    @PostMapping("/admin/volc-asset-config/resync/{assetId}")
    public Dtos.VolcResyncAssetResp volcResyncAsset(@org.springframework.web.bind.annotation.PathVariable String assetId) {
        guard();
        return volcAssetService.adminResyncAsset(assetId);
    }

    /* ---------------- [v162e-4] 系统配置（并发度） ---------------- */

    /** 读取系统配置。用户诉求：「后台系统管理有个配置可以配置线程池数量」。 */
    @GetMapping("/admin/sys-configs")
    public Dtos.SysConfigListResp sysConfigs() {
        guard();
        java.util.List<com.yingju.entity.SysConfig> rows = sysConfigService.listAll();
        java.util.List<Dtos.SysConfigItemDto> items = new java.util.ArrayList<>();
        java.util.List<String> groups = new java.util.ArrayList<>();
        for (com.yingju.entity.SysConfig r : rows) {
            String[] d = SysConfigService.DEFAULTS.get(r.getConfigKey());
            String def = d == null ? "" : d[0];
            String g = r.getConfigGroup() == null || r.getConfigGroup().isBlank() ? "other" : r.getConfigGroup();
            if (!groups.contains(g)) {
                groups.add(g);
            }
            items.add(new Dtos.SysConfigItemDto(r.getConfigKey(),
                    /* [v236] 密钥类配置打码回显：保留首尾各 4 位便于核对，中间 ******。
                       前端把掩码原样回传时，SysConfigService.update 会跳过，不会覆盖真值。 */
                    SysConfigService.SECRET_KEYS.contains(r.getConfigKey())
                            ? SysConfigService.maskSecret(r.getConfigValue())
                            : r.getConfigValue(),
                    SysConfigService.SECRET_KEYS.contains(r.getConfigKey())
                            ? SysConfigService.maskSecret(def)
                            : def, g,
                    r.getValueType() == null ? "string" : r.getValueType(),
                    r.getName() == null ? r.getConfigKey() : r.getName(),
                    r.getRemark() == null ? "" : r.getRemark(),
                    /* 「已调整」判定用真值，不能用掩码后的值 */
                    !def.equals(r.getConfigValue()),
                    r.getUpdatedAt() == null ? "" : com.yingju.util.Secure.fmtCn(r.getUpdatedAt()),
                    r.getUpdatedBy() == null ? "" : r.getUpdatedBy()));
        }
        return new Dtos.SysConfigListResp(groups, items,
                KeyGate.currentMaxConcurrent(), KeyGate.currentMinGapMs());
    }

    /** 保存系统配置：保存后**立即热生效**（刷缓存 + 推 KeyGate），无需重启。 */
    @PutMapping("/admin/sys-configs")
    public Dtos.SysConfigSaveResp saveSysConfigs(@RequestBody Dtos.SysConfigSaveReq req) {
        LoginUser u = guard();
        sysConfigService.update(req == null ? null : req.values(), u.id());
        return new Dtos.SysConfigSaveResp(true,
                sysConfigService.imageBatchSize(), sysConfigService.imageTaskConcurrency(),
                KeyGate.currentMaxConcurrent(), KeyGate.currentMinGapMs(),
                "已保存并立即生效");
    }

    private LoginUser admin() {
        LoginUser u = UserContext.get();
        if (u == null) {
            throw ApiException.authExpired();
        }
        if (!u.isAdmin()) {
            throw ApiException.forbidden("需要管理员权限");
        }
        return u;
    }

    private LoginUser guard() {
        return admin();
    }
}
