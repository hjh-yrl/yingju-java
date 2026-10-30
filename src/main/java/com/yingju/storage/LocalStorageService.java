package com.yingju.storage;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Base64;
import java.util.Locale;

/**
 * 本地磁盘存储实现（开发联调用）：写 ./uploads/{path}，经 WebConfig /files/** 静态映射暴露。
 * [v120] 由 DynamicStorageService 按 DB 配置路由（type=local）；本类自身不再条件激活。
 */
@Slf4j
@Component
public class LocalStorageService implements StorageService {

    private final Path baseDir;
    private final String publicBase;

    public LocalStorageService(@Value("${yingju.storage.local-dir:./uploads}") String localDir,
                               @Value("${yingju.storage.public-base:http://localhost:8080/files}") String publicBase) {
        this.baseDir = Path.of(localDir).toAbsolutePath().normalize();
        this.publicBase = publicBase.endsWith("/") ? publicBase.substring(0, publicBase.length() - 1) : publicBase;
    }

    @Override
    public String put(String path, byte[] data, String contentType) {
        Path target = baseDir.resolve(path).normalize();
        if (!target.startsWith(baseDir)) {
            throw new IllegalArgumentException("非法存储路径: " + path);
        }
        try {
            Files.createDirectories(target.getParent());
            Files.write(target, data);
            return publicUrl(path);
        } catch (IOException e) {
            log.error("本地文件写入失败 path={}", path, e);
            throw new RuntimeException("存储服务异常", e);
        }
    }

    /**
     * [v282] 流式写入（成片等大文件走这里，避免整块 byte[] 进堆）。
     * 🔴 REPLACE_EXISTING 必须显式加：{@link Files#copy} 默认「目标已存在即抛 FileAlreadyExistsException」，
     * 而上面 put() 用的 {@link Files#write} 默认是覆盖——漏这个参数等于悄悄改变同名文件上传的语义。
     */
    @Override
    public String putStream(String path, InputStream in, long size, String contentType) {
        Path target = baseDir.resolve(path).normalize();
        if (!target.startsWith(baseDir)) {
            throw new IllegalArgumentException("非法存储路径: " + path);
        }
        try {
            Files.createDirectories(target.getParent());
            Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
            return publicUrl(path);
        } catch (IOException e) {
            log.error("本地文件写入失败 path={}", path, e);
            throw new RuntimeException("存储服务异常", e);
        }
    }

    @Override
    public String publicUrl(String path) {
        return publicBase + "/" + path;
    }

    /** [v114] 删除本存储对象：URL 必须是本存储域（publicBase 前缀）才能删除本地文件，否则返回 false */
    @Override
    public boolean delete(String url) {
        if (url == null || !url.startsWith(publicBase + "/")) {
            return false;
        }
        String rel = url.substring((publicBase + "/").length());
        Path target = baseDir.resolve(rel).normalize();
        if (!target.startsWith(baseDir)) {
            log.warn("delete 非法本地路径 url={}", url);
            return false;
        }
        try {
            return Files.deleteIfExists(target);
        } catch (IOException e) {
            log.warn("delete 删除本地文件失败 url={} err={}", url, e.toString());
            return false;
        }
    }

    @Override
    public String toUpstreamImage(String url) {
        if (url == null || url.isBlank()) {
            return url;
        }
        String u = url.trim();
        // 已 base64 内联（data:image/...;base64,）或非本存储的公网地址 → 原样直通
        if (u.startsWith("data:image/") || !u.startsWith(publicBase + "/")) {
            return u;
        }
        // 本存储本地 URL：解析相对路径 -> 读文件 -> base64 data URI（云端无法访问 localhost，须内联）
        String rel = u.substring((publicBase + "/").length());
        Path target = baseDir.resolve(rel).normalize();
        if (!target.startsWith(baseDir)) {
            log.warn("toUpstreamImage 非法本地路径 url={}", u);
            return u;
        }
        try {
            byte[] data = Files.readAllBytes(target);
            String mime = probeMime(rel);
            return "data:" + mime + ";base64," + Base64.getEncoder().encodeToString(data);
        } catch (IOException e) {
            log.warn("toUpstreamImage 读本地文件失败 url={} err={}", u, e.toString());
            return u; // 回退原 URL，由上游报错兜底
        }
    }

    /** [v135c] 将历史存储的 URL 重写为当前 publicBase。
     * 从 URL 中提取 "files/" 之后的相对路径，用当前 publicBase 重建。非本存储 URL 原样返回。 */
    @Override
    public String rewriteUrl(String url) {
        if (url == null || url.isBlank() || url.startsWith("data:")) return url;
        if (url.startsWith(publicBase + "/")) return url;
        int idx = url.indexOf("/files/");
        if (idx >= 0) {
            String rel = url.substring(idx + 7); // skip "/files/"
            return publicBase + "/" + rel;
        }
        return url;
    }

    /** 按扩展名探测 MIME（默认 image/png；上传路径固定 _ref.png）
     *  [v218] 补音频类型：年龄音色（`assets/voice/*.mp3|wav`）在同一条 toUpstreamImage 通道上
     *  做 base64 内联，扩展名探不到会退成 image/png → 上游按图片解析音频字节直接报错。 */
    private static String probeMime(String path) {
        String lower = path.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) {
            return "image/jpeg";
        }
        if (lower.endsWith(".webp")) {
            return "image/webp";
        }
        if (lower.endsWith(".gif")) {
            return "image/gif";
        }
        /* [v218] 音频（火山方舟 reference_audio 只认 wav/mp3；其余为兼容历史上传） */
        if (lower.endsWith(".mp3")) {
            return "audio/mpeg";
        }
        if (lower.endsWith(".wav")) {
            return "audio/wav";
        }
        if (lower.endsWith(".m4a") || lower.endsWith(".aac")) {
            return "audio/mp4";
        }
        if (lower.endsWith(".ogg")) {
            return "audio/ogg";
        }
        return "image/png";
    }
}
