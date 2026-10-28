package com.yingju.service;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * [v274] 剧本切分回归测试。
 *
 * <p>守的是这个坑：剧本常见写法 `△ [中景] 胡帕把彩票摊在柜台上…`，
 * 解析器先按方括号切开得到 `[中景] 胡帕把…`，若「中景」不在动作词表里，
 * 就会被当成**角色名** → 整行动作描述被判成对白。后果是连锁的：
 * 句数虚高 → 分镜数虚高 → 时长估算把动作描写也读出来 → 分镜对白混进动作描写。
 *
 * <p>实测那一集的真实情况：四幕 66 行里只有 36 行是真对白，30 行是 △ 动作。
 */
class ScriptClassifyTest {

    /* 全部依赖都只被「生成」类方法用到，切分是纯函数，传 null 安全 */
    private final ShotLensService svc = new ShotLensService(null, null, null, null, null, null, null);

    /** 第 1 幕原文：15 行，其中 9 行真对白、6 行 △ 动作（含 [特写] 微信弹出… 这类带冒号的动作行） */
    private static final String SCENE1 = """
            △ [中景] 胡帕把皱彩票摊在福利彩票店玻璃柜上，指尖压着边角。老板用圆珠笔点开奖栏，一号一号划。
            彩票店老板：蓝球07，红球03、12、18、22、29、31……小伙子，自己再对一遍。
            胡帕：03、12、18、22、29、31，蓝球07。全中。
            △ [特写] 胡帕拇指搓彩票二维码，纸边被汗浸软，露出手机壳夹层。
            彩票店老板：头奖一注。税后八百七十二万四千。你要晕，我先打120。
            胡帕：别打，我清醒。老板，这事先别往外说。
            △ [近景] 胡帕把彩票塞进手机壳夹层，点开苏薇微信，按住语音，声音压低。
            胡帕：薇薇，今天我去接你下班。有个天大的好事，见了面说。
            △ [特写] 微信弹出苏薇的文字：别来公司，我在国贸谈事。
            胡帕：谈事？那我更得去。
            △ [中景] 胡帕转身出门，撞到门框又退回来，抓起柜台找零，一枚硬币滚到地上。他没捡，冲老板摆手。
            胡帕：老板，硬币算我请你喝水。
            彩票店老板：中了大奖还抠这一块？
            胡帕：习惯了。四年了，她总说我抠。今天开始不抠了。
            △ [近景] 出门前他又看手机，苏薇没再回。他脸上的笑还挂着，拇指把屏幕亮度按暗。
            """;

    @Test
    void scene1_onlyRealDialogueCounted() {
        List<ShotLensService.ScriptUnit> units = svc.scriptUnits(SCENE1);
        assertEquals(9, units.size(),
                "15 行里应只识别出 9 句真对白；若返回 15 说明 △ [景别] 动作行又被当成角色台词");
    }

    @Test
    void actionPara_withColon_isStillAction() {
        /* △ 声明了这是画面描述，哪怕里面带冒号也不是台词。
           这条不认的话，「△ [特写] 微信弹出苏薇的文字：别来国贸」会被 speakerColon 判成对白。 */
        List<ShotLensService.ScriptUnit> units = svc.scriptUnits("△ [特写] 微信弹出苏薇的文字：别来公司，我在国贸谈事。\n");
        assertEquals(0, units.size(), "△ 段里的冒号不代表台词");
    }

    @Test
    void inlineDialogueInsideActionPara_stillCounted() {
        /* 内联格式：画面描述和台词写在同一行，台词用【角色】标记 → 不能丢 */
        List<ShotLensService.ScriptUnit> units = svc.scriptUnits("△ 林深推开门。【林深】执行归零。\n");
        assertEquals(1, units.size(), "△ 段里的【角色】内联台词必须保留");
    }

    @Test
    void plainSpeakerLine_stillDialogue() {
        assertEquals(1, svc.scriptUnits("胡帕：我清醒。\n").size(), "普通「角色：台词」不能被误伤");
    }

    @Test
    void narration_stillCounted() {
        assertEquals(1, svc.scriptUnits("【旁白】2147 年深夜。\n").size(), "旁白不能被误伤");
    }

    @Test
    void bracketAsSpeaker_stillDialogue() {
        /* 【角色】格式与方括号是同一分支，加动作词表后不能把真角色名也吃进去 */
        assertEquals(1, svc.scriptUnits("【林深】执行归零。\n").size(), "【角色】格式不能被误伤");
    }
}
