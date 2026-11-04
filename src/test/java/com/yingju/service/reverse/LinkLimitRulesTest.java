package com.yingju.service.reverse;

import com.sun.net.httpserver.HttpServer;
import com.yingju.common.ApiException;
import com.yingju.controller.NarrationController;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * [v286] 「100MB / 5 分钟硬规则」的边界测试。
 *
 * <p><b>为什么写这个测试</b>：这两条规则是用户要求的「死规则」，靠人肉点链接验证不了边界
 * （很难正好找一个 100MB+ 或 5:00/5:01 的抖音视频）。这里把两个判定点单独拎出来打：
 * <ul>
 *   <li>体积：本地起一个 HTTP 服务吐出 2MB，上限设 1MB → **必须抛 {@link VideoTooLargeException}**；
 *       并且要覆盖「有 Content-Length」和「chunked 无长度」两条路径（现实中抖音两种都会出现）。</li>
 *   <li>时长：反射调 {@code NarrationController.assertLinkDuration}，
 *       300000ms 放行、300001ms 必须拒绝 —— **正好卡在阈值上，改坏一个数字就红**。</li>
 * </ul>
 *
 * <p>不启 Spring、不连库、不调付费模型。
 */
class LinkLimitRulesTest {

    private HttpServer server;

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    /** 起本地 HTTP 服务吐 {@code bytes} 个字节；{@code declaredLength=true} 时带 Content-Length */
    private String serve(byte[] data, boolean declaredLength) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v.mp4", ex -> {
            /* 0 表示 chunked（不发 Content-Length），正是「响应头没长度」那条分支 */
            ex.sendResponseHeaders(200, declaredLength ? data.length : 0);
            try (OutputStream out = ex.getResponseBody()) {
                out.write(data);
            }
        });
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/v.mp4";
    }

    private DouyinLinkResolver resolver(Path workDir) {
        /* detailClient 传 null：download 不使用它，只有 resolve 才用 */
        return new DouyinLinkResolver("", 20_000, 150_000, workDir.toString(), false, null);
    }

    private DouyinLinkResolver.Resolved resolved(String url) {
        return new DouyinLinkResolver.Resolved("test-aweme", "t", "a", 1000L, url, null, null);
    }

    @Test
    void sizeCapRejectsWhenContentLengthDeclared() throws Exception {
        byte[] data = new byte[2 * 1024 * 1024];          // 2MB
        Path workDir = Files.createTempDirectory("yingju-limit-a-");
        DouyinLinkResolver r = resolver(workDir);

        VideoTooLargeException e = assertThrows(VideoTooLargeException.class,
                () -> r.download(resolved(serve(data, true)), 1));   // 上限 1MB

        assertTrue(e.getMessage().contains("超过 1MB 上限"), "报错要带上限值，实际：" + e.getMessage());
        /* 声明的长度就超限 → 一个字节都不该落盘（workDir 里不能有残留） */
        try (var files = Files.list(workDir)) {
            assertEquals(0, files.count(), "声明超限时不应落盘临时文件");
        }
    }

    @Test
    void sizeCapRejectsDuringStreamWhenNoContentLength() throws Exception {
        byte[] data = new byte[2 * 1024 * 1024];
        Path workDir = Files.createTempDirectory("yingju-limit-b-");
        DouyinLinkResolver r = resolver(workDir);

        VideoTooLargeException e = assertThrows(VideoTooLargeException.class,
                () -> r.download(resolved(serve(data, false)), 1));

        assertTrue(e.getMessage().contains("下载已中断"), "chunked 超限要提示已中断，实际：" + e.getMessage());
        try (var files = Files.list(workDir)) {
            assertEquals(0, files.count(), "中断后必须删掉半截文件");
        }
    }

    /** 阈值边界：5:00 放行、5:01 拒绝（改坏 MAGIC 数字这里就红） */
    @Test
    void durationRuleBoundary() throws Exception {
        Method m = NarrationController.class.getDeclaredMethod("assertLinkDuration", long.class);
        m.setAccessible(true);

        m.invoke(null, 300_000L);                       // 正好 5:00 —— 不抛

        var ex = assertThrows(Exception.class, () -> m.invoke(null, 300_001L));  // 5:00.001
        Throwable cause = ex.getCause() == null ? ex : ex.getCause();
        assertTrue(cause instanceof ApiException, "应抛 ApiException，实际：" + cause);
        assertTrue(cause.getMessage().contains("5 分钟上限"), "文案要说明上限，实际：" + cause.getMessage());
    }

    @Test
    void durationTextIsHumanReadable() throws Exception {
        Method m = NarrationController.class.getDeclaredMethod("humanDuration", long.class);
        m.setAccessible(true);
        assertEquals("6 分 12 秒", m.invoke(null, 372_000L));
        assertEquals("5 分钟", m.invoke(null, 300_000L));
        assertEquals("45 秒", m.invoke(null, 45_000L));
    }
}
