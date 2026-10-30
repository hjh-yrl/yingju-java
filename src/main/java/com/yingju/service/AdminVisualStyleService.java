package com.yingju.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yingju.common.ApiException;
import com.yingju.dto.Dtos;
import com.yingju.entity.ModelCatalog;
import com.yingju.entity.VisualStyle;
import com.yingju.entity.VisualStyleSelection;
import com.yingju.mapper.ModelCatalogMapper;
import com.yingju.mapper.VisualStyleMapper;
import com.yingju.mapper.VisualStyleSelectionMapper;
import com.yingju.storage.StorageService;
import com.yingju.util.Secure;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;

/** [v78] admin 系统风格库管理：系统预设（scope=system）的增删改查 + AI 生成封面图（生成后回填 image_url）。
 *  系统风格仅管理员可维护；用户自建（scope=user）仍走 /visual-styles。 */
@Service
public class AdminVisualStyleService {

    private static final Logger log = LoggerFactory.getLogger(AdminVisualStyleService.class);

    private final VisualStyleMapper styleMapper;
    private final VisualStyleSelectionMapper selMapper;
    private final ModelCatalogMapper catalogMapper;
    private final ModelGatewayService gateway;
    private final StorageService storage;

    public AdminVisualStyleService(VisualStyleMapper styleMapper, VisualStyleSelectionMapper selMapper,
                                   ModelCatalogMapper catalogMapper, ModelGatewayService gateway,
                                   StorageService storage) {
        this.styleMapper = styleMapper;
        this.selMapper = selMapper;
        this.catalogMapper = catalogMapper;
        this.gateway = gateway;
        this.storage = storage;
    }

    /** 系统风格列表（scope=system 全部） */
    public Dtos.VisualStyleListResp list() {
        List<VisualStyle> rows = styleMapper.selectList(new LambdaQueryWrapper<VisualStyle>()
                .eq(VisualStyle::getScope, "system")
                .orderByAsc(VisualStyle::getSortNo)
                .orderByDesc(VisualStyle::getCreatedAt));
        List<Dtos.VisualStyleDto> out = new ArrayList<>();
        for (VisualStyle s : rows) {
            out.add(toDto(s));
        }
        return new Dtos.VisualStyleListResp(out);
    }

    /** 新建系统风格 */
    public Dtos.VisualStyleDto create(Dtos.AdminVisualStyleSaveReq req) {
        String name = req == null || req.name() == null ? "" : req.name().trim();
        if (name.isEmpty()) {
            throw ApiException.badRequest("请填写风格名称");
        }
        if (name.length() > 40) {
            throw ApiException.badRequest("风格名称不能超过 40 个字");
        }
        VisualStyle s = new VisualStyle();
        s.setId(Secure.uuid());
        s.setUserId(null);
        s.setScope("system");
        s.setName(name);
        /* [v280] 分类：真人 / 3D / 2D，空串 = 未分类 */
        s.setStyleCategory(VisualStyleService.normCategory(req.styleCategory()));
        s.setDefinition(req.definition() == null ? "" : req.definition().trim());
        s.setImageUrl(req.imageUrl() == null ? "" : req.imageUrl().trim());
        s.setSortNo(req.sortNo() == null ? maxSort() + 1 : req.sortNo());
        Date now = new Date();
        s.setCreatedAt(now);
        s.setUpdatedAt(now);
        styleMapper.insert(s);
        return toDto(s);
    }

