package com.yingju.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.yingju.common.ApiException;
import com.yingju.dto.Dtos;
import com.yingju.entity.Asset;
import com.yingju.entity.AssetImage;
import com.yingju.entity.VolcAssetConfig;
import com.yingju.mapper.AssetImageMapper;
import com.yingju.mapper.AssetMapper;
import com.yingju.mapper.VolcAssetConfigMapper;
import com.yingju.storage.DynamicStorageService;
import com.yingju.util.Secure;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.stereotype.Service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * [B6-需求3] 火山虚拟人像库（私域虚拟人像素材资产库）素材同步服务。
 *
 * <p><b>流程：</b>角色资产生成图片后异步上传到火山 → 轮询 Status 变为 Active →
 * 将火山 Asset ID 写回 {@code assets.volc_asset_id}；删除资产时同步删火山侧素材。
 *
 * <p><b>鉴权（v4 改造）：</b>直连<b>火山引擎官方 Ark OpenAPI</b>，
 * 使用 <b>AccessKeyId / SecretAccessKey</b> 做标准 V4 签名（HMAC-SHA256）。
 * <ul>
 *   <li>端点 {@code https://ark.cn-beijing.volcengineapi.com/}，Action 走 query 路由</li>
 *   <li>credential scope = {@code {yyyyMMdd}/cn-beijing/ark/request}</li>
 *   <li>签名链 = HMAC(SK, date) → region → service → "request"</li>
 *   <li>Query 按 key 字典序拼接（{@code Action} 在 {@code Version} 之前）、值做 RFC3986 编码</li>
 * </ul>
 *
 * <p><b>⚠️ 前置条件（全部由后台人工配置，本服务不创建素材组）：</b>
 * <ul>
 *   <li>{@code access_key} + {@code secret_key}：火山账号的 AK/SK</li>
 *   <li>{@code project_name}：项目名，默认 {@code default}（同一素材组与其素材必须用同一值）</li>
 *   <li>{@code asset_group_id}：<b>用户在火山控制台自行创建</b>的 AIGC 素材组 Id，本服务只往组里插素材</li>
 * </ul>
 */
@Service
public class VolcAssetService implements DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(VolcAssetService.class);

    /** 火山官方 Ark 端点（cn-beijing） */
    private static final String BASE_URL = "https://ark.cn-beijing.volcengineapi.com";
    private static final String PATH = "/";
    private static final String SERVICE = "ark";
    private static final String REGION = "cn-beijing";
    private static final String API_VERSION = "2024-01-01";
    /** 官方默认项目名 */
    private static final String DEFAULT_PROJECT = "default";
    private static final DateTimeFormatter X_DATE_FMT =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);
    /** 脱敏占位（与存储配置一致）：回填该值时视为「不修改」 */
    private static final String MASK = "******";
    /** 素材异步处理状态轮询：最多 10 次 × 6s = 60s */
    private static final int POLL_TIMES = 10;
    private static final long POLL_INTERVAL_MS = 6000L;

    /**
     * 写接口最小间隔（毫秒）。
     * ⚠️ 火山对「创建素材」有 QPM 写入配额，实测 2 线程并发 21 条 → 15 条 429。
     * 故写接口全程串行 + 至少 1.5s 间隔（≈40 次/分钟），把 QPM 压在配额内。
     * 21 条存量资产约需 21 × (1.5s + 轮询等待)，可接受。
     */
    private static final long RATE_LIMIT_INTERVAL_MS = 1500L;
    /** 写接口最多尝试次数（含首次）；仅对限流类错误重试 */
    private static final int WRITE_MAX_ATTEMPTS = 4;
    /** 限流退避基数：第 n 次重试等 n × 3s */
    private static final long RATE_LIMIT_BACKOFF_MS = 3000L;

    private final VolcAssetConfigMapper configMapper;
    private final AssetMapper assetMapper;
    private final AssetImageMapper imageMapper;
    private final DynamicStorageService storage;
    /**
     * 同步线程池（**必须单线程**）。
     *
     * <p>🔴 2026-10-10 实测教训：原本用 2 线程，一批 21 个存量资产并发提交，
     * 立刻打满火山「创建素材」的写入 QPM 配额，回
     * {@code QuotaWriteQPMExceeded}（HTTP 429）—— 15 失败 / 3 成功。
     * 火山素材写入是**严格限流的写接口**（非查询），并发对它没有收益，
     * 只会换来一批 429。故固定单线程串行，让 {@link #RATE_LIMIT_INTERVAL_MS}
     * 的节流真正生效（并发下节流形同虚设）。
     */
    private final ExecutorService volcExecutor = Executors.newSingleThreadExecutor(
            namedFactory("volc-sync"));
    /**
     * 远端素材删除专用线程池（单线程）。
     * ⚠️ 必须与同步池分开：同步任务每条要轮询约 60s，若共用池子，
     * 一批批量同步会把删除任务饿在后面几十分钟，导致火山侧素材长期残留。
     * 删除只需一次 API 调用（毫秒级），单线程足够。
     */
    private final ExecutorService volcDeleteExecutor = Executors.newSingleThreadExecutor(
            namedFactory("volc-del"));

    /** 给线程起名，便于在日志里区分「同步」与「删除」两类任务（排查池子是否饥饿时很有用） */
    private static ThreadFactory namedFactory(String prefix) {
        AtomicInteger seq = new AtomicInteger(1);
        return r -> {
            Thread t = new Thread(r, prefix + "-" + seq.getAndIncrement());
            t.setDaemon(true);
            return t;
        };
    }
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    public VolcAssetService(VolcAssetConfigMapper configMapper, AssetMapper assetMapper,
                            AssetImageMapper imageMapper, DynamicStorageService storage) {
        this.configMapper = configMapper;
        this.assetMapper = assetMapper;
        this.imageMapper = imageMapper;
        this.storage = storage;
        log.info("[B6-VOLC] VolcAssetService 就绪（火山官方 Ark / AK-SK 鉴权）");
    }

    /** 容器关闭时优雅停掉线程池（默认线程非 daemon，不关会拖住 JVM 退出） */
    @Override
    public void destroy() {
        volcExecutor.shutdown();
        volcDeleteExecutor.shutdown();
    }

    /* ---------------- 对外：同步 / 批量同步 / 删除 ---------------- */

    /**
     * 资产生成图片后调用（异步，不阻塞主流程）。仅对角色资产同步。
     *
     * <p>⚠️ 只做「准入判断」后立即返回，**真正的取图/上传/轮询都在线程池内完成**。
     * 早前版本把 `doSync` 放在调用方线程里（`AssetGenService` 生成回调），会让图片生成接口
     * 被火山 API 阻塞 —— 因此这里严格保证「提交即返回」。
     */
    public void syncAsset(Asset asset) {
        // [B6-需求3] 只同步角色资产到虚拟人像库
        // ⚠️ 修复：DB 中 assets.kind 实际存中文「人物」，原判断只认 "character"
        //    → 真实数据永不触发同步。改用 isCharacterKind 统一兼容中英文。
        if (asset == null || !isCharacterKind(asset.getKind())) {
            return;
        }
        if (!isSwitchOn()) {
            log.debug("[B6-VOLC] 同步跳过：配置不存在或关闭 asset={}", asset.getId());
            return;
        }
        if (!isReady(getConfig())) {
            log.warn("[B6-VOLC] 同步跳过：配置不完整（缺 AK/SK 或 项目名 或 素材组）asset={}", asset.getId());
            return;
        }
        final String assetId = asset.getId();
        volcExecutor.submit(() -> {
            // 线程池内重新读资产与配置：避免调用方的实体是过期快照（图片 URL 刚被 update 过）
            Asset fresh = assetMapper.selectById(assetId);
            if (fresh == null) {
                log.warn("[B6-VOLC] 同步跳过：资产已不存在 asset={}", assetId);
                return;
            }
            VolcAssetConfig cfg = getConfig();
            if (cfg == null || !isReady(cfg)) return;
            try {
                doSync(fresh, cfg);
            } catch (Exception e) {
                log.warn("[B6-VOLC] 同步失败 asset={}: {}", assetId, describeErr(e));
            }
        });
    }

    /**
     * 批量补齐：把所有「尚未同步」的角色资产排队上传到火山人像库。
     *
     * <p>用途：功能上线前已存在的存量资产、或此前因配置未就绪/同步失败而漏掉的角色资产 ——
     * 否则这些资产只有「重新生成图片」才会触发同步。
     *
     * <p>返回排队数量（异步执行，完成情况看日志与统计数字）。
     */
    public Dtos.VolcSyncPendingResp adminSyncPending() {
        VolcAssetConfig cfg = getConfig();
        if (cfg == null || cfg.getEnabled() == null || cfg.getEnabled() != 1) {
            throw ApiException.badRequest("请先启用自动同步");
        }
        if (!isReady(cfg)) {
            throw ApiException.badRequest("配置不完整：需填齐 AK + SK + 项目名 + 素材组 GroupId");
        }
        // ① 未同步过（volc_asset_id 空）
        List<Asset> pending = assetMapper.selectList(new LambdaQueryWrapper<Asset>()
                .eq(Asset::getKind, "人物")
                .and(w -> w.isNull(Asset::getVolcAssetId).or().eq(Asset::getVolcAssetId, "")));
        // ② 同步过但本地主图已换（重新生成/换了封面）→ 火山侧还是旧图，需要重传。
        //    这里只能按「有 volc_asset_id 的人物资产」全量比对 URL 与 asset_images 最后落点，
        //    代价高，故只处理 ①，②留给「重新生成」路径自动覆盖（doSync 会先删旧素材）。
        List<Asset> targets = new ArrayList<>();
        int skippedForNoUrl = 0;
        for (Asset a : pending) {
            String u = storage.rewriteUrl(a.getImageUrl());
            if (u == null || u.isBlank()) {
                skippedForNoUrl++;
                continue;
            }
            targets.add(a);
        }
        // 上限保护：避免一次点爆（每条要轮询 60s，线程池只有 2 线程）
        int limit = 200;
        boolean truncated = targets.size() > limit;
        if (truncated) {
            targets = targets.subList(0, limit);
        }
        for (Asset a : targets) {
            volcExecutor.submit(() -> {
                try {
                    VolcAssetConfig cur = getConfig();
                    if (cur == null || !isReady(cur)) return;
                    Asset fresh = assetMapper.selectById(a.getId());
                    if (fresh == null) return;
                    doSync(fresh, cur);
                } catch (Exception e) {
                    log.warn("[B6-VOLC] 批量同步失败 asset={}: {}", a.getId(), describeErr(e));
                }
            });
        }
        String msg = "已排队 " + targets.size() + " 个角色资产"
                + (skippedForNoUrl > 0 ? "，跳过 " + skippedForNoUrl + " 个无图片的" : "")
                + (truncated ? "（单次上限 " + limit + "，剩余请再次点击）" : "")
                + "。上传需逐条等待火山处理，约 1 分钟/个。";
        log.info("[B6-VOLC] 批量同步排队 {} 个（跳过无图 {} 个）", targets.size(), skippedForNoUrl);
        return new Dtos.VolcSyncPendingResp(targets.size(), skippedForNoUrl, truncated, msg);
    }

    /**
     * 删除资产时同步删火山侧素材。
     *
     * <p>⚠️ 本方法**立即返回**，删除请求走线程池后台执行。
     * 原因：调用方 `AssetService.deleteChildAssets` 是**递归删除**，
     * 一次删除父资产可能触发 N 个子资产逐个删除；若这里同步阻塞（每次最坏 30s 超时），
     * 删除接口会被拖到分钟级。远端素材删除失败不影响本地删除已完成的事实。
     */
    public void deleteFromVolc(String volcAssetId) {
        if (volcAssetId == null || volcAssetId.isBlank()) return;
        volcDeleteExecutor.submit(() -> {
            try {
                VolcAssetConfig cfg = getConfig();
                if (cfg == null || !hasCredential(cfg)) return;
                deleteAsset(cfg, volcAssetId);
                log.info("[B6-VOLC] 已删除火山素材 {}", volcAssetId);
            } catch (Exception e) {
                log.warn("[B6-VOLC] 删除火山素材失败（本地删除已生效）volcAsset={}: {}", volcAssetId, describeErr(e));
            }
        });
    }

    /* ---------------- [v234] 批准 / 候选 / 删除 实时镜像 ---------------- */

    /**
     * [v234] 把「该造型当前那张图」实时镜像到火山人像库（用户 2026-10-21 要求：
     * 「每次角色的批准和候选和删除，要求实时新增和删除到火山的人像虚拟库」）。
     *
     * <ul>
     *   <li><b>批准</b> → 入库（库里已有且就是这张 → 跳过，避免白烧火山写入 QPM）</li>
     *   <li><b>候选</b> / <b>删除封面</b> → 该造型此刻没有定稿图 → 从库里<b>撤下</b>并清空本地 ID</li>
     * </ul>
     *
     * <p><b>为什么判定放在线程池内、而不是调用方提交前</b>：三个按钮会被连点
     * （批准 → 候选 → 再批准）。若在提交时就把「传 / 删」定死，FIFO 队列里会留下一条
     * 按**旧封面**执行的陈旧任务，最终库里可能多出一条谁都不认的素材。
     * 这里每次执行时**重新读库再判**，队列跑完后状态一定收敛到「最后一次操作后的封面」。
     *
     * <p>⚠️ 提交即返回，绝不阻塞审核接口（上传要轮询约 60s）。
     */
    public void mirrorPortrait(String assetId) {
        if (assetId == null || assetId.isBlank()) return;
        if (!isSwitchOn()) return;
        volcExecutor.submit(() -> {
            try {
                doMirrorPortrait(assetId);
            } catch (Exception e) {
                log.warn("[B6-VOLC] 镜像失败 asset={}: {}", assetId, describeErr(e));
            }
        });
    }

    private void doMirrorPortrait(String assetId) throws Exception {
        Asset a = assetMapper.selectById(assetId);
        if (a == null || !isCharacterKind(a.getKind())) return;
        VolcAssetConfig cfg = getConfig();
        if (cfg == null) return;
        String cover = nz(a.getImageUrl()).trim();
        String volcId = nz(a.getVolcAssetId()).trim();
        if (isCoverApproved(a, cover)) {
            /* 库里已有且正是这张 → 什么都不做（否则每点一次「批准」就重传一次，白烧配额） */
            if (!volcId.isEmpty() && cover.equals(nz(a.getVolcAssetUrl()).trim())) {
                log.info("[B6-VOLC] 已在库且为同一张，跳过重传 asset={}", assetId);
                return;
            }
            if (!isReady(cfg)) {
                log.warn("[B6-VOLC] 镜像跳过：火山配置不完整 asset={}", assetId);
                return;
            }
            doSync(a, cfg);
            return;
        }
        /* 未批准（点了候选 / 封面被删 / 已无图）→ 该造型不该留在人像库里 */
        if (volcId.isEmpty()) return;
        if (!hasCredential(cfg) || isBlank(cfg.getProjectName())) return;
        deleteAsset(cfg, volcId);
        clearVolcId(assetId, volcId);
        log.info("[B6-VOLC] 已从人像库撤下（当前无已批准图）asset={} volcId={}", assetId, volcId);
    }

    /**
     * 封面这张图本身是否 approved。
     * <p>⚠️ 不能用 `assets.review_status` 判：它只在「批准」时写，**点候选不会改它**
     * （候选改的是封面 URL 与 asset_images 的状态），拿它判会把候选当成已批准。
     */
    private boolean isCoverApproved(Asset a, String coverUrl) {
        if (coverUrl.isEmpty()) return false;
        Long cnt = imageMapper.selectCount(new LambdaQueryWrapper<AssetImage>()
                .eq(AssetImage::getAssetId, a.getId())
                .eq(AssetImage::getImageUrl, coverUrl)
                .eq(AssetImage::getReviewStatus, "approved"));
        return cnt != null && cnt > 0;
    }

    /** 清空本地火山 ID / URL：CAS 写法，只有仍是这条 volcId 时才清，别把并发刚同步上的新值抹掉 */
    private void clearVolcId(String assetId, String expectVolcId) {
        assetMapper.update(null, new LambdaUpdateWrapper<Asset>()
                .set(Asset::getVolcAssetId, "")
                .set(Asset::getVolcAssetUrl, "")
                .eq(Asset::getId, assetId)
                .eq(Asset::getVolcAssetId, expectVolcId));
    }

    /* ---------------- [B6-需求3] 后台配置读写（admin） ---------------- */

    /** 读取配置（AK/SK 脱敏，仅回传 hasCredential 标记） */
    public Dtos.VolcAssetConfigGetResp adminGetConfig() {
        return new Dtos.VolcAssetConfigGetResp(toConfigDto(getConfig()));
    }

    /**
     * [v175-需求5] 管理员手动重推单个资产到火山。
     * <p>用途：批量补齐无法覆盖到的「单条修复」场景——
     *   - 同步曾因公网 URL 不可访问、AK/SK 错误等临时原因失败
     *   - 主图已换但 volc_asset_id 仍指向旧素材
     *   - 想强制重传某一条做调试
     * <p>行为：
     *   - 加载资产（不存在则 404）
     *   - 校验火山配置已就绪（enabled + AK + SK + GroupId）
     *   - <b>不强制 kind=人物</b>（管理员场景下放行所有类型，但仅当 DB 中是人物时才有真实业务价值，
     *     否则 doSync 内部会在写库时正常返回）
     *   - 提交到 volcExecutor 异步执行，立即返回「已排队」
     * <p>doSync 内部已处理「先删旧素材再上传新素材」的重推逻辑，所以无需特殊处理 volc_asset_id。
     */
    public Dtos.VolcResyncAssetResp adminResyncAsset(String assetId) {
        if (assetId == null || assetId.isBlank()) {
            throw ApiException.badRequest("缺少资产 ID");
        }
        Asset a = assetMapper.selectById(assetId);
        if (a == null) {
            throw ApiException.notFound("资产不存在");
        }
        VolcAssetConfig cfg = getConfig();
        if (cfg == null || cfg.getEnabled() == null || cfg.getEnabled() != 1) {
            throw ApiException.badRequest("请先启用自动同步");
        }
        if (!isReady(cfg)) {
            throw ApiException.badRequest("配置不完整：需填齐 AK + SK + 项目名 + 素材组 GroupId");
        }
        final String finalId = a.getId();
        volcExecutor.submit(() -> {
            try {
                VolcAssetConfig cur = getConfig();
                if (cur == null || !isReady(cur)) return;
                Asset fresh = assetMapper.selectById(finalId);
                if (fresh == null) return;
                doSync(fresh, cur);
            } catch (Exception e) {
                log.warn("[B6-VOLC] 单资产重推失败 asset={}: {}", finalId, describeErr(e));
            }
        });
        String kind = a.getKind() == null ? "—" : a.getKind();
        String volcId = a.getVolcAssetId();
        String msg = "已把资产「" + (a.getName() == null ? finalId : a.getName())
                + "」（类型 " + kind + "）加入上传队列，"
                + (volcId == null || volcId.isBlank() ? "首次同步" : "将先删除旧素材 volcId=" + volcId + " 再上传新图")
                + "。约 1 分钟内完成，可刷新统计页查看是否回写 volc_asset_id。";
        log.info("[B6-VOLC] 管理员手动重推 asset={} kind={} prevVolcId={}", finalId, kind, volcId);
        return new Dtos.VolcResyncAssetResp(finalId, a.getName(), kind, volcId, msg);
    }

    /**
     * 保存配置。
     * <p>AK / SK 留空（或回传脱敏占位符）表示不修改，沿用已存值。
     * <p><b>素材组 GroupId 必须由用户提供</b>（在火山控制台自行创建），本服务不会自动建组。
     */
    public Dtos.VolcAssetConfigSaveResp adminSaveConfig(String adminUserId, Dtos.VolcAssetConfigSaveReq req) {
        VolcAssetConfig cfg = getConfig();
        boolean exists = cfg != null;
        if (cfg == null) {
            cfg = new VolcAssetConfig();
            cfg.setId(1L);
        }
        // AK/SK 留空 = 不修改；回传脱敏占位符（******）时同样视为不修改，避免把掩码存成真凭据
        if (isRealInput(req.accessKey())) {
            cfg.setAccessKey(req.accessKey().trim());
        }
        if (isRealInput(req.secretKey())) {
            cfg.setSecretKey(req.secretKey().trim());
        }
        if (req.projectName() != null) {
            String pn = req.projectName().trim();
            // 官方 Ark 支持 default；留空则回落 default（素材组与素材必须同项目名）
            cfg.setProjectName(pn.isEmpty() ? DEFAULT_PROJECT : pn);
        } else if (isBlank(cfg.getProjectName())) {
            cfg.setProjectName(DEFAULT_PROJECT);
        }
        if (req.assetGroupId() != null) {
            cfg.setAssetGroupId(req.assetGroupId().trim());
        }
        cfg.setEnabled(req.enabled() == null ? 1 : (req.enabled() ? 1 : 0));

        cfg.setUpdatedAt(new Date());
        cfg.setUpdatedBy(adminUserId);
        try {
            if (exists) {
                configMapper.updateById(cfg);
            } else {
                configMapper.insert(cfg);
            }
        } catch (Exception e) {
            throw new ApiException(500, "火山人像库配置保存失败: " + describeErr(e));
        }

        boolean ready = isReady(cfg);
        String msg;
        if (ready) {
            msg = "配置已保存，角色资产将自动同步到火山人像库（素材组 " + cfg.getAssetGroupId() + "）";
        } else {
            List<String> lack = new ArrayList<>();
            if (!hasCredential(cfg)) lack.add("AK/SK");
            if (isBlank(cfg.getProjectName())) lack.add("项目名");
            if (isBlank(cfg.getAssetGroupId())) lack.add("素材组 GroupId（请在火山控制台创建后填入）");
            if (cfg.getEnabled() == null || cfg.getEnabled() != 1) lack.add("启用开关");
            msg = "配置已保存，但尚缺：" + String.join("、", lack);
        }
        return new Dtos.VolcAssetConfigSaveResp(true, ready, msg);
    }

    /**
     * 连通性自检：用已配置的 AK/SK 调 ListAssetGroups 验证凭据与网络。
     * <p>key/secret 可从请求带入（用于「只填了还没保存」的场景），留空则用已存值。
     */
    public Dtos.VolcProjectDiscoverResp adminDiscoverProject(Dtos.VolcProjectDiscoverReq req) {
        VolcAssetConfig cfg = getConfig();
        String ak = (req != null && isRealInput(req.accessKey()))
                ? req.accessKey().trim()
                : (cfg == null ? "" : nz(cfg.getAccessKey()));
        String sk = (req != null && isRealInput(req.secretKey()))
                ? req.secretKey().trim()
                : (cfg == null ? "" : nz(cfg.getSecretKey()));
        if (isBlank(ak) || isBlank(sk)) {
            throw ApiException.badRequest("请先填写火山 AccessKeyId 与 SecretAccessKey");
        }
        String want = req == null ? null : req.projectName();
        String pn = isBlank(want)
                ? (cfg == null || isBlank(cfg.getProjectName()) ? DEFAULT_PROJECT : cfg.getProjectName().trim())
                : want.trim();
        String gid = cfg == null ? "" : nz(cfg.getAssetGroupId());
        try {
            // [修复] ListAssetGroups 的 Filter.GroupType 是必填参数，漏传会回
            // MissingParameter.Filter.GroupType（HTTP 400）。此前未传，导致「验证 AK/SK」
            // 即便凭据完全正确也必然失败，从而把「SK 输错」误判成「签名算法有问题」。
            // 实测 Filter.GroupType=AIGC 方可命中素材组列表。
            String body = json(Map.of("ProjectName", pn, "Filter", Map.of("GroupType", "AIGC")));
            String resp = call(ak, sk, "ListAssetGroups", body);
            // 顺带把该账号在本项目下的素材组数量带回，便于确认凭据归属与可见范围
            int groupCount = countJsonArray(resp, "Result.Items");
            return new Dtos.VolcProjectDiscoverResp(true, pn, gid,
                    "AK/SK 验证通过，项目：" + pn + "，可见素材组 " + groupCount + " 个");
        } catch (Exception e) {
            throw new ApiException(400, "火山凭据验证失败：" + describeErr(e));
        }
    }

    /** 数一下响应里某个 JSON 数组的 element 个数（轻量解析，不引额外依赖，失败回 0） */
    private static int countJsonArray(String resp, String path) {
        try {
            var node = new com.fasterxml.jackson.databind.ObjectMapper().readTree(resp);
            for (String seg : path.split("\\.")) {
                node = node == null ? null : node.get(seg);
            }
            return node != null && node.isArray() ? node.size() : 0;
        } catch (Exception e) {
            return 0;
        }
    }

    /** 同步统计：角色资产总数 / 已同步数（volc_asset_id 非空）/ 待同步数 */
    public Dtos.VolcAssetStatsResp adminStats() {
        Long total = assetMapper.selectCount(new LambdaQueryWrapper<Asset>()
                .eq(Asset::getKind, "人物"));
        Long synced = assetMapper.selectCount(new LambdaQueryWrapper<Asset>()
                .eq(Asset::getKind, "人物")
                .isNotNull(Asset::getVolcAssetId)
                .ne(Asset::getVolcAssetId, ""));
        int t = total == null ? 0 : total.intValue();
        int s = synced == null ? 0 : synced.intValue();
        return new Dtos.VolcAssetStatsResp(t, s, Math.max(0, t - s));
    }

    private Dtos.VolcAssetConfigDto toConfigDto(VolcAssetConfig cfg) {
        if (cfg == null) {
            return new Dtos.VolcAssetConfigDto("", "", "", DEFAULT_PROJECT, true, false, false, null);
        }
        boolean hasAk = !isBlank(cfg.getAccessKey());
        boolean hasSk = !isBlank(cfg.getSecretKey());
        return new Dtos.VolcAssetConfigDto(
                hasAk ? MASK : "",
                hasSk ? MASK : "",
                nz(cfg.getAssetGroupId()),
                isBlank(cfg.getProjectName()) ? DEFAULT_PROJECT : cfg.getProjectName(),
                cfg.getEnabled() == null || cfg.getEnabled() == 1,
                hasAk,
                hasSk,
                cfg.getUpdatedAt() == null ? null : Secure.fmtCn(cfg.getUpdatedAt()));
    }

    /* ---------------- 内部：同步逻辑 ---------------- */

    private void doSync(Asset asset, VolcAssetConfig cfg) throws Exception {
        // ① 公网可访问 URL（MinIO publicBase 重写）
        String publicUrl = storage.rewriteUrl(asset.getImageUrl());
        if (publicUrl == null || publicUrl.isBlank()) {
            log.warn("[B6-VOLC] 无法获得公网 URL asset={} rawUrl={}", asset.getId(), asset.getImageUrl());
            return;
        }
        // 存量坏数据护栏：本地图片地址从来就不该长这样，火山回源必然失败。
        // 注意：**不要**按「内网 IP」判断 —— 本项目 MinIO 走的公网 IP（8.134.196.145），实测可取。
        if (publicUrl.startsWith("data:")) {
            log.warn("[B6-VOLC] 跳过：图片是 data: 内联数据，无法作为 URL 交给火山 asset={}", asset.getId());
            return;
        }
        /* [v234] 预检只作**提示**，不再拦：本机到自家公网 IP 的 HEAD 探测会偶发失败
           （实测同一个 URL 15:32 通过、15:37 判「外部不可访问」），
           而这一步是「实时同步」的必经路径 —— 拿一个会抖的探测去当闸门，
           表现就是「点了批准什么都没发生」，比多建一条 Failed 素材严重得多。
           真取不到时火山会把素材标 Failed，doSync 的失败分支会把它删掉并打日志。 */
        if (!isPubliclyFetchable(publicUrl)) {
            log.warn("[B6-VOLC] 预检未通过（可能只是本机探测抖动），仍继续上传 asset={} url={}",
                    asset.getId(), publicUrl);
        }

        String pn = cfg.getProjectName();
        String gid = cfg.getAssetGroupId();
        String name = (asset.getName() == null ? "" : asset.getName());
        // ⚠️ 重复生成场景：该资产可能已同步过旧素材（如重新生成图片）。
        //    先删旧素材再建新的，否则火山侧会堆积孤儿素材（本地只保留最新 volcAssetId）。
        String oldVolcId = asset.getVolcAssetId();
        if (oldVolcId != null && !oldVolcId.isBlank()) {
            try {
                deleteAsset(cfg, oldVolcId);
                log.info("[B6-VOLC] 已清理旧素材 old={} asset={}", oldVolcId, asset.getId());
            } catch (Exception e) {
                log.warn("[B6-VOLC] 清理旧素材失败（继续建新）old={}: {}", oldVolcId, describeErr(e));
            }
        }

        // ② 上传到火山（异步接口，立即返回 asset-Id）
        String volcId = createAsset(cfg, gid, name, publicUrl);
        log.info("[B6-VOLC] CreateAsset 成功 volcId={} asset={}", volcId, asset.getId());

        // ③ 轮询等待 Status → Active
        for (int i = 0; i < POLL_TIMES; i++) {
            Thread.sleep(POLL_INTERVAL_MS);
            String status = getAssetStatus(cfg, volcId);
            if ("Active".equalsIgnoreCase(status)) {
                // ④ 回写（只更新 volc_asset_id / volc_asset_url 这两列）
                markSynced(asset.getId(), volcId, asset.getImageUrl());
                log.info("[B6-VOLC] 素材已就绪 volcId={} asset={}", volcId, asset.getId());
                return;
            }
            if ("Failed".equalsIgnoreCase(status)) {
                /* [v234] 打全 GetAsset 的原始响应：火山只回一个 Status=Failed，
                   「哪条规则不合规」在返回体里（实测 4 宫格拼图会被判不合规），
                   不打出来就只能靠猜，用户也只会看到「同步没生效」。 */
                log.warn("[B6-VOLC] 素材处理失败 volcId={} asset={} 原始响应={}",
                        volcId, asset.getId(), abbreviate(getAssetRaw(cfg, volcId), 500));
                // 删掉这个失败的火山素材，避免垃圾
                try {
                    deleteAsset(cfg, volcId);
                } catch (Exception ignored) {
                }
                return;
            }
        }
        log.warn("[B6-VOLC] 素材轮询超时（仍为 Processing）volcId={}", volcId);
    }

    /**
     * 把火山素材 ID / 对应图片 URL 回写到 assets（只更新这两列，
     * 避免整实体 update 覆盖他人并发改动）。
     * <p>[v234] 同时记下「这条素材对应哪张图」→ 再点一次批准同一个图时可比对跳过重传。
     */
    private void markSynced(String assetId, String volcAssetId, String sourceUrl) {
        assetMapper.update(null, new LambdaUpdateWrapper<Asset>()
                .set(Asset::getVolcAssetId, volcAssetId)
                .set(Asset::getVolcAssetUrl, sourceUrl)
                .eq(Asset::getId, assetId));
    }

    /* ---------------- 火山官方 Ark API ---------------- */

    /**
     * 创建素材（写接口，受火山 QPM 写入配额限制）。
     *
     * <p>⚠️ 必须串行 + 节流：实测并发 2 线程提交 21 个即触发
     * {@code QuotaWriteQPMExceeded}（HTTP 429）。这里在调用前先过
     * {@link #throttleWrite()}，命中 429/限流时按退避重试到上限。
     */
    private String createAsset(VolcAssetConfig cfg, String groupId, String name, String imageUrl)
            throws Exception {
        String body = json(Map.of(
                "AssetType", "Image",
                "GroupId", groupId,
                "Name", name.isBlank() ? "asset" : name,
                "ProjectName", cfg.getProjectName(),
                "URL", imageUrl));
        String resp = callWithRetry(cfg.getAccessKey(), cfg.getSecretKey(), "CreateAsset", body);
        // 响应结构：{ "ResponseMetadata": {...}, "Result": { "Id": "asset-..." } }
        String id = extractJsonStr(resp, new String[]{"Result.Id"});
        if (id == null || id.isBlank()) {
            throw new IOException("CreateAsset 未返回 Id，响应=" + abbreviate(resp, 300));
        }
        return id;
    }

    /**
     * 带节流 + 退避重试的调用（专给**写接口**用）。
     *
     * <p>火山对素材写入有 QPM 配额，撞上时返回 HTTP 429 / {@code QuotaWriteQPMExceeded}。
     * 这种情况属于「稍后重试即可成功」，不该直接判失败 —— 否则批量补齐存量时
     * 会有一大半资产被无谓跳过（实测 15/21 失败）。
     */
    private String callWithRetry(String ak, String sk, String action, String body) throws Exception {
        Exception last = null;
        for (int attempt = 1; attempt <= WRITE_MAX_ATTEMPTS; attempt++) {
            throttleWrite();
            try {
                return call(ak, sk, action, body);
            } catch (Exception e) {
                last = e;
                if (!isRateLimited(e) || attempt == WRITE_MAX_ATTEMPTS) {
                    throw e;
                }
                long backoff = RATE_LIMIT_BACKOFF_MS * attempt;
                log.warn("[B6-VOLC] {} 触发限流，{}ms 后第 {}/{} 次重试：{}",
                        action, backoff, attempt + 1, WRITE_MAX_ATTEMPTS, describeErr(e));
                Thread.sleep(backoff);
            }
        }
        throw last == null ? new IOException(action + " 调用失败") : last;
    }

    /** 是否属于「限流，稍后重试可成功」类错误 */
    private static boolean isRateLimited(Throwable e) {
        String s = String.valueOf(describeErr(e));
        return s.contains("429") || s.contains("RateLimit") || s.contains("Quota")
                || s.contains("rate limit") || s.contains("QPM") || s.contains("QPS");
    }

    /**
     * 全服务写接口节流（串行化 + 最小间隔）。
     *
     * <p>配合单线程 {@link #volcExecutor} 使用：既保证写接口串行，
     * 又保证两次写之间至少间隔 {@link #RATE_LIMIT_INTERVAL_MS}。
     * {@code synchronized} 是兜底 —— 万一将来有人误把它改成多线程池，
     * 这里仍能锁住节流语义（上次调用时刻是共享状态）。
     */
    private void throttleWrite() {
        synchronized (writeGate) {
            long now = System.currentTimeMillis();
            long wait = writeGate.lastCallAt + RATE_LIMIT_INTERVAL_MS - now;
            if (writeGate.lastCallAt > 0 && wait > 0) {
                try {
                    Thread.sleep(wait);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            }
            writeGate.lastCallAt = System.currentTimeMillis();
        }
    }

    /** 写接口节流闸门（上次写调用时刻） */
    private static final class WriteGate {
        private long lastCallAt = 0L;
    }

    private final WriteGate writeGate = new WriteGate();

    private String getAssetStatus(VolcAssetConfig cfg, String assetId) throws Exception {
        String body = json(Map.of("Id", assetId, "ProjectName", cfg.getProjectName()));
        String resp = call(cfg.getAccessKey(), cfg.getSecretKey(), "GetAsset", body);
        return extractJsonStr(resp, new String[]{"Result.Status"});
    }

    /** [v234] GetAsset 的原始响应（失败时打日志用，排查「为什么不入库」） */
    private String getAssetRaw(VolcAssetConfig cfg, String assetId) {
        try {
            String body = json(Map.of("Id", assetId, "ProjectName", cfg.getProjectName()));
            return call(cfg.getAccessKey(), cfg.getSecretKey(), "GetAsset", body);
        } catch (Exception e) {
            return "取详情失败: " + describeErr(e);
        }
    }

    private void deleteAsset(VolcAssetConfig cfg, String assetId) throws Exception {
        String body = json(Map.of("Id", assetId, "ProjectName", cfg.getProjectName()));
        call(cfg.getAccessKey(), cfg.getSecretKey(), "DeleteAsset", body);
    }

    /* ---------------- V4 签名 + HTTP 调用 ---------------- */

    /**
     * 火山官方 OpenAPI 调用（标准 V4 签名）。
     *
     * <p>⚠️ 两个已踩过的坑，勿改：
     * <ol>
     *   <li>不要手动设置 {@code Host} 请求头：JDK HttpClient 将其列为 restricted header，
     *       会抛 IllegalArgumentException。Host 由 HttpClient 依 URI 自动生成，
     *       只需保证签名里的 host 值与之一致。</li>
     *   <li>签名头必须包含 {@code host}，且 canonical headers 按 key 字典序排列。</li>
     * </ol>
     */
    private String call(String ak, String sk, String action, String body) throws Exception {
        String host = "ark.cn-beijing.volcengineapi.com";
        String xDate = X_DATE_FMT.format(ZonedDateTime.now(ZoneOffset.UTC));
        String dateShort = xDate.substring(0, 8);
        String payloadHash = sha256hex(body);
        // query 按 key 字典序拼接（Action < Version），值做 RFC3986 编码
        String query = "Action=" + rfc3986(action) + "&Version=" + rfc3986(API_VERSION);
        String signedHeaders = "content-type;host;x-content-sha256;x-date";

        String canonicalHeaders = "content-type:application/json\n"
                + "host:" + host + "\n"
                + "x-content-sha256:" + payloadHash + "\n"
                + "x-date:" + xDate + "\n";

        String canonicalRequest = "POST\n" + PATH + "\n" + query + "\n"
                + canonicalHeaders + "\n" + signedHeaders + "\n" + payloadHash;

        String credentialScope = dateShort + "/" + REGION + "/" + SERVICE + "/request";
        String stringToSign = "HMAC-SHA256\n" + xDate + "\n" + credentialScope + "\n"
                + sha256hex(canonicalRequest);

        // 签名链：HMAC(SK, date) → region → service → "request"（火山官方标准）
        byte[] signKey = hmac256(sk.getBytes(StandardCharsets.UTF_8), dateShort.getBytes(StandardCharsets.UTF_8));
        signKey = hmac256(signKey, REGION.getBytes(StandardCharsets.UTF_8));
        signKey = hmac256(signKey, SERVICE.getBytes(StandardCharsets.UTF_8));
        signKey = hmac256(signKey, "request".getBytes(StandardCharsets.UTF_8));
        String signature = hex(hmac256(signKey, stringToSign.getBytes(StandardCharsets.UTF_8)));

        String auth = "HMAC-SHA256 Credential=" + ak + "/" + credentialScope
                + ", SignedHeaders=" + signedHeaders + ", Signature=" + signature;

        var req = HttpRequest.newBuilder(URI.create(BASE_URL + PATH + "?" + query))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json")
                .header("X-Date", xDate)
                .header("X-Content-Sha256", payloadHash)
                .header("Authorization", auth)
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();
        var res = http.send(req, BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (res.statusCode() >= 400) {
            throw new IOException("火山 API " + action + " HTTP " + res.statusCode() + "：" + describeArkError(res.body()));
        }
        // 官方接口即使 HTTP 200 也可能带业务错误，这里一并抛出，避免上层拿到空 Id 后报「未返回 Id」
        String bizErr = describeArkError(res.body());
        if (!bizErr.isEmpty()) {
            throw new IOException("火山 API " + action + " 业务错误：" + bizErr);
        }
        return res.body();
    }

    /* ---------------- 工具 ---------------- */

    private VolcAssetConfig getConfig() {
        return configMapper.selectById(1L);
    }

    /** 同步是否已具备全部前置条件：AK + SK + 项目名 + 素材组 + 启用 */
    private static boolean isReady(VolcAssetConfig cfg) {
        return cfg != null && hasCredential(cfg)
                && !isBlank(cfg.getProjectName())
                && !isBlank(cfg.getAssetGroupId())
                && cfg.getEnabled() != null && cfg.getEnabled() == 1;
    }

    private static boolean hasCredential(VolcAssetConfig cfg) {
        return cfg != null && !isBlank(cfg.getAccessKey()) && !isBlank(cfg.getSecretKey());
    }

    /** 开关是否打开（配置存在 + enabled=1） */
    private boolean isSwitchOn() {
        VolcAssetConfig cfg = getConfig();
        return cfg != null && cfg.getEnabled() != null && cfg.getEnabled() == 1;
    }

    /**
     * 预检图片 URL 是否可被火山服务端回源拉取。
     *
     * <p>火山 {@code CreateAsset} 是「给 URL 让它自己去下载」，若该地址外部取不到，
     * 素材会以 {@code Failed} 收场 —— 与其建一个垃圾素材，不如提前跳过并留日志。
     *
     * <p>⚠️ 有些图床（如 picsum）**不支持 HEAD**，对 HEAD 回 405/501；
     * 若直接判失败会误杀正常图片，故遇到 405/501 时回落用「Range 只取 1 字节的 GET」再探一次。
     */
    private boolean isPubliclyFetchable(String url) {
        /* [v234] 探测本身会抖（本机 → 自家公网 IP 常走 NAT 回环），失败要重试一次再下结论 */
        for (int i = 0; i < 2; i++) {
            Integer head = probe(url, "HEAD");
            if (head != null && head >= 200 && head < 400) return true;
            // 405 Method Not Allowed / 501 Not Implemented → 该图床不支持 HEAD，换 GET 探测
            if (head != null && (head == 405 || head == 501)) {
                Integer get = probeGet1Byte(url);
                if (get != null && get >= 200 && get < 400) return true;
            }
            if (i == 0) {
                try {
                    Thread.sleep(800);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
        }
        return false;
    }

    /** 发一个探测请求，返回状态码；任何异常返回 null */
    private Integer probe(String url, String method) {
        try {
            var req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(8))
                    .method(method, HttpRequest.BodyPublishers.noBody())
                    .build();
            return http.send(req, BodyHandlers.discarding()).statusCode();
        } catch (Exception e) {
            log.debug("[B6-VOLC] URL 预检({})失败 url={}: {}", method, url, describeErr(e));
            return null;
        }
    }

    /** 用 Range: bytes=0-0 的 GET 探测（只回 1 字节，成本极低），应对不支持 HEAD 的图床 */
    private Integer probeGet1Byte(String url) {
        try {
            var req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(8))
                    .header("Range", "bytes=0-0")
                    .GET()
                    .build();
            return http.send(req, BodyHandlers.discarding()).statusCode();
        } catch (Exception e) {
            log.debug("[B6-VOLC] URL 预检(GET)失败 url={}: {}", url, describeErr(e));
            return null;
        }
    }

    /** 是否为用户真实输入（非空且不是脱敏占位符） */
    private static boolean isRealInput(String v) {
        return v != null && !v.isBlank() && !MASK.equals(v.trim());
    }

    /** [B6-需求3] 角色类型判定：DB 实际存中文「人物」，需同时兼容 "character" */
    private static boolean isCharacterKind(String kind) {
        if (kind == null) return false;
        String k = kind.trim();
        return "character".equalsIgnoreCase(k) || "人物".equals(k) || "角色".equals(k);
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    /** 从官方错误响应中提取可读信息；正常响应返回空串 */
    private static String describeArkError(String body) {
        if (body == null || body.isBlank()) return "";
        try {
            var root = new com.fasterxml.jackson.databind.ObjectMapper().readTree(body);
            var err = root.path("ResponseMetadata").path("Error");
            if (!err.isMissingNode() && !err.isNull()) {
                String code = err.path("Code").asText("");
                String msg = err.path("Message").asText("");
                if (!code.isEmpty() || !msg.isEmpty()) {
                    return "[" + code + "] " + msg;
                }
            }
            return "";
        } catch (Exception e) {
            return "";
        }
    }

    /** RFC3986 编码（火山签名对 query 值的编码要求） */
    private static String rfc3986(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8)
                .replace("+", "%20")
                .replace("*", "%2A")
                .replace("%7E", "~");
    }

    /** 异常可读化：连接类异常 message 常为 null，回落类名 + cause，避免提示出现「失败：null」 */
    private static String describeErr(Throwable e) {
        if (e == null) return "未知错误";
        StringBuilder sb = new StringBuilder();
        Throwable cur = e;
        int depth = 0;
        while (cur != null && depth++ < 3) {
            String m = cur.getMessage();
            if (m != null && !m.isBlank()) {
                sb.append(cur.getClass().getSimpleName()).append(": ").append(m);
                return sb.toString();
            }
            if (sb.length() > 0) sb.append(" ← ");
            sb.append(cur.getClass().getSimpleName());
            cur = cur.getCause();
        }
        return sb.toString();
    }

    private static String nz(String v) {
        return v == null ? "" : v;
    }

    private static String sha256hex(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return hex(md.digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new RuntimeException("SHA-256 不可用", e);
        }
    }

    private static byte[] hmac256(byte[] key, byte[] data) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return mac.doFinal(data);
    }

    private static String json(Object o) {
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(o);
        } catch (Exception e) {
            return "{}";
        }
    }

    private static String extractJsonStr(String json, String[] paths) {
        try {
            var om = new com.fasterxml.jackson.databind.ObjectMapper();
            var root = om.readTree(json);
            for (String path : paths) {
                String val = jsonPathRead(root, path);
                if (val != null) return val;
            }
            return null;
        } catch (Exception e) {
            return null;
        }
    }

    /** 简单的 JSON 路径读取：仅支持 {@code Result.xxx} 或 {@code $.data[0].xxx} */
    private static String jsonPathRead(com.fasterxml.jackson.databind.JsonNode root, String path) {
        try {
            var node = root;
            // 如果以 $ 开头，跳过
            String p = path.startsWith("$.") ? path.substring(2) : path;
            String[] segs = p.split("\\.");
            for (String seg : segs) {
                if (seg.isEmpty()) continue;
                if (seg.contains("[") && seg.contains("]")) {
                    // arr[0] 写法
                    String name = seg.substring(0, seg.indexOf('['));
                    int idx = Integer.parseInt(seg.substring(seg.indexOf('[') + 1, seg.indexOf(']')));
                    node = node.path(name).path(idx);
                } else {
                    node = node.path(seg);
                }
                if (node.isMissingNode()) return null;
            }
            return node.isTextual() ? node.asText() : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static String abbreviate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }

    private static String hex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }
}
