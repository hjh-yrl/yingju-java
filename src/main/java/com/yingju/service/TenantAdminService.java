package com.yingju.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.yingju.common.ApiException;
import com.yingju.dto.Dtos;
import com.yingju.dto.Mappers;
import com.yingju.entity.Asset;
import com.yingju.entity.ModelCatalog;
import com.yingju.entity.ModelProvider;
import com.yingju.entity.PointsTransaction;
import com.yingju.entity.Project;
import com.yingju.entity.RedemptionCode;
import com.yingju.entity.RechargeOrder;
import com.yingju.entity.TenantModel;
import com.yingju.entity.User;
import com.yingju.mapper.ApiCallLogMapper;
import com.yingju.mapper.AssetMapper;
import com.yingju.mapper.ModelCatalogMapper;
import com.yingju.mapper.ModelProviderMapper;
import com.yingju.mapper.PointsTransactionMapper;
import com.yingju.mapper.ProjectMapper;
import com.yingju.mapper.RechargeOrderMapper;
import com.yingju.mapper.RedemptionCodeMapper;
import com.yingju.mapper.TenantModelMapper;
import com.yingju.mapper.UserMapper;
import com.yingju.security.LoginUser;
import com.yingju.util.Secure;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TimeZone;

/**
 * 租户子后台（B5 批，语义对齐线上 /tenant*，强制 tenant_id 隔离）：
 *  guard：仅 role=tenant_admin 且有租户（admin 不在此域）。
 *  dashboard / statistics / users(增删改查、启停、调整积分、项目、消耗) / models(平台模型只读、池覆盖配置) /
 *  assets(本租户待审、通过/驳回) / redemption-codes(列表、批量生成、作废、核销记录)。
 */
@Service
public class TenantAdminService {

    private static final String CODE_CHARS = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";

    private final UserMapper userMapper;
    private final ProjectMapper projectMapper;
    private final PointsTransactionMapper txMapper;
    private final ApiCallLogMapper apiCallLogMapper;
    private final RechargeOrderMapper orderMapper;
    private final AssetMapper assetMapper;
    private final TenantModelMapper tenantModelMapper;
    private final ModelCatalogMapper catalogMapper;
    private final ModelProviderMapper providerMapper;
    private final RedemptionCodeMapper codeMapper;

    public TenantAdminService(UserMapper userMapper, ProjectMapper projectMapper,
                              PointsTransactionMapper txMapper, ApiCallLogMapper apiCallLogMapper,
                              RechargeOrderMapper orderMapper, AssetMapper assetMapper,
                              TenantModelMapper tenantModelMapper, ModelCatalogMapper catalogMapper,
                              ModelProviderMapper providerMapper, RedemptionCodeMapper codeMapper) {
        this.userMapper = userMapper;
        this.projectMapper = projectMapper;
        this.txMapper = txMapper;
        this.apiCallLogMapper = apiCallLogMapper;
        this.orderMapper = orderMapper;
        this.assetMapper = assetMapper;
        this.tenantModelMapper = tenantModelMapper;
        this.catalogMapper = catalogMapper;
        this.providerMapper = providerMapper;
        this.codeMapper = codeMapper;
    }

    public static void guardTenantAdmin(LoginUser user) {
        if (user == null || !"tenant_admin".equals(user.role()) || user.tenantId() == null) {
            throw ApiException.forbidden("需要租户管理员权限");
        }
    }

    /* ---------------- dashboard / statistics ---------------- */