    /** 更新系统风格 */
    public Dtos.VisualStyleDto update(String id, Dtos.AdminVisualStyleSaveReq req) {
        VisualStyle s = requireSystem(id);
        if (req == null || req.name() == null || req.name().trim().isEmpty()) {
            throw ApiException.badRequest("请填写风格名称");
        }
        String name = req.name().trim();
        if (name.length() > 40) {
            throw ApiException.badRequest("风格名称不能超过 40 个字");
        }
        s.setName(name);
        s.setDefinition(req.definition() == null ? "" : req.definition().trim());
        /* [v280] 传了才改（null = 本次不动分类），避免老前端不带该字段时把分类清空 */
        if (req.styleCategory() != null) {
            s.setStyleCategory(VisualStyleService.normCategory(req.styleCategory()));
        }
        if (req.imageUrl() != null) {
            s.setImageUrl(req.imageUrl().trim());
        }
        if (req.sortNo() != null) {
            s.setSortNo(req.sortNo());
        }
        s.setUpdatedAt(new Date());
        styleMapper.updateById(s);
        return toDto(s);
    }

    /** 删除系统风格：若被某些用户的项目选中，一并清掉选择 */
    public Dtos.TnVoidResp delete(String id) {
        VisualStyle s = requireSystem(id);
        // [v120c] 同步删除存储对象（MinIO/本地），失败只告警不影响删记录
        if (s != null && s.getImageUrl() != null && !s.getImageUrl().isBlank()) {
            try {
                storage.delete(s.getImageUrl());
            } catch (Exception e) {
                log.warn("[admin-style] delete storage fail id={} url={} err={}", id, s.getImageUrl(), e.toString());
            }
        }
        styleMapper.deleteById(id);
        selMapper.delete(new com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<VisualStyleSelection>()
                .eq("style_id", id));
        return new Dtos.TnVoidResp(true, 1);
    }

    /** [v78] AI 生成系统风格封面图：prompt = 名称 + 风格定义；成功回填 image_url（生成图转存本地）。 */
    public Dtos.GenImageResp generateImage(String id, String modelCodeRaw) {
        VisualStyle s = requireSystem(id);
        // 图像模型：参数 > image 默认 > 首个可用（与 AssetGenService 同口径）
        ModelCatalog modelRow = null;
        String mc = modelCodeRaw == null ? "" : modelCodeRaw.trim();
        if (!mc.isEmpty()) {
            modelRow = catalogMapper.selectOne(new LambdaQueryWrapper<ModelCatalog>()
                    .eq(ModelCatalog::getModelCode, mc)
                    .eq(ModelCatalog::getStatus, "enabled")
                    .last("limit 1"));
        }
        if (modelRow == null) {
            modelRow = catalogMapper.selectOne(new LambdaQueryWrapper<ModelCatalog>()
                    .eq(ModelCatalog::getModelType, "image")
                    .eq(ModelCatalog::getStatus, "enabled")
                    .eq(ModelCatalog::getIsDefault, 1)
                    .last("limit 1"));
        }
        if (modelRow == null) {
            modelRow = catalogMapper.selectOne(new LambdaQueryWrapper<ModelCatalog>()
                    .eq(ModelCatalog::getModelType, "image")
                    .eq(ModelCatalog::getStatus, "enabled")
                    .last("limit 1"));
        }
        if (modelRow == null) {
            return new Dtos.GenImageResp(false, null, "暂无可用图像模型，请先在模型目录配置");
        }
        String def = s.getDefinition() == null ? "" : s.getDefinition().trim();
        String prompt = (def.isEmpty() ? s.getName() : s.getName() + "，" + def)
                + "，风格展示封面图，竖屏 9:16 构图，高清细节";
        try {
            ModelGatewayService.ImageResult res = gateway.invokeImage(modelRow, prompt,
                    ModelGatewayService.imageSizeFor("9:16", "1K"), "admin-" + s.getId(), "系统风格封面");
            if (!res.ok() || res.imageUrl() == null || res.imageUrl().isEmpty()) {
                return new Dtos.GenImageResp(false, null,
                        (res.reason() == null ? "生成失败" : res.reason()));
            }
            // 转存本地 Storage（与资产生成一致：b64/URL -> assets/）
            String finalUrl = res.imageUrl();
            if (!res.simulated()) {
                try {
                    String persisted = persistImageLocal(s.getId(), finalUrl);
                    if (persisted != null && !persisted.isBlank()) {
                        finalUrl = persisted;
                    }
                } catch (Exception e) {
                    log.warn("[admin-style] persist image fail id={} err={}", id, e.toString());
                }
            }
            s.setImageUrl(finalUrl);
            s.setUpdatedAt(new Date());
            styleMapper.updateById(s);
            return new Dtos.GenImageResp(true, finalUrl, null);
        } catch (Exception e) {
            log.warn("[admin-style] generate image fail id={} err={}", id, e.toString());
            return new Dtos.GenImageResp(false, null, "生成异常：" + e.getMessage());
        }
    }

