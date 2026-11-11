package com.yingju.service.figure;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.yingju.common.ApiException;
import com.yingju.entity.BillingConfig;
import com.yingju.entity.FigureOutfit;
import com.yingju.entity.LookItem;
import com.yingju.entity.ModelCatalog;
import com.yingju.entity.PointsTransaction;
import com.yingju.entity.PortraitLibrary;
import com.yingju.entity.User;
import com.yingju.mapper.BillingConfigMapper;
import com.yingju.mapper.FigureOutfitMapper;
import com.yingju.mapper.LookItemMapper;
import com.yingju.mapper.ModelCatalogMapper;
import com.yingju.mapper.PointsTransactionMapper;
import com.yingju.mapper.PortraitLibraryMapper;
import com.yingju.mapper.UserMapper;
import com.yingju.security.LoginUser;
import com.yingju.service.ModelGatewayService;
import com.yingju.storage.DynamicStorageService;
import com.yingju.util.Secure;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.imageio.ImageIO;
import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * [v308] 形象换装-换装生成与成品入库。
 *
 * <p><b>为什么是同步接口而不是任务+轮询：</b>一次只出一张图（20~60s）。
 * 反推（v230）之所以要任务化，是因为一次并发生成 3 张、单请求必然超时；
 * 这里没有这个前提，同步更简单、前端也不用维护轮询状态机。真需要一次出多张再改造。
 *
 * <p><b>计费三律（照 {@code AssetGenService} 的口径，不另立一套）：</b>
 * <ol>
 *   <li>扣费必须<b>运算下沉到 SQL</b>：{@code setSql("credits = credits - N").ge(credits, N)}，
 *       affected==0 就是余额不足。禁止「先 select 再 eq 旧值」——并发下两笔都读到同一个余额。</li>
 *   <li>退款同样 {@code setSql("credits = credits + N")}，禁止读旧值写回（会丢退款）。</li>
 *   <li>扣费之后的任何异常都必须退款；<b>退款方法永不抛异常</b>，否则会打断上层收口。</li>
 * </ol>
 */
@Service
public class FigureDressService {

    private static final Logger log = LoggerFactory.getLogger(FigureDressService.class);

    /** 成品图存储目录 */
    private static final String RESULT_PREFIX = "uploads/figures/";
    /** 单张图的估算 token（与 AssetGenService.IMG_EST_TOKENS 同量级，仅用于兜底算价） */
    private static final long IMG_EST_TOKENS = 100_000L;
    /** 下载上游成品图的上限（换装图正常 1~5MB，给 40MB 冗余） */
    private static final long MAX_DOWNLOAD_BYTES = 40L * 1024 * 1024;
    /** 本地存储地址（localhost）需要内联 base64 时的体积上限 */
    private static final long MAX_INLINE_BYTES = 12L * 1024 * 1024;

