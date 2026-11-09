package com.yingju.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yingju.common.ApiException;
import com.yingju.entity.PortraitLibrary;
import com.yingju.entity.PortraitVoiceBind;
import com.yingju.entity.UserVoice;
import com.yingju.entity.VolcAssetConfig;
import com.yingju.mapper.PortraitLibraryMapper;
import com.yingju.mapper.PortraitVoiceBindMapper;
import com.yingju.mapper.VolcAssetConfigMapper;
import com.yingju.storage.DynamicStorageService;
import com.yingju.util.Secure;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * [v292] 本地虚拟人像库服务：把火山方舟「预置人像库」的素材搬进自有库。
 *
 * <p><b>实测依据（2026-11-04，全部只读零成本）：</b>
 * <ul>
 *   <li>{@code GetAsset(Id, ProjectName)} 用本项目 AK/SK <b>能读到平台预置素材</b>——
 *       官方文档示例 ID {@code asset-20260401123823-6d4x2} 返回 200，
 *       其 GroupId 是平台的 {@code group-20260401123823-rfspg}，不在我们素材组内，照样可读。</li>
 *   <li>返回的 URL 可直接下载（实测 2.7MB PNG，正面单人半身灰底）。</li>
 *   <li>🔴 URL 带 {@code X-Tos-Expires=41400} 签名，<b>约 11.5 小时过期</b> →
 *       必须立刻转存到本地对象存储，绝不能把火山 URL 存进库。</li>
 *   <li>🔴 {@code ListAssets} 按账号隔离：传平台 GroupId 返回 0 条，
 *       所以<b>无法批量枚举预置库</b>，只能由用户从体验中心复制 asset ID 逐个导入。</li>
 * </ul>
 */
@Service
public class PortraitLibraryService {

    private static final Logger log = LoggerFactory.getLogger(PortraitLibraryService.class);

    private static final String HOST = "ark.cn-beijing.volcengineapi.com";
    private static final String REGION = "cn-beijing";
    private static final String SERVICE = "ark";
    private static final String API_VERSION = "2024-01-01";
    private static final String DEFAULT_PROJECT = "default";
    /** 人像图存储目录 */
    private static final String PATH_PREFIX = "uploads/portraits/";
    /** 单图下载上限（火山图片素材 < 30MB，这里给 40MB 冗余） */
    private static final long MAX_DOWNLOAD_BYTES = 40L * 1024 * 1024;
    /** [v300] 用户自行上传的单图上限（手机原图普遍 3~8MB，10MB 足够） */
    private static final long MAX_UPLOAD_BYTES = 10L * 1024 * 1024;
    /** [v300] 单个用户的私有形象数量上限：防刷（每次上传都占存储 + 出网带宽） */
    private static final int MAX_PER_USER = 200;