    public Dtos.TnDashboardResp dashboard(String tid) {
        List<User> users = userMapper.selectList(new LambdaQueryWrapper<User>().eq(User::getTenantId, tid));
        List<String> uids = new ArrayList<>();
        for (User u : users) {
            uids.add(u.getId());
        }
        Long userCount = userMapper.selectCount(new LambdaQueryWrapper<User>().eq(User::getTenantId, tid));
        Long projectCount = projectMapper.selectCount(new LambdaQueryWrapper<Project>().eq(Project::getTenantId, tid));
        int totalConsumption = 0;
        List<Dtos.TrendPoint> trend = new ArrayList<>();
        if (!uids.isEmpty()) {
            List<PointsTransaction> txns = txMapper.selectList(new LambdaQueryWrapper<PointsTransaction>()
                    .in(PointsTransaction::getUserId, uids)
                    .eq(PointsTransaction::getType, "consume")
                    .orderByDesc(PointsTransaction::getCreatedAt)
                    .last("limit 5000"));
            long sevenAgo = System.currentTimeMillis() - 7L * 86400_000;
            Map<String, Integer> map = new LinkedHashMap<>();
            SimpleDateFormat df = new SimpleDateFormat("yyyy-MM-dd");
            df.setTimeZone(TimeZone.getTimeZone("UTC"));
            for (int i = 6; i >= 0; i--) {
                map.put(df.format(new Date(System.currentTimeMillis() - (long) i * 86400_000)), 0);
            }
            for (PointsTransaction t : txns) {
                int c = t.getCredits() == null ? 0 : t.getCredits().intValue();
                totalConsumption += c;
                if (t.getCreatedAt() != null && t.getCreatedAt().getTime() >= sevenAgo) {
                    String d = df.format(t.getCreatedAt());
                    map.put(d, map.getOrDefault(d, 0) + c);
                }
            }
            for (Map.Entry<String, Integer> e : map.entrySet()) {
                trend.add(new Dtos.TrendPoint(e.getKey(), e.getValue()));
            }
        }
        return new Dtos.TnDashboardResp(userCount == null ? 0 : userCount.intValue(),
                projectCount == null ? 0 : projectCount.intValue(), totalConsumption, trend);
    }

    public Dtos.TnStatsResp statistics(String tid) {
        List<User> users = userMapper.selectList(new LambdaQueryWrapper<User>().eq(User::getTenantId, tid));
        List<String> uids = new ArrayList<>();
        for (User u : users) {
            uids.add(u.getId());
        }
        long callCount = 0;
        long consumption = 0;
        BigDecimal rechargeAmount = BigDecimal.ZERO;
        if (!uids.isEmpty()) {
            Long c = apiCallLogMapper.selectCount(new LambdaQueryWrapper<com.yingju.entity.ApiCallLog>()
                    .in(com.yingju.entity.ApiCallLog::getUserId, uids));
            callCount = c == null ? 0 : c;
            List<com.yingju.entity.ApiCallLog> logs = apiCallLogMapper.selectList(new LambdaQueryWrapper<com.yingju.entity.ApiCallLog>()
                    .in(com.yingju.entity.ApiCallLog::getUserId, uids)
                    .last("limit 5000"));
            for (com.yingju.entity.ApiCallLog l : logs) {
                if (l.getCredits() != null) {
                    consumption += l.getCredits().longValue();
                }
            }
            List<RechargeOrder> orders = orderMapper.selectList(new LambdaQueryWrapper<RechargeOrder>()
                    .in(RechargeOrder::getUserId, uids)
                    .eq(RechargeOrder::getStatus, "paid")
                    .last("limit 5000"));
            for (RechargeOrder o : orders) {
                if (o.getActualPrice() != null) {
                    rechargeAmount = rechargeAmount.add(o.getActualPrice());
                }
            }
        }
        return new Dtos.TnStatsResp(callCount, consumption, rechargeAmount);
    }

    /* ---------------- users ---------------- */

    public Dtos.TnUsersResp listUsers(String tid) {
        List<User> rows = userMapper.selectList(new LambdaQueryWrapper<User>()
                .eq(User::getTenantId, tid)
                .orderByDesc(User::getCreatedAt)
                .last("limit 500"));
        List<Dtos.TnUser> out = new ArrayList<>();
        for (User u : rows) {
            out.add(toTnUser(u));
        }
        return new Dtos.TnUsersResp(out);
    }

    public Dtos.TnUserResp addUser(String tid, Dtos.TnAddUserReq req) {
        String phone = req.phone() == null ? "" : req.phone().trim();
        String nickname = req.nickname() == null ? "" : req.nickname().trim();
        int initialCredits = Math.max(0, req.initialCredits() == null ? 0 : req.initialCredits());
        String password = req.password() == null ? "" : req.password().trim();
        if (!phone.matches("^1[3-9]\\d{9}$")) {
            throw ApiException.badRequest("手机号格式不正确");
        }
        if (password.length() < 6) {
            throw ApiException.badRequest("初始密码至少 6 位");
        }
        if (userMapper.selectOne(new LambdaQueryWrapper<User>().eq(User::getPhone, phone)) != null) {
            throw ApiException.badRequest("手机号已被注册");
        }
        String suffix = phone.substring(phone.length() - 4);
        String uid = Secure.uuid();
        Date now = new Date();
        User u = new User();
        u.setId(uid);
        u.setUsername("u_" + suffix + "_" + randomAlnum(4));
        u.setPasswordHash(Secure.hashPassword(password));
        u.setNickname(nickname.isEmpty() ? "用户" + suffix : nickname);
        u.setPhone(phone);
        u.setTenantId(tid);
        u.setRole("user");
        u.setCredits(initialCredits);
        u.setMemberLevel("L1");
        u.setStatus("active");
        u.setCreatedAt(now);
        userMapper.insert(u);
        if (initialCredits > 0) {
            addTx(uid, "gift", initialCredits, initialCredits, "-", "租户管理员赠送", "-", 0, "success", now);
        }
        return new Dtos.TnUserResp(toTnUser(userMapper.selectById(uid)));
    }

