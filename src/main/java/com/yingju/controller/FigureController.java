package com.yingju.controller;

import com.yingju.common.ApiException;
import com.yingju.dto.Dtos;
import com.yingju.entity.FigureOutfit;
import com.yingju.entity.LookItem;
import com.yingju.entity.PortraitLibrary;
import com.yingju.security.LoginUser;
import com.yingju.security.UserContext;
import com.yingju.service.figure.FigureDressService;
import com.yingju.service.figure.FigurePhotoService;
import com.yingju.service.figure.FigurePhotoValidator.PhotoCheck;
import com.yingju.service.figure.LookItemService;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;

/**
 * [v308] 形象换装（用户端）：照片接入 → 单品挑选 → 换装生成 → 存进「我的形象」。
 *
 * <p><b>为什么不复用 {@code /portraits/*}：</b>那套是「存一张能拿去口播的脸」，不做任何判断；
 * 这里要的是「这张照片能不能用来换装」「换出来后长什么样」。
 * 换装成品最终仍写进 {@code portrait_library}（source='figure'），只是入口不同。
 *
 * <p>鉴权：本类所有路径由 {@code AuthInterceptor} 的 {@code /**} 统一拦截，
 * 不在 {@code WebConfig.excludePathPatterns} 白名单里 → 必须带登录态。
 */
@RestController
public class FigureController {

    private final FigurePhotoService photos;
    private final FigureDressService dress;
    private final LookItemService lookItems;

    public FigureController(FigurePhotoService photos, FigureDressService dress,
                            LookItemService lookItems) {
        this.photos = photos;
        this.dress = dress;
        this.lookItems = lookItems;
    }

    private LoginUser user() {
        LoginUser u = UserContext.get();
        if (u == null) {
            throw ApiException.authExpired();
        }
        return u;
    }

    /**
     * 上传一张照片，立刻返回「能不能用 + 人脸框 + 不能用的原因」。
     *
     * <p>一次调用做三件事：存原图（原尺寸）、生成送检缩略副本、调视觉模型判定。
     * 即使 {@code ok=false}，{@code imageUrl} 也是有效的（已存下来），换一张重传即可。
     */
    @PostMapping("/figures/photos")
    public Dtos.FigurePhotoResp uploadPhoto(@RequestParam("file") MultipartFile file) {
        LoginUser u = user();
        FigurePhotoService.UploadResult r = photos.upload(u.id(), file);
        PhotoCheck c = r.check();
        return new Dtos.FigurePhotoResp(
                r.imageUrl(), r.width(), r.height(),
                c.checked(), c.ok(), c.faceCount(), c.frontFace(), c.sharp(),
                c.framing(), c.gender(),
                c.box() == null || c.box().isEmpty() ? List.of() : c.box(),
                c.reason());
    }

    /**
     * 按类目列可选单品：服饰 / 发型 / 鞋子。
     *
     * @param category 不传则三类都返回（前端可按 tab 分组）
     * @param style    风格分组（写实/二次元/商务…）。建议前端传：
     *                 混搭不同风格会拼出「贴纸感」，这是产品约定。
     */
    @GetMapping("/look-items")
    public Dtos.LookItemListResp listItems(@RequestParam(value = "category", required = false) String category,
                                           @RequestParam(value = "style", required = false) String style) {
        LoginUser u = user();
        List<LookItem> rows = photos.listItems(u.id(), category, style);
        List<Dtos.LookItemDto> out = rows.stream().map(this::toDto).toList();
        return new Dtos.LookItemListResp(out);
    }

    /**
     * 执行换装（**付费**：一张图）。
     *
     * <p>同步返回成品；上游正常 20~60s。失败会自动退款，{@code errorReason} 里是给人看的原因。
     */
    @PostMapping("/figures/dress-up")
    public Dtos.FigureOutfitDto dressUp(@RequestBody Dtos.FigureDressReq req) {
        LoginUser u = user();
        if (req == null) {
            throw ApiException.badRequest("缺少参数");
        }
        FigureOutfit row = dress.dressUp(u, req.baseImageUrl(), req.outfitId(),
                req.hairId(), req.shoesId(), req.modelCode());
        return toDto(row);
    }

    /** 我的换装记录（新在前），附带「单张多少钱」供前端展示 */
    @GetMapping("/figures/outfits")
    public Dtos.FigureOutfitListResp listOutfits(@RequestParam(value = "limit", required = false) Integer limit) {
        LoginUser u = user();
        List<Dtos.FigureOutfitDto> out = dress.listOutfits(u.id(), limit == null ? 30 : limit)
                .stream().map(this::toDto).toList();
        return new Dtos.FigureOutfitListResp(out, dress.imageCreditCost());
    }

