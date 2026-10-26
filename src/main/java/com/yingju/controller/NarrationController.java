package com.yingju.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.yingju.common.ApiException;
import com.yingju.dto.Dtos;
import com.yingju.security.LoginUser;
import com.yingju.security.UserContext;
import com.yingju.service.NarrationService;
import com.yingju.service.VideoEditService;
import com.yingju.service.reverse.DouyinLinkResolver;
import com.yingju.storage.StorageService;
import com.yingju.util.Secure;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import javax.imageio.ImageIO;

/**
 * [v237] 口播视频生成入口（项目列表「导入视频」左侧按钮）。
 *
 * <p>两段式：{@code POST /narration/prompt} 异步生成提示词 →
 * 前端轮询 {@code GET /narration/task/{id}} → 用户填项目信息后
 * {@code POST /narration/commit} 一次性落成「项目 + 1 集 + 1 幕 + N 分镜」。
 *
 * <p><b>为什么上传/裁剪要独立端点</b>：现成的 {@code /upload-image} / {@code /upload-video} /
 * {@code /video-trim} 都强制要求 {@code project_id}（走 {@code ProjectService.requireOwned}），
 * 而本流程**在项目创建之前**就要传视频和参考图 —— 项目此时还不存在，
 * 硬套会直接 400（「缺少 project_id」）。所以这里给一组只校验登录态的平行端点。
 */
@Slf4j
@RestController
public class NarrationController {

    private final NarrationService narrationService;
    private final VideoEditService videoEditService;
    private final StorageService storageService;
    /** [v245] 分享链接解析（口播「解析视频」按钮）：复用「视频复刻」那套抖音解析器 */
    private final DouyinLinkResolver douyinLinkResolver;

    /** [v245] 链接下载上限。比上传的 200MB 收窄：解析后要把整个文件读进内存再传存储 */
    private static final int MAX_LINK_MB = 100;

    public NarrationController(NarrationService narrationService, VideoEditService videoEditService,
                               StorageService storageService, DouyinLinkResolver douyinLinkResolver) {
        this.narrationService = narrationService;
        this.videoEditService = videoEditService;
        this.storageService = storageService;
        this.douyinLinkResolver = douyinLinkResolver;
    }

    /** 提交提示词生成（异步）：body {sourceKind, sourceUrl, refImages[], segmentSeconds} → {taskId} */
    @PostMapping("/narration/prompt")
    public Dtos.NarrationSubmitResp prompt(@RequestBody Dtos.NarrationSubmitReq req) {
        return new Dtos.NarrationSubmitResp(narrationService.submit(user(), req));
    }

    /** 轮询任务：done 时带 resultPrompt（含「片段N：」）+ fragmentCount */
    @GetMapping("/narration/task/{id}")
    public Dtos.NarrationTaskDto task(@PathVariable("id") String id) {
        return narrationService.poll(user(), id);
    }

    /**
     * [v239] 右侧任务栏列表（最近 30 条）。
     * 为什么不能只靠前端乐观插入：任务中心每轮轮询都会重建整份列表，本地条目会被冲掉。
     */
    @GetMapping("/narration/tasks")
    public Dtos.NarrationTaskListResp tasks() {
        return narrationService.list(user());
    }

