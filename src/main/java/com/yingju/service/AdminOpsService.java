package com.yingju.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yingju.common.ApiException;
import com.yingju.dto.Dtos;
import com.yingju.dto.Mappers;
import com.yingju.entity.Anomaly;
import com.yingju.entity.ApiCallLog;
import com.yingju.entity.Asset;
import com.yingju.entity.BillingConfig;
import com.yingju.entity.MemberLevel;
import com.yingju.entity.ModelCatalog;
import com.yingju.entity.ModelProvider;
import com.yingju.entity.Package;
import com.yingju.entity.PointsTransaction;
import com.yingju.entity.Project;
import com.yingju.entity.RedemptionCode;
import com.yingju.entity.RechargeOrder;
import com.yingju.entity.Tenant;
import com.yingju.entity.ThirdPartyCallLog;
import com.yingju.entity.User;
import com.yingju.mapper.AnomalyMapper;
import com.yingju.mapper.ApiCallLogMapper;
import com.yingju.mapper.AssetMapper;
import com.yingju.mapper.BillingConfigMapper;
import com.yingju.mapper.MemberLevelMapper;
import com.yingju.mapper.ModelCatalogMapper;
import com.yingju.mapper.ModelProviderMapper;
import com.yingju.mapper.PackageMapper;
import com.yingju.mapper.PointsTransactionMapper;
import com.yingju.mapper.ProjectMapper;
import com.yingju.mapper.RechargeOrderMapper;
import com.yingju.mapper.RedemptionCodeMapper;
import com.yingju.mapper.TenantMapper;
import com.yingju.mapper.ThirdPartyCallLogMapper;
import com.yingju.mapper.UserMapper;
import com.yingju.util.Secure;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * admin 运营侧（B6 批，对齐线上 /admin/tenants、redemption-codes、assets、billing、packages、
 * member-levels、anomalies、stats、third-party-logs）：平台级管理 + 统计 + 三方日志查询。
 */
@Slf4j
@Service
public class AdminOpsService {

    private final TenantMapper tenantMapper;
    private final UserMapper userMapper;
    private final ProjectMapper projectMapper;
    private final PointsTransactionMapper txMapper;
    private final ApiCallLogMapper apiCallLogMapper;
    private final RechargeOrderMapper orderMapper;
    private final AssetMapper assetMapper;
    private final BillingConfigMapper billingConfigMapper;
    private final PackageMapper packageMapper;
    private final MemberLevelMapper memberLevelMapper;
    private final AnomalyMapper anomalyMapper;
    private final RedemptionCodeMapper codeMapper;
    private final ModelProviderMapper providerMapper;
    private final ModelCatalogMapper catalogMapper;
    private final ThirdPartyCallLogMapper thirdPartyLogMapper;
    private final AdminCatalogService catalogService;
    private final ObjectMapper om;
    /* [v120] 对象存储后台配置 */
    private final com.yingju.mapper.StorageConfigMapper storageConfigMapper;
    private final com.yingju.storage.DynamicStorageService storageService;

    public AdminOpsService(TenantMapper tenantMapper, UserMapper userMapper, ProjectMapper projectMapper,
                           PointsTransactionMapper txMapper, ApiCallLogMapper apiCallLogMapper,
                           RechargeOrderMapper orderMapper, AssetMapper assetMapper,
                           BillingConfigMapper billingConfigMapper, PackageMapper packageMapper,
                           MemberLevelMapper memberLevelMapper, AnomalyMapper anomalyMapper,
                           RedemptionCodeMapper codeMapper, ModelProviderMapper providerMapper,
                           ModelCatalogMapper catalogMapper, ThirdPartyCallLogMapper thirdPartyLogMapper,
                           AdminCatalogService catalogService, ObjectMapper om,
                           com.yingju.mapper.StorageConfigMapper storageConfigMapper,
                           com.yingju.storage.DynamicStorageService storageService) {
        this.tenantMapper = tenantMapper;
        this.userMapper = userMapper;
        this.projectMapper = projectMapper;
        this.txMapper = txMapper;
        this.apiCallLogMapper = apiCallLogMapper;
        this.orderMapper = orderMapper;
        this.assetMapper = assetMapper;
        this.billingConfigMapper = billingConfigMapper;
        this.packageMapper = packageMapper;
        this.memberLevelMapper = memberLevelMapper;
        this.anomalyMapper = anomalyMapper;
        this.codeMapper = codeMapper;
        this.providerMapper = providerMapper;
        this.catalogMapper = catalogMapper;
        this.thirdPartyLogMapper = thirdPartyLogMapper;
        this.catalogService = catalogService;
        this.om = om;
        this.storageConfigMapper = storageConfigMapper;
        this.storageService = storageService;
    }

    /* ================= tenants ================= */