    /**
     * 把换装成品保存进「我的形象」。
     *
     * <p>幂等：重复调用返回同一条，不会在形象库里堆出多份。存完就能直接拿去口播。
     */
    @PostMapping("/figures/outfits/{id}/save")
    public Dtos.PortraitDto saveOutfit(@PathVariable("id") String id,
                                       @RequestBody(required = false) Dtos.FigureSaveReq req) {
        LoginUser u = user();
        PortraitLibrary p = dress.saveToLibrary(u, id, req == null ? null : req.name());
        return new Dtos.PortraitDto(
                p.getId(),
                p.getName() == null ? "" : p.getName(),
                p.getSource(),
                p.getVolcAssetId(),
                p.getImageUrl(),
                p.getWidth(),
                p.getHeight(),
                p.getTags() == null || p.getTags().isBlank() ? "[]" : p.getTags(),
                p.getEnabled() != null && p.getEnabled() == 1,
                p.getSortNo() == null ? 0 : p.getSortNo(),
                p.getUserId() == null || p.getUserId().isBlank(),
                com.yingju.util.Secure.fmtCn(p.getCreatedAt()),
                null);
    }

    /**
     * [v309] 用户自己上传一件单品（服饰 / 发型 / 鞋子）。
     *
     * <p><b>为什么让用户能加</b>：运营预置的库永远不够用 —— 用户想穿的是自己衣柜里那件。
     * 上传的单品 `user_id` 指向本人，只有自己挑得到（走 {@link FigurePhotoService#listItems}
     * 的「平台预置 + 自己的」过滤），不影响别人看到的库。
     *
     * <p>🔴 <b>不校验类目以外的内容</b>：这里不调视觉模型。上传单品是**免费**动作，
     * 一旦加校验就变成付费，而用户上传时并不知道会花钱。图片好不好用，交给换装结果说话。
     */
    @PostMapping("/look-items")
    public Dtos.LookItemDto uploadLookItem(@RequestParam("file") MultipartFile file,
                                           @RequestParam("category") String category,
                                           @RequestParam(value = "name", required = false) String name,
                                           @RequestParam(value = "styleTag", required = false) String styleTag,
                                           @RequestParam(value = "gender", required = false) String gender) {
        LoginUser u = user();
        LookItem it = lookItems.upload(u.id(), file, category, name, styleTag, gender, false);
        return toDto(it);
    }

    /**
     * [v309] 删除自己上传的单品。
     *
     * <p>被换装记录引用过时只下架不删（返回 {@code deleted=false}），
     * 这样历史记录里的「用了哪件」还能追溯。
     */
    @DeleteMapping("/look-items/{id}")
    public Dtos.LookItemDeleteResp deleteLookItem(@PathVariable("id") String id) {
        LoginUser u = user();
        boolean deleted = lookItems.delete(id, u.id(), u.isAdmin());
        return new Dtos.LookItemDeleteResp(deleted, !deleted);
    }

    private Dtos.LookItemDto toDto(LookItem it) {
        return new Dtos.LookItemDto(
                it.getId(),
                it.getCategory(),
                it.getName() == null ? "" : it.getName(),
                it.getImageUrl(),
                it.getStyleTag() == null ? "" : it.getStyleTag(),
                it.getGender() == null ? "all" : it.getGender(),
                it.getTags() == null || it.getTags().isBlank() ? "[]" : it.getTags(),
                it.getEnabled() != null && it.getEnabled() == 1,
                it.getSortNo() == null ? 0 : it.getSortNo(),
                /* platform = 运营预置（user_id 为空）→ 前端不显示「删除」按钮 */
                it.getUserId() == null || it.getUserId().isBlank());
    }

    private Dtos.FigureOutfitDto toDto(FigureOutfit r) {
        return new Dtos.FigureOutfitDto(
                r.getId(),
                r.getStatus(),
                r.getBaseImageUrl(),
                r.getResultUrl(),
                r.getPortraitId(),
                r.getOutfitId(),
                r.getHairId(),
                r.getShoesId(),
                r.getModelCode() == null ? "" : r.getModelCode(),
                r.getErrorReason() == null ? "" : r.getErrorReason(),
                r.getCreditsCost() == null ? 0 : r.getCreditsCost(),
                com.yingju.util.Secure.fmtCn(r.getCreatedAt()));
    }
}
