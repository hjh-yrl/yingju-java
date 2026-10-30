package com.yingju.controller;

import com.yingju.common.ApiException;
import com.yingju.dto.Dtos;
import com.yingju.entity.RenderOutput;
import com.yingju.security.LoginUser;
import com.yingju.security.UserContext;
import com.yingju.service.ShareService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/**
 * [v274] 成片分享。
 *
 * <p>路径刻意分成两组，白名单只放开一组：
 * <ul>
 *   <li>{@code /projects/{id}/share} —— 需登录（生成/查看/关闭自己的分享）；</li>
 *   <li>{@code /s/{code}}、{@code /s/{code}/download/{outputId}} —— <b>公开</b>，
 *       凭随机码访问，已加入鉴权白名单（见 WebConfig）。</li>
 * </ul>
 * 下载走服务端代理而不是直链：成片在 MinIO 里的地址跨域，前端 {@code <a download>}
 * 对跨源链接无效（浏览器会当导航打开而不是存盘），拿不到「下载」这个动作。
 */
@RestController
public class ShareController {

    private static final Logger log = LoggerFactory.getLogger(ShareController.class);

    private final ShareService shareService;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    public ShareController(ShareService shareService) {
        this.shareService = shareService;
    }

    private LoginUser user() {
        LoginUser u = UserContext.get();
        if (u == null) {
            throw ApiException.authExpired();
        }
        return u;
    }

    /* ---------------- 控制台侧 ---------------- */

    /** GET /projects/{id}/share：当前分享设置（没有分享过时 share 为 null） */
    @GetMapping("/projects/{id}/share")
    public Dtos.ShareLinkResp get(@PathVariable("id") String projectId) {
        return shareService.get(projectId, user());
    }

    /** POST /projects/{id}/share：生成（或复用）分享链接 */
    @PostMapping("/projects/{id}/share")
    public Dtos.ShareLinkDto create(@PathVariable("id") String projectId,
                                    @RequestBody(required = false) Dtos.ShareCreateReq req) {
        return shareService.create(projectId, user(), req);
    }

    /** DELETE /shares/{code}：关闭分享（旧链接立刻失效） */
    @DeleteMapping("/shares/{code}")
    public Dtos.OkResp disable(@PathVariable("code") String code) {
        return shareService.disable(code, user());
    }

    /* ---------------- 公开侧（白名单） ---------------- */

    /** GET /s/{code}：分享页数据（标题 / 项目名 / 各集成片） */
    @GetMapping("/s/{code}")
    public Dtos.SharedPageDto page(@PathVariable("code") String code) {
        return shareService.publicPage(code);
    }

    /** GET /s/{code}/download/{outputId}：下载代理（带附件头，跨域也能存盘） */
    @GetMapping("/s/{code}/download/{outputId}")
    public ResponseEntity<byte[]> download(@PathVariable("code") String code,
                                           @PathVariable("outputId") String outputId) {
        RenderOutput o = shareService.resolveDownload(code, outputId);
        String src = o.getUrl();
        try {
            HttpResponse<InputStream> resp = http.send(
                    HttpRequest.newBuilder(URI.create(src)).timeout(Duration.ofMinutes(5)).GET().build(),
                    HttpResponse.BodyHandlers.ofInputStream());
            if (resp.statusCode() / 100 != 2) {
                throw ApiException.notFound("成片文件暂不可下载（源站返回 " + resp.statusCode() + "）");
            }
            byte[] bytes;
            try (InputStream in = resp.body()) {
                bytes = in.readAllBytes();
            }
            String name = "第" + (o.getEpisodeNo() == null ? 1 : o.getEpisodeNo()) + "集.mp4";
            return ResponseEntity.ok()
                    .contentType(MediaType.parseMediaType("video/mp4"))
                    .header(HttpHeaders.CONTENT_DISPOSITION,
                            "attachment; filename=\"episode.mp4\"; filename*=UTF-8''"
                                    + java.net.URLEncoder.encode(name, StandardCharsets.UTF_8).replace("+", "%20"))
                    .header(HttpHeaders.CACHE_CONTROL, "no-store")
                    .body(bytes);
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            log.warn("[share] 下载成片失败 code={} output={} url={} err={}", code, outputId, src, e.toString());
            throw ApiException.notFound("成片文件暂不可下载");
        }
    }
}