    public Dtos.OkResp setUserStatus(String tid, String uid, String statusRaw) {
        String status = "disabled".equals(statusRaw) ? "disabled" : "active";
        int rows = userMapper.update(null, new LambdaUpdateWrapper<User>()
                .set(User::getStatus, status)
                .eq(User::getId, uid)
                .eq(User::getTenantId, tid));
        if (rows == 0) {
            throw ApiException.notFound("用户不存在");
        }
        return new Dtos.OkResp(true);
    }

    public Dtos.TnAdjustResp adjustCredits(String tid, String uid, Dtos.TnAdjustCreditsReq req) {
        int amount = req.amount() == null ? 0 : req.amount();
        if (amount == 0) {
            throw ApiException.badRequest("调整积分数不能为 0");
        }
        String remark = req.remark() == null ? "" : req.remark().trim();
        User target = userMapper.selectOne(new LambdaQueryWrapper<User>()
                .eq(User::getId, uid)
                .eq(User::getTenantId, tid));
        if (target == null) {
            throw ApiException.notFound("用户不存在");
        }
        /* [v187][bugfix-同族加固] 🔴 调整积分必须**原子运算 + 回读**：
           原写法「读旧值 → Math.max(0, old + amount) → 整值写回」并发下会静默丢更新
           （同时发两笔积分只生效一笔；同时扣两笔只扣一笔）。加=原子自增；
           减=原子自减 + `ge` 兜底（不足则扣到 0，**不赊账**，与原 Math.max(0, …) 口径一致）。 */
        if (amount > 0) {
            userMapper.update(null, new LambdaUpdateWrapper<User>()
                    .setSql("credits = credits + " + amount)
                    .eq(User::getId, uid));
        } else {
            int need = -amount;
            int updated = userMapper.update(null, new LambdaUpdateWrapper<User>()
                    .setSql("credits = credits - " + need)
                    .eq(User::getId, uid)
                    .ge(User::getCredits, need));
            if (updated == 0) {
                userMapper.update(null, new LambdaUpdateWrapper<User>()
                        .setSql("credits = 0")
                        .eq(User::getId, uid));
            }
        }
        User afterAdjust = userMapper.selectById(uid);
        int newBalance = afterAdjust == null || afterAdjust.getCredits() == null ? 0 : afterAdjust.getCredits();
        String nodeName = remark.isEmpty() ? (amount > 0 ? "积分调整-增加" : "积分调整-减少") : remark;
        addTx(uid, "adjust", Math.abs(amount), newBalance, "-", nodeName, amount > 0 ? "+" : "-", 0, "success", new Date());
        return new Dtos.TnAdjustResp(true, newBalance);
    }

    public Dtos.TnUserResp userDetail(String tid, String uid) {
        User u = userMapper.selectOne(new LambdaQueryWrapper<User>()
                .eq(User::getId, uid)
                .eq(User::getTenantId, tid));
        if (u == null) {
            throw ApiException.notFound("用户不存在");
        }
        return new Dtos.TnUserResp(toTnUser(u));
    }

    public Dtos.TnProjectsResp userProjects(String tid, String uid) {
        List<Project> rows = projectMapper.selectList(new LambdaQueryWrapper<Project>()
                .eq(Project::getOwnerId, uid)
                .eq(Project::getTenantId, tid)
                .orderByDesc(Project::getCreatedAt)
                .last("limit 100"));
        List<Dtos.TnProject> out = new ArrayList<>();
        for (Project p : rows) {
            out.add(new Dtos.TnProject(p.getId(), nz(p.getName()), nz(p.getType()), nz(p.getStatus()),
                    Secure.fmtCn(p.getCreatedAt())));
        }
        return new Dtos.TnProjectsResp(out);
    }

