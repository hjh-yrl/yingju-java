package com.yingju.service.figure;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yingju.common.ApiException;
import com.yingju.entity.FigureOutfit;
import com.yingju.entity.LookItem;
import com.yingju.entity.ModelCatalog;
import com.yingju.mapper.FigureOutfitMapper;
import com.yingju.mapper.LookItemMapper;
import com.yingju.mapper.ModelCatalogMapper;
import com.yingju.service.AssetGenService;
import com.yingju.storage.DynamicStorageService;
import com.yingju.util.Secure;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * [v308] 形象换装-单品库维护（运营后台）。
 *
 * <p><b>两类来源：</b>
 * <ul>
 *   <li><b>上传单品图</b>：已经有干净的商品图/发型图，直接传（推荐，可控）；</li>
 *   <li><b>从照片抠</b>：给一张「穿好这套衣服的人物照」，用
 *       {@link AssetGenService#generateReverseLookImage} 抠成透明底单品 —— 这条能力是 v228 就有的，
 *       这里只是换个地方调，不重写抠图逻辑。</li>
 * </ul>
 *
 * <p>🔴 <b>单品图必须是透明底</b>：白底图在换装时会被模型当成「画面里的一个白框」一起贴到人身上。
 * v228 实测：不显式要求透明时透明占比 0%，补上约束后 54.6%。所以「上传」这条路径要提醒运营，
 * 「从照片抠」这条路径由内置提示词保证。
 */
@Service
public class LookItemService {

    private static final Logger log = LoggerFactory.getLogger(LookItemService.class);

    /** 单品图存储目录（与换装原图 uploads/figures/ 分开，便于按目录治理） */
    private static final String PATH_PREFIX = "uploads/looks/";
    private static final long MAX_UPLOAD_BYTES = 10L * 1024 * 1024;
    /** 类目白名单：与 FigurePromptService.SLOT_ORDER 一致 */
    private static final List<String> CATEGORIES = FigurePromptService.SLOT_ORDER;

    private final LookItemMapper itemMapper;
    private final FigureOutfitMapper outfitMapper;
    private final ModelCatalogMapper catalogMapper;
    private final AssetGenService assetGen;
    private final DynamicStorageService storage;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(15)).build();

    public LookItemService(LookItemMapper itemMapper, FigureOutfitMapper outfitMapper,
                           ModelCatalogMapper catalogMapper, AssetGenService assetGen,
                           DynamicStorageService storage) {
        this.itemMapper = itemMapper;
        this.outfitMapper = outfitMapper;
        this.catalogMapper = catalogMapper;
        this.assetGen = assetGen;
        this.storage = storage;
    }

    /** 后台列表：包含已下架（运营要能看到并恢复） */
    public List<LookItem> listAll(String category) {
        LambdaQueryWrapper<LookItem> q = new LambdaQueryWrapper<LookItem>()
                .orderByAsc(LookItem::getCategory)
                .orderByAsc(LookItem::getSortNo)
                .orderByDesc(LookItem::getCreatedAt);
        if (category != null && !category.isBlank()) {
            q.eq(LookItem::getCategory, category.trim());
        }
        return itemMapper.selectList(q);
    }

    /** 上传一张单品图入库（运营预置：user_id 为空，所有人可见） */
    public LookItem upload(String adminId, MultipartFile file, String category, String name,
                           String styleTag, String gender) {
        return upload(adminId, file, category, name, styleTag, gender, true);
    }

    /**
     * 上传一张单品图入库。
     *
     * @param platform true = 运营预置（{@code user_id} 留空，所有人可见）；
     *                 false = 用户自己的单品（只在自己挑单品时出现）
     */
    public LookItem upload(String ownerId, MultipartFile file, String category, String name,
                           String styleTag, String gender, boolean platform) {
        requireCategory(category);
        if (file == null || file.isEmpty()) {
            throw ApiException.badRequest("请选择单品图片");
        }
        String fname = file.getOriginalFilename() == null ? ""
                : file.getOriginalFilename().toLowerCase(Locale.ROOT);
        if (!fname.matches(".*\\.(jpe?g|png|webp)$")) {
            throw ApiException.badRequest("仅支持 jpg / png / webp 格式");
        }
        if (file.getSize() > MAX_UPLOAD_BYTES) {
            throw ApiException.badRequest("图片超过 10MB，请压缩后再上传");
        }
        byte[] data;
        try {
            data = file.getBytes();
        } catch (Exception e) {
            throw ApiException.badRequest("读取上传文件失败，请重试");
        }
        String ext = fname.matches(".*\\.(jpe?g)$") ? "jpg"
                : fname.endsWith(".webp") ? "webp" : "png";
        String url;
        try {
            url = storage.put(PATH_PREFIX + Secure.uuid() + "." + ext, data,
                    "image/" + ("jpg".equals(ext) ? "jpeg" : ext));
        } catch (Exception e) {
            log.error("[v308] 单品图落存储失败 owner={}", ownerId, e);
            throw ApiException.badRequest("图片保存失败，请重试");
        }
        return create(ownerId, category, name, url, styleTag, gender, null, platform);
    }

    /**
     * 从一张人物照里抠出某类单品（透明底）。
     *
     * <p>🔴 <b>这是付费调用</b>（生成一张图 = 一张图的积分），所以：
     * ① 用 {@link AssetGenService#imageCreditCost()} 回传给前端「这次花多少」；
     * ② 抠图失败必须把上游原因带回去，不能只说「失败」。
     */
    public AssetGenService.SingleGenResult extractFromPhoto(String adminId, String refImageUrl,
                                                           String category, String modelCode) {
        requireCategory(category);
        if (refImageUrl == null || refImageUrl.isBlank()) {
            throw ApiException.badRequest("请先提供一张人物照片");
        }
        String code = resolveImageModel(modelCode);
        String prompt = assetGen.reverseLookPrompt(category);
        /* projectId 传 null：单品库不属于任何剧本项目，与形象换装「不挂在项目下」同一口径 */
        AssetGenService.SingleGenResult r = assetGen.generateReverseLookImage(
                adminId, null, code, prompt, List.of(refImageUrl));
        return new AssetGenService.SingleGenResult(
                persistOrRefund(adminId, code, r), r.simulated());
    }

    /**
     * [v309] 按描述凭空生成一张单品图（运营批量造预置素材）。
     *
     * <p>与 {@link #extractFromPhoto} 的区别：那条要求「先有一张穿着它的人物照」，
     * 这条只要一句描述 —— 对应「库里一件单品都没有、得从零铺货」的场景。
     *
     * <p>🔴 同样是**付费调用**，且扣的是调用者（管理员）的积分。上游失败会自己退款，
     * 这里不重复退（重复退 = 白送钱）。
     */
    public AssetGenService.SingleGenResult generateItem(String adminId, String prompt,
                                                        String category, String modelCode) {
        requireCategory(category);
        if (prompt == null || prompt.isBlank()) {
            throw ApiException.badRequest("请填写要生成的单品描述");
        }
        String code = resolveImageModel(modelCode);
        /* refs 传空 → runImageGen 走「纯文生图 + 透明底」，不会去读任何参考图 */
        AssetGenService.SingleGenResult r = assetGen.generateReverseLookImage(
                adminId, null, code, prompt.trim(), List.of(), "形象换装-单品素材");
        return new AssetGenService.SingleGenResult(
                persistOrRefund(adminId, code, r), r.simulated());
    }

    /**
     * 生成本身已成功（钱也扣了），转存失败必须把这笔钱退回去。
     *
     * <p>🔴 {@code assetGen} 内部只在**它自己**失败时退款；图已经生成、只是我们落存储失败，
     * 它压根不知道。少这一步就是「钱扣了、图没到手」。
     */
    private String persistOrRefund(String ownerId, String modelCode,
                                   AssetGenService.SingleGenResult r) {
        try {
            return persistRemote(r.imageUrl());
        } catch (RuntimeException e) {
            if (!r.simulated()) {
                assetGen.refundImageCost(ownerId, null, modelCode, "形象换装-转存失败退款");
            }
            throw e;
        }
    }

    /** 把抠出来的单品图登记入库 */
    public LookItem create(String adminId, String category, String name, String imageUrl,
                           String styleTag, String gender, String tags, boolean platform) {
        requireCategory(category);
        if (imageUrl == null || imageUrl.isBlank()) {
            throw ApiException.badRequest("缺少单品图片");
        }
        /* 兜一层：前端如果把上游临时地址直接传给入库接口，这里也会转存成本站地址 */
        imageUrl = persistRemote(imageUrl);
        LookItem it = new LookItem();
        it.setId(Secure.uuid());
        it.setCategory(category.trim());
        it.setName(name == null || name.isBlank() ? category.trim() + "单品" : name.trim());
        it.setImageUrl(imageUrl.trim());
        it.setStyleTag(styleTag == null ? "" : styleTag.trim());
        it.setGender(normalizeGender(gender));
        it.setTags(tags == null || tags.isBlank() ? "[]" : tags);
        it.setEnabled(1);
        it.setSortNo(0);
        /* platform=true → 运营预置（user_id 为空，所有人可见） */
        it.setUserId(platform ? null : adminId);
        it.setCreatedAt(new Date());
        it.setUpdatedAt(new Date());
        itemMapper.insert(it);
        return it;
    }

    public LookItem update(String id, String name, String styleTag, String gender,
                           Integer sortNo, String tags) {
        LookItem it = require(id);
        LookItem up = new LookItem();
        up.setId(it.getId());
        if (name != null) {
            up.setName(name.trim());
        }
        /* 🔴 这三个字段允许被清空（改成空串），所以必须走 set 显式赋值。
           `updateById` 会跳过 null，但空串是有效值 —— 用 UpdateWrapper 才能把「写实」清成「不分组」。 */
        itemMapper.update(null, new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<LookItem>()
                .set(name != null, LookItem::getName, name == null ? null : name.trim())
                .set(styleTag != null, LookItem::getStyleTag, styleTag == null ? null : styleTag.trim())
                .set(gender != null, LookItem::getGender, normalizeGender(gender))
                .set(sortNo != null, LookItem::getSortNo, sortNo)
                .set(tags != null, LookItem::getTags, tags)
                .eq(LookItem::getId, it.getId()));
        return itemMapper.selectById(it.getId());
    }

    /** 上架 / 下架（不删行：已保存的换装记录还引用着这张图） */
    public LookItem setEnabled(String id, boolean enabled) {
        LookItem it = require(id);
        itemMapper.update(null, new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<LookItem>()
                .set(LookItem::getEnabled, enabled ? 1 : 0)
                .eq(LookItem::getId, it.getId()));
        return itemMapper.selectById(it.getId());
    }

    /**
     * 删除（管理员视角：任何单品都能删）。
     *
     * <p>🔴 已经被换装记录引用过的不做物理删除，只下架 —— 删了之后历史记录里的「用了哪件」
     * 就永久丢了，用户回头看不出这张图是怎么换出来的。
     */
    public boolean delete(String id) {
        return delete(id, null, true);
    }

    /**
     * 删除（带归属校验）。
     *
     * @param requesterId 发起人；为空表示管理员后台调用，不做归属判断
     * @param isAdmin     {@code true} = 管理员，可删任意单品
     *
     * <p>🔴 用户只能删**自己上传**的。运营预置（{@code user_id} 为空）是公共资产，
     * 用户删掉就等于删所有人的挑选项 —— 这里必须显式拦，不能靠前端不显示按钮。
     */
    public boolean delete(String id, String requesterId, boolean isAdmin) {
        LookItem it = require(id);
        if (requesterId != null && !isAdmin) {
            boolean platform = it.getUserId() == null || it.getUserId().isBlank();
            if (platform) {
                throw ApiException.forbidden("运营预置的单品不能删除");
            }
            if (!requesterId.equals(it.getUserId())) {
                throw ApiException.forbidden("只能删除自己上传的单品");
            }
        }
        long refs = outfitMapper.selectCount(new LambdaQueryWrapper<FigureOutfit>()
                .eq(FigureOutfit::getOutfitId, id)
                .or().eq(FigureOutfit::getHairId, id)
                .or().eq(FigureOutfit::getShoesId, id));
        if (refs > 0) {
            setEnabled(id, false);
            log.info("[v308] 单品被 {} 条换装记录引用，改为下架 id={}", refs, id);
            return false;
        }
        itemMapper.deleteById(it.getId());
        return true;
    }

    /** 抠一张单品图要花多少积分（前端在按钮旁提示，别让运营点完才发现扣了多少） */
    public int imageCreditCost() {
        return assetGen.imageCreditCost();
    }

    /** 给后台配「从照片抠」时用的图像模型下拉 */
    public List<ModelCatalog> imageModels() {
        return catalogMapper.selectList(new LambdaQueryWrapper<ModelCatalog>()
                .eq(ModelCatalog::getModelType, "image")
                .eq(ModelCatalog::getStatus, "enabled")
                .orderByDesc(ModelCatalog::getIsDefault));
    }

    /* ------------------------------------------------------------------ 工具 */

    /**
     * [v309] 把上游返回的图片转存到本站存储，返回稳定地址。
     *
     * <p>🔴 <b>为什么必须有这一步</b>：火山/8api 返回的是**带签名的临时直链**
     * （实测 {@code ark-acg-...tos-cn-beijing.volces.com/...?X-Tos-Expires=86400}），
     * 24 小时后全部 403。直接把这种地址写进 {@code look_item.image_url}，
     * 第二天所有预置素材都变成破图 —— 而且不会有任何报错，用户只会说「图挂了」。
     *
     * <p>已经在本站存储里的（含 {@code uploads/looks/}）跳过，不重复下载上传。
     */
    private String persistRemote(String url) {
        if (url == null || url.isBlank() || url.contains(PATH_PREFIX)) {
            return url;
        }
        /* 🔴 上游返回图片有三种形态，必须都认：
           ① 本站地址（含 uploads/looks/）→ 已转存过，直接返回；
           ② http(s) 临时直链（火山 TOS 签名地址）→ 下载；
           ③ **裸 base64 字符串**（8api 的 gpt-image 系返回 b64_json，gateway 原样透传，
              **没有 `data:` 前缀**）→ 直接解码。漏了这一种，gpt-image 出图会一直报「图片下载失败」。 */
        byte[] raw;
        String hintMime = null;
        try {
            if (url.startsWith("data:")) {
                int comma = url.indexOf(',');
                if (comma < 0) {
                    throw ApiException.badRequest("图片数据格式异常，请重试");
                }
                String head = url.substring(0, comma);
                raw = Base64.getMimeDecoder().decode(url.substring(comma + 1));
                if (head.contains("jpeg") || head.contains("jpg")) {
                    hintMime = "image/jpeg";
                } else if (head.contains("webp")) {
                    hintMime = "image/webp";
                }
            } else if (!url.regionMatches(true, 0, "http", 0, 4)) {
                /* 裸 base64：不含协议前缀的都按 base64 处理（MIME 解码器容忍换行） */
                raw = Base64.getMimeDecoder().decode(url);
            } else {
                raw = fetchBytes(url);
            }
        } catch (IllegalArgumentException e) {
            log.warn("[v309] 图片数据无法解码，长度={}", url.length());
            throw ApiException.badRequest("图片数据无法解码，请重试");
        }
        if (raw == null || raw.length == 0) {
            throw ApiException.badRequest("图片下载失败，请重试");
        }
        if (raw.length > MAX_UPLOAD_BYTES) {
            throw ApiException.badRequest("图片过大（" + raw.length / 1024 / 1024 + "MB），无法入库");
        }
        String mime = hintMime != null ? hintMime : sniffMime(raw);
        String ext = "image/jpeg".equals(mime) ? "jpg" : "image/webp".equals(mime) ? "webp" : "png";
        try {
            return storage.put(PATH_PREFIX + Secure.uuid() + "." + ext, raw,
                    "image/" + ("jpg".equals(ext) ? "jpeg" : ext));
        } catch (Exception e) {
            log.error("[v309] 单品图转存失败", e);
            throw ApiException.badRequest("图片保存失败，请重试");
        }
    }

    /** 下载外部图片（上限 MAX_UPLOAD_BYTES，避免被一个坏地址拖死） */
    private byte[] fetchBytes(String url) {
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(60)).GET().build();
            HttpResponse<byte[]> res = http.send(req, HttpResponse.BodyHandlers.ofByteArray());
            if (res.statusCode() < 200 || res.statusCode() >= 300) {
                log.warn("[v309] 下载单品图失败 HTTP {} {}", res.statusCode(), url);
                return null;
            }
            return res.body();
        } catch (Exception e) {
            log.warn("[v309] 下载单品图异常 {}：{}", url, e.getMessage());
            return null;
        }
    }

    /** 按魔数判图片类型（上游返回不带可靠扩展名） */
    private String sniffMime(byte[] d) {
        if (d == null || d.length < 12) {
            return "image/png";
        }
        if ((d[0] & 0xFF) == 0x89 && d[1] == 'P' && d[2] == 'N' && d[3] == 'G') {
            return "image/png";
        }
        if ((d[0] & 0xFF) == 0xFF && (d[1] & 0xFF) == 0xD8) {
            return "image/jpeg";
        }
        if (d[0] == 'R' && d[1] == 'I' && d[2] == 'F' && d[3] == 'F'
                && d[8] == 'W' && d[9] == 'E' && d[10] == 'B' && d[11] == 'P') {
            return "image/webp";
        }
        return "image/png";
    }

    private LookItem require(String id) {
        LookItem it = id == null ? null : itemMapper.selectById(id);
        if (it == null) {
            throw ApiException.badRequest("单品不存在");
        }
        return it;
    }

    private void requireCategory(String category) {
        String c = category == null ? "" : category.trim();
        if (!CATEGORIES.contains(c)) {
            throw ApiException.badRequest("类目只能是：" + String.join(" / ", CATEGORIES));
        }
    }

    private String normalizeGender(String gender) {
        String g = gender == null ? "" : gender.trim().toLowerCase(Locale.ROOT);
        return ("male".equals(g) || "female".equals(g)) ? g : "all";
    }

    private String resolveImageModel(String modelCode) {
        ModelCatalog m = null;
        if (modelCode != null && !modelCode.isBlank()) {
            m = catalogMapper.selectOne(new LambdaQueryWrapper<ModelCatalog>()
                    .eq(ModelCatalog::getModelCode, modelCode.trim())
                    .eq(ModelCatalog::getStatus, "enabled")
                    .last("limit 1"));
        }
        if (m == null) {
            m = catalogMapper.selectOne(new LambdaQueryWrapper<ModelCatalog>()
                    .eq(ModelCatalog::getModelType, "image")
                    .eq(ModelCatalog::getStatus, "enabled")
                    .eq(ModelCatalog::getIsDefault, 1)
                    .last("limit 1"));
        }
        if (m == null) {
            throw ApiException.badRequest("没有可用的图像模型，请联系管理员");
        }
        return m.getModelCode();
    }
}