    private VisualStyle requireSystem(String id) {
        VisualStyle s = styleMapper.selectById(id);
        if (s == null || !"system".equals(s.getScope())) {
            throw ApiException.notFound("系统风格不存在");
        }
        return s;
    }

    /** 图片转存本地 Storage：URL/dataURL/裸 base64 -> assets/{styleId}_cover.png；失败回退原 URL */
    private String persistImageLocal(String styleId, String source) {
        try {
            if (source == null || source.isEmpty()) {
                return source;
            }
            byte[] buf;
            String contentType = "image/png";
            if (source.startsWith("data:image/") && source.contains(";base64,")) {
                String[] parts = source.split(",", 2);
                buf = java.util.Base64.getDecoder().decode(parts[1]);
            } else if (source.startsWith("http://") || source.startsWith("https://")) {
                if (source.contains("/files/")) {
                    return source; // 已是本服务地址，幂等
                }
                java.net.http.HttpClient http = java.net.http.HttpClient.newBuilder()
                        .connectTimeout(java.time.Duration.ofSeconds(10)).build();
                java.net.http.HttpRequest req = java.net.http.HttpRequest.newBuilder(java.net.URI.create(source))
                        .timeout(java.time.Duration.ofSeconds(120)).GET().build();
                java.net.http.HttpResponse<byte[]> resp = http.send(req,
                        java.net.http.HttpResponse.BodyHandlers.ofByteArray());
                if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                    throw new IllegalStateException("下载失败 HTTP " + resp.statusCode());
                }
                buf = resp.body();
            } else if (source.length() > 40 && source.matches("^[A-Za-z0-9+/=\\s]+$")) {
                String trimmed = source.replaceAll("\\s", "");
                contentType = trimmed.startsWith("iVBORw0KGgo") ? "image/png" : "image/jpeg";
                int rem = trimmed.length() % 4;
                if (rem != 0) {
                    trimmed = trimmed + "=".repeat(4 - rem);
                }
                buf = java.util.Base64.getDecoder().decode(trimmed);
            } else {
                return source;
            }
            if (buf.length > 20L * 1024 * 1024) {
                throw new IllegalStateException("图片超过 20MB 限制");
            }
            String path = "assets/" + styleId + "_cover.png";
            return storage.put(path, buf, contentType);
        } catch (Exception e) {
            log.warn("[admin-style] persist fail style={} err={}", styleId, e.toString());
            return source;
        }
    }

    private int maxSort() {
        List<VisualStyle> rows = styleMapper.selectList(new LambdaQueryWrapper<VisualStyle>()
                .eq(VisualStyle::getScope, "system")
                .orderByDesc(VisualStyle::getSortNo)
                .last("limit 1"));
        return rows.isEmpty() || rows.get(0).getSortNo() == null ? 0 : rows.get(0).getSortNo();
    }

    private Dtos.VisualStyleDto toDto(VisualStyle s) {
        return new Dtos.VisualStyleDto(s.getId(), s.getScope(),
                s.getStyleCategory() == null ? "" : s.getStyleCategory(), s.getName(),
                s.getDefinition() == null ? "" : s.getDefinition(),
                s.getImageUrl() == null ? "" : s.getImageUrl(),
                s.getSortNo(),
                s.getCreatedAt() == null ? "" : new java.text.SimpleDateFormat("yyyy/M/d HH:mm:ss").format(s.getCreatedAt()));
    }
}
