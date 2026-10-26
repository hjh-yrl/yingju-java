package com.yingju.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.yingju.common.ApiException;
import com.yingju.security.LoginUser;
import com.yingju.security.UserContext;
import com.yingju.service.ProjectService;
import com.yingju.service.VideoEditService;
import com.yingju.storage.StorageService;
import com.yingju.util.Secure;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * [v222] 参考视频工作台：POST /video-timeline（取时长 + 抽帧雪碧图）、POST /video-trim（裁剪片段）。
 *
 * 为什么放在后端：裁剪需要 ffmpeg（服务端已有，成片渲染共用），浏览器端做要引入 ffmpeg.wasm（~30MB）
 * 且会吃掉用户机器内存；而抽帧雪碧图更是只有 ffmpeg 能一次生成。
 */
@Slf4j
@RestController
public class VideoEditController {

    private final ProjectService projectService;
    private final VideoEditService videoEditService;
    private final StorageService storageService;

    public VideoEditController(ProjectService projectService,
                               VideoEditService videoEditService,
                               StorageService storageService) {
        this.projectService = projectService;
        this.videoEditService = videoEditService;
        this.storageService = storageService;
    }

    /** 时间轴：返回 { duration, count, spriteUrl } */
    @PostMapping("/video-timeline")
    public Map<String, Object> timeline(@RequestBody JsonNode body) {
        requireOwned(body);
        String src = videoUrl(body);
        int count = body.path("count").asInt(12);
        VideoEditService.Timeline t = videoEditService.buildTimeline(src, count);
        /* 存储失败由统一异常处理兜底（StorageService.put 不声明受检异常，无需再包 try） */
        String path = "videos/" + Secure.uuid() + "_sprite.png";
        String spriteUrl = storageService.put(path, t.sprite(), "image/png");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("duration", t.duration());
        out.put("count", t.count());
        out.put("spriteUrl", spriteUrl);
        return out;
    }

    /** 裁剪：[start, end] 秒 → { url, duration } */
    @PostMapping("/video-trim")
    public Map<String, Object> trim(@RequestBody JsonNode body) {
        requireOwned(body);
        String src = videoUrl(body);
        double start = body.path("start").asDouble(-1);
        double end = body.path("end").asDouble(-1);
        if (start < 0 || end <= start) {
            throw ApiException.badRequest("裁剪区间不合法");
        }
        VideoEditService.Trim t = videoEditService.trim(src, start, end);
        String path = "videos/" + Secure.uuid() + "_trim.mp4";
        String url = storageService.put(path, t.mp4(), "video/mp4");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("url", url);
        out.put("duration", t.duration());
        return out;
    }

    private void requireOwned(JsonNode body) {
        LoginUser user = UserContext.get();
        if (user == null) {
            throw ApiException.authExpired();
        }
        String projectId = body.path("project_id").asText("");
        if (projectId.isBlank()) {
            throw ApiException.badRequest("缺少 project_id");
        }
        projectService.requireOwned(projectId, user);
    }

    /** 只接受 http(s)：避免把任意本地路径（file:// 等）交给 ffmpeg 读 */
    private String videoUrl(JsonNode body) {
        String url = body.path("url").asText("").trim();
        if (!url.matches("(?i)^https?://.+")) {
            throw ApiException.badRequest("视频地址不合法");
        }
        return url;
    }
}