    public Dtos.TnConsumptionResp userConsumption(String uid) {
        List<PointsTransaction> rows = txMapper.selectList(new LambdaQueryWrapper<PointsTransaction>()
                .eq(PointsTransaction::getUserId, uid)
                .orderByDesc(PointsTransaction::getCreatedAt)
                .last("limit 100"));
        List<Dtos.TxDto> out = new ArrayList<>();
        for (PointsTransaction t : rows) {
            out.add(new Dtos.TxDto(t.getId(), Secure.fmtCn(t.getCreatedAt()), t.getProjectId(), t.getNodeName(),
                    t.getModelName(), t.getTokens(), t.getCredits(), t.getBalanceAfter(), t.getType(), t.getStatus()));
        }
        return new Dtos.TnConsumptionResp(out);
    }

    /* ---------------- models（平台只读 + 池覆盖） ---------------- */

    public Dtos.AvailableModelsResp platformModels() {
        List<ModelCatalog> catalog = catalogMapper.selectList(new LambdaQueryWrapper<ModelCatalog>()
                .eq(ModelCatalog::getStatus, "enabled"));
        List<ModelProvider> providers = providerMapper.selectList(new LambdaQueryWrapper<ModelProvider>()
                .eq(ModelProvider::getStatus, "active"));
        Map<String, String> nameMap = new HashMap<>();
        for (ModelProvider p : providers) {
            nameMap.put(p.getId(), p.getName() == null ? "" : p.getName());
        }
        List<Dtos.ModelAvailDto> out = new ArrayList<>();
        for (ModelCatalog m : catalog) {
            if (m.getProviderId() == null || !nameMap.containsKey(m.getProviderId())) {
                continue;
            }
            out.add(toModelDto(m, nameMap.get(m.getProviderId())));
        }
        return new Dtos.AvailableModelsResp(out);
    }

    public Dtos.AvailableModelsResp tenantModels(String tid) {
        List<TenantModel> tms = tenantModelMapper.selectList(new LambdaQueryWrapper<TenantModel>()
                .eq(TenantModel::getTenantId, tid));
        List<Dtos.ModelAvailDto> out = new ArrayList<>();
        for (TenantModel tm : tms) {
            ModelCatalog m = catalogMapper.selectById(tm.getModelId());
            if (m == null) {
                continue;
            }
            String pn = "";
            if (m.getProviderId() != null) {
                ModelProvider p = providerMapper.selectById(m.getProviderId());
                if (p != null) {
                    pn = p.getName() == null ? "" : p.getName();
                }
            }
            out.add(toModelDto(m, pn));
        }
        return new Dtos.AvailableModelsResp(out);
    }

    public Dtos.OkCountResp configureModels(String tid, List<String> modelIds) {
        tenantModelMapper.delete(new LambdaQueryWrapper<TenantModel>().eq(TenantModel::getTenantId, tid));
        List<String> ids = modelIds == null ? List.of() : modelIds;
        if (!ids.isEmpty()) {
            List<ModelCatalog> valid = catalogMapper.selectList(new LambdaQueryWrapper<ModelCatalog>()
                    .eq(ModelCatalog::getStatus, "enabled")
                    .in(ModelCatalog::getId, ids));
            Date now = new Date();
            for (ModelCatalog m : valid) {
                TenantModel tm = new TenantModel();
                tm.setId(Secure.uuid());
                tm.setTenantId(tid);
                tm.setModelId(m.getId());
                tm.setCreatedAt(now);
                tenantModelMapper.insert(tm);
            }
        }
        return new Dtos.OkCountResp(true, ids.size());
    }

    /* ---------------- assets 审核 ---------------- */

