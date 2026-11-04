package com.yingju.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.yingju.common.ApiException;
import com.yingju.dto.Dtos;
import com.yingju.security.LoginUser;
import com.yingju.security.UserContext;
import com.yingju.service.NarrationService;
import com.yingju.service.VideoEditService;
import com.yingju.service.reverse.DouyinLinkResolver;
/* [v286] 体积超限专用异常：与「下载失败」区分开，解耦成用户可读的规则提示 */
import com.yingju.service.reverse.VideoTooLargeException;
import com.yingju.storage.RemotePullService;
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
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
/* [v290] 预览与转存解耦：转存挪到后台线程，任务状态放内存 */
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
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
    /** [v291] 代拉：把「下载 + 写存储」整体交给广州那台（451 秒 → 5.3 秒），见 {@link RemotePullService} */
    private final RemotePullService remotePullService;

    /* ================= [v290] 链接解析：预览与转存解耦 =================
     *
     * 动机（2026-11-02 线上实测）：云端解析一条 77.8 秒 / 10.79MB 的视频，
     * resolve 0.4s + download 0.5s，而 store（上传到广州 MinIO）要 76~92 秒 ——
     * 因为主站在北京、MinIO 在广州，走公网，主站出网带宽只有 ~1Mbps。
     * 同一条链路换成 90MB 视频时转存要 451 秒（见 v291 的代拉方案）。
     * 同一份代码在本地上传只要 1.55 秒（家用宽带上行 56Mbps），证明慢的是管道不是代码。
     *
     * 既然带宽一时加不上去，就把「用户能看见」和「文件进自己的桶」拆开：
     *  - 同步：resolve + download（约 1 秒）→ 立刻把抖音直链还给前端，用户马上能看
     *  - 异步：转存丢到这个线程池慢慢跑，跑完前端再来问
     * 前端播放直链必须 `fetch(url, {referrerPolicy:'no-referrer'})` 再转 blob ——
     * 实测 `<video src=直链>` 会被防盗链拦（错误码 4），而 fetch 不带 Referer 返回 200。
     */

    /** 转存任务（内存态，重启即丢 —— 丢了也无妨，前端会重新解析一次） */
    private record StoreTask(String status, String url, String error, long createdAt) {
    }

    /** taskId → 状态。⚠️ 多实例部署时必须换成 Redis/DB，否则轮询会打到没有该任务的实例 */
    private final Map<String, StoreTask> storeTasks = new ConcurrentHashMap<>();
    /** 转存线程池：纯 IO 等待，2 个并发够用；daemon 线程不阻止 JVM 退出 */
    private final ExecutorService storePool;
    /** 任务保留时长：够前端轮询即可，超时惰性清理 */
    private static final long STORE_TASK_TTL_MS = 30 * 60 * 1000L;

    /** [v245] 链接下载上限。比上传的 200MB 收窄：解析后要把整个文件读进内存再传存储 */
    private static final int MAX_LINK_MB = 100;

    /**
     * [v286] 链接解析的**时长硬上限：5 分钟**。用户原话：「定个死规则，超过 100MB 和 5 分钟以上的视频不给解析」。
     *
     * <p><b>为什么要在下载前就判</b>：解析详情接口本身就带 {@code durationMs}，命中超限时
     * 一个字节都不用下 —— 既省服务器出网带宽（这点本项目吃过亏，见 depthCapture 的 v285 事故），
     * 也省用户等待。只有解析结果拿不到时长（老降级路径）才在下载后用 ffprobe 兜底复核。
     */
    private static final long MAX_LINK_SECONDS = 300L;

    public NarrationController(NarrationService narrationService, VideoEditService videoEditService,
                               StorageService storageService, DouyinLinkResolver douyinLinkResolver,
                               RemotePullService remotePullService) {
        this.narrationService = narrationService;
        this.videoEditService = videoEditService;
        this.storageService = storageService;
        this.douyinLinkResolver = douyinLinkResolver;
        this.remotePullService = remotePullService;
        /* [v290] 转存线程池：命名 + daemon，便于 jstack 里一眼认出、也不拖住关机 */
        this.storePool = Executors.newFixedThreadPool(2, r -> {
            Thread t = new Thread(r, "narration-store");
            t.setDaemon(true);
            return t;
        });
    }

    /**
     * [v286] 时长硬规则的唯一判定点 —— 两处调用（下载前用解析值、下载后用 ffprobe 兜底）都走这里，
     * 避免「两处各写一份阈值」以后改一处漏一处。
     *
     * @param durationMs 视频时长；{@code <= 0} 表示未知，此时**不拦**（由下载后的 ffprobe 复核）
     */
    private static void assertLinkDuration(long durationMs) {
        if (durationMs > MAX_LINK_SECONDS * 1000L) {
            throw ApiException.badRequest(
                    "视频时长 " + humanDuration(durationMs) + "，超过 " + (MAX_LINK_SECONDS / 60) + " 分钟上限，不支持解析");
        }
    }

    /** 毫秒 → 「6 分 12 秒」，报错文案用（用户看不懂 372000ms） */
    private static String humanDuration(long durationMs) {
        long totalSec = Math.round(durationMs / 1000.0);
        long min = totalSec / 60;
        long sec = totalSec % 60;
        if (min <= 0) {
            return sec + " 秒";
        }
        return sec == 0 ? min + " 分钟" : min + " 分 " + sec + " 秒";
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
     * <p><b>耗时提醒</b>：正常走免 Cookie 详情接口，1s 内完成（见 {@link DouyinLinkResolver} 类注释）；
     * 只有接口不可用降级 chrome 时才会到几十秒（冷 profile 约 40s）。
     * 前端仍需给「解析中」态，不能当同步接口用。
     */
    @PostMapping("/narration/resolve-link")
    public Map<String, Object> resolveLink(@RequestBody(required = false) JsonNode body,
                                           @RequestParam(value = "async", defaultValue = "false") boolean async) {
        user();
        String input = body == null ? "" : body.path("url").asText("").trim();
        if (input.isEmpty()) {
            throw ApiException.badRequest("请粘贴视频链接");
        }
        Path tmp = null;
        long tStart = System.currentTimeMillis();
        try {
            DouyinLinkResolver.Resolved r = douyinLinkResolver.resolve(input);
            long tResolved = System.currentTimeMillis();
            /* [v286] 规则一（时长）：详情接口本身带 durationMs → 超 5 分钟在这里就拒，一个字节都不下 */
            long durationMs = r.durationMs() == null ? 0L : r.durationMs();
            assertLinkDuration(durationMs);
            final String path = "narration/src-" + Secure.uuid() + ".mp4";

            /* ---------- [v291] 代拉优先：不下载、不上传，让广州自己拉 ----------
               北京出网只有 ~1Mbps，90MB 视频「下载 8.4 秒 + 上传 451 秒」，瓶颈全在后一跳；
               交给广州本地处理后实测 5.3 秒（快 84 倍），北京一个字节都不搬。
               代拉失败一律落到下面的老路径 —— 加速是优化、不是依赖：
               那台用的是 7 天期 IP 证书，续期失手时不能把解析功能一起拖垮。
               durationMs<=0 时不走（下面要用 ffprobe 复核，需要本地文件）。 */
            if (remotePullService.isEnabled() && durationMs > 0) {
                try {
                    return resolveByPull(r, path, durationMs, tStart, tResolved, async);
                } catch (Exception e) {
                    log.warn("[v291] 代拉失败，回退本机下载+上传：{}", e.toString());
                }
            }

            /* [v286] 规则二（体积）：download 内部边下边累计，越过 100MB 立刻中断并抛 VideoTooLargeException */
            tmp = douyinLinkResolver.download(r, MAX_LINK_MB);
            long tDownloaded = System.currentTimeMillis();
            /* [v286] 规则一的兜底：解析结果拿不到时长时（降级路径/字段缺失），用 ffprobe 复核下载物。
               否则「拿不到时长」就成了绕过 5 分钟规则的缺口。 */
            if (durationMs <= 0) {
                durationMs = Math.round(videoEditService.probeDurationSec(tmp.toFile()) * 1000);
                assertLinkDuration(durationMs);
                log.info("[v286] 解析结果无时长，已用 ffprobe 复核为 {}ms", durationMs);
            }
            /* 抖音下发的都是 mp4，固定 mime —— 与 uploadVideo 同样不能靠推测 */
            long bytes = Files.size(tmp);

            /* ---------- 老路径（async=false，默认）：转存完再返回，行为与 v289 完全一致 ---------- */
            if (!async) {
                String url;
                /* [v290] 换 putStream：原写法 put(path, Files.readAllBytes(tmp), ...) 会把整个文件读进堆，
                   10MB 视频无所谓，但 100MB 视频并发几个就直接把堆吃穿（v282 已提供 putStream，这里没用上）。 */
                try (InputStream in = Files.newInputStream(tmp)) {
                    url = storageService.putStream(path, in, bytes, "video/mp4");
                }
                long tStored = System.currentTimeMillis();
                /* [v287] 分段耗时日志：用户报「云端解析慢」时，靠它一眼分清是
                   「拉抖音慢」（download 大）、「转存慢」（store 大）还是「解析接口慢」（resolve 大），不用猜。 */
                log.info("[v287] 解析耗时明细 awemeId={} source={} resolve={}ms download={}ms store={}ms total={}ms size={}MB durationMs={}",
                        r.awemeId(), r.source(), tResolved - tStart, tDownloaded - tResolved,
                        tStored - tDownloaded, tStored - tStart, bytes / 1048576.0, durationMs);
                log.info("[v245] 口播链接解析完成 awemeId={} title={} durationMs={} → {}",
                        r.awemeId(), r.title(), durationMs, url);
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("url", url);
                out.put("title", r.title() == null ? "" : r.title());
                out.put("author", r.author() == null ? "" : r.author());
                out.put("durationMs", durationMs);
                return out;
            }

            /* ---------- [v290] 新路径（async=true）：立刻返回可播直链，转存丢后台 ---------- */
            String taskId = Secure.uuid();
            final Path file = tmp;
            /* 所有权转移给后台线程：置空后 finally 不再删它，否则后台还在读、前台已经删了 */
            tmp = null;
            storeTasks.put(taskId, new StoreTask("storing", null, null, System.currentTimeMillis()));
            storePool.submit(() -> {
                long t0 = System.currentTimeMillis();
                try (InputStream in = Files.newInputStream(file)) {
                    String storedUrl = storageService.putStream(path, in, bytes, "video/mp4");
                    storeTasks.put(taskId, new StoreTask("done", storedUrl, null, System.currentTimeMillis()));
                    /* 这条与同步路径的 store= 字段同义，排查时靠它对比后台转存到底多慢 */
                    log.info("[v290] 后台转存完成 taskId={} awemeId={} size={}MB 耗时={}ms → {}",
                            taskId, r.awemeId(), bytes / 1048576.0, System.currentTimeMillis() - t0, storedUrl);
                } catch (Exception e) {
                    storeTasks.put(taskId, new StoreTask("failed", null,
                            e.getMessage() == null ? e.toString() : e.getMessage(), System.currentTimeMillis()));
                    log.warn("[v290] 后台转存失败 taskId={} path={} err={}", taskId, path, e.toString());
                } finally {
                    try {
                        Files.deleteIfExists(file);
                    } catch (IOException ignore) {
                        /* 删不掉不影响用户，下一轮也不会复用这个名字 */
                    }
                }
            });
            purgeStaleStoreTasks();

            /* 前端要用它 fetch（必须 referrerPolicy:'no-referrer'，带 Referer 会被防盗链 403）。
               主链 + 全部备选都给：抖音同一档码率下发多条不同 CDN 的 URL，单条抽风是常态。 */
            List<String> previewUrls = new ArrayList<>();
            if (r.videoUrl() != null && !r.videoUrl().isBlank()) {
                previewUrls.add(r.videoUrl());
            }
            if (r.backupUrls() != null) {
                for (String u : r.backupUrls()) {
                    if (u != null && !u.isBlank() && !previewUrls.contains(u)) {
                        previewUrls.add(u);
                    }
                }
            }

            Map<String, Object> out = new LinkedHashMap<>();
            /* url 先给空串：转存没完成时它确实还不存在，别返回一个会 404 的地址让前端当成功 */
            out.put("url", "");
            out.put("previewUrls", previewUrls);
            out.put("storeTaskId", taskId);
            out.put("storeStatus", "storing");
            out.put("title", r.title() == null ? "" : r.title());
            out.put("author", r.author() == null ? "" : r.author());
            out.put("durationMs", durationMs);
            log.info("[v290] 解析已返回，转存转后台 awemeId={} taskId={} resolve={}ms download={}ms size={}MB previewUrls={} durationMs={}",
                    r.awemeId(), taskId, tResolved - tStart, tDownloaded - tResolved,
                    bytes / 1048576.0, previewUrls.size(), durationMs);
            return out;
        } catch (VideoTooLargeException e) {
            /* [v286] 体积超限是**规则拒绝**、不是故障：文案原样给用户，不加「解析失败：」前缀 */
            log.info("[v286] 链接解析被体积规则拒绝 input={} msg={}", input, e.getMessage());
            throw ApiException.badRequest(e.getMessage());
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            /* 解析器的报错文案是给用户看的（短链失效 / 无 Chrome / 风控），原样透出 */
            log.warn("[v245] 口播链接解析失败 input={} err={}", input, e.toString());
            throw new ApiException(400, "解析失败：" + e.getMessage());
        } finally {
            /* 临时文件必须删：解析目录是常驻的（workDir 复用 persistent profile），不清会越积越多。
               [v290] async 路径已把 tmp 置空并转移所有权，这里的 null 判断就是那道闸。 */
            if (tmp != null) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (IOException ignore) {
                    /* 删不掉不影响用户（下一轮也不会复用这个文件） */
                }
            }
        }
    }

    /**
     * [v291] 代拉路径：把「去抖音下载 + 写对象存储」整体交给广州那台执行。
     *
     * <p>实测同一条 90MB 视频：老链路 451 秒（北京上传广州只有 204~423 KB/s），
     * 代拉 <b>5.3 秒</b>。北京这边只发一条 JSON 指令，一个字节都不搬。
     *
     * <p>🔴 <b>失败必须能让调用方回退老路径</b>：广州那台用的是 7 天期 IP 证书，
     * 续期失手时 HTTPS 直接握手失败。所以同步路径直接抛出去（外层 catch 后落到老路径），
     * 异步路径在后台线程里自己兜底下载+上传 —— 最坏退化回 451 秒，功能不能丢。
     */
    private Map<String, Object> resolveByPull(DouyinLinkResolver.Resolved r, String path,
                                              long durationMs, long tStart, long tResolved,
                                              boolean async) throws Exception {
        List<String> urls = pullCandidates(r);

        /* ---------- 同步：代拉完再返回，接口耗时从 460 秒降到 5 秒级 ---------- */
        if (!async) {
            RemotePullService.Result res = remotePullService.pull(urls, path, MAX_LINK_MB);
            long tDone = System.currentTimeMillis();
            log.info("[v291-pull] 解析耗时明细 awemeId={} resolve={}ms pull={}ms total={}ms size={}MB durationMs={}",
                    r.awemeId(), tResolved - tStart, tDone - tResolved, tDone - tStart,
                    res.bytes() / 1048576.0, durationMs);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("url", res.url());
            out.put("title", r.title() == null ? "" : r.title());
            out.put("author", r.author() == null ? "" : r.author());
            out.put("durationMs", durationMs);
            return out;
        }

        /* ---------- 异步：立刻把直链还给前端让用户先看，代拉丢后台（正常 5 秒完成） ---------- */
        String taskId = Secure.uuid();
        storeTasks.put(taskId, new StoreTask("storing", null, null, System.currentTimeMillis()));
        storePool.submit(() -> {
            long t0 = System.currentTimeMillis();
            try {
                RemotePullService.Result res = remotePullService.pull(urls, path, MAX_LINK_MB);
                storeTasks.put(taskId, new StoreTask("done", res.url(), null, System.currentTimeMillis()));
                log.info("[v291] 后台代拉完成 taskId={} awemeId={} size={}MB 耗时={}ms → {}",
                        taskId, r.awemeId(), res.bytes() / 1048576.0,
                        System.currentTimeMillis() - t0, res.url());
            } catch (Exception e) {
                /* 加速服务挂了 ≠ 功能挂了：自己下载 + 上传，最坏退化回 451 秒 */
                log.warn("[v291] 代拉失败，后台改走本机下载+上传 taskId={} err={}", taskId, e.toString());
                Path fallback = null;
                try {
                    fallback = douyinLinkResolver.download(r, MAX_LINK_MB);
                    long sz = Files.size(fallback);
                    String storedUrl;
                    try (InputStream in = Files.newInputStream(fallback)) {
                        storedUrl = storageService.putStream(path, in, sz, "video/mp4");
                    }
                    storeTasks.put(taskId, new StoreTask("done", storedUrl, null, System.currentTimeMillis()));
                    log.info("[v291] 兜底转存完成 taskId={} size={}MB 耗时={}ms → {}",
                            taskId, sz / 1048576.0, System.currentTimeMillis() - t0, storedUrl);
                } catch (Exception e2) {
                    storeTasks.put(taskId, new StoreTask("failed", null,
                            e2.getMessage() == null ? e2.toString() : e2.getMessage(),
                            System.currentTimeMillis()));
                    log.warn("[v291] 兜底转存也失败 taskId={} err={}", taskId, e2.toString());
                } finally {
                    if (fallback != null) {
                        try {
                            Files.deleteIfExists(fallback);
                        } catch (IOException ignore) {
                            /* 删不掉不影响用户 */
                        }
                    }
                }
            }
        });
        purgeStaleStoreTasks();

        Map<String, Object> out = new LinkedHashMap<>();
        /* url 先给空串：代拉没完成时它确实还不存在，别返回一个会 404 的地址让前端当成功 */
        out.put("url", "");
        out.put("previewUrls", urls);
        out.put("storeTaskId", taskId);
        out.put("storeStatus", "storing");
        out.put("title", r.title() == null ? "" : r.title());
        out.put("author", r.author() == null ? "" : r.author());
        out.put("durationMs", durationMs);
        log.info("[v291] 解析已返回，转入代拉 awemeId={} taskId={} resolve={}ms previewUrls={} durationMs={}",
                r.awemeId(), taskId, tResolved - tStart, urls.size(), durationMs);
        return out;
    }

    /**
     * 主链 + 全部备选（去重）。既给代拉当候选，也给前端当 previewUrls ——
     * 抖音同一档码率会下发多条不同 CDN 的 URL，单条抽风是常态。
     */
    private static List<String> pullCandidates(DouyinLinkResolver.Resolved r) {
        List<String> urls = new ArrayList<>();
        if (r.videoUrl() != null && !r.videoUrl().isBlank()) {
            urls.add(r.videoUrl());
        }
        if (r.backupUrls() != null) {
            for (String u : r.backupUrls()) {
                if (u != null && !u.isBlank() && !urls.contains(u)) {
                    urls.add(u);
                }
            }
        }
        return urls;
    }

    /**
     * [v290] 转存状态查询。
     *
     * <p>前端解析完立刻就能播（走 previewUrls），但要等这里变 {@code done} 才拿到
     * 「能交给后端用」的正式地址（裁剪 / 火山方舟拉取都只认自己桶里的 URL）。
     *
     * @return {@code status} = {@code storing} | {@code done} | {@code failed} |
     *         {@code unknown}（任务已过期清理或后端重启过 → 前端应重新解析）
     */
    @GetMapping("/narration/resolve-link/store/{taskId}")
    public Map<String, Object> resolveStoreStatus(@PathVariable String taskId) {
        user();
        Map<String, Object> out = new LinkedHashMap<>();
        StoreTask t = storeTasks.get(taskId);
        if (t == null) {
            out.put("status", "unknown");
            out.put("url", "");
            out.put("error", "");
            return out;
        }
        out.put("status", t.status());
        out.put("url", t.url() == null ? "" : t.url());
        out.put("error", t.error() == null ? "" : t.error());
        return out;
    }

    /** [v290] 惰性清理：只在提交新任务时顺手跑一次，不额外开定时线程 */
    private void purgeStaleStoreTasks() {
        long now = System.currentTimeMillis();
        storeTasks.entrySet().removeIf(e -> now - e.getValue().createdAt() > STORE_TASK_TTL_MS);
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
