package com.yingju.service.figure;

import com.yingju.common.ApiException;
import com.yingju.entity.LookItem;
import com.yingju.mapper.LookItemMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yingju.service.figure.FigurePhotoValidator.PhotoCheck;
import com.yingju.storage.DynamicStorageService;
import com.yingju.util.Secure;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import javax.imageio.ImageIO;
import java.io.ByteArrayInputStream;
import java.util.List;
import java.util.Locale;

/**
 * [v308] 形象换装-照片接入：上传 → 存本地 → 校验，一步到位。
 *
 * <p><b>为什么把「上传」和「校验」合成一个接口，而不是先传后验两个接口：</b>
 * 用户点一次「上传照片」就该看到「这张能不能用」的结论。拆成两步的话，
 * 前端要么得记住临时文件句柄，要么校验失败时已经白占了一份存储 —— 而且是用户自己看不见的那种占。
 *
 * <p>🔴 <b>原图必须按原尺寸存</b>：校验时发给模型的是缩到 1024 长边的副本，
 * 但换装要用原图（缩过的图换出来衣服纹理和脸都会糊）。两件事不能混。
 *
 * <p>🔴 <b>照片存下来就有一个「孤儿」问题</b>：用户传了但不点生成，文件会一直在
 * {@code uploads/figures/} 下。这与现有 {@code portraits} 上传同策略（不主动清理），
 * 后续如要治理，按「created_at 超过 7 天且没有被任何 figure_outfit.base_image_url 引用」批量清。
 */
@Service
public class FigurePhotoService {

    private static final Logger log = LoggerFactory.getLogger(FigurePhotoService.class);

    /** 换装原图存储目录（与人像库 uploads/portraits/ 分开，便于按目录治理） */
    private static final String PATH_PREFIX = "uploads/figures/";
    /** 单图上限，与 PortraitLibraryService.MAX_UPLOAD_BYTES 同口径（手机原图普遍 3~8MB） */
    private static final long MAX_UPLOAD_BYTES = 10L * 1024 * 1024;

    private final DynamicStorageService storage;
    private final FigurePhotoValidator validator;
    private final LookItemMapper lookItemMapper;

    public FigurePhotoService(DynamicStorageService storage,
                              FigurePhotoValidator validator,
                              LookItemMapper lookItemMapper) {
        this.storage = storage;
        this.validator = validator;
        this.lookItemMapper = lookItemMapper;
    }

    /**
     * 上传结果：{@code check} 是校验结论，其余是这张照片本身的信息。
     *
     * <p>注意「上传成功」与「照片可用」是两件事：即使 {@code check.ok()=false}，
     * {@code imageUrl} 也是有效的（已存下来），前端换一张重传即可，不必删。
     */
    public record UploadResult(String imageUrl, int width, int height, PhotoCheck check) {
    }

    /**
     * 上传一张照片并立即校验。
     *
     * @param userId 归属用户（只用于日志与后续归属，不落库到照片本身）
     */
    public UploadResult upload(String userId, MultipartFile file) {
        if (file == null || file.isEmpty()) {
            throw ApiException.badRequest("请选择要上传的照片");
        }
        String fname = file.getOriginalFilename() == null ? ""
                : file.getOriginalFilename().toLowerCase(Locale.ROOT);
        if (!fname.matches(".*\\.(jpe?g|png|webp)$")) {
            throw ApiException.badRequest("仅支持 jpg / png / webp 格式");
        }
        if (file.getSize() > MAX_UPLOAD_BYTES) {
            throw ApiException.badRequest("照片超过 10MB，请压缩后再上传");
        }

        byte[] data;
        try {
            data = file.getBytes();
        } catch (Exception e) {
            throw ApiException.badRequest("读取上传文件失败，请重试");
        }

        int[] wh = readImageSize(data);
        int w = wh[0], h = wh[1];
        /* 尺寸硬拦放在落存储之前：不合规的照片没有任何保留价值，先存再判会白占存储 */
        if (w > 0 && h > 0) {
            if (w < 300 || h < 300) {
                throw ApiException.badRequest("照片太小（" + w + "×" + h + "），宽高至少 300px");
            }
            if (w > 6000 || h > 6000) {
                throw ApiException.badRequest("照片太大（" + w + "×" + h + "），宽高不要超过 6000px");
            }
        }

        String ext = guessExt(fname, data);
        String path = PATH_PREFIX + Secure.uuid() + "." + ext;
        String localUrl;
        try {
            localUrl = storage.put(path, data, "image/" + ("jpg".equals(ext) ? "jpeg" : ext));
        } catch (Exception e) {
            log.error("[v308] 换装原图落存储失败 userId={}", userId, e);
            throw ApiException.badRequest("照片保存失败，请重试");
        }

        PhotoCheck check = validator.check(data, w, h, userId);
        log.info("[v308] 换装照片已上传 userId={} {}x{} checked={} ok={} framing={} reason={}",
                userId, w, h, check.checked(), check.ok(), check.framing(), check.reason());
        return new UploadResult(localUrl, w, h, check);
    }

    /**
     * 按类目列可用单品。
     *
     * <p>返回「平台预置（user_id 为空）+ 自己传的」两类，与 portrait_library 的可见性口径一致。
     * 🔴 必须 {@code enabled=1}：下架的单品不能再被选出来，否则换出来的图和运营看到的库不一致。
     *
     * @param styleTag 风格分组；为空则不过滤（前端不传时不限制）
     */
    public List<LookItem> listItems(String userId, String category, String styleTag) {
        LambdaQueryWrapper<LookItem> q = new LambdaQueryWrapper<LookItem>()
                .eq(LookItem::getEnabled, 1)
                /* 平台预置对所有可见；用户自传的只有本人可见 —— 用 or 拼，别写成两个 eq 串起来 */
                .and(w -> w.isNull(LookItem::getUserId).or().eq(LookItem::getUserId, userId))
                .orderByAsc(LookItem::getSortNo)
                .orderByDesc(LookItem::getCreatedAt);
        if (category != null && !category.isBlank()) {
            q.eq(LookItem::getCategory, category.trim());
        }
        if (styleTag != null && !styleTag.isBlank()) {
            q.eq(LookItem::getStyleTag, styleTag.trim());
        }
        return lookItemMapper.selectList(q);
    }

    /** 读图片宽高（用 ImageIO，支持 png/jpg/gif/bmp/webp 视 JDK 而定；失败返回 0,0） */
    private int[] readImageSize(byte[] data) {
        try (ByteArrayInputStream in = new ByteArrayInputStream(data)) {
            var img = ImageIO.read(in);
            if (img == null) {
                return new int[]{0, 0};
            }
            return new int[]{img.getWidth(), img.getHeight()};
        } catch (Exception e) {
            return new int[]{0, 0};
        }
    }

    /** 按文件名优先、魔数兜底判断扩展名（用户改过后缀的情况很常见） */
    private String guessExt(String fname, byte[] data) {
        if (fname.matches(".*\\.(jpe?g)$")) {
            return "jpg";
        }
        if (fname.endsWith(".png")) {
            return "png";
        }
        if (fname.endsWith(".webp")) {
            return "webp";
        }
        if (data.length > 12) {
            if ((data[0] & 0xFF) == 0xFF && (data[1] & 0xFF) == 0xD8) {
                return "jpg";
            }
            if ((data[0] & 0xFF) == 0x89 && data[1] == 'P') {
                return "png";
            }
            if (data[0] == 'R' && data[8] == 'W') {
                return "webp";
            }
        }
        return "jpg";
    }
}
