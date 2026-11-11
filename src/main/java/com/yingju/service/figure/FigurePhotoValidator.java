package com.yingju.service.figure;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yingju.entity.ModelProvider;
import com.yingju.entity.ThirdPartyCallLog;
import com.yingju.mapper.ThirdPartyCallLogMapper;
import com.yingju.service.reverse.VisionClient;
import com.yingju.util.Secure;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageOutputStream;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Date;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * [v308] 形象换装-照片校验：判断用户传的这张照片能不能拿来换装。
 *
 * <p><b>一次调用判完全部</b>（不是「先人脸检测再判清晰度」串两个模型）：
 * 单人？正脸？清晰？全身还是半身？人脸框在哪？这些在同一次视觉理解里就能答完，
 * 串两个模型只会把延迟翻倍、且两者口径还可能不一致。
 *
 * <p><b>为什么不复用 {@link VisionClient#invoke}：</b>那个方法的入参是本地帧文件
 * {@code List<Path>}，且日志节点名硬编码成「视频拆解-视觉理解」——
 * 形象校验的调用会混进视频拆解的日志里，排查时根本分不清。
 * 这里只复用它的「供应商与模型名怎么选」（{@code pickProvider} / {@code fallbackModelName}），
 * 请求与日志各自独立，避免改坏那条已经跑通的视频拆解链路。
 *
 * <p>🔴 <b>为什么必须内联 base64 而不能传 URL：</b>本项目存储是本地目录
 * （{@code public-base: http://localhost:8080/files}），上游 8api 在公网**取不到**这个地址。
 * 直接下发 URL 会让上游返回「下载图片失败」，而报错信息看起来像「图片格式不支持」，
 * 极易误判成用户照片有问题。
 *
 * <p>🔴 <b>为什么要先缩图再发：</b>手机原图 3~8MB，base64 后 4~11MB，
 * 请求体过大既慢又容易被上游网关 502（VisionClient 注释里记过同类波动）。
 * 校验只需要看「有没有人、脸清不清楚、到不到脚」，缩到 1024 长边完全够，
 * 而且**原图仍按原尺寸存着**，换装时用的是未缩放的版本。
 */
@Component
public class FigurePhotoValidator {

    private static final Logger log = LoggerFactory.getLogger(FigurePhotoValidator.class);

    /** 校验请求超时：单张图，正常 3~15s；给 90s 覆盖上游排队 */
    private static final int TIMEOUT_SEC = 90;
    /** 最大尝试次数（含首次）。上游大请求偶发 502，补一次；不补第二次是因为用户在前端等着 */
    private static final int ATTEMPTS = 2;
    /** 送检时长边上限（只影响送检副本，不影响落库原图） */
    private static final int MAX_EDGE = 1024;
    /** 人脸框宽度占画面宽度的下限（低于此值视为「人脸太小」） */
    private static final double MIN_FACE_RATIO = 0.08;
    /** 请求体落库上限，与 ModelGatewayService.LOG_BODY_LIMIT 同口径 */
    private static final int LOG_BODY_LIMIT = 200_000;
    private static final int LOG_RESP_LIMIT = 200_000;

    private final VisionClient vision;
    private final ThirdPartyCallLogMapper callLogMapper;
    /**
     * [v308] 校验用的视觉模型。
     *
     * <p>🔴 <b>为什么单独配一个、不复用 {@code yingju.reverse.vision-model}（qwen3.8-max）：</b>
     * 2026-11-09 实测，8api 对 **qwen 全系**（qwen3.8-max / qwen3.7-max / qwen3.8-flash / qwen3.5-plus）
     * 一律返回 <b>403 "Please bind a phone number before using the API"</b>，
     * 而 {@code deepseek-v4.1-flash} 同账号同 key 返回 200 且**确实能读图**
     * （判别性探针：给它一张 RGB(180,170,160) 纯色图，它答「低饱和灰褐色/浅卡其」；
     *   给真人半身照，它答「1 个人、正脸、看不到脚」——两条都猜不出来）。
     * 两者是**不同模型家族的不同准入状态**，共用一个配置项会导致「改了形象校验、顺带把视频拆解搞挂」。
     *
     * <p>火山方舟侧的 doubao 视觉模型实测全 404（账号未开通），故不能作为兜底。
     */
    private final String visionModel;
    private final ObjectMapper om = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(15)).build();

    public FigurePhotoValidator(VisionClient vision, ThirdPartyCallLogMapper callLogMapper,
                                @Value("${yingju.figure.vision-model:deepseek-v4.1-flash}") String visionModel) {
        this.vision = vision;
        this.callLogMapper = callLogMapper;
        this.visionModel = (visionModel == null || visionModel.isBlank())
                ? "deepseek-v4.1-flash" : visionModel.trim();
    }

    /**
     * 校验结果。
     *
     * <p>🔴 {@code checked} 与 {@code ok} 必须分开：
     * 「模型说不合格」和「我们压根没校验成功」是两件事。
     * 后者绝不能兜底成通过 —— 否则界面全绿、用户挑完衣服点生成才炸，
     * 而且他看不出是校验没跑还是照片真不行。
     */
    public record PhotoCheck(boolean checked, boolean ok, int faceCount, boolean frontFace,
                             boolean sharp, String framing, String gender,
                             List<Double> box, String reason) {

        /** 校验本身没跑成功（网络/解析失败）——一律拦下，但要说清是「暂时不可用」 */
        public static PhotoCheck unavailable(String reason) {
            return new PhotoCheck(false, false, 0, false, false, "NONE", "unknown", List.of(), reason);
        }

        /** 校验跑成功了，但照片不合格 */
        public static PhotoCheck reject(String reason) {
            return new PhotoCheck(true, false, 0, false, false, "NONE", "unknown", List.of(), reason);
        }
    }

    private static final String INSTRUCTION = """
            你是一张「换装用照片」的质检员。只输出一个 JSON 对象，不要解释、不要 Markdown 代码块、不要任何多余文字。
            字段与含义：
            {"faceCount": 0, "frontFace": false, "sharp": false, "framing": "NONE",
             "gender": "unknown", "box": [0, 0, 0, 0], "reason": ""}
            - faceCount：画面中清晰可辨的人脸数量（整数）
            - frontFace：是否正脸或接近正脸；侧脸超过 45 度、低头、被遮挡算 false
            - sharp：人脸是否清晰；明显模糊、逆光成剪影、过黑过曝算 false
            - framing：FULL=画面能看到脚；HALF=只到腰或胸以上；NONE=画面里没有人
            - gender：male / female / unknown（拿不准就 unknown）
            - box：人脸外接矩形，用 0~1000 的归一化坐标，顺序为 [左上x, 左上y, 宽, 高]；
                   没有人脸时填 [0,0,0,0]
            - reason：只有当这张照片不能用于换装时，用一句简短中文说明原因（例如「没有检测到人」
              「画面里有多个人」「人脸太小」「照片是背影」）；能用于换装时填空字符串 ""
            判定口径：单人 + 正脸 + 清晰 + 人脸宽度不小于画面宽度的 8%，才算能用。
            """;

    /**
     * 校验一张已存下来的照片。
     *
     * @param raw    图片原始字节（落库的那份，未缩放）
     * @param width  原图宽（0 表示读不出来）
     * @param height 原图高（0 表示读不出来）
     * @param userId 触发用户（写三方日志用）
     */
    public PhotoCheck check(byte[] raw, int width, int height, String userId) {
        if (raw == null || raw.length == 0) {
            return PhotoCheck.reject("图片内容为空，请重新上传");
        }
        /* 本地初筛：太小就别浪费一次调用。判据与 PortraitLibraryService.upload 一致（s2v 要 300~6000px），
           换装出来的成品要能直接拿去口播，所以入口就得卡同一个下限。 */
        if (width > 0 && height > 0 && (width < 300 || height < 300)) {
            return PhotoCheck.reject("图片太小（" + width + "×" + height + "），宽高至少 300px");
        }

        Encoded enc = encodeForVision(raw);
        if (enc == null) {
            return PhotoCheck.reject("图片无法识别，请换一张 jpg / png 格式的照片");
        }

        ModelProvider provider = vision.pickProvider();
        if (provider == null) {
            return PhotoCheck.unavailable("照片校验服务未配置，请联系管理员");
        }

        List<Map<String, Object>> content = new ArrayList<>();
        content.add(Map.of("type", "text", "text", "【用户上传的照片】"));
        content.add(Map.of("type", "image_url", "image_url",
                Map.of("url", "data:" + enc.mime() + ";base64," + enc.base64())));
        content.add(Map.of("type", "text", "text", INSTRUCTION));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", visionModel);
        body.put("messages", List.of(Map.of("role", "user", "content", content)));
        /* 🔴 deepseek-v4.1-flash 是**推理模型**：思考过程单独记在 reasoning_tokens 里，
           但同样消耗 completion 预算。实测一次短问答 reasoning 就吃掉 169 tokens；
           给 600 会频繁出现 finish_reason=length、content 为空 → 被误判成「校验不可用」。 */
        body.put("max_tokens", 1500);
        body.put("temperature", 0.1);
        body.put("stream", false);

        String bodyJson;
        try {
            bodyJson = om.writeValueAsString(body);
        } catch (Exception e) {
            return PhotoCheck.unavailable("照片校验失败，请重试");
        }

        String base = nz(provider.getApiUrl()).replaceAll("/+$", "")
                .replaceAll("(?i)/chat/completions$", "");
        String endpoint = base + "/chat/completions";

        PhotoCheck last = null;
        for (int attempt = 1; attempt <= ATTEMPTS; attempt++) {
            long t0 = System.currentTimeMillis();
            try {
                HttpRequest req = HttpRequest.newBuilder(URI.create(endpoint))
                        .timeout(Duration.ofSeconds(TIMEOUT_SEC))
                        .header("Content-Type", "application/json")
                        .header("Authorization", "Bearer " + nz(provider.getApiKey()))
                        .POST(HttpRequest.BodyPublishers.ofString(bodyJson, StandardCharsets.UTF_8))
                        .build();
                HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                int ms = (int) (System.currentTimeMillis() - t0);
                String text = res.body() == null ? "" : res.body();

                if (res.statusCode() < 200 || res.statusCode() >= 300) {
                    log.warn("[v308] 照片校验失败 HTTP {} ({}ms) attempt={}/{}: {}",
                            res.statusCode(), ms, attempt, ATTEMPTS, brief(text));
                    last = PhotoCheck.unavailable("照片校验暂时不可用，请稍后重试");
                    if (attempt < ATTEMPTS && retryable(res.statusCode())) {
                        continue;
                    }
                    logCall(userId, provider, endpoint, enc, res.statusCode(), text,
                            last.reason(), ms);
                    return last;
                }

                String content2 = om.readTree(text).path("choices").path(0)
                        .path("message").path("content").asText("");
                log.info("[v308] 照片校验完成 {}ms attempt={}/{} len={}",
                        ms, attempt, ATTEMPTS, content2.length());
                logCall(userId, provider, endpoint, enc, res.statusCode(), text, "", ms);
                PhotoCheck r = parse(content2);
                if (r != null) {
                    return r;
                }
                /* 解析不出来 = 没校验成功，**不能**当成通过 */
                return PhotoCheck.unavailable("照片校验结果无法识别，请重试");
            } catch (Exception e) {
                int ms = (int) (System.currentTimeMillis() - t0);
                log.warn("[v308] 照片校验异常 attempt={}/{} ({}ms): {}",
                        attempt, ATTEMPTS, ms, e.toString());
                last = PhotoCheck.unavailable("照片校验暂时不可用，请稍后重试");
                if (attempt < ATTEMPTS) {
                    continue;
                }
                logCall(userId, provider, endpoint, enc, null, null,
                        VisionClient.describeErr(e), ms);
            }
        }
        return last != null ? last : PhotoCheck.unavailable("照片校验失败，请重试");
    }

    /**
     * 解析模型返回的 JSON。
     *
     * <p>🔴 模型偶尔会把 JSON 包在 {@code ```json} 代码块里，或前后加一句「好的，以下是结果」。
     * 所以取**第一个 { 到最后一个 }** 之间的内容再解析；还失败就返回 null（上层判为「没校验成功」），
     * 绝不返回「通过」。
     */
    private PhotoCheck parse(String content) {
        if (content == null || content.isBlank()) {
            return null;
        }
        int start = content.indexOf('{');
        int end = content.lastIndexOf('}');
        if (start < 0 || end <= start) {
            return null;
        }
        try {
            JsonNode n = om.readTree(content.substring(start, end + 1));
            int faceCount = n.path("faceCount").asInt(0);
            boolean frontFace = n.path("frontFace").asBoolean(false);
            boolean sharp = n.path("sharp").asBoolean(false);
            String framing = n.path("framing").asText("NONE").toUpperCase(Locale.ROOT);
            if (!"FULL".equals(framing) && !"HALF".equals(framing)) {
                framing = faceCount > 0 ? "HALF" : "NONE";
            }
            String gender = n.path("gender").asText("unknown").toLowerCase(Locale.ROOT);
            if (!"male".equals(gender) && !"female".equals(gender)) {
                gender = "unknown";
            }

            List<Double> box = new ArrayList<>();
            JsonNode b = n.path("box");
            if (b.isArray() && b.size() >= 4) {
                for (int i = 0; i < 4; i++) {
                    /* 归一化坐标统一到 0~1000；模型偶尔给 0~1 或像素值，这里按量级兜一下 */
                    double v = b.get(i).asDouble(0);
                    if (v > 1000) {
                        v = 1000;
                    }
                    if (v < 0) {
                        v = 0;
                    }
                    box.add(v);
                }
            }
            String reason = n.path("reason").asText("").trim();

            /* —— 判定 —— 模型给了 reason 但没给出 ok，这里按同一套口径自己算，
               保证「前端看到的结论」与「后端拦不拦」是同一个来源（同一判定写两份必然漂移）。 */
            if (faceCount <= 0) {
                return PhotoCheck.reject(reason.isEmpty() ? "照片里没有检测到人" : reason);
            }
            if (faceCount > 1) {
                return new PhotoCheck(true, false, faceCount, frontFace, sharp, framing, gender, box,
                        reason.isEmpty() ? "画面里有 " + faceCount + " 个人，请只放一个人" : reason);
            }
            if (!frontFace) {
                return new PhotoCheck(true, false, 1, false, sharp, framing, gender, box,
                        reason.isEmpty() ? "请用正脸照片，侧脸或低头会换得不准" : reason);
            }
            if (!sharp) {
                return new PhotoCheck(true, false, 1, true, false, framing, gender, box,
                        reason.isEmpty() ? "照片不够清晰，请换一张或重拍" : reason);
            }
            if (box.size() == 4 && box.get(2) > 0 && box.get(2) / 1000.0 < MIN_FACE_RATIO) {
                return new PhotoCheck(true, false, 1, true, true, framing, gender, box,
                        "人脸太小，请靠近一些或换一张更大的照片");
            }
            return new PhotoCheck(true, true, 1, true, true, framing, gender, box, "");
        } catch (Exception e) {
            log.warn("[v308] 照片校验 JSON 解析失败: {}", e.toString());
            return null;
        }
    }

    /* ------------------------------------------------------------------ 送检图编码 */

    private record Encoded(byte[] bytes, String mime, String base64) {
    }

    /**
     * 生成送检副本：长边缩到 {@link #MAX_EDGE}、转 JPEG 提质。
     * 读不出像素时（如 JDK 不支持 webp）退回原图原样发送 —— 交给上游判，不在这里误拦。
     */
    private Encoded encodeForVision(byte[] raw) {
        String srcMime = sniffMime(raw);
        try {
            BufferedImage src = ImageIO.read(new ByteArrayInputStream(raw));
            if (src == null) {
                return srcMime == null ? null
                        : new Encoded(raw, srcMime, java.util.Base64.getEncoder().encodeToString(raw));
            }
            int w = src.getWidth();
            int h = src.getHeight();
            double scale = Math.min(1.0, (double) MAX_EDGE / Math.max(w, h));
            int nw = Math.max(1, (int) Math.round(w * scale));
            int nh = Math.max(1, (int) Math.round(h * scale));
            BufferedImage dst = new BufferedImage(nw, nh, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = dst.createGraphics();
            try {
                g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
                /* 透明 PNG 先铺白底，否则转 JPEG 后透明区会变成黑块，模型会误判成「人像在阴影里」 */
                g.setColor(java.awt.Color.WHITE);
                g.fillRect(0, 0, nw, nh);
                g.drawImage(src, 0, 0, nw, nh, null);
            } finally {
                g.dispose();
            }
            byte[] jpeg = writeJpeg(dst);
            if (jpeg == null || jpeg.length == 0) {
                return new Encoded(raw, srcMime == null ? "image/jpeg" : srcMime,
                        java.util.Base64.getEncoder().encodeToString(raw));
            }
            return new Encoded(jpeg, "image/jpeg", java.util.Base64.getEncoder().encodeToString(jpeg));
        } catch (Exception e) {
            log.warn("[v308] 送检图缩放失败，改发原图: {}", e.toString());
            return srcMime == null ? null
                    : new Encoded(raw, srcMime, java.util.Base64.getEncoder().encodeToString(raw));
        }
    }

    private byte[] writeJpeg(BufferedImage img) {
        try {
            Iterator<ImageWriter> it = ImageIO.getImageWritersByFormatName("jpeg");
            if (!it.hasNext()) {
                return null;
            }
            ImageWriter writer = it.next();
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            try (ImageOutputStream ios = ImageIO.createImageOutputStream(bos)) {
                writer.setOutput(ios);
                ImageWriteParam p = writer.getDefaultWriteParam();
                if (p.canWriteCompressed()) {
                    p.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
                    p.setCompressionQuality(0.88f);
                }
                writer.write(null, new IIOImage(img, null, null), p);
            } finally {
                writer.dispose();
            }
            return bos.toByteArray();
        } catch (Exception e) {
            log.warn("[v308] JPEG 编码失败: {}", e.toString());
            return null;
        }
    }

    /** 按魔数嗅探 MIME；认不出返回 null（上层据此判「无法识别」） */
    private static String sniffMime(byte[] b) {
        if (b == null || b.length < 12) {
            return null;
        }
        if ((b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8) {
            return "image/jpeg";
        }
        if ((b[0] & 0xFF) == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G') {
            return "image/png";
        }
        if (b[0] == 'R' && b[1] == 'I' && b[2] == 'F' && b[3] == 'F'
                && b[8] == 'W' && b[9] == 'E' && b[10] == 'B' && b[11] == 'P') {
            return "image/webp";
        }
        return null;
    }

    /** 只对「上游临时性故障」重试；4xx 参数错直接返回，重试只会更慢 */
    private static boolean retryable(int status) {
        return status == 402 || status == 408 || status == 425 || status == 429
                || (status >= 500 && status <= 599);
    }

    /* ------------------------------------------------------------------ 三方日志 */

    /**
     * 写 {@code third_party_call_logs}，节点名固定「形象照片校验」。
     * 🔴 base64 绝不落库（与 VisionClient.logCall 同一条铁律）：只记体积与尺寸。
     */
    private void logCall(String userId, ModelProvider provider, String endpoint, Encoded enc,
                         Integer statusCode, String respBody, String error, int durationMs) {
        try {
            Map<String, Object> params = new LinkedHashMap<>();
            params.put("model", visionModel);
            params.put("image_bytes", enc == null ? 0 : enc.bytes().length);
            params.put("image_mime", enc == null ? "" : enc.mime());
            params.put("image_frames", 1);
            params.put("instruction", "形象照片校验（单人/正脸/清晰/构图/人脸框）");

            ThirdPartyCallLog l = new ThirdPartyCallLog();
            l.setId(Secure.uuid());
            l.setUserId(userId == null ? "" : userId);
            l.setNodeName("形象照片校验");
            l.setProviderName(nz(provider.getName()));
            l.setModelCode(visionModel);
            l.setUpstreamModel(visionModel);
            l.setEndpoint(endpoint);
            l.setMethod("POST");
            String reqJson = om.writeValueAsString(params);
            l.setRequestParams(reqJson.length() > LOG_BODY_LIMIT
                    ? reqJson.substring(0, LOG_BODY_LIMIT) : reqJson);
            l.setStatusCode(statusCode);
            l.setResponseBody(respBody == null ? ""
                    : (respBody.length() > LOG_RESP_LIMIT ? respBody.substring(0, LOG_RESP_LIMIT) : respBody));
            l.setError(error == null ? "" : (error.length() > 500 ? error.substring(0, 500) : error));
            l.setTaskId("");
            l.setDurationMs(durationMs);
            l.setCreatedAt(new Date());
            l.setImageFrames(1);
            callLogMapper.insert(l);
        } catch (Exception e) {
            /* 日志失败绝不影响主流程 */
            log.error("write third_party_call_log failed (figure photo check): {}", e.getMessage(), e);
        }
    }

    private static String brief(String s) {
        if (s == null) {
            return "";
        }
        String t = s.replaceAll("\\s+", " ").trim();
        return t.length() > 400 ? t.substring(0, 400) + "…" : t;
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }
}
