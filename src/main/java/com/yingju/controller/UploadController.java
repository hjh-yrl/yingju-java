package com.yingju.controller;

import com.yingju.common.ApiException;
import com.yingju.dto.Dtos;
import com.yingju.security.LoginUser;
import com.yingju.security.UserContext;
import com.yingju.service.ProjectService;
import com.yingju.storage.StorageService;
import com.yingju.util.Secure;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.util.Locale;

/**
 * POST /upload-image：图生视频参考图上传（multipart: project_id + file）。
 * 校验 jpg/png/webp ≤10MB -> 存储 assets/{uuid}_ref.png -> 返回 {url}（对齐线上）。
 * [v221] POST /upload-video：参考视频上传（官方 doc/6492/2595411 只接受 mp4 / mov）。
 * 单文件上限 60MB（官方单视频 ≤200MB，但请求体建议 ≤64MB；参考视频通常只有几秒）。
 */
@RestController
public class UploadController {

    private final ProjectService projectService;
    private final StorageService storageService;

    public UploadController(ProjectService projectService, StorageService storageService) {
        this.projectService = projectService;
        this.storageService = storageService;
    }

    @PostMapping("/upload-image")
    public Dtos.UrlResp uploadImage(@RequestParam("project_id") String projectId,
                                    @RequestParam("file") MultipartFile file) {
        LoginUser user = UserContext.get();
        if (user == null) {
            throw ApiException.authExpired();
        }
        projectService.requireOwned(projectId, user);
        String fname = (file.getOriginalFilename() == null ? "" : file.getOriginalFilename()).toLowerCase(Locale.ROOT);
        if (!fname.matches(".*\\.(jpe?g|png|webp)$")) {
            throw ApiException.badRequest("仅支持 jpg / png / webp 格式");
        }
        if (file.getSize() > 10 * 1024 * 1024) {
            throw ApiException.badRequest("文件大小超过 10MB 限制");
        }
        try {
            String path = "assets/" + Secure.uuid() + "_ref.png";
            String url = storageService.put(path, file.getBytes(), file.getContentType());
            return new Dtos.UrlResp(url);
        } catch (java.io.IOException e) {
            throw new ApiException(500, "上传失败");
        }
    }

    /** [v221] 参考视频上传：官方只认 mp4 / mov（doc/6492/2595411），≤60MB。 */
    @PostMapping("/upload-video")
    public Dtos.UrlResp uploadVideo(@RequestParam("project_id") String projectId,
                                    @RequestParam("file") MultipartFile file) {
        LoginUser user = UserContext.get();
        if (user == null) {
            throw ApiException.authExpired();
        }
        projectService.requireOwned(projectId, user);
        String fname = (file.getOriginalFilename() == null ? "" : file.getOriginalFilename()).toLowerCase(Locale.ROOT);
        if (!fname.matches(".*\\.(mp4|mov)$")) {
            throw ApiException.badRequest("参考视频仅支持 mp4 / mov 格式");
        }
        if (file.getSize() > 60L * 1024 * 1024) {
            throw ApiException.badRequest("视频大小超过 60MB 限制");
        }
        String ext = fname.endsWith(".mov") ? ".mov" : ".mp4";
        try {
            String path = "videos/" + Secure.uuid() + "_ref" + ext;
            String url = storageService.put(path, file.getBytes(), file.getContentType());
            return new Dtos.UrlResp(url);
        } catch (java.io.IOException e) {
            throw new ApiException(500, "上传失败");
        }
    }
}