    /** [v239] 取消进行中的口播任务（不退款：本功能不计费）→ {stopped} */
    @PostMapping("/narration/task/{id}/cancel")
    public Map<String, Object> cancel(@PathVariable("id") String id) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("stopped", narrationService.cancel(user(), id));
        return out;
    }

    /** [v239] 重试失败的口播任务（复用同一行，不用重新上传素材）→ {taskId} */
    @PostMapping("/narration/task/{id}/retry")
    public Map<String, Object> retry(@PathVariable("id") String id) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("taskId", narrationService.retry(user(), id));
        return out;
    }

    /** 下一步：按提示词建项目 + 分镜 */
    @PostMapping("/narration/commit")
    public Dtos.NarrationCommitResp commit(@RequestBody Dtos.NarrationCommitReq req) {
        NarrationService.CommitResult r = narrationService.commit(user(), req);
        return new Dtos.NarrationCommitResp(r.projectId(), r.shotCount(), r.fragmentCount());
    }

    /**
     * [v240] 参考图分类（弹窗内「下一步」触发）：body {refImages[], thumbImages[]} → {taskId}。
     * 前端轮询 {@code GET /narration/classify/{id}}，**不关弹窗**，识别完在弹窗里给用户确认。
     */
    @PostMapping("/narration/classify")
    public Dtos.NarrationClassifySubmitResp classify(@RequestBody Dtos.NarrationClassifyReq req) {
        return new Dtos.NarrationClassifySubmitResp(narrationService.submitClassify(user(), req));
    }

    /** [v240] 分类任务轮询：done 时 items 长度恒等于图片张数（缺的补 unknown） */
    @GetMapping("/narration/classify/{id}")
    public Dtos.NarrationClassifyDto classifyTask(@PathVariable("id") String id) {
        return narrationService.pollClassify(user(), id);
    }

    /** 参考图上传（无 project 依赖）：≤10MB，jpg/png/webp */
    @PostMapping("/narration/upload-image")
    public Dtos.NarrationUploadResp uploadImage(@RequestParam("file") MultipartFile file) {
        user();
        if (file == null || file.isEmpty()) {
            throw ApiException.badRequest("缺少上传文件");
        }
        String fname = (file.getOriginalFilename() == null ? "" : file.getOriginalFilename()).toLowerCase(Locale.ROOT);
        if (!fname.matches(".*\\.(jpe?g|png|webp)$")) {
            throw ApiException.badRequest("仅支持 jpg / png / webp 格式");
        }
        if (file.getSize() > 10L * 1024 * 1024) {
            throw ApiException.badRequest("图片大小超过 10MB 限制");
        }
        try {
            byte[] bytes = file.getBytes();
            String path = "narration/ref-" + Secure.uuid() + ".png";
            String url = storageService.put(path, bytes, file.getContentType());
            /* [v240] 同时存一份「长边 1024」的缩略图：分类阶段用它喂模型。
               原图动辄 3000px，一张要吃好几千 token；缩略图大约只要 1/4。
               生成提示词仍用原图（质量优先）。缩放失败不影响上传 —— thumbUrl 回退成原图。 */
            String thumbUrl = url;
            byte[] thumb = thumbPng(bytes, 1024);
            if (thumb != null) {
                try {
                    thumbUrl = storageService.put("narration/thumb-" + Secure.uuid() + ".png", thumb, "image/png");
                } catch (Exception e) {
                    log.warn("[v240] 缩略图上传失败，分类将用原图 err={}", e.toString());
                    thumbUrl = url;
                }
            }
            return new Dtos.NarrationUploadResp(url, thumbUrl);
        } catch (IOException e) {
            throw new ApiException(500, "上传失败");
        }
    }

    /**
     * 长边缩到 {@code maxEdge} 的 PNG（透明底保真，不转 JPEG —— 服饰/道具图常带透明通道）。
     * 返回 null 表示这张图缩放不了（格式不支持 / 损坏）→ 调用方回退用原图。
     */
    private static byte[] thumbPng(byte[] src, int maxEdge) {
        try {
            BufferedImage img = ImageIO.read(new ByteArrayInputStream(src));
            if (img == null) {
                return null;
            }
            int w = img.getWidth();
            int h = img.getHeight();
            int longEdge = Math.max(w, h);
            if (longEdge <= maxEdge) {
                return null;   /* 本来就够小，不必再存一份 */
            }
            double ratio = (double) maxEdge / longEdge;
            int tw = Math.max(1, (int) Math.round(w * ratio));
            int th = Math.max(1, (int) Math.round(h * ratio));
            BufferedImage out = new BufferedImage(tw, th,
                    img.getColorModel().hasAlpha() ? BufferedImage.TYPE_INT_ARGB : BufferedImage.TYPE_INT_RGB);
            Graphics2D g = out.createGraphics();
            try {
                g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
                g.drawImage(img, 0, 0, tw, th, null);
            } finally {
                g.dispose();
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            ImageIO.write(out, "png", bos);
            return bos.toByteArray();
        } catch (Exception e) {
            return null;
        }
    }

    /** 源视频上传（无 project 依赖）：≤200MB，mp4/mov/avi/mkv/webm（源视频只用于裁剪与留档，限制比参考视频宽） */
    @PostMapping("/narration/upload-video")
    public Dtos.UrlResp uploadVideo(@RequestParam("file") MultipartFile file) {
        user();
        if (file == null || file.isEmpty()) {
            throw ApiException.badRequest("缺少上传文件");
        }
        String fname = (file.getOriginalFilename() == null ? "" : file.getOriginalFilename()).toLowerCase(Locale.ROOT);
        if (!fname.matches(".*\\.(mp4|mov|avi|mkv|webm)$")) {
            throw ApiException.badRequest("仅支持 mp4 / mov / avi / mkv / webm 格式");
        }
        if (file.getSize() > 200L * 1024 * 1024) {
            throw ApiException.badRequest("视频大小超过 200MB 限制");
        }
        String ext = fname.substring(fname.lastIndexOf('.'));
        try {
            String path = "narration/src-" + Secure.uuid() + ext;
            /* 🔴 必须按扩展名给 Content-Type，不能信 multipart 里带的值：
               实测（curl -F / 部分浏览器）会传 application/octet-stream，对象存进 MinIO 后
               火山方舟拉取时直接 400 `video mimetype application/octet-stream is not supported`。 */
            return new Dtos.UrlResp(storageService.put(path, file.getBytes(), videoMime(ext)));
        } catch (IOException e) {
            throw new ApiException(500, "上传失败");
        }
    }

    /**
     * [v245] 分享链接 → 解析 → 下载 → 转存 → 返回可播放 URL。
     *
     * <p>用户需求原文：「视频源右边放一个链接入口，下方有个解析视频按钮」「解析完视频之后，把视频放在左侧」。
     * 即：解析成功后就等同于「上传了一个源视频」，前端直接 setSourceUrl，左侧预览框立刻出画面。
     *
     * <p><b>为什么必须转存到自己存储、不能把抖音直链丢给前端</b>：
     * ① 直链带签名会过期（几分钟级），用户过一会儿再点生成就 403；
     * ② 后端下游（ffmpeg 裁剪、火山方舟拉取）都要求稳定可访问，火山拉不到 douyinvod 的鉴权直链。
     *
     * <p><b>耗时提醒</b>：冷 profile 首次解析约 40s（见 {@link DouyinLinkResolver} 注释），
     * 前端必须给「解析中」态，不能当同步接口用。
     */
    @PostMapping("/narration/resolve-link")
    public Map<String, Object> resolveLink(@RequestBody(required = false) JsonNode body) {
        user();
        String input = body == null ? "" : body.path("url").asText("").trim();
        if (input.isEmpty()) {
            throw ApiException.badRequest("请粘贴视频链接");
        }
        Path tmp = null;
        try {
            DouyinLinkResolver.Resolved r = douyinLinkResolver.resolve(input);
            tmp = douyinLinkResolver.download(r, MAX_LINK_MB);
            /* 抖音下发的都是 mp4，固定 mime —— 与 uploadVideo 同样不能靠推测 */
            String url = storageService.put("narration/src-" + Secure.uuid() + ".mp4",
                    Files.readAllBytes(tmp), "video/mp4");
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("url", url);
            out.put("title", r.title() == null ? "" : r.title());
            out.put("author", r.author() == null ? "" : r.author());
            out.put("durationMs", r.durationMs() == null ? 0L : r.durationMs());
            log.info("[v245] 口播链接解析完成 awemeId={} title={} → {}", r.awemeId(), r.title(), url);
            return out;
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            /* 解析器的报错文案是给用户看的（短链失效 / 无 Chrome / 风控），原样透出 */
            log.warn("[v245] 口播链接解析失败 input={} err={}", input, e.toString());
            throw new ApiException(400, "解析失败：" + e.getMessage());
        } finally {
            /* 临时文件必须删：解析目录是常驻的（workDir 复用 persistent profile），不清会越积越多 */
            if (tmp != null) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (IOException ignore) {
                    /* 删不掉不影响用户（下一轮也不会复用这个文件） */
                }
            }
        }
    }

    /** 扩展名 → 视频 mime（只覆盖 uploadVideo 放行的 5 种） */
    private static String videoMime(String ext) {        return switch (ext.toLowerCase(Locale.ROOT)) {
            case ".mov" -> "video/quicktime";
            case ".webm" -> "video/webm";
            case ".avi" -> "video/x-msvideo";
            case ".mkv" -> "video/x-matroska";
            default -> "video/mp4";
        };
    }

    /**
     * 裁剪源视频（无 project 依赖）：body {url, start, end} → {url, duration}。
     * 与 {@code /video-trim} 同一套 ffmpeg 逻辑（{@link VideoEditService#trim}），只是不作项目归属校验。
     */
    @PostMapping("/narration/trim-video")
    public Map<String, Object> trimVideo(@RequestBody JsonNode body) {
        user();
        String src = requireHttpUrl(body == null ? "" : body.path("url").asText(""));
        double start = body.path("start").asDouble(-1);
        double end = body.path("end").asDouble(-1);
        if (start < 0 || end <= start) {
            throw ApiException.badRequest("裁剪区间不合法");
        }
        VideoEditService.Trim t = videoEditService.trim(src, start, end);
        String url = storageService.put("narration/trim-" + Secure.uuid() + ".mp4", t.mp4(), "video/mp4");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("url", url);
        out.put("duration", t.duration());
        return out;
    }

    /**
     * 时间轴（无 project 依赖）：body {url, count} → {duration, count, spriteUrl}。
     * 参考视频工作台复用到这里时必须成对存在 —— 少这一个，「裁剪视频」打开后时间轴永远空白。
     */
    @PostMapping("/narration/video-timeline")
    public Map<String, Object> timeline(@RequestBody JsonNode body) {
        user();
        String src = requireHttpUrl(body == null ? "" : body.path("url").asText(""));
        int count = body.path("count").asInt(12);
        VideoEditService.Timeline t = videoEditService.buildTimeline(src, count);
        String spriteUrl = storageService.put("narration/sprite-" + Secure.uuid() + ".png", t.sprite(), "image/png");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("duration", t.duration());
        out.put("count", t.count());
        out.put("spriteUrl", spriteUrl);
        return out;
    }

    /** 只接受 http(s)：避免把任意本地路径（file:// 等）交给 ffmpeg 读 */
    private static String requireHttpUrl(String url) {
        String u = url == null ? "" : url.trim();
        if (!u.matches("(?i)^https?://.+")) {
            throw ApiException.badRequest("视频地址不合法");
        }
        return u;
    }

    private LoginUser user() {
        LoginUser u = UserContext.get();
        if (u == null) {
            throw ApiException.authExpired();
        }
        return u;
    }
}