    public Dtos.TnPendingAssetsResp pendingAssets(String tid) {
        List<User> users = userMapper.selectList(new LambdaQueryWrapper<User>().eq(User::getTenantId, tid));
        Map<String, String> uidName = new HashMap<>();
        List<String> uids = new ArrayList<>();
        for (User u : users) {
            uids.add(u.getId());
            uidName.put(u.getId(), u.getNickname() == null || u.getNickname().isBlank() ? u.getUsername() : u.getNickname());
        }
        List<Asset> list = new ArrayList<>();
        if (!uids.isEmpty()) {
            list = assetMapper.selectList(new LambdaQueryWrapper<Asset>()
                    .eq(Asset::getPublicStatus, "pending")
                    .in(Asset::getUserId, uids)
                    .orderByDesc(Asset::getCreatedAt)
                    .last("limit 200"));
        }
        Map<String, String> projMap = new HashMap<>();
        List<String> pids = new ArrayList<>();
        for (Asset a : list) {
            if (a.getProjectId() != null && !a.getProjectId().isBlank() && !pids.contains(a.getProjectId())) {
                pids.add(a.getProjectId());
            }
        }
        if (!pids.isEmpty()) {
            for (Project p : projectMapper.selectBatchIds(pids)) {
                projMap.put(p.getId(), p.getName());
            }
        }
        List<Dtos.TnPendingAsset> out = new ArrayList<>();
        for (Asset a : list) {
            out.add(new Dtos.TnPendingAsset(a.getId(), a.getKind(), nz(a.getName()), nz(a.getDescription()),
                    nz(a.getImageUrl()), nz(a.getStatus(), "done"),
                    Mappers.parseNode(a.getTags()), nz(a.getVisibility(), "private"),
                    nz(a.getPublicStatus(), "private"), nz(a.getRejectReason()), a.getProjectId(), a.getUserId(),
                    Secure.fmtCn(a.getCreatedAt()),
                    uidName.getOrDefault(a.getUserId(), "未知用户"),
                    a.getProjectId() == null ? "—" : projMap.getOrDefault(a.getProjectId(), "未知项目")));
        }
        return new Dtos.TnPendingAssetsResp(out);
    }

    public Dtos.OkResp approveAsset(String tid, String assetId) {
        Asset a = requireTenantAsset(tid, assetId);
        assetMapper.update(null, new LambdaUpdateWrapper<Asset>()
                .set(Asset::getVisibility, "public")
                .set(Asset::getPublicStatus, "approved")
                .set(Asset::getRejectReason, "")
                .eq(Asset::getId, assetId));
        return new Dtos.OkResp(true);
    }

    public Dtos.OkResp rejectAsset(String tid, String assetId, String reasonRaw) {
        String reason = reasonRaw == null ? "" : reasonRaw.trim();
        if (reason.isEmpty()) {
            throw ApiException.badRequest("请填写驳回原因");
        }
        requireTenantAsset(tid, assetId);
        assetMapper.update(null, new LambdaUpdateWrapper<Asset>()
                .set(Asset::getPublicStatus, "rejected")
                .set(Asset::getRejectReason, reason)
                .eq(Asset::getId, assetId));
        return new Dtos.OkResp(true);
    }

    /* ---------------- redemption-codes ---------------- */

    public Dtos.TnCodesResp listCodes(String tid) {
        List<RedemptionCode> rows = codeMapper.selectList(new LambdaQueryWrapper<RedemptionCode>()
                .eq(RedemptionCode::getTenantId, tid)
                .orderByDesc(RedemptionCode::getCreatedAt)
                .last("limit 500"));
        Long total = codeMapper.selectCount(new LambdaQueryWrapper<RedemptionCode>()
                .eq(RedemptionCode::getTenantId, tid));
        return new Dtos.TnCodesResp(mapCodes(rows), total == null ? 0 : total.intValue());
    }