    private final PortraitLibraryMapper mapper;
    private final VolcAssetConfigMapper volcConfigMapper;
    private final DynamicStorageService storage;
    /* [v303] 形象 ↔ 音色 绑定 */
    private final PortraitVoiceBindMapper bindMapper;
    /* [v303] 校验「绑定的音色现在还能不能用」。走 UserVoiceService.selectable ——
       和口播下拉同一个口径，避免「下拉里没有、绑定却说可用」。 */
    private final UserVoiceService userVoices;
    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(15)).build();

    private static final DateTimeFormatter X_DATE_FMT =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);

    public PortraitLibraryService(PortraitLibraryMapper mapper,
                                  VolcAssetConfigMapper volcConfigMapper,
                                  DynamicStorageService storage,
                                  PortraitVoiceBindMapper bindMapper,
                                  UserVoiceService userVoices) {
        this.mapper = mapper;
        this.volcConfigMapper = volcConfigMapper;
        this.storage = storage;
        this.bindMapper = bindMapper;
        this.userVoices = userVoices;
    }

    /* ===================== [v303] 形象 ↔ 音色 ===================== */

    /**
     * 某个用户给各形象绑的音色：{@code portraitId -> voiceType}。
     *
     * <p>🔴 必须过滤掉「已经不能用的音色」：音色被删了、下架了、还在训练、或因槽位回收失效时，
     * 这里若照原样返回，下游选形象会自动选中一个下拉里不存在的值 ——
     * 界面看着像什么都没选，点生成却带着一个死音色去请求。
     *
     * @return 只含「当前确实可用」的绑定
     */
    public Map<String, String> voiceBinds(String userId) {
        Map<String, String> out = new HashMap<>();
        if (userId == null || userId.isBlank()) return out;
        Set<String> usable = usableVoiceTypes(userId);
        for (PortraitVoiceBind b : bindMapper.selectList(
                new LambdaQueryWrapper<PortraitVoiceBind>().eq(PortraitVoiceBind::getUserId, userId))) {
            if (b.getPortraitId() != null && usable.contains(b.getVoiceType())) {
                out.put(b.getPortraitId(), b.getVoiceType());
            }
        }
        return out;
    }

    /** 单个形象的绑定（给「上传/改名」这种单条返回的接口用） */
    public String voiceBindOf(String userId, String portraitId) {
        if (userId == null || portraitId == null) return null;
        PortraitVoiceBind b = bindMapper.selectOne(new LambdaQueryWrapper<PortraitVoiceBind>()
                .eq(PortraitVoiceBind::getUserId, userId)
                .eq(PortraitVoiceBind::getPortraitId, portraitId).last("limit 1"));
        if (b == null) return null;
        return usableVoiceTypes(userId).contains(b.getVoiceType()) ? b.getVoiceType() : null;
    }

    /** 按 id 取一条（不存在返回 null）。[v303] 绑定音色后要把整条回给前端刷新卡片。 */
    public PortraitLibrary get(String id) {
        return id == null || id.isBlank() ? null : mapper.selectById(id);
    }

    /**
     * 绑定 / 解绑。{@code voiceType} 为空即解绑。
     *
     * <p>绑的是「我的音色」里的某个，所以必须校验归属 —— 否则可以拿任意音色 ID 去打上游。
     */
    public void bindVoice(String userId, String portraitId, String voiceType) {
        PortraitLibrary p = mapper.selectById(portraitId);
        if (p == null) {
            throw ApiException.notFound("形象不存在");
        }
        if (p.getUserId() != null && !p.getUserId().equals(userId)) {
            throw ApiException.badRequest("只能给自己的形象绑定音色");
        }
        String vt = voiceType == null ? "" : voiceType.trim();
        if (vt.isEmpty()) {
            bindMapper.delete(new LambdaQueryWrapper<PortraitVoiceBind>()
                    .eq(PortraitVoiceBind::getUserId, userId)
                    .eq(PortraitVoiceBind::getPortraitId, portraitId));
            return;
        }
        if (!usableVoiceTypes(userId).contains(vt)) {
            throw ApiException.badRequest("这个音色现在不可用（可能已删除、下架或还在训练），请换一个");
        }
        PortraitVoiceBind old = bindMapper.selectOne(new LambdaQueryWrapper<PortraitVoiceBind>()
                .eq(PortraitVoiceBind::getUserId, userId)
                .eq(PortraitVoiceBind::getPortraitId, portraitId).last("limit 1"));
        PortraitVoiceBind b = new PortraitVoiceBind();
        b.setUserId(userId);
        b.setPortraitId(portraitId);
        b.setVoiceType(vt);
        b.setUpdatedAt(new Date());
        if (old == null) {
            bindMapper.insert(b);
        } else {
            /* 联合主键没有单列 id，updateById 用不了，只能按两列条件更新 */
            bindMapper.update(b, new LambdaQueryWrapper<PortraitVoiceBind>()
                    .eq(PortraitVoiceBind::getUserId, userId)
                    .eq(PortraitVoiceBind::getPortraitId, portraitId));
        }
        log.info("[v303] 形象 {} 绑定音色 {}（user={}）", portraitId, vt, userId);
    }

    /**
     * 该用户当前真正可用的音色 ID 集合。
     *
     * <p>🔴 直接复用 {@link UserVoiceService#selectable}，不要自己查表 ——
     * 口播下拉用的就是它（我的启用的；一条都没有时回落系统池）。
     * 早先这里自己写了一份「自己 + 系统池」的查询，结果用户下架了自己的那份后，
     * 下拉里已经没有它、绑定校验却还说可用，选形象时自动选中了一个下拉里不存在的值。
     */
    private Set<String> usableVoiceTypes(String userId) {
        Set<String> out = new HashSet<>();
        for (UserVoice v : userVoices.selectable(userId)) {
            /* 训练中/失败的不能绑：绑了也用不了 */
            if (v.getVoiceType() != null && !v.getVoiceType().isBlank()
                    && "ready".equals(v.getStatus())
                    && (v.getEnabled() == null || v.getEnabled() == 1)) {
                out.add(v.getVoiceType().trim());
            }
        }
        return out;
    }

    /* ===================== 查询 ===================== */

    /**
     * 列表。
     *
     * @param userId     当前用户
     * @param admin      true=管理员看全部（含他人私有的），false=只看「公共 + 自己」的
     * @param includeDisabled 是否包含已下架的
     *
     * <p>🔴 踩过：管理员导入的人像若记在自己名下（user_id=admin），
     * 而列表对非 admin 只返回「user_id IS NULL 或 = 自己」，
     * 结果普通用户一条都看不到 —— 公共形象必须 user_id=NULL。
     */
    public List<PortraitLibrary> list(String userId, boolean admin, boolean includeDisabled) {
        LambdaQueryWrapper<PortraitLibrary> qw = new LambdaQueryWrapper<>();
        if (!includeDisabled) {
            qw.eq(PortraitLibrary::getEnabled, 1);
        }
        if (!admin) {
            // 非管理员只能看公共 + 自己的
            qw.and(w -> w.isNull(PortraitLibrary::getUserId).or().eq(PortraitLibrary::getUserId, userId));
        }
        qw.orderByAsc(PortraitLibrary::getSortNo).orderByDesc(PortraitLibrary::getCreatedAt);
        return mapper.selectList(qw);
    }

    /* ===================== 从火山导入 ===================== */

    /** 导入结果（逐个报告，不因一条失败就中断整批） */
    public record ImportResult(String assetId, boolean ok, String name, String imageUrl, String error) {
    }

    /**
     * 批量导入火山预置人像。
     *
     * <p>入参是用户从体验中心复制来的一串 asset ID（换行/逗号/空格分隔均可）。
     * 每个 ID：GetAsset 取签名 URL → 立刻下载 → 转存本地存储 → 校验尺寸 → 入库。
     *
     * <p><b>为什么逐条 catch：</b>批量粘贴时难免混入失效 ID（实测库里 95 条 volc_asset_id
     * 现在只剩 40 条在火山侧存活），一条失败不该让整批回滚。
     */
    public List<ImportResult> importFromVolc(String userId, String rawIds, String defaultTags) {
        Set<String> ids = parseIds(rawIds);
        if (ids.isEmpty()) {
            throw ApiException.badRequest("请粘贴至少一个火山素材 ID（形如 asset-20260401123823-6d4x2）");
        }
        VolcAssetConfig cfg = volcConfigMapper.selectById(1L);
        if (cfg == null || isBlank(cfg.getAccessKey()) || isBlank(cfg.getSecretKey())) {
            throw ApiException.badRequest("请先在后台配置火山 AccessKey / SecretAccessKey");
        }
        String project = isBlank(cfg.getProjectName()) ? DEFAULT_PROJECT : cfg.getProjectName().trim();

        List<ImportResult> out = new ArrayList<>();
        for (String aid : ids) {
            try {
                out.add(importOne(cfg, project, aid, userId, defaultTags));
            } catch (Exception e) {
                log.warn("[v292] 导入人像失败 asset={}: {}", aid, describeErr(e));
                out.add(new ImportResult(aid, false, null, null, describeErr(e)));
            }
        }
        long ok = out.stream().filter(ImportResult::ok).count();
        log.info("[v292] 人像导入完成：成功 {} / 共 {}", ok, out.size());
        return out;
    }

    /** 导入单个：取 URL → 下载 → 转存 → 校验 → 入库 */
    private ImportResult importOne(VolcAssetConfig cfg, String project, String assetId,
                                   String userId, String defaultTags) throws Exception {
        // ① 已导入过就跳过（同一火山素材只入一次，靠 uk_volc_asset 兜底）
        PortraitLibrary exist = mapper.selectOne(new LambdaQueryWrapper<PortraitLibrary>()
                .eq(PortraitLibrary::getVolcAssetId, assetId).last("limit 1"));
        if (exist != null) {
            return new ImportResult(assetId, true, exist.getName(), exist.getImageUrl(), null);
        }

        // ② 取火山素材详情 → 拿签名 URL
        String detail = callArk(cfg, "GetAsset",
                json.writeValueAsString(Map.of("Id", assetId, "ProjectName", project)));
        JsonNode result = json.readTree(detail).path("Result");
        String remoteUrl = result.path("URL").asText("");
        if (isBlank(remoteUrl)) {
            throw new IllegalStateException("火山未返回 URL（素材可能未处理完或已失效）");
        }
        String status = result.path("Status").asText("");
        if (!"Active".equalsIgnoreCase(status)) {
            throw new IllegalStateException("素材状态为 " + status + "，需为 Active 才能使用");
        }

        // ③ 立刻下载（URL 约 11.5 小时后过期，必须当场取到字节）
        byte[] data = download(remoteUrl);

        // ④ 转存本地存储
        String ext = guessExt(remoteUrl, data);
        String path = PATH_PREFIX + Secure.uuid() + "." + ext;
        String localUrl = storage.put(path, data, "image/" + ("jpg".equals(ext) ? "jpeg" : ext));

        // ⑤ 读尺寸并校验（s2v 要求宽高 300~6000px）
        int[] wh = readImageSize(data);
        int w = wh[0], h = wh[1];
        if (w > 0 && h > 0 && (w < 300 || h < 300 || w > 6000 || h > 6000)) {
            // 不阻断入库（尺寸后续可裁），但要记录，前端会显示警示
            log.warn("[v292] 人像尺寸不合 s2v 要求 asset={} {}x{}", assetId, w, h);
        }

        // ⑥ 入库
        PortraitLibrary p = new PortraitLibrary();
        p.setId(Secure.uuid());
        p.setName("");
        p.setSource("volc_preset");
        p.setVolcAssetId(assetId);
        p.setImageUrl(localUrl);
        p.setWidth(w > 0 ? w : null);
        p.setHeight(h > 0 ? h : null);
        p.setTags(normalizeTags(defaultTags));
        p.setEnabled(1);
        p.setSortNo(0);
        p.setUserId(userId);
        Date now = new Date();
        p.setCreatedAt(now);
        p.setUpdatedAt(now);
        mapper.insert(p);

        log.info("[v292] 人像入库 asset={} -> {} ({}x{})", assetId, localUrl, w, h);
        return new ImportResult(assetId, true, "", localUrl, null);
    }

    /* ===================== [v300] 用户自行上传 ===================== */

    /**
     * [v300] 上传一张本机图片作为形象。
     *
     * <p><b>为什么必须有这个方法：</b>v292 只做了「粘贴火山 asset ID 导入」，
     * 对普通用户是死路 —— 他们连方舟控制台都没有。形象库要真的能用，
     * 就得让用户把自己手里的人像照直接传上来。
     *
     * <p><b>尺寸为什么直接拒而不是只警告：</b>s2v（OmniHuman）要求宽高 300~6000px，
     * 小于 300 是**硬失败**（上游必报错），用户改了也没用，不如当场说清楚；
     * 导入路径之所以只 warn，是因为那是批量粘贴、一条不合规不该中断整批。
     *
     * @param userId 归属用户；<b>私有形象</b>（与管理员导入的公共形象 user_id=NULL 区分）
     */
    public PortraitLibrary upload(String userId, MultipartFile file, String name) {
        if (file == null || file.isEmpty()) {
            throw ApiException.badRequest("请选择要上传的图片");
        }
        String fname = file.getOriginalFilename() == null ? "" : file.getOriginalFilename().toLowerCase(Locale.ROOT);
        if (!fname.matches(".*\\.(jpe?g|png|webp)$")) {
            throw ApiException.badRequest("仅支持 jpg / png / webp 格式");
        }
        if (file.getSize() > MAX_UPLOAD_BYTES) {
            throw ApiException.badRequest("图片超过 10MB，请压缩后再上传");
        }
        long owned = mapper.selectCount(new LambdaQueryWrapper<PortraitLibrary>()
                .eq(PortraitLibrary::getUserId, userId));
        if (owned >= MAX_PER_USER) {
            throw ApiException.badRequest("形象数量已达上限（" + MAX_PER_USER + " 个），请先删除不用的");
        }

        byte[] data;
        try {
            data = file.getBytes();
        } catch (Exception e) {
            throw ApiException.badRequest("读取上传文件失败，请重试");
        }

        // 尺寸校验：读不出宽高（如 JDK 不支持 webp）时不误拦，交给上游判
        int[] wh = readImageSize(data);
        int w = wh[0], h = wh[1];
        if (w > 0 && h > 0) {
            if (w < 300 || h < 300) {
                throw ApiException.badRequest("图片太小（" + w + "×" + h + "），宽高至少 300px");
            }
            if (w > 6000 || h > 6000) {
                throw ApiException.badRequest("图片太大（" + w + "×" + h + "），宽高不要超过 6000px");
            }
        }

        String ext = guessExt(fname, data);
        String path = PATH_PREFIX + Secure.uuid() + "." + ext;
        String localUrl;
        try {
            localUrl = storage.put(path, data, "image/" + ("jpg".equals(ext) ? "jpeg" : ext));
        } catch (Exception e) {
            log.error("[v300] 形象上传落存储失败 userId={}", userId, e);
            throw ApiException.badRequest("图片保存失败，请重试");
        }

        PortraitLibrary p = new PortraitLibrary();
        p.setId(Secure.uuid());
        p.setName(trimName(name, fname));
        p.setSource("upload");
        p.setVolcAssetId(null);
        p.setImageUrl(localUrl);
        p.setWidth(w > 0 ? w : null);
        p.setHeight(h > 0 ? h : null);
        p.setTags("[]");
        p.setEnabled(1);
        p.setSortNo(0);
        p.setUserId(userId);
        Date now = new Date();
        p.setCreatedAt(now);
        p.setUpdatedAt(now);
        mapper.insert(p);

        log.info("[v300] 用户上传形象 userId={} {} ({}x{}) -> {}", userId, fname, w, h, localUrl);
        return p;
    }

    /** 名称：用户给了就用用户的，没给就取文件名（去掉扩展名），都空则留空由前端显示「未命名」 */
    private String trimName(String name, String fname) {
        String n = name == null ? "" : name.trim();
        if (n.isEmpty() && !fname.isEmpty()) {
            int dot = fname.lastIndexOf('.');
            n = dot > 0 ? fname.substring(0, dot) : fname;
        }
        return n.length() > 120 ? n.substring(0, 120) : n;
    }

    /* ===================== 编辑 ===================== */

    public PortraitLibrary rename(String id, String userId, boolean admin, String name, String tags) {
        PortraitLibrary p = requireEditable(id, userId, admin);
        if (name != null) {
            String n = name.trim();
            if (n.length() > 120) {
                throw ApiException.badRequest("名称最长 120 字");
            }
            p.setName(n);
        }
        if (tags != null) {
            p.setTags(normalizeTags(tags));
        }
        p.setUpdatedAt(new Date());
        mapper.updateById(p);
        return p;
    }

    public void setEnabled(String id, String userId, boolean admin, boolean enabled) {
        PortraitLibrary p = requireEditable(id, userId, admin);
        // 下架只改开关，不删行：已引用它的任务仍能取到图
        p.setEnabled(enabled ? 1 : 0);
        p.setUpdatedAt(new Date());
        mapper.updateById(p);
    }

    /** 删除：连本地图一起删（仅在确实没人引用时由前端确认后调用） */
    public void delete(String id, String userId, boolean admin) {
        PortraitLibrary p = requireEditable(id, userId, admin);
        try {
            storage.delete(p.getImageUrl());
        } catch (Exception e) {
            log.warn("[v292] 删除人像图失败（本地行仍会删）id={}: {}", id, describeErr(e));
        }
        mapper.deleteById(id);
    }

    /** 公共形象（user_id 为空）只有管理员能改；私有形象只有本人能改 */
    private PortraitLibrary requireEditable(String id, String userId, boolean admin) {
        PortraitLibrary p = mapper.selectById(id);
        if (p == null) {
            throw ApiException.notFound("人像不存在");
        }
        boolean isPublic = isBlank(p.getUserId());
        if (isPublic && !admin) {
            throw ApiException.badRequest("公共人像只能由管理员修改");
        }
        if (!isPublic && !admin && !p.getUserId().equals(userId)) {
            throw ApiException.badRequest("只能修改自己导入的人像");
        }
        return p;
    }

    /* ===================== 解析辅助 ===================== */

    /** 从任意分隔符文本里抽出 asset-xxx；保持顺序并去重 */
    private Set<String> parseIds(String raw) {
        Set<String> out = new LinkedHashSet<>();
        if (raw == null) return out;
        for (String s : raw.split("[\\s,;，；、]+")) {
            String t = s.trim();
            if (t.isEmpty()) continue;
            // 允许用户粘贴 asset://asset-xxx 的完整 URI 形式
            int i = t.indexOf("asset-");
            if (i >= 0) {
                String id = t.substring(i);
                // 去掉可能的尾随引号/括号
                id = id.replaceAll("[\"'）)\\]】]+$", "");
                out.add(id);
            }
        }
        return out;
    }

    /** 标签一律存 JSON 数组字符串；逗号分隔的输入转成数组 */
    private String normalizeTags(String raw) {
        List<String> list = new ArrayList<>();
        if (raw != null) {
            for (String s : raw.split("[,，、\\s]+")) {
                String t = s.trim();
                if (!t.isEmpty() && !list.contains(t)) list.add(t);
            }
        }
        try {
            return json.writeValueAsString(list);
        } catch (Exception e) {
            return "[]";
        }
    }

    /** 下载图片（限制体积，避免误拉超大文件） */
    private byte[] download(String url) throws Exception {
        var req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(60)).GET().build();
        var res = http.send(req, BodyHandlers.ofByteArray());
        if (res.statusCode() >= 400) {
            throw new IllegalStateException("下载人像图失败 HTTP " + res.statusCode()
                    + "（火山签名 URL 约 11.5 小时过期，可能已失效）");
        }
        byte[] body = res.body();
        if (body == null || body.length == 0) {
            throw new IllegalStateException("下载到的人像图为空");
        }
        if (body.length > MAX_DOWNLOAD_BYTES) {
            throw new IllegalStateException("人像图超过 40MB 上限");
        }
        return body;
    }

    private String guessExt(String url, byte[] data) {
        String u = url.toLowerCase();
        if (u.contains(".png")) return "png";
        if (u.contains(".webp")) return "webp";
        if (u.contains(".jpg") || u.contains(".jpeg")) return "jpg";
        // 兜底按文件头判断
        if (data.length > 8) {
            if ((data[0] & 0xFF) == 0x89 && data[1] == 'P') return "png";
            if ((data[0] & 0xFF) == 0xFF && (data[1] & 0xFF) == 0xD8) return "jpg";
        }
        return "jpg";
    }

    /** 读图片宽高（用 ImageIO，支持 png/jpg/gif/bmp/webp 视 JDK 而定；失败返回 0,0） */
    private int[] readImageSize(byte[] data) {
        try (var in = new ByteArrayInputStream(data)) {
            var img = javax.imageio.ImageIO.read(in);
            if (img == null) return new int[]{0, 0};
            return new int[]{img.getWidth(), img.getHeight()};
        } catch (Exception e) {
            return new int[]{0, 0};
        }
    }

    /* ===================== 火山 V4 签名（只读 GetAsset） ===================== */

    /**
     * 调火山 Ark OpenAPI。签名与 {@link VolcAssetService#call} 完全一致
     * （credential scope = {date}/cn-beijing/ark/request）。
     *
     * <p>这里独立实现而不复用，是因为 VolcAssetService 的 call 是 private，
     * 且它的语义绑定「同步角色资产」；人像库只读、不写，不该受同步开关/素材组约束。
     */
    private String callArk(VolcAssetConfig cfg, String action, String body) throws Exception {
        String ak = cfg.getAccessKey().trim();
        String sk = cfg.getSecretKey().trim();
        String xDate = X_DATE_FMT.format(ZonedDateTime.now(ZoneOffset.UTC));
        String dateShort = xDate.substring(0, 8);
        String payloadHash = sha256hex(body);
        String query = "Action=" + rfc3986(action) + "&Version=" + rfc3986(API_VERSION);
        String signedHeaders = "content-type;host;x-content-sha256;x-date";
        String canonicalHeaders = "content-type:application/json\n"
                + "host:" + HOST + "\n"
                + "x-content-sha256:" + payloadHash + "\n"
                + "x-date:" + xDate + "\n";
        String canonicalRequest = "POST\n/\n" + query + "\n"
                + canonicalHeaders + "\n" + signedHeaders + "\n" + payloadHash;
        String scope = dateShort + "/" + REGION + "/" + SERVICE + "/request";
        String stringToSign = "HMAC-SHA256\n" + xDate + "\n" + scope + "\n" + sha256hex(canonicalRequest);

        byte[] k = hmac256(sk.getBytes(StandardCharsets.UTF_8), dateShort.getBytes(StandardCharsets.UTF_8));
        k = hmac256(k, REGION.getBytes(StandardCharsets.UTF_8));
        k = hmac256(k, SERVICE.getBytes(StandardCharsets.UTF_8));
        k = hmac256(k, "request".getBytes(StandardCharsets.UTF_8));
        String signature = HexFormat.of().formatHex(hmac256(k, stringToSign.getBytes(StandardCharsets.UTF_8)));

        String auth = "HMAC-SHA256 Credential=" + ak + "/" + scope
                + ", SignedHeaders=" + signedHeaders + ", Signature=" + signature;

        var req = HttpRequest.newBuilder(URI.create("https://" + HOST + "/?" + query))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json")
                .header("X-Date", xDate)
                .header("X-Content-Sha256", payloadHash)
                .header("Authorization", auth)
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();
        var res = http.send(req, BodyHandlers.ofString(StandardCharsets.UTF_8));
        String respBody = res.body();
        if (res.statusCode() >= 400) {
            throw new IllegalStateException("火山 " + action + " HTTP " + res.statusCode()
                    + "：" + abbreviate(respBody, 200));
        }
        JsonNode err = json.readTree(respBody).path("ResponseMetadata").path("Error");
        if (!err.isMissingNode() && !err.isEmpty()) {
            throw new IllegalStateException("火山 " + action + " 业务错误："
                    + err.path("Code").asText() + " " + err.path("Message").asText());
        }
        return respBody;
    }

    private static byte[] hmac256(byte[] key, byte[] msg) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return mac.doFinal(msg);
    }

    private static String sha256hex(String s) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        return HexFormat.of().formatHex(md.digest(s.getBytes(StandardCharsets.UTF_8)));
    }

    /** RFC3986 编码（火山签名要求；URLEncoder 会把空格变 +，不合规） */
    private static String rfc3986(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8)
                .replace("+", "%20").replace("*", "%2A").replace("%7E", "~");
    }

    private static String abbreviate(String s, int n) {
        if (s == null) return "";
        return s.length() <= n ? s : s.substring(0, n) + "...";
    }

    private static String describeErr(Throwable e) {
        String m = e.getMessage();
        return m == null || m.isBlank() ? e.getClass().getSimpleName() : m;
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
