package com.yingju.controller;

import com.yingju.common.ApiException;
import com.yingju.dto.Dtos;
import com.yingju.entity.LookItem;
import com.yingju.entity.ModelCatalog;
import com.yingju.security.LoginUser;
import com.yingju.security.UserContext;
import com.yingju.service.AssetGenService;
import com.yingju.service.figure.LookItemService;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;

/**
 * [v308] 后台-形象换装单品库：/admin/look-items*。
 *
 * <p>运营在这里维护「用户能挑什么」：一条裤子、一个发型、一双鞋。
 * 用户端只读（{@code GET /look-items}），增删改一律走这里。
 *
 * <p>🔴 所有写操作都要求管理员：单品是**公共资产**（user_id 为空 → 所有人可见），
 * 普通用户能改就等于能改别人看到的库。判定统一走 {@link LoginUser#isAdmin()}，
 * 不要各处自己比角色字符串。
 */
@RestController
public class AdminLookItemController {

    private final LookItemService service;

    public AdminLookItemController(LookItemService service) {
        this.service = service;
    }

    private LoginUser admin() {
        LoginUser u = UserContext.get();
        if (u == null) {
            throw ApiException.authExpired();
        }
        if (!u.isAdmin()) {
            throw ApiException.forbidden("仅管理员可维护单品库");
        }
        return u;
    }

    /** 列表（含已下架，便于恢复） */
    @GetMapping("/admin/look-items")
    public Dtos.LookItemListResp list(@RequestParam(value = "category", required = false) String category) {
        admin();
        List<Dtos.LookItemDto> out = service.listAll(category).stream().map(this::toDto).toList();
        return new Dtos.LookItemListResp(out);
    }

    /** 上传单品图（**推荐**：已有干净的商品图/发型图时走这条，可控性最好） */
    @PostMapping("/admin/look-items/upload")
    public Dtos.LookItemDto upload(@RequestParam("file") MultipartFile file,
                                   @RequestParam("category") String category,
                                   @RequestParam(value = "name", required = false) String name,
                                   @RequestParam(value = "styleTag", required = false) String styleTag,
                                   @RequestParam(value = "gender", required = false) String gender) {
        LoginUser u = admin();
        return toDto(service.upload(u.id(), file, category, name, styleTag, gender));
    }

    /**
     * 从一张人物照里抠出某类单品（**付费**：一张图一份积分）。
     *
     * <p>返回 {@code imageUrl} + 本次花费，前端再调 {@code POST /admin/look-items} 登记入库
     * —— 刻意拆成两步：抠出来不满意可以只重抠、不往库里塞废图。
     */
    @PostMapping("/admin/look-items/extract")
    public Dtos.LookExtractResp extract(@RequestBody Dtos.LookExtractReq req) {
        LoginUser u = admin();
        if (req == null) {
            throw ApiException.badRequest("缺少参数");
        }
        AssetGenService.SingleGenResult r = service.extractFromPhoto(
                u.id(), req.refImageUrl(), req.category(), req.modelCode());
        if (r == null || r.imageUrl() == null || r.imageUrl().isBlank()) {
            throw ApiException.badRequest("抠图失败，请重试");
        }
        return new Dtos.LookExtractResp(r.imageUrl(), r.simulated(), service.imageCreditCost());
    }

    /**
     * [v309] 按描述生成一件单品（**付费**：一张图一份积分），用于从零铺预置素材。
     *
     * <p>和 {@link #extract} 一样拆成两步：先生成拿到 {@code imageUrl} 看一眼，
     * 满意再调 {@code POST /admin/look-items} 入库 —— 生成废图不该自动进库。
     */
    @PostMapping("/admin/look-items/generate")
    public Dtos.LookExtractResp generate(@RequestBody Dtos.LookGenerateReq req) {
        LoginUser u = admin();
        if (req == null) {
            throw ApiException.badRequest("缺少参数");
        }
        AssetGenService.SingleGenResult r = service.generateItem(
                u.id(), req.prompt(), req.category(), req.modelCode());
        if (r == null || r.imageUrl() == null || r.imageUrl().isBlank()) {
            throw ApiException.badRequest("生成失败，请重试");
        }
        return new Dtos.LookExtractResp(r.imageUrl(), r.simulated(), service.imageCreditCost());
    }

    /** 登记入库（图片已在存储里：上传或抠图产出的地址） */
    @PostMapping("/admin/look-items")
    public Dtos.LookItemDto create(@RequestBody Dtos.LookItemCreateReq req) {
        LoginUser u = admin();
        if (req == null) {
            throw ApiException.badRequest("缺少参数");
        }
        return toDto(service.create(u.id(), req.category(), req.name(), req.imageUrl(),
                req.styleTag(), req.gender(), req.tags(), true));
    }

    /** 改名 / 改风格分组 / 改排序。字段传 null = 不改，传空串 = 清空 */
    @PutMapping("/admin/look-items/{id}")
    public Dtos.LookItemDto update(@PathVariable("id") String id,
                                   @RequestBody Dtos.LookItemUpdateReq req) {
        admin();
        if (req == null) {
            throw ApiException.badRequest("缺少参数");
        }
        return toDto(service.update(id, req.name(), req.styleTag(), req.gender(),
                req.sortNo(), req.tags()));
    }

    /** 上架 / 下架（不删行：已保存的换装记录还引用着这张图） */
    @PatchMapping("/admin/look-items/{id}/enabled")
    public Dtos.LookItemDto setEnabled(@PathVariable("id") String id,
                                       @RequestBody Dtos.LookItemEnabledReq req) {
        admin();
        boolean enabled = req == null || req.enabled() == null || req.enabled();
        return toDto(service.setEnabled(id, enabled));
    }

    /**
     * 删除。已被换装记录引用过的只下架不删（{@code deleted=false}），
     * 否则历史记录里的「用了哪件」永久丢失。
     */
    @DeleteMapping("/admin/look-items/{id}")
    public Dtos.LookItemDeleteResp delete(@PathVariable("id") String id) {
        admin();
        boolean deleted = service.delete(id);
        return new Dtos.LookItemDeleteResp(deleted, !deleted);
    }

    /** 「从照片抠单品」可选的图像模型 */
    @GetMapping("/admin/look-items/models")
    public List<Dtos.LookItemModelDto> models() {
        admin();
        return service.imageModels().stream()
                .map(m -> new Dtos.LookItemModelDto(m.getModelCode(), m.getModelName(),
                        m.getIsDefault() != null && m.getIsDefault() == 1))
                .toList();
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
                it.getUserId() == null || it.getUserId().isBlank());
    }
}