    public Dtos.TnCodeGenResp generateCodes(String tid, String adminId, Dtos.TnCodeGenReq req) {
        int count = Math.min(200, Math.max(1, req.count() == null ? 10 : req.count()));
        int credits = req.credits() == null ? 0 : req.credits();
        if (credits <= 0) {
            throw ApiException.badRequest("面值必须为正数");
        }
        int days = req.expireDays() == null || req.expireDays() <= 0 ? 365 : req.expireDays();
        Date expireAt = new Date(System.currentTimeMillis() + (long) days * 86400_000);
        Date now = new Date();
        List<RedemptionCode> rows = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            RedemptionCode rc = new RedemptionCode();
            rc.setId(Secure.uuid());
            rc.setCode(generateCode(12));
            rc.setTenantId(tid);
            rc.setCredits(credits);
            rc.setStatus(0);
            rc.setExpireAt(expireAt);
            rc.setCreatedBy(adminId);
            rc.setRemark(req.remark());
            rc.setCreatedAt(now);
            codeMapper.insert(rc);
            rows.add(rc);
        }
        return new Dtos.TnCodeGenResp(mapCodes(rows), rows.size());
    }

    public Dtos.TnVoidResp voidCodes(String tid, List<String> ids) {
        if (ids == null || ids.isEmpty()) {
            throw ApiException.badRequest("请选择兑换码");
        }
        int affected = codeMapper.update(null, new LambdaUpdateWrapper<RedemptionCode>()
                .set(RedemptionCode::getStatus, 2)
                .eq(RedemptionCode::getStatus, 0)
                .eq(RedemptionCode::getTenantId, tid)
                .in(RedemptionCode::getId, ids));
        return new Dtos.TnVoidResp(true, affected);
    }

    public Dtos.TnHistoryResp codeHistory(String tid) {
        List<RedemptionCode> rows = codeMapper.selectList(new LambdaQueryWrapper<RedemptionCode>()
                .eq(RedemptionCode::getTenantId, tid)
                .isNotNull(RedemptionCode::getUsedBy)
                .orderByDesc(RedemptionCode::getUsedAt)
                .last("limit 500"));
        return new Dtos.TnHistoryResp(mapCodes(rows));
    }

    /* ---------------- 内部 ---------------- */

    private Asset requireTenantAsset(String tid, String assetId) {
        Asset a = assetMapper.selectById(assetId);
        if (a == null) {
            throw ApiException.notFound("资产不存在");
        }
        User u = userMapper.selectById(a.getUserId());
        if (u == null || !tid.equals(u.getTenantId())) {
            throw ApiException.notFound("资产不存在");
        }
        return a;
    }

    private List<Dtos.TnCode> mapCodes(List<RedemptionCode> rows) {
        List<Dtos.TnCode> out = new ArrayList<>();
        for (RedemptionCode r : rows) {
            out.add(new Dtos.TnCode(r.getId(), r.getCode(), r.getCredits(), r.getStatus(), r.getUsedBy(),
                    Secure.fmtCn(r.getUsedAt()), Secure.fmtCn(r.getExpireAt()),
                    r.getRemark() == null ? "" : r.getRemark(), Secure.fmtCn(r.getCreatedAt())));
        }
        return out;
    }

    private Dtos.TnUser toTnUser(User u) {
        return new Dtos.TnUser(u.getId(), u.getUsername(), nz(u.getNickname()), nz(u.getPhone()),
                u.getCredits() == null ? 0 : u.getCredits(), nz(u.getStatus(), "active"),
                nz(u.getRole(), "user"), nz(u.getMemberLevel(), "L1"), Secure.fmtCn(u.getCreatedAt()));
    }

    private static Dtos.ModelAvailDto toModelDto(ModelCatalog m, String providerName) {
        return new Dtos.ModelAvailDto(m.getId(), m.getProviderId(), providerName, m.getModelCode(),
                m.getModelName(), m.getModelType(), nz(m.getUpstreamModel()),
                m.getIsDefault() == null ? 0 : m.getIsDefault(), nz(m.getStatus(), "enabled"),
                m.getPriceRate() == null ? BigDecimal.ONE : m.getPriceRate(), false,
                nz(m.getVideoSubType()),   /* [v133] */
                m.getMaxDuration());       /* [v145] 视频最大时长上限，null=按模型族回退 */
    }

    private void addTx(String userId, String type, int credits, int balance, String projectId,
                       String nodeName, String modelName, int tokens, String status, Date createdAt) {
        PointsTransaction tx = new PointsTransaction();
        tx.setId(Secure.uuid());
        tx.setUserId(userId);
        tx.setType(type);
        tx.setCredits(BigDecimal.valueOf(credits));
        tx.setProjectId(projectId);
        tx.setNodeName(nodeName);
        tx.setModelName(modelName);
        tx.setTokens(tokens);
        tx.setBalanceAfter(BigDecimal.valueOf(balance));
        tx.setStatus(status);
        tx.setCreatedAt(createdAt == null ? new Date() : createdAt);
        txMapper.insert(tx);
    }

    public static String generateCode(int len) {
        Random rnd = new Random();
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < len; i++) {
            out.append(CODE_CHARS.charAt(rnd.nextInt(CODE_CHARS.length())));
        }
        String s = out.toString();
        return s.substring(0, 4) + "-" + s.substring(4, 8) + "-" + s.substring(8, 12);
    }

    private static String randomAlnum(int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) {
            int c = (int) (Math.random() * 36);
            sb.append((char) (c < 10 ? '0' + c : 'a' + c - 10));
        }
        return sb.toString();
    }

    private static String nz(String v) {
        return v == null ? "" : v;
    }

    private static String nz(String v, String def) {
        return v == null || v.isBlank() ? def : v;
    }
}
