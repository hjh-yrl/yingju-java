package com.yingju.service.reverse;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * [v281] 抖音解析冒烟测试：用真实分享链接验证「详情接口优先 + chrome 降级」这条链路。
 *
 * <p><b>为什么写成不启 Spring 的普通测试：</b>手动 {@code new} 两个类，不拉 Spring 上下文 →
 * 不连 MySQL、不跑 Flyway、不调任何计费模型，秒级完成，也不产生任何业务数据。
 * {@code /video-reverse/preview} 那条真实入口会调 qwen3.8-max 拆剧本（按次计费），
 * 不能拿来「看看通不通」。
 *
 * <p><b>断言重点不是「能解析」，而是「走的是 api 不是 chrome」</b>：
 * {@code source} 必须是 {@code api}，且耗时远小于 chrome 路径。
 * 否则就是悄悄降级了还自我感觉良好 —— 这条断言能 FAIL，不是摆设。
 */
class DouyinResolverSmokeTest {

    /**
     * 真实分享文案（含干扰中文 + 短链），原文照抄用户粘贴的内容，
     * 不做「只留链接」的清洗 —— 顺带验证 extractUrl 的兜底正则。
     */
    private static final String SHARE_TEXT =
            "6.61 Z@z.TY kCu:/ :8pm 01/12 不到80，多亏骨架了！ # 给陌生人拍照 "
                    + "# 挑战拍摄100位漂亮女生 # 三亚旅游  https://v.douyin.com/mSARXE6ym4U/ "
                    + "复制此链接，打开Dou音搜索，直接观看视频！";

    @Test
    void resolveRealShareLinkViaDetailApi() throws Exception {
        DouyinDetailClient client = new DouyinDetailClient(15_000, false);
        DouyinLinkResolver resolver = new DouyinLinkResolver(
                "",        // chrome-bin 留空走自动探测；接口命中就不会用到 Chrome
                6_000,     // virtual-time-budget-ms，只在降级时才生效
                150_000,   // wait-timeout-ms，同上
                "",        // work-dir 留空用系统临时目录
                true,      // detail-api-enabled
                client);

        long t0 = System.nanoTime();
        DouyinLinkResolver.Resolved r = resolver.resolve(SHARE_TEXT);
        long resolveMs = (System.nanoTime() - t0) / 1_000_000;

        System.out.println("[SMOKE] ===== 解析结果 =====");
        System.out.println("[SMOKE] source      = " + r.source());
        System.out.println("[SMOKE] type        = " + r.type());
        System.out.println("[SMOKE] awemeId     = " + r.awemeId());
        System.out.println("[SMOKE] title       = " + r.title());
        System.out.println("[SMOKE] author      = " + r.author());
        System.out.println("[SMOKE] durationMs  = " + r.durationMs());
        System.out.println("[SMOKE] cover       = " + abbreviate(r.coverUrl()));
        System.out.println("[SMOKE] music       = " + r.musicTitle());
        System.out.println("[SMOKE] videoUrl    = " + abbreviate(r.videoUrl()));
        System.out.println("[SMOKE] backupUrls  = " + r.backupUrls().size());
        System.out.println("[SMOKE] images      = " + r.images().size());
        System.out.println("[SMOKE] 解析耗时    = " + resolveMs + "ms");

        /* 关键断言：必须走详情接口。若这里变成 chrome，说明接口挂了在悄悄降级 */
        assertEquals("api", r.source(), "没有走免 Cookie 详情接口，而是降级到了 chrome（说明接口不可用）");
        assertEquals("video", r.type());
        assertNotNull(r.videoUrl(), "视频直链为空");
        assertTrue(r.videoUrl().startsWith("https://"), "直链未升级为 https：" + r.videoUrl());
        assertTrue(r.hasMedia());
        assertEquals("7700993506111178867", r.awemeId(), "作品 ID 不匹配");
        assertNotNull(r.title(), "标题为空");
        assertTrue(r.title().contains("骨架"), "标题不是该作品：" + r.title());
        assertEquals(80534L, r.durationMs(), "时长对不上（期望 80534ms）");
        assertTrue(r.backupUrls().size() >= 1, "没有备选直链");
        /* chrome 路径云端实测 53s+，给 10s 上限：超过了就说明不是接口在干活 */
        assertTrue(resolveMs < 10_000, "解析耗时 " + resolveMs + "ms，超过 10s，基本可判定走了 chrome");

        /* 直链必须真能下 —— 只验证解析不算完，签名直链 403 是常见坑 */
        Path f = null;
        try {
            long d0 = System.nanoTime();
            f = resolver.download(r, 200);
            long dlMs = (System.nanoTime() - d0) / 1_000_000;
            long size = Files.size(f);
            System.out.println("[SMOKE] 下载耗时    = " + dlMs + "ms, 大小=" + size + " bytes ("
                    + (size / 1048576) + "MB)");
            assertTrue(size > 1_000_000, "下载文件过小：" + size + " bytes");
        } finally {
            /* 临时文件必删：workDir 是常驻目录，不删会越积越多 */
            if (f != null) {
                Files.deleteIfExists(f);
            }
        }
    }

    private static String abbreviate(String s) {
        if (s == null) {
            return "null";
        }
        return s.length() <= 90 ? s : s.substring(0, 90) + "…";
    }
}