    private final FigureOutfitMapper outfitMapper;
    private final LookItemMapper lookItemMapper;
    private final PortraitLibraryMapper portraitMapper;
    private final ModelCatalogMapper catalogMapper;
    private final UserMapper userMapper;
    private final PointsTransactionMapper txMapper;
    private final BillingConfigMapper billingMapper;
    private final ModelGatewayService gateway;
    private final DynamicStorageService storage;
    private final FigurePromptService prompts;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(15)).build();

    /**
     * [v308] 换装默认用的图像模型（请求里显式指定 modelCode 时以请求为准）。
     *
     * <p><b>为什么要专门配一个，而不是跟着「默认启用的图像模型」走</b>：换装对模型的要求和普通出图不一样，
     * 它必须是「多参考图编辑 + 强保脸」，而全局默认的 {@code gpt-image-2-c} 实测做不到 ——
     * 2026-11-09 探针：同一份报文（图1 原照片 + 图2 单品）下发给它，产出把发型、衣服、背景全换了。
     * 反过来 {@code doubao-seedream-5-0-*} 在库里已有「把图2 人脸换到图1」的成功历史。
     * 用配置钉住的好处：以后谁把后台默认图像模型改成别的，不会连带把换装搞坏。
     */
    private final String defaultImageModel;

    public FigureDressService(FigureOutfitMapper outfitMapper, LookItemMapper lookItemMapper,
                              PortraitLibraryMapper portraitMapper, ModelCatalogMapper catalogMapper,
                              UserMapper userMapper, PointsTransactionMapper txMapper,
                              BillingConfigMapper billingMapper, ModelGatewayService gateway,
                              DynamicStorageService storage, FigurePromptService prompts,
                              @Value("${yingju.figure.image-model:}") String defaultImageModel) {
        this.outfitMapper = outfitMapper;
        this.lookItemMapper = lookItemMapper;
        this.portraitMapper = portraitMapper;
        this.catalogMapper = catalogMapper;
        this.userMapper = userMapper;
        this.txMapper = txMapper;
        this.billingMapper = billingMapper;
        this.gateway = gateway;
        this.storage = storage;
        this.prompts = prompts;
        this.defaultImageModel = defaultImageModel == null ? "" : defaultImageModel.trim();
    }

    /** 单张图的积分成本（与资产出图同一口径，读的是同一张 billing_config） */
    public int imageCreditCost() {
        BillingConfig rule = billingMapper.selectById("image");
        double mul = rule == null || rule.getTokenMultiplier() == null
                ? 2 : rule.getTokenMultiplier().doubleValue();
        double t2c = rule == null || rule.getTokenToCredit() == null
                ? 0.001 : rule.getTokenToCredit().doubleValue();
        return Math.max(1, (int) Math.round(mul * t2c * IMG_EST_TOKENS));
    }

    /**
     * 执行一次换装。
     *
     * @param baseImageUrl 用户照片（{@code POST /figures/photos} 返回的 imageUrl），作为**图1**
     * @param outfitId     服饰单品 id，可空
     * @param hairId       发型单品 id，可空
     * @param shoesId      鞋子单品 id，可空
     * @param modelCode    图像模型；空则用「默认启用的图像模型」
     */
    public FigureOutfit dressUp(LoginUser user, String baseImageUrl,
                                String outfitId, String hairId, String shoesId, String modelCode) {
        if (baseImageUrl == null || baseImageUrl.isBlank()) {
            throw ApiException.badRequest("请先上传照片");
        }
        if (blank(outfitId) && blank(hairId) && blank(shoesId)) {
            throw ApiException.badRequest("请至少选一件要换的服饰、发型或鞋子");
        }

        /* ① 校验三件单品：类目必须与槽位匹配。🔴 不能只看 id 存在 ——
           把「鞋子」的 id 传到 outfitId，提示词会说「换衣服」却下发一张鞋图，出图必崩且原因难查。 */
        LookItem outfit = requireItem(user.id(), outfitId, "服饰");
        LookItem hair = requireItem(user.id(), hairId, "发型");
        LookItem shoes = requireItem(user.id(), shoesId, "鞋子");

        ModelCatalog model = pickModel(modelCode);
        int cost = imageCreditCost();

        /* ② 先落一行 pending（此时不扣钱）。有了这行，失败也能给用户交代「哪张图、用了哪几件」。 */
        FigureOutfit row = new FigureOutfit();
        row.setId(Secure.uuid());
        row.setUserId(user.id());
        row.setBaseImageUrl(baseImageUrl.trim());
        row.setOutfitId(outfit == null ? null : outfit.getId());
        row.setHairId(hair == null ? null : hair.getId());
        row.setShoesId(shoes == null ? null : shoes.getId());
        row.setModelCode(model.getModelCode());
        row.setStatus(FigureOutfit.STATUS_PENDING);
        row.setCreditsCost(0);
        row.setErrorReason("");
        outfitMapper.insert(row);

        /* ③ 状态流转当闸门：pending → running，affected==1 才算抢到。
           🔴 「先 select 读 status 再判断」不是闸门 —— 两个并发请求都会读到 pending。 */
        int gate = outfitMapper.update(null, new LambdaUpdateWrapper<FigureOutfit>()
                .set(FigureOutfit::getStatus, FigureOutfit.STATUS_RUNNING)
                .eq(FigureOutfit::getId, row.getId())
                .eq(FigureOutfit::getStatus, FigureOutfit.STATUS_PENDING));
        if (gate != 1) {
            throw ApiException.badRequest("这次换装已经在处理中，请勿重复提交");
        }

        /* ④ 原子扣费。affected==0 即余额不足；此时还没花上游的钱，直接把行收口成 failed 即可，不用退款。 */
        int deducted = userMapper.update(null, new LambdaUpdateWrapper<User>()
                .setSql("credits = credits - " + cost)
                .eq(User::getId, user.id())
                .ge(User::getCredits, cost));
        if (deducted == 0) {
            markFailed(row.getId(), "积分不足（需 " + cost + "），请先充值");
            throw ApiException.badRequest("积分不足（需 " + cost + "），请先充值");
        }
        int balanceAfterDeduct = currentCredits(user.id());
        outfitMapper.update(null, new LambdaUpdateWrapper<FigureOutfit>()
                .set(FigureOutfit::getCreditsCost, cost)
                .eq(FigureOutfit::getId, row.getId()));
        addTx(user.id(), "consume", cost, balanceAfterDeduct, "形象换装", model.getModelCode());

        boolean refunded = false;
        try {
            /* ⑤ 组图：原照片永远第一张，单品按固定顺序追加。图序 = 提示词里的图号。 */
            List<String> images = new ArrayList<>();
            List<String[]> slots = new ArrayList<>();
            images.add(toUpstreamRef(baseImageUrl.trim()));
            if (outfit != null) {
                images.add(toUpstreamRef(outfit.getImageUrl()));
                slots.add(new String[]{"服饰", "图" + images.size()});
            }
            if (hair != null) {
                images.add(toUpstreamRef(hair.getImageUrl()));
                slots.add(new String[]{"发型", "图" + images.size()});
            }
            if (shoes != null) {
                images.add(toUpstreamRef(shoes.getImageUrl()));
                slots.add(new String[]{"鞋子", "图" + images.size()});
            }
            String prompt = prompts.compose(slots);

            String size = pickSize(baseImageUrl);
            /* ⑥ 发送前把最终报文打进日志（零成本留痕）：以后再怀疑「传的图对不对」
               直接看这行即可，不必真发一次去抓包。base64 不落日志，只记张数与来源。 */
            log.info("[v308] 换装报文已注入 outfit={} model={} size={} 图数={} promptLen={} 图序={}",
                    row.getId(), model.getModelCode(), size, images.size(), prompt.length(), refSummary(images));

            ModelGatewayService.ImageResult res = gateway.invokeImage(
                    model, prompt, size, images, user.id(), "形象换装");
            if (!res.ok() || res.imageUrl() == null || res.imageUrl().isBlank()) {
                String reason = res.reason() == null || res.reason().isBlank()
                        ? "生成失败，请重试" : brief(res.reason());
                markFailed(row.getId(), reason);
                refund(user.id(), cost, "形象换装-失败退款");
                refunded = true;
                throw ApiException.badRequest("换装失败：" + reason);
            }

            /* ⑦ 成品转存本地：上游 URL 有有效期，存 URL 会让「我的形象」过一阵全裂。 */
            String localUrl = persistResult(row.getId(), res.imageUrl());
            outfitMapper.update(null, new LambdaUpdateWrapper<FigureOutfit>()
                    .set(FigureOutfit::getStatus, FigureOutfit.STATUS_DONE)
                    .set(FigureOutfit::getResultUrl, localUrl)
                    .set(FigureOutfit::getErrorReason, "")
                    .eq(FigureOutfit::getId, row.getId())
                    .eq(FigureOutfit::getStatus, FigureOutfit.STATUS_RUNNING));
            log.info("[v308] 换装完成 outfit={} url={}", row.getId(), localUrl);
            return outfitMapper.selectById(row.getId());
        } catch (ApiException ae) {
            /* 已在上面的分支退过款就别重复退（重复退 = 白送积分） */
            if (!refunded) {
                markFailed(row.getId(), brief(ae.getMessage()));
                refund(user.id(), cost, "形象换装-失败退款");
            }
            throw ae;
        } catch (Exception e) {
            /* 🔴 执行体抛异常必须收口成 failed，否则这行永远卡在 running、前端一直转圈 */
            log.error("[v308] 换装异常 outfit={}", row.getId(), e);
            if (!refunded) {
                markFailed(row.getId(), "换装失败，请重试");
                refund(user.id(), cost, "形象换装-异常退款");
            }
            throw ApiException.badRequest("换装失败，请重试");
        }
    }

    /**
     * [F5] 把换装成品保存进「我的形象」。
     *
     * <p>用 {@code source='figure'} 与手工上传的 {@code upload} 区分开：
     * 用户能在形象库里看出「这是我换装换出来的」。
     *
     * <p>🔴 幂等：靠 {@code portrait_id IS NULL} 做条件更新。重复点保存只回同一条，
     * 不会在形象库里堆出 N 份一样的图（点两下就多两张，用户会认为是 bug）。
     */
    public PortraitLibrary saveToLibrary(LoginUser user, String outfitId, String name) {
        FigureOutfit row = outfitMapper.selectById(outfitId);
        if (row == null || !user.id().equals(row.getUserId())) {
            throw ApiException.badRequest("换装记录不存在");
        }
        if (!FigureOutfit.STATUS_DONE.equals(row.getStatus()) || blank(row.getResultUrl())) {
            throw ApiException.badRequest("这次换装还没有完成，不能保存");
        }
        if (!blank(row.getPortraitId())) {
            PortraitLibrary exist = portraitMapper.selectById(row.getPortraitId());
            if (exist != null) {
                return exist;
            }
        }

        int[] wh = readSizeFromUrl(row.getResultUrl());
        PortraitLibrary p = new PortraitLibrary();
        p.setId(Secure.uuid());
        p.setName(blank(name) ? defaultName(row) : name.trim());
        p.setSource("figure");
        p.setVolcAssetId(null);
        p.setImageUrl(row.getResultUrl());
        p.setWidth(wh[0] > 0 ? wh[0] : null);
        p.setHeight(wh[1] > 0 ? wh[1] : null);
        p.setTags("[]");
        p.setEnabled(1);
        p.setSortNo(0);
        p.setUserId(user.id());
        p.setCreatedAt(new Date());
        p.setUpdatedAt(new Date());
        portraitMapper.insert(p);

        /* 条件更新兜住并发：两个请求同时到这里，只有一个能把 portrait_id 写进去；
           另一个的 update affected=0 → 删掉自己刚插的那条，返回已有记录。 */
        int bound = outfitMapper.update(null, new LambdaUpdateWrapper<FigureOutfit>()
                .set(FigureOutfit::getPortraitId, p.getId())
                .eq(FigureOutfit::getId, row.getId())
                .isNull(FigureOutfit::getPortraitId));
        if (bound != 1) {
            portraitMapper.deleteById(p.getId());
            FigureOutfit again = outfitMapper.selectById(row.getId());
            if (again != null && !blank(again.getPortraitId())) {
                PortraitLibrary exist = portraitMapper.selectById(again.getPortraitId());
                if (exist != null) {
                    return exist;
                }
            }
            throw ApiException.badRequest("保存失败，请重试");
        }
        return p;
    }

    /** 我的换装记录（新在前），只返回自己的 */
    public List<FigureOutfit> listOutfits(String userId, int limit) {
        int n = limit <= 0 ? 30 : Math.min(limit, 200);
        return outfitMapper.selectList(new LambdaQueryWrapper<FigureOutfit>()
                .eq(FigureOutfit::getUserId, userId)
                .orderByDesc(FigureOutfit::getCreatedAt)
                .last("limit " + n));
    }

    /* ------------------------------------------------------------------ 内部工具 */

    /** 取单品并校验类目；id 为空返回 null（表示这一类不换） */
    private LookItem requireItem(String userId, String id, String expectCategory) {
        if (blank(id)) {
            return null;
        }
        LookItem it = lookItemMapper.selectById(id);
        if (it == null) {
            throw ApiException.badRequest("所选" + expectCategory + "已不存在，请重新选择");
        }
        if (!expectCategory.equals(it.getCategory())) {
            /* 传错槽位是最容易发生的调用错误，直接点明而不是让它生成出一张怪图 */
            throw ApiException.badRequest("「" + it.getName() + "」不是" + expectCategory
                    + "（实际类目：" + it.getCategory() + "），请检查选择");
        }
        if (it.getEnabled() == null || it.getEnabled() != 1) {
            throw ApiException.badRequest("「" + it.getName() + "」已下架，请重新选择");
        }
        if (!blank(it.getUserId()) && !it.getUserId().equals(userId)) {
            throw ApiException.badRequest("「" + it.getName() + "」不属于当前账号");
        }
        return it;
    }

    private ModelCatalog pickModel(String modelCode) {
        ModelCatalog m = null;
        /* 请求没指定 → 先用配置钉住的那个（换装专用）。配置写错/被下架也不报错，
           继续往「默认启用的图像模型」退，避免一个配置笔误把功能整体堵死。 */
        String code = blank(modelCode) ? defaultImageModel : modelCode.trim();
        if (!blank(code)) {
            m = catalogMapper.selectOne(new LambdaQueryWrapper<ModelCatalog>()
                    .eq(ModelCatalog::getModelCode, code)
                    .eq(ModelCatalog::getStatus, "enabled")
                    .last("limit 1"));
            if (m != null && !"image".equals(m.getModelType())) {
                throw ApiException.badRequest("请选择图像类型模型");
            }
            if (m == null && !blank(modelCode)) {
                throw ApiException.badRequest("模型不存在或已下架：" + code);
            }
        }
        if (m == null) {
            m = catalogMapper.selectOne(new LambdaQueryWrapper<ModelCatalog>()
                    .eq(ModelCatalog::getModelType, "image")
                    .eq(ModelCatalog::getStatus, "enabled")
                    .eq(ModelCatalog::getIsDefault, 1)
                    .last("limit 1"));
        }
        if (m == null) {
            m = catalogMapper.selectOne(new LambdaQueryWrapper<ModelCatalog>()
                    .eq(ModelCatalog::getModelType, "image")
                    .eq(ModelCatalog::getStatus, "enabled")
                    .last("limit 1"));
        }
        if (m == null) {
            throw ApiException.badRequest("没有可用的图像模型，请联系管理员");
        }
        return m;
    }

    /**
     * 出图尺寸只给三档标准值。
     * 🔴 不按原图比例算任意宽高：gpt-image 系只认 1024x1024 / 1024x1536 / 1536x1024，
     * 传别的会直接 400，而报错信息不会告诉你是尺寸问题。
     */
    private String pickSize(String baseImageUrl) {
        try {
            byte[] raw = fetchBytes(baseImageUrl);
            if (raw != null) {
                var img = ImageIO.read(new ByteArrayInputStream(raw));
                if (img != null && img.getWidth() > 0 && img.getHeight() > 0) {
                    double r = (double) img.getWidth() / img.getHeight();
                    if (r > 1.15) {
                        return "1536x1024";
                    }
                    if (r < 0.87) {
                        return "1024x1536";
                    }
                    return "1024x1024";
                }
            }
        } catch (Exception e) {
            log.warn("[v308] 读原图比例失败，用竖屏兜底: {}", e.toString());
        }
        return "1024x1536";
    }

    /**
     * 把存储地址转成上游取得到的形式。
     *
     * <p>🔴 <b>为什么需要这一步：</b>本项目的 {@code storage.public-base} 有两种现实形态 ——
     * 生产是 MinIO 公网地址（{@code http://8.134.196.145:9000/...}，上游能拉），
     * 但默认配置是 {@code http://localhost:8080/files}（上游**永远拉不到**）。
     * 后端若直接下发 localhost，上游会报「下载图片失败」，看起来像图片坏了。
     * 所以遇到 localhost/127.0.0.1 就内联成 base64 data URI。
     */
    private String toUpstreamRef(String url) {
        if (url == null) {
            return "";
        }
        if (url.startsWith("data:")) {
            return url;
        }
        String low = url.toLowerCase();
        boolean local = low.contains("localhost") || low.contains("127.0.0.1")
                || low.startsWith("http://0.0.0.0");
        if (!local) {
            return url;
        }
        byte[] raw = fetchBytes(url);
        if (raw == null) {
            throw ApiException.badRequest("读取图片失败，请重新上传");
        }
        if (raw.length > MAX_INLINE_BYTES) {
            throw ApiException.badRequest("图片过大（" + raw.length / 1024 / 1024
                    + "MB），请压缩后再试");
        }
        return "data:" + sniffMime(raw) + ";base64," + Base64.getEncoder().encodeToString(raw);
    }

    /** 下载成品图并转存到本地存储；返回本地稳定地址 */
    private String persistResult(String outfitId, String remoteUrl) {
        byte[] raw;
        String ext;
        if (remoteUrl.startsWith("data:")) {
            int comma = remoteUrl.indexOf(',');
            String head = remoteUrl.substring(0, Math.max(0, comma));
            raw = Base64.getDecoder().decode(remoteUrl.substring(comma + 1));
            ext = head.contains("jpeg") || head.contains("jpg") ? "jpg"
                    : head.contains("webp") ? "webp" : "png";
        } else {
            raw = fetchBytes(remoteUrl);
            if (raw == null) {
                throw new IllegalStateException("下载成品图失败");
            }
            String m = sniffMime(raw);
            ext = "image/jpeg".equals(m) ? "jpg" : "image/png".equals(m) ? "png"
                    : "image/webp".equals(m) ? "webp" : "png";
        }
        if (raw.length == 0) {
            throw new IllegalStateException("成品图为空");
        }
        /* 转存失败不能让已经扣过费的用户白等：这里抛异常会走外层退款分支 */
        return storage.put(RESULT_PREFIX + "result_" + outfitId + "." + ext, raw,
                "image/" + ("jpg".equals(ext) ? "jpeg" : ext));
    }

    private byte[] fetchBytes(String url) {
        if (url == null || url.isBlank()) {
            return null;
        }
        if (url.startsWith("data:")) {
            int comma = url.indexOf(',');
            if (comma < 0) {
                return null;
            }
            /* 🔴 多分片 base64 不在这一步拼（那是 TTS 音频的问题），图片只有一个 data URI */
            return Base64.getDecoder().decode(url.substring(comma + 1));
        }
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(60)).GET().build();
            HttpResponse<byte[]> res = http.send(req, HttpResponse.BodyHandlers.ofByteArray());
            if (res.statusCode() < 200 || res.statusCode() >= 300) {
                log.warn("[v308] 取图失败 HTTP {} url={}", res.statusCode(), url);
                return null;
            }
            byte[] body = res.body();
            if (body != null && body.length > MAX_DOWNLOAD_BYTES) {
                log.warn("[v308] 取图过大 {} bytes url={}", body.length, url);
                return null;
            }
            return body;
        } catch (Exception e) {
            log.warn("[v308] 取图异常 url={} err={}", url, e.toString());
            return null;
        }
    }

    private int[] readSizeFromUrl(String url) {
        try {
            byte[] raw = fetchBytes(url);
            if (raw == null) {
                return new int[]{0, 0};
            }
            var img = ImageIO.read(new ByteArrayInputStream(raw));
            if (img == null) {
                return new int[]{0, 0};
            }
            return new int[]{img.getWidth(), img.getHeight()};
        } catch (Exception e) {
            return new int[]{0, 0};
        }
    }

    /** 收口成 failed；本身不抛异常 */
    private void markFailed(String id, String reason) {
        try {
            outfitMapper.update(null, new LambdaUpdateWrapper<FigureOutfit>()
                    .set(FigureOutfit::getStatus, FigureOutfit.STATUS_FAILED)
                    .set(FigureOutfit::getErrorReason, reason == null ? "" : brief(reason))
                    .set(FigureOutfit::getCreditsCost, 0)
                    .eq(FigureOutfit::getId, id)
                    .ne(FigureOutfit::getStatus, FigureOutfit.STATUS_DONE));
        } catch (Exception e) {
            log.error("[v308] 🔴 收口 failed 失败 id={} err={}", id, e.toString());
        }
    }

    /**
     * 失败退款。🔴 <b>永不抛异常</b>：调用点在外面还有收口逻辑，
     * 退款一旦上抛会打断收口，变成「状态卡 running + 钱已扣未退」。
     */
    private void refund(String userId, int cost, String nodeName) {
        int balance;
        try {
            userMapper.update(null, new LambdaUpdateWrapper<User>()
                    .setSql("credits = credits + " + cost)
                    .eq(User::getId, userId));
            balance = currentCredits(userId);
        } catch (Exception e) {
            /* 余额都没回补 → 绝不能写流水，否则变成「有退款流水但钱没到账」 */
            log.error("[v308] 🔴 退款未回补积分，需人工核对 user={} cost={} err={}",
                    userId, cost, e.toString());
            return;
        }
        try {
            addTx(userId, "refund", cost, balance, nodeName, "");
        } catch (Exception e) {
            log.error("[v308] 🔴 积分已回补但退款流水写入失败，需人工补流水 user={} cost={} err={}",
                    userId, cost, e.toString());
        }
    }

    private void addTx(String userId, String type, int credits, int balance,
                       String nodeName, String modelName) {
        try {
            PointsTransaction tx = new PointsTransaction();
            tx.setId(Secure.uuid());
            tx.setUserId(userId);
            tx.setType(type);
            tx.setCredits(BigDecimal.valueOf(credits));
            /* 形象换装不挂在某个项目下，用 "-" 占位（与资产出图 projectId 为空时的口径一致） */
            tx.setProjectId("-");
            tx.setNodeName(nodeName);
            tx.setModelName(modelName == null || modelName.isBlank() ? "-" : modelName);
            tx.setTokens(0);
            tx.setBalanceAfter(BigDecimal.valueOf(balance));
            tx.setStatus("success");
            tx.setCreatedAt(new Date());
            txMapper.insert(tx);
        } catch (Exception e) {
            /* 流水失败不影响主流程（钱已经动了，流水可人工补） */
            log.error("[v308] 积分流水写入失败 user={} type={} cost={} err={}",
                    userId, type, credits, e.toString());
        }
    }

    private int currentCredits(String userId) {
        User u = userMapper.selectById(userId);
        return u == null || u.getCredits() == null ? 0 : u.getCredits();
    }

    private String defaultName(FigureOutfit row) {
        String d = row.getCreatedAt() == null ? ""
                : new java.text.SimpleDateFormat("MM-dd HH:mm").format(row.getCreatedAt());
        return "换装形象 " + d;
    }

    /** 报文留痕用：只记「第几张来自哪个目录」，绝不记 base64 */
    private String refSummary(List<String> urls) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < urls.size(); i++) {
            String u = urls.get(i);
            String tag;
            if (u.startsWith("data:")) {
                tag = "inline-base64(" + (u.length() * 3L / 4L / 1024) + "KB)";
            } else {
                int slash = u.lastIndexOf('/');
                tag = slash > 0 ? u.substring(slash + 1) : u;
            }
            sb.append("图").append(i + 1).append("=").append(tag);
            if (i < urls.size() - 1) {
                sb.append(", ");
            }
        }
        return sb.toString();
    }

    private static String sniffMime(byte[] b) {
        if (b == null || b.length < 12) {
            return "image/png";
        }
        if ((b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8) {
            return "image/jpeg";
        }
        if (b[0] == 'R' && b[8] == 'W') {
            return "image/webp";
        }
        return "image/png";
    }

    private static String brief(String s) {
        if (s == null) {
            return "";
        }
        String t = s.replaceAll("\\s+", " ").trim();
        return t.length() > 400 ? t.substring(0, 400) + "…" : t;
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }
}