    public Map<String, Object> listTenants() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Tenant t : tenantMapper.selectList(new LambdaQueryWrapper<Tenant>().orderByAsc(Tenant::getCreatedAt))) {
            out.add(tenantMap(t));
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("tenants", out);
        return m;
    }

    public Map<String, Object> createTenant(JsonNode body) {
        String name = nz(text(body, "name")).trim();
        if (name.isEmpty()) {
            throw ApiException.badRequest("租户名称不能为空");
        }
        String adminPhone = nz(text(body, "tenantAdminPhone")).trim();
        String adminName = nz(text(body, "tenantAdminName")).trim();
        if (!adminPhone.isEmpty() && !adminPhone.matches("^1[3-9]\\d{9}$")) {
            throw ApiException.badRequest("租户管理员手机号格式不正确");
        }
        String tid = Secure.uuid();
        Date now = new Date();
        Tenant t = new Tenant();
        t.setId(tid);
        t.setName(name);
        t.setStatus(nz(text(body, "status"), "enabled"));
        t.setQuota(body.get("quota") == null ? 100000 : body.get("quota").asInt());
        t.setUsedQuota(0);
        t.setUserCount(1);
        t.setProjectCount(0);
        JsonNode perms = body.get("permissions");
        t.setPermissions(perms != null && perms.isArray() ? perms.toString() : "[]");
        t.setCreatedAt(now);
        tenantMapper.insert(t);
        if (!adminPhone.isEmpty()) {
            User dup = userMapper.selectOne(new LambdaQueryWrapper<User>().eq(User::getPhone, adminPhone).last("limit 1"));
            if (dup == null) {
                User u = new User();
                u.setId(Secure.uuid());
                u.setUsername("admin_" + adminPhone.substring(adminPhone.length() - 4));
                u.setPasswordHash(Secure.hashPassword(adminPhone.substring(adminPhone.length() - 6)));
                u.setNickname(adminName.isEmpty() ? "租户管理员" : adminName);
                u.setPhone(adminPhone);
                u.setTenantId(tid);
                u.setRole("tenant_admin");
                u.setCredits(5000);
                u.setMemberLevel("L1");
                u.setStatus("active");
                u.setCreatedAt(now);
                userMapper.insert(u);
            } else {
                userMapper.update(null, new LambdaUpdateWrapper<User>()
                        .set(User::getTenantId, tid)
                        .set(User::getRole, "tenant_admin")
                        .eq(User::getId, dup.getId()));
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("tenant", tenantMap(tenantMapper.selectById(tid)));
        return out;
    }

    public Map<String, Object> updateTenant(String tid, JsonNode body) {
        Tenant t = tenantMapper.selectById(tid);
        if (t == null) {
            throw ApiException.notFound("租户不存在");
        }
        LambdaUpdateWrapper<Tenant> uw = new LambdaUpdateWrapper<Tenant>().eq(Tenant::getId, tid);
        if (has(body, "name")) {
            uw.set(Tenant::getName, text(body, "name"));
        }
        if (has(body, "status")) {
            uw.set(Tenant::getStatus, text(body, "status"));
        }
        if (body.get("quota") != null) {
            uw.set(Tenant::getQuota, body.get("quota").asInt());
        }
        if (body.get("permissions") != null && body.get("permissions").isArray()) {
            uw.set(Tenant::getPermissions, body.get("permissions").toString());
        }
        tenantMapper.update(null, uw);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("tenant", tenantMap(tenantMapper.selectById(tid)));
        return out;
    }

    public Dtos.OkResp deleteTenant(String tid) {
        tenantMapper.deleteById(tid);
        return new Dtos.OkResp(true);
    }

    private Map<String, Object> tenantMap(Tenant t) {
        if (t == null) {
            return null;
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", t.getId());
        m.put("name", nz(t.getName()));
        m.put("status", nz(t.getStatus(), "enabled"));
        m.put("quota", nzInt(t.getQuota()));
        m.put("usedQuota", nzInt(t.getUsedQuota()));
        m.put("userCount", nzInt(t.getUserCount()));
        m.put("projectCount", nzInt(t.getProjectCount()));
        m.put("createdAt", Secure.fmtCn(t.getCreatedAt()));
        m.put("permissions", Mappers.parseNode(t.getPermissions()));
        m.put("tenantAdminPhone", "");
        m.put("tenantAdminName", "");
        return m;
    }

    /* ================= redemption-codes ================= */

    public Map<String, Object> listCodes(String tenantIdFilter) {
        QueryWrapper<RedemptionCode> qw = new QueryWrapper<>();
        if (tenantIdFilter != null && !"all".equals(tenantIdFilter) && !tenantIdFilter.isBlank()) {
            qw.eq("tenant_id", tenantIdFilter);
        }
        qw.orderByDesc("created_at").last("limit 500");
        List<RedemptionCode> rows = codeMapper.selectList(qw);
        Long total = codeMapper.selectCount(tenantIdFilter != null && !"all".equals(tenantIdFilter)
                ? new LambdaQueryWrapper<RedemptionCode>().eq(RedemptionCode::getTenantId, tenantIdFilter)
                : new LambdaQueryWrapper<RedemptionCode>());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("codes", codeRows(rows));
        out.put("total", total == null ? 0 : total.intValue());
        return out;
    }

    public Map<String, Object> generateCodes(String adminId, JsonNode body) {
        int count = Math.min(200, Math.max(1, body.get("count") == null ? 10 : body.get("count").asInt()));
        int credits = body.get("credits") == null ? 0 : body.get("credits").asInt();
        if (credits <= 0) {
            throw ApiException.badRequest("面值必须为正数");
        }
        String tenantId = body.get("tenantId") != null && !body.get("tenantId").isNull()
                ? body.get("tenantId").asText() : null;
        int days = body.get("expireDays") == null || body.get("expireDays").asInt() <= 0
                ? 365 : body.get("expireDays").asInt();
        Date expireAt = new Date(System.currentTimeMillis() + (long) days * 86400_000);
        Date now = new Date();
        List<RedemptionCode> rows = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            RedemptionCode rc = new RedemptionCode();
            rc.setId(Secure.uuid());
            rc.setCode(genCode());
            rc.setTenantId(tenantId);
            rc.setCredits(credits);
            rc.setStatus(0);
            rc.setExpireAt(expireAt);
            rc.setCreatedBy(adminId);
            rc.setRemark(body.get("remark") == null ? null : body.get("remark").asText());
            rc.setCreatedAt(now);
            codeMapper.insert(rc);
            rows.add(rc);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("codes", codeRows(rows));
        out.put("count", rows.size());
        return out;
    }

    public Dtos.TnVoidResp voidCodes(JsonNode body) {
        List<String> ids = stringList(body == null ? null : body.get("ids"));
        if (ids.isEmpty()) {
            throw ApiException.badRequest("请选择兑换码");
        }
        int affected = codeMapper.update(null, new LambdaUpdateWrapper<RedemptionCode>()
                .set(RedemptionCode::getStatus, 2)
                .eq(RedemptionCode::getStatus, 0)
                .in(RedemptionCode::getId, ids));
        return new Dtos.TnVoidResp(true, affected);
    }

    public Dtos.TnHistoryResp codeHistory() {
        List<RedemptionCode> rows = codeMapper.selectList(new LambdaQueryWrapper<RedemptionCode>()
                .isNotNull(RedemptionCode::getUsedBy)
                .orderByDesc(RedemptionCode::getUsedAt)
                .last("limit 500"));
        return new Dtos.TnHistoryResp(codeRows(rows));
    }

    private List<Dtos.TnCode> codeRows(List<RedemptionCode> rows) {
        List<Dtos.TnCode> out = new ArrayList<>();
        for (RedemptionCode r : rows) {
            out.add(new Dtos.TnCode(r.getId(), r.getCode(), r.getCredits(), r.getStatus(), r.getUsedBy(),
                    Secure.fmtCn(r.getUsedAt()), Secure.fmtCn(r.getExpireAt()),
                    r.getRemark() == null ? "" : r.getRemark(), Secure.fmtCn(r.getCreatedAt())));
        }
        return out;
    }

    private static final String CODE_CHARS = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";

    private static String genCode() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 12; i++) {
            sb.append(CODE_CHARS.charAt((int) (Math.random() * CODE_CHARS.length())));
        }
        String s = sb.toString();
        return s.substring(0, 4) + "-" + s.substring(4, 8) + "-" + s.substring(8, 12);
    }

    /* ================= assets 审核 ================= */

    public Map<String, Object> pendingAssets() {
        List<Asset> list = assetMapper.selectList(new LambdaQueryWrapper<Asset>()
                .eq(Asset::getPublicStatus, "pending")
                .orderByDesc(Asset::getCreatedAt)
                .last("limit 200"));
        Map<String, String> userMap = new HashMap<>();
        for (Asset a : list) {
            if (a.getUserId() != null && !userMap.containsKey(a.getUserId())) {
                User u = userMapper.selectById(a.getUserId());
                if (u != null) {
                    userMap.put(a.getUserId(), u.getNickname() == null || u.getNickname().isBlank() ? u.getUsername() : u.getNickname());
                }
            }
        }
        Map<String, String> projMap = new HashMap<>();
        for (Asset a : list) {
            if (a.getProjectId() != null && !projMap.containsKey(a.getProjectId())) {
                Project p = projectMapper.selectById(a.getProjectId());
                if (p != null) {
                    projMap.put(a.getProjectId(), p.getName());
                }
            }
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Asset a : list) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", a.getId());
            m.put("kind", nz(a.getKind(), "道具"));
            m.put("name", nz(a.getName()));
            m.put("description", nz(a.getDescription()));
            m.put("imageUrl", nz(a.getImageUrl()));
            m.put("status", nz(a.getStatus(), "done"));
            m.put("tags", Mappers.parseNode(a.getTags()));
            m.put("visibility", nz(a.getVisibility(), "private"));
            m.put("publicStatus", nz(a.getPublicStatus(), "private"));
            m.put("rejectReason", nz(a.getRejectReason()));
            m.put("projectId", a.getProjectId());
            m.put("userId", a.getUserId());
            m.put("createdAt", Secure.fmtCn(a.getCreatedAt()));
            m.put("submitter", userMap.getOrDefault(a.getUserId(), "未知用户"));
            m.put("projectName", a.getProjectId() == null ? "—" : projMap.getOrDefault(a.getProjectId(), "未知项目"));
            out.add(m);
        }
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("assets", out);
        return res;
    }

    public Dtos.OkResp approveAsset(String aid) {
        Asset a = assetMapper.selectById(aid);
        if (a == null) {
            throw ApiException.notFound("资产不存在");
        }
        assetMapper.update(null, new LambdaUpdateWrapper<Asset>()
                .set(Asset::getVisibility, "public")
                .set(Asset::getPublicStatus, "approved")
                .set(Asset::getRejectReason, "")
                .eq(Asset::getId, aid));
        return new Dtos.OkResp(true);
    }

    public Dtos.OkResp rejectAsset(String aid, String reasonRaw) {
        String reason = reasonRaw == null ? "" : reasonRaw.trim();
        if (reason.isEmpty()) {
            throw ApiException.badRequest("请填写驳回原因");
        }
        Asset a = assetMapper.selectById(aid);
        if (a == null) {
            throw ApiException.notFound("资产不存在");
        }
        assetMapper.update(null, new LambdaUpdateWrapper<Asset>()
                .set(Asset::getPublicStatus, "rejected")
                .set(Asset::getRejectReason, reason)
                .eq(Asset::getId, aid));
        return new Dtos.OkResp(true);
    }

    /* ================= billing ================= */

    public Map<String, Object> billingGet() {
        List<Map<String, Object>> rules = new ArrayList<>();
        Map<String, Object> typeMultipliers = new LinkedHashMap<>();
        for (BillingConfig r : billingConfigMapper.selectList(new LambdaQueryWrapper<BillingConfig>()
                .orderByAsc(BillingConfig::getNodeId))) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("nodeId", r.getNodeId());
            m.put("nodeName", nz(r.getNodeName()));
            m.put("tokenMultiplier", r.getTokenMultiplier() == null ? 1 : r.getTokenMultiplier());
            m.put("tokenToCredit", r.getTokenToCredit() == null ? 0.001 : r.getTokenToCredit());
            m.put("alertThreshold", nzInt(r.getAlertThreshold()));
            rules.add(m);
            if ("script".equals(r.getNodeId())) {
                JsonNode tm = Mappers.parseNode(r.getTypeMultipliers());
                if (tm != null && tm.isObject()) {
                    tm.fields().forEachRemaining(e -> typeMultipliers.put(e.getKey(), e.getValue().numberValue()));
                }
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("rules", rules);
        out.put("typeMultipliers", typeMultipliers);
        out.put("typeOptions", catalogService.listTypeOptionsAll());
        return out;
    }

    public Map<String, Object> setTypeMultipliers(JsonNode body) {
        JsonNode map = body == null ? null : body.get("typeMultipliers");
        Map<String, Object> clean = new LinkedHashMap<>();
        if (map != null && map.isObject()) {
            map.fields().forEachRemaining(e -> {
                if (!e.getKey().trim().isEmpty() && e.getValue().isNumber()) {
                    clean.put(e.getKey().trim(), e.getValue().doubleValue());
                }
            });
        }
        billingConfigMapper.update(null, new LambdaUpdateWrapper<BillingConfig>()
                .set(BillingConfig::getTypeMultipliers, writeJson(clean))
                .eq(BillingConfig::getNodeId, "script"));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("typeMultipliers", clean);
        return out;
    }

    public Map<String, Object> applyTypeRate(JsonNode body) {
        String type = nz(text(body, "type"));
        if (type.isEmpty()) {
            throw ApiException.badRequest("请选择模型类型");
        }
        double rate = body.get("priceRate") == null ? 0 : body.get("priceRate").asDouble();
        if (!(rate > 0)) {
            throw ApiException.badRequest("倍率需为正数");
        }
        int count = catalogMapper.update(null, new LambdaUpdateWrapper<ModelCatalog>()
                .set(ModelCatalog::getPriceRate, BigDecimal.valueOf(rate))
                .eq(ModelCatalog::getModelType, type));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("count", count);
        out.put("type", type);
        out.put("priceRate", rate);
        return out;
    }

    public Dtos.OkResp updateBillingRule(String nodeId, JsonNode body) {
        BillingConfig r = billingConfigMapper.selectById(nodeId);
        if (r == null) {
            throw ApiException.notFound("计费节点不存在");
        }
        billingConfigMapper.update(null, new LambdaUpdateWrapper<BillingConfig>()
                .set(BillingConfig::getTokenMultiplier, body.get("tokenMultiplier") == null
                        ? BigDecimal.ONE : BigDecimal.valueOf(body.get("tokenMultiplier").asDouble()))
                .set(BillingConfig::getTokenToCredit, body.get("tokenToCredit") == null
                        ? new BigDecimal("0.001") : BigDecimal.valueOf(body.get("tokenToCredit").asDouble()))
                .set(BillingConfig::getAlertThreshold, body.get("alertThreshold") == null
                        ? 5000 : body.get("alertThreshold").asInt())
                .eq(BillingConfig::getNodeId, nodeId));
        return new Dtos.OkResp(true);
    }

    /* ================= packages / member-levels ================= */

    public Map<String, Object> createPackage(JsonNode body) {
        Package p = new Package();
        p.setId(Secure.uuid());
        p.setName(nz(text(body, "name")));
        p.setPrice(body.get("price") == null ? BigDecimal.ZERO : BigDecimal.valueOf(body.get("price").asDouble()));
        p.setCredits(body.get("credits") == null ? 0 : body.get("credits").asInt());
        p.setBonusCredits(body.get("bonusCredits") == null ? 0 : body.get("bonusCredits").asInt());
        p.setIsLimited(body.get("isLimited") != null && body.get("isLimited").asBoolean(false) ? 1 : 0);
        p.setDiscount(body.get("discount") == null ? BigDecimal.ONE : BigDecimal.valueOf(body.get("discount").asDouble()));
        p.setStatus(nz(text(body, "status"), "enabled"));
        p.setSalesCount(0);
        p.setCreatedAt(new Date());
        packageMapper.insert(p);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("package", pkgMap(packageMapper.selectById(p.getId())));
        return out;
    }

    public Map<String, Object> updatePackage(String pid, JsonNode body) {
        Package p = packageMapper.selectById(pid);
        if (p == null) {
            throw ApiException.notFound("套餐不存在");
        }
        LambdaUpdateWrapper<Package> uw = new LambdaUpdateWrapper<Package>().eq(Package::getId, pid);
        if (has(body, "name")) {
            uw.set(Package::getName, text(body, "name"));
        }
        if (body.get("price") != null) {
            uw.set(Package::getPrice, BigDecimal.valueOf(body.get("price").asDouble()));
        }
        if (body.get("credits") != null) {
            uw.set(Package::getCredits, body.get("credits").asInt());
        }
        if (body.get("bonusCredits") != null) {
            uw.set(Package::getBonusCredits, body.get("bonusCredits").asInt());
        }
        if (body.get("isLimited") != null) {
            uw.set(Package::getIsLimited, body.get("isLimited").asBoolean(false) ? 1 : 0);
        }
        if (body.get("discount") != null) {
            uw.set(Package::getDiscount, BigDecimal.valueOf(body.get("discount").asDouble()));
        }
        if (has(body, "status")) {
            uw.set(Package::getStatus, text(body, "status"));
        }
        packageMapper.update(null, uw);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("package", pkgMap(packageMapper.selectById(pid)));
        return out;
    }

    public Dtos.OkResp deletePackage(String pid) {
        packageMapper.deleteById(pid);
        return new Dtos.OkResp(true);
    }

    public Dtos.OkResp updateMemberLevel(String id, JsonNode body) {
        MemberLevel l = memberLevelMapper.selectById(id);
        if (l == null) {
            throw ApiException.notFound("会员等级不存在");
        }
        LambdaUpdateWrapper<MemberLevel> uw = new LambdaUpdateWrapper<MemberLevel>().eq(MemberLevel::getId, id);
        if (has(body, "name")) {
            uw.set(MemberLevel::getName, text(body, "name"));
        }
        if (body.get("discount") != null) {
            uw.set(MemberLevel::getDiscount, BigDecimal.valueOf(body.get("discount").asDouble()));
        }
        if (has(body, "benefits")) {
            uw.set(MemberLevel::getBenefits, text(body, "benefits"));
        }
        if (has(body, "status")) {
            uw.set(MemberLevel::getStatus, text(body, "status"));
        }
        memberLevelMapper.update(null, uw);
        return new Dtos.OkResp(true);
    }

    private Map<String, Object> pkgMap(Package p) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", p.getId());
        m.put("name", nz(p.getName()));
        m.put("price", p.getPrice());
        m.put("credits", nzInt(p.getCredits()));
        m.put("bonusCredits", nzInt(p.getBonusCredits()));
        m.put("isLimited", p.getIsLimited() == null ? 0 : p.getIsLimited());
        m.put("discount", p.getDiscount());
        m.put("status", nz(p.getStatus(), "enabled"));
        m.put("salesCount", nzInt(p.getSalesCount()));
        m.put("createdAt", Secure.fmtCn(p.getCreatedAt()));
        return m;
    }

    /* ================= anomalies ================= */

    public Map<String, Object> listAnomalies() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Anomaly a : anomalyMapper.selectList(new LambdaQueryWrapper<Anomaly>()
                .orderByDesc(Anomaly::getCreatedAt)
                .last("limit 100"))) {
            out.add(anomalyMap(a));
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("anomalies", out);
        return m;
    }

    public Dtos.OkResp resolveAnomaly(String id) {
        Anomaly a = anomalyMapper.selectById(id);
        if (a == null) {
            throw ApiException.notFound("异常记录不存在");
        }
        anomalyMapper.update(null, new LambdaUpdateWrapper<Anomaly>()
                .set(Anomaly::getResolved, 1)
                .eq(Anomaly::getId, id));
        return new Dtos.OkResp(true);
    }

    private Map<String, Object> anomalyMap(Anomaly a) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", a.getId());
        m.put("time", Secure.fmtCn(a.getCreatedAt()));
        m.put("tenantName", nz(a.getTenantName()));
        m.put("username", nz(a.getUsername()));
        m.put("nodeName", nz(a.getNodeName()));
        m.put("modelName", nz(a.getModelName()));
        m.put("credits", a.getCredits() == null ? 0 : a.getCredits());
        m.put("reason", nz(a.getReason()));
        m.put("resolved", a.getResolved() == null ? 0 : a.getResolved());
        return m;
    }

    /* ================= stats ================= */

    public Map<String, Object> stats() {
        List<Tenant> tenants = tenantMapper.selectList(null);
        List<User> users = userMapper.selectList(null);
        List<Project> projects = projectMapper.selectList(null);
        List<PointsTransaction> txs = txMapper.selectList(null);
        List<ApiCallLog> logs = apiCallLogMapper.selectList(null);
        List<Package> pkgs = packageMapper.selectList(null);
        List<Anomaly> anomalies = anomalyMapper.selectList(new LambdaQueryWrapper<Anomaly>().orderByDesc(Anomaly::getCreatedAt));
        List<ModelProvider> providers = providerMapper.selectList(null);
        long consume = 0;
        for (PointsTransaction t : txs) {
            if ("consume".equals(t.getType()) && t.getCredits() != null) {
                consume += t.getCredits().longValue();
            }
        }
        Map<String, Integer> nodeMap = new HashMap<>();
        for (ApiCallLog l : logs) {
            String k = nz(l.getNodeName(), "-");
            nodeMap.put(k, nodeMap.getOrDefault(k, 0) + 1);
        }
        Map<String, long[]> modelMap = new LinkedHashMap<>();
        for (ApiCallLog l : logs) {
            String k = nz(l.getModelName(), "-");
            long[] cur = modelMap.computeIfAbsent(k, x -> new long[]{0, 0, 0});
            cur[0]++;
            if ("success".equals(l.getStatus())) {
                cur[1]++;
            }
            cur[2] += l.getDuration() == null ? 0 : l.getDuration();
        }
        BigDecimal pkgRevenue = BigDecimal.ZERO;
        int pkgSales = 0;
        for (Package p : pkgs) {
            BigDecimal price = p.getPrice() == null ? BigDecimal.ZERO : p.getPrice();
            BigDecimal disc = p.getDiscount() == null ? BigDecimal.ONE : p.getDiscount();
            int sales = p.getSalesCount() == null ? 0 : p.getSalesCount();
            pkgRevenue = pkgRevenue.add(price.multiply(disc).multiply(BigDecimal.valueOf(sales)));
            pkgSales += sales;
        }
        List<Map<String, Object>> nodeDist = new ArrayList<>();
        for (Map.Entry<String, Integer> e : nodeMap.entrySet()) {
            Map<String, Object> n = new LinkedHashMap<>();
            n.put("name", e.getKey());
            n.put("value", e.getValue());
            nodeDist.add(n);
        }
        List<Map<String, Object>> modelStats = new ArrayList<>();
        for (Map.Entry<String, long[]> e : modelMap.entrySet()) {
            long[] v = e.getValue();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("model", e.getKey());
            m.put("calls", v[0]);
            m.put("successRate", Math.round(v[1] * 100f / v[0]));
            m.put("avgDuration", Math.round(v[2] / (float) v[0]));
            modelStats.add(m);
        }
        modelStats.sort((a, b) -> ((Number) b.get("calls")).intValue() - ((Number) a.get("calls")).intValue());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("tenantCount", tenants.size());
        out.put("userCount", users.size());
        out.put("projectCount", projects.size());
        out.put("totalConsume", consume);
        out.put("pkgRevenue", pkgRevenue);
        out.put("pkgSales", pkgSales);
        List<Map<String, Object>> tenantList = new ArrayList<>();
        for (Tenant t : tenants) {
            tenantList.add(tenantMap(t));
        }
        out.put("tenants", tenantList);
        List<Map<String, Object>> providerList = new ArrayList<>();
        for (ModelProvider p : providers) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", p.getId());
            m.put("name", nz(p.getName()));
            m.put("status", nz(p.getStatus(), "active"));
            m.put("latency", nzInt(p.getLatency()));
            providerList.add(m);
        }
        out.put("providers", providerList);
        out.put("nodeDist", nodeDist);
        out.put("modelStats", modelStats);
        List<Map<String, Object>> anomalyList = new ArrayList<>();
        for (Anomaly a : anomalies) {
            anomalyList.add(anomalyMap(a));
        }
        out.put("anomalies", anomalyList);
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("stats", out);
        return res;
    }

    /* ================= third-party logs ================= */

    public Map<String, Object> thirdPartyLogs(String provider, String modelKw, String status,
                                              String sinceRaw, int page, int pageSize) {
        QueryWrapper<ThirdPartyCallLog> qw = new QueryWrapper<>();
        if (provider != null && !provider.isBlank()) {
            qw.eq("provider_name", provider);
        }
        if ("success".equals(status)) {
            qw.eq("status_code", 200);
        } else if ("failed".equals(status)) {
            qw.ne("status_code", 200).and(w -> w.isNotNull("status_code"));
        }
        if (sinceRaw != null && !sinceRaw.isBlank()) {
            try {
                qw.ge("created_at", new java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX").parse(sinceRaw));
            } catch (Exception ignored) {
                // 非法时间忽略
            }
        }
        if (modelKw != null && !modelKw.isBlank()) {
            qw.and(w -> w.like("model_code", modelKw).or().like("upstream_model", modelKw));
        }
        int p = Math.max(1, page);
        int ps = Math.min(100, Math.max(10, pageSize));
        Long total = thirdPartyLogMapper.selectCount(qw);
        qw.orderByDesc("created_at").last("limit " + ps + " offset " + (p - 1) * ps);
        List<Map<String, Object>> logs = new ArrayList<>();
        for (ThirdPartyCallLog l : thirdPartyLogMapper.selectList(qw)) {
            logs.add(tpLogMap(l));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("logs", logs);
        out.put("total", total == null ? 0 : total.intValue());
        out.put("page", p);
        out.put("pageSize", ps);
        return out;
    }

    public Map<String, Object> thirdPartyLogDetail(String id) {
        ThirdPartyCallLog l = thirdPartyLogMapper.selectById(id);
        if (l == null) {
            throw ApiException.notFound("日志不存在");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("log", tpLogMap(l));
        return out;
    }

    private Map<String, Object> tpLogMap(ThirdPartyCallLog l) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", l.getId());
        m.put("time", Secure.fmtCn(l.getCreatedAt()));
        m.put("nodeName", nz(l.getNodeName()));
        m.put("providerName", nz(l.getProviderName()));
        m.put("modelCode", nz(l.getModelCode()));
        m.put("upstreamModel", nz(l.getUpstreamModel()));
        m.put("endpoint", nz(l.getEndpoint()));
        m.put("method", nz(l.getMethod(), "POST"));
        m.put("requestParams", Mappers.parseNode(l.getRequestParams()));
        Integer code = l.getStatusCode();
        m.put("statusCode", code);
        m.put("status", code == null ? "error" : code >= 200 && code < 300 ? "success" : "failed");
        // [修复] response_body 是 LONGTEXT（可能是完整 JSON，也可能是截断/非 JSON 文本）：
        // 解析成功返回对象供前端格式化；失败返回原始字符串，不再丢成 null
        String rb = l.getResponseBody();
        m.put("responseBody", rb == null || rb.isBlank() ? null : orParse(rb));
        m.put("error", nz(l.getError()));
        m.put("taskId", nz(l.getTaskId()));
        m.put("durationMs", nzInt(l.getDurationMs()));
        /* [V8] 多模态调用的输入图片帧数（文本调用为 null）——前端可据此标注「带图调用」 */
        m.put("imageFrames", l.getImageFrames());
        return m;
    }

    /* ================= 工具 ================= */

    private String writeJson(Object o) {
        try {
            return om.writeValueAsString(o);
        } catch (Exception e) {
            return "{}";
        }
    }

    private static boolean has(JsonNode node, String field) {
        return node != null && node.has(field) && !node.get(field).isNull();
    }

    private static String text(JsonNode node, String field) {
        JsonNode v = node.get(field);
        return v == null ? null : (v.isTextual() ? v.asText() : v.toString());
    }

    private static List<String> stringList(JsonNode node) {
        List<String> out = new ArrayList<>();
        if (node == null || !node.isArray()) {
            return out;
        }
        for (JsonNode n : node) {
            String v = n.isTextual() ? n.asText() : n.toString();
            if (!v.isEmpty()) {
                out.add(v);
            }
        }
        return out;
    }

    private static String nz(String v) {
        return v == null ? "" : v;
    }

    private static String nz(String v, String def) {
        return v == null || v.isBlank() ? def : v;
    }

    private static int nzInt(Integer v) {
        return v == null ? 0 : v;
    }

    /* ---------------- [v120] admin 对象存储配置 ---------------- */

    /** 读取当前存储配置（DB 行缺失时回退 yml 默认并返回 local 形态） */
    public Dtos.StorageConfigGetResp storageConfig() {
        com.yingju.entity.StorageConfig cfg = storageService.dbConfig();
        Dtos.StorageConfigDto dto = toStorageDto(cfg);
        return new Dtos.StorageConfigGetResp(dto);
    }

    /** 保存存储配置：写 DB（secretKey 留空不覆盖）→ 立即刷新存储实现 → 返回当前生效类型 */
    public Dtos.StorageConfigSaveResp saveStorageConfig(String adminUserId, Dtos.StorageConfigSaveReq req) {
        String type = req.type() == null || req.type().isBlank() ? "local" : req.type().trim().toLowerCase();
        if (!"local".equals(type) && !"minio".equals(type)) {
            throw ApiException.badRequest("存储类型仅支持 local / minio");
        }
        if ("minio".equals(type)) {
            if (nz(req.endpoint()).isEmpty()) {
                throw ApiException.badRequest("MinIO 模式必须填写 endpoint");
            }
            if (nz(req.publicBase()).isEmpty()) {
                throw ApiException.badRequest("MinIO 模式必须填写 public-base（模型 API 下载图片用的公网前缀）");
            }
        }
        com.yingju.entity.StorageConfig cfg = storageService.dbConfig();
        if (cfg == null) {
            cfg = new com.yingju.entity.StorageConfig();
            cfg.setId(1L);
        }
        cfg.setType(type);
        cfg.setEndpoint(nz(req.endpoint()));
        cfg.setAccessKey(nz(req.accessKey()));
        // secretKey 留空 = 不修改（首次配置且为空时允许空）
        if (req.secretKey() != null && !req.secretKey().isBlank()) {
            cfg.setSecretKey(req.secretKey().trim());
        }
        cfg.setBucket(nz(req.bucket(), "yingju"));
        cfg.setPublicBase(nz(req.publicBase()));
        cfg.setEnabled(req.enabled() == null ? 1 : (req.enabled() ? 1 : 0));
        cfg.setUpdatedAt(new Date());
        cfg.setUpdatedBy(adminUserId);
        try {
            if (storageService.dbConfig() == null) {
                storageConfigMapper.insert(cfg);
            } else {
                storageConfigMapper.updateById(cfg);
            }
        } catch (Exception e) {
            throw new ApiException(500, "存储配置保存失败: " + e.getMessage());
        }
        // 即时刷新存储实现（local/minio 切换 + MinIO 参数变更）
        storageService.refresh();
        String msg = "minio".equals(storageService.currentType())
                ? "已切换到 MinIO 对象存储"
                : "已切换到本地存储";
        return new Dtos.StorageConfigSaveResp(true, storageService.currentType(), msg);
    }

    private Dtos.StorageConfigDto toStorageDto(com.yingju.entity.StorageConfig cfg) {
        if (cfg == null) {
            return new Dtos.StorageConfigDto("local", "", "", "", "yingju", "", true, false, false);
        }
        boolean hasSk = cfg.getSecretKey() != null && !cfg.getSecretKey().isBlank();
        boolean hasAk = cfg.getAccessKey() != null && !cfg.getAccessKey().isBlank();
        return new Dtos.StorageConfigDto(
                nz(cfg.getType(), "local"),
                nz(cfg.getEndpoint()),
                nz(cfg.getAccessKey()),
                hasSk ? "******" : "",
                nz(cfg.getBucket(), "yingju"),
                nz(cfg.getPublicBase()),
                cfg.getEnabled() == null || cfg.getEnabled() == 1,
                hasSk, hasAk);
    }

    /* ---------------- [v120c] admin 存量存储迁移 ---------------- */

    /**
     * [v120c] 存量存储迁移：把 DB 中所有指向本地存储的 URL（localhost:9000 本地 MinIO / localhost:8080/files 本地文件）
     * 的对象上传到目标 MinIO（公网），并把 DB 中的 URL 批量替换为公网地址。
     *  - 目标 = 请求体配置（公网 MinIO）；源 = 本地（先读本地 MinIO，再读本地 uploads 文件，最后尝试 HTTP GET）
     *  - 不改变当前激活存储类型（迁移后由后台「保存并切换」正式切换）
     */
    public Dtos.StorageMigrateResp migrateStorage(Dtos.StorageMigrateReq req) {
        if (req == null || nz(req.endpoint()).isEmpty() || nz(req.publicBase()).isEmpty()) {
            throw ApiException.badRequest("迁移目标 MinIO 必须填写 endpoint / public-base");
        }
        String ep = req.endpoint().trim();
        String ak = nz(req.accessKey()).trim();
        String sk = nz(req.secretKey()).trim();
        String bk = nz(req.bucket(), "yingju").trim();
        String pb = req.publicBase().trim();
        if (pb.endsWith("/")) {
            pb = pb.substring(0, pb.length() - 1);
        }
        if (ak.isEmpty() || sk.isEmpty()) {
            throw ApiException.badRequest("迁移目标 MinIO 必须填写 access-key / secret-key");
        }

        // 目标 MinIO client（不切换当前激活存储，仅用于上传）
        io.minio.MinioClient target;
        try {
            target = io.minio.MinioClient.builder().endpoint(ep).credentials(ak, sk).build();
            boolean exists = target.bucketExists(io.minio.BucketExistsArgs.builder().bucket(bk).build());
            if (!exists) {
                target.makeBucket(io.minio.MakeBucketArgs.builder().bucket(bk).build());
            }
            // 目标 bucket 公开读策略（模型 API 需直接下载公网 URL）
            String policy = "{"
                    + "\"Version\":\"2012-10-17\","
                    + "\"Statement\":[{"
                    + "\"Effect\":\"Allow\","
                    + "\"Principal\":{\"AWS\":[\"*\"]},"
                    + "\"Action\":[\"s3:GetObject\"],"
                    + "\"Resource\":[\"arn:aws:s3:::" + bk + "/*\"]"
                    + "}]}";
            target.setBucketPolicy(io.minio.SetBucketPolicyArgs.builder().bucket(bk).config(policy).build());
        } catch (Exception e) {
            throw new ApiException(500, "连接目标 MinIO 失败: " + e.getMessage());
        }

        // 源配置：本地 MinIO（DB 当前配置若是 minio 且 endpoint 是 localhost）或本地文件
        String srcBase = "http://localhost:9000/yingju";   // 本地 MinIO 公网前缀
        String srcFileBase = "http://localhost:8080/files"; // 本地文件前缀
        io.minio.MinioClient srcMinio = null;
        try {
            com.yingju.entity.StorageConfig cur = storageService.dbConfig();
            if (cur != null && "minio".equalsIgnoreCase(cur.getType())
                    && cur.getEndpoint() != null && cur.getEndpoint().contains("localhost")) {
                srcBase = cur.getPublicBase() == null || cur.getPublicBase().isBlank()
                        ? srcBase : cur.getPublicBase();
                srcMinio = io.minio.MinioClient.builder()
                        .endpoint(cur.getEndpoint())
                        .credentials(cur.getAccessKey(), cur.getSecretKey())
                        .build();
            }
        } catch (Exception e) {
            log.warn("[storage-migrate] 读取源 MinIO 配置失败，将走本地文件/HTTP 回退 err={}", e.toString());
        }

        // 收集所有待迁移 URL（含 JSON 数组列里的 URL）
        List<String> tableCols = List.of(
                "assets.image_url", "asset_images.image_url",
                "shots.image_url", "shots.first_frame_url", "shots.video_url", "shots.ref_images", "shots.ref_video_url",
                "shot_video_history.video_url", "shot_video_history.cover_url",
                "visual_styles.image_url");
        Map<String, String> oldToNew = new LinkedHashMap<>();
        for (String tc : tableCols) {
            String[] parts = tc.split("\\.");
            String table = parts[0];
            String col = parts[1];
            List<Map<String, Object>> rows;
            try {
                rows = jdbcQuery("SELECT id, " + col + " FROM " + table + " WHERE " + col + " LIKE '%localhost:9000%' OR " + col + " LIKE '%localhost:8080/files%'");
            } catch (Exception e) {
                log.warn("[storage-migrate] 查询 {}.{} 失败: {}", table, col, e.toString());
                continue;
            }
            for (Map<String, Object> row : rows) {
                Object idv = row.get("id");
                Object colv = row.get(col);
                if (idv == null || colv == null) {
                    continue;
                }
                String val = String.valueOf(colv);
                // 正则提取 URL（JSON 数组里多 URL 用引号/逗号/括号分隔）
                Matcher m = Pattern.compile("https?://[^\\s\"',\\]\\}]+").matcher(val);
                List<String> found = new ArrayList<>();
                while (m.find()) {
                    String u = m.group(0);
                    if (u.startsWith(srcBase + "/") || u.startsWith(srcFileBase + "/")) {
                        found.add(u);
                    }
                }
                if (found.isEmpty()) {
                    continue;
                }
                String newVal = val;
                for (String u : found) {
                    String mapped = oldToNew.get(u);
                    if (mapped == null) {
                        String rel = u.startsWith(srcBase + "/")
                                ? u.substring((srcBase + "/").length())
                                : u.substring((srcFileBase + "/").length());
                        mapped = pb + "/" + rel;
                        oldToNew.put(u, mapped);
                    }
                    newVal = newVal.replace(u, mapped);
                }
                try {
                    jdbcUpdate("UPDATE " + table + " SET " + col + "=? WHERE id=?", newVal, String.valueOf(idv));
                } catch (Exception e) {
                    log.warn("[storage-migrate] 替换 {}.{} id={} 失败: {}", table, col, idv, e.toString());
                }
            }
        }

        int migrated = 0;
        int failed = 0;
        for (Map.Entry<String, String> e : oldToNew.entrySet()) {
            String oldUrl = e.getKey();
            String newUrl = e.getValue();
            String rel = newUrl.substring((pb + "/").length());
            try {
                byte[] data = readSource(oldUrl, srcBase, srcFileBase, srcMinio);
                if (data == null) {
                    log.warn("[storage-migrate] 源不可读，跳过 rel={}", rel);
                    failed++;
                    continue;
                }
                String contentType = rel.toLowerCase(java.util.Locale.ROOT).endsWith(".png") ? "image/png"
                        : rel.toLowerCase(java.util.Locale.ROOT).endsWith(".jpg") || rel.toLowerCase(java.util.Locale.ROOT).endsWith(".jpeg") ? "image/jpeg"
                        : rel.toLowerCase(java.util.Locale.ROOT).endsWith(".mp4") ? "video/mp4"
                        : "application/octet-stream";
                target.putObject(io.minio.PutObjectArgs.builder()
                        .bucket(bk).object(rel)
                        .stream(new java.io.ByteArrayInputStream(data), data.length, -1)
                        .contentType(contentType).build());
                migrated++;
                if (migrated % 20 == 0) {
                    log.info("[storage-migrate] 已迁移 {}/{}", migrated, oldToNew.size());
                }
            } catch (Exception ex) {
                failed++;
                log.warn("[storage-migrate] 迁移失败 rel={} err={}", rel, ex.toString());
            }
        }
        log.info("[storage-migrate] 完成: scanned={} migrated={} failed={}", oldToNew.size(), migrated, failed);
        String msg = String.format("迁移完成：共 %d 个对象，成功 %d，失败 %d", oldToNew.size(), migrated, failed);
        return new Dtos.StorageMigrateResp(true, oldToNew.size(), migrated, failed, oldToNew.size(), msg);
    }

    /** 读取源对象字节：优先本地 MinIO，其次本地 uploads 文件，最后 HTTP GET */
    private byte[] readSource(String url, String srcBase, String srcFileBase,
                              io.minio.MinioClient srcMinio) {
        try {
            if (url.startsWith(srcBase + "/") && srcMinio != null) {
                String rel = url.substring((srcBase + "/").length());
                io.minio.GetObjectArgs ga = io.minio.GetObjectArgs.builder()
                        .bucket(storageService.dbConfig() == null ? "yingju" : nz(storageService.dbConfig().getBucket(), "yingju"))
                        .object(rel).build();
                try (var is = srcMinio.getObject(ga)) {
                    return is.readAllBytes();
                }
            }
        } catch (Exception e) {
            log.debug("[storage-migrate] 本地 MinIO 读取失败，走文件回退 url={} err={}", url, e.toString());
        }
        if (url.startsWith(srcFileBase + "/")) {
            String rel = url.substring((srcFileBase + "/").length());
            java.nio.file.Path p = java.nio.file.Path.of("./uploads", rel);
            try {
                if (java.nio.file.Files.exists(p)) {
                    return java.nio.file.Files.readAllBytes(p);
                }
            } catch (Exception e) {
                log.debug("[storage-migrate] 本地文件读取失败 url={} err={}", url, e.toString());
            }
        }
        // HTTP 兜底（外网可达的 URL）
        try {
            java.net.http.HttpClient http = java.net.http.HttpClient.newBuilder()
                    .connectTimeout(java.time.Duration.ofSeconds(8)).build();
            java.net.http.HttpRequest rq = java.net.http.HttpRequest.newBuilder(java.net.URI.create(url))
                    .timeout(java.time.Duration.ofSeconds(30)).GET().build();
            var resp = http.send(rq, java.net.http.HttpResponse.BodyHandlers.ofByteArray());
            if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                return resp.body();
            }
        } catch (Exception e) {
            log.debug("[storage-migrate] HTTP 读取失败 url={} err={}", url, e.toString());
        }
        return null;
    }

    /** 简单 JDBC 查询辅助（避免为该场景引入 JdbcTemplate 注入） */
    private List<Map<String, Object>> jdbcQuery(String sql) {
        try {
            javax.sql.DataSource ds = SpringContextHolder.dataSource();
            try (java.sql.Connection conn = ds.getConnection();
                 java.sql.Statement st = conn.createStatement();
                 java.sql.ResultSet rs = st.executeQuery(sql)) {
                List<Map<String, Object>> out = new ArrayList<>();
                java.sql.ResultSetMetaData md = rs.getMetaData();
                int n = md.getColumnCount();
                while (rs.next()) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    for (int i = 1; i <= n; i++) {
                        m.put(md.getColumnLabel(i), rs.getObject(i));
                    }
                    out.add(m);
                }
                return out;
            }
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private int jdbcUpdate(String sql, Object... args) {
        try {
            javax.sql.DataSource ds = SpringContextHolder.dataSource();
            try (java.sql.Connection conn = ds.getConnection();
                 java.sql.PreparedStatement ps = conn.prepareStatement(sql)) {
                for (int i = 0; i < args.length; i++) {
                    ps.setObject(i + 1, args[i]);
                }
                return ps.executeUpdate();
            }
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    /** 静态持有 DataSource（由 Spring 注入），避免 AdminOpsService 构造器再扩参数 */
    @org.springframework.stereotype.Component
    public static class SpringContextHolder {
        private static javax.sql.DataSource ds;

        public SpringContextHolder(javax.sql.DataSource dataSource) {
            ds = dataSource;
        }

        static javax.sql.DataSource dataSource() {
            return ds;
        }
    }

    /** 尝试解析为 JSON 树；失败（非 JSON 文本/被截断）则返回原始字符串（不为 null） */
    private static Object orParse(String raw) {
        try {
            return Mappers.parseNode(raw) != null ? Mappers.parseNode(raw) : raw;
        } catch (Exception e) {
            return raw;
        }
    }
}
