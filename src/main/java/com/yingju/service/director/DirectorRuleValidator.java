package com.yingju.service.director;

import com.yingju.entity.ShotLens;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * [v154 导演表 v1] 硬规则校验器 —— 取代 {@code ShotLensService.normalizeShotSizes}。
 *
 * <p>设计口径（来自 {@code output/导演表与提示词编译层设计方案.md} 第 3 节）：
 * <ul>
 *   <li><b>自动修（autoFix）</b>：不调 LLM，直接改字段 → 零成本零延迟，覆盖机械违规；</li>
 *   <li><b>回炉（needRegen）</b>：不是「值不对」而是「没拍明白」，须带原因重生成该镜。</li>
 * </ul>
 *
 * <p>本类**纯函数、无 IO、无 Spring 依赖**，方便回归测试。所有 autoFix 规则就地修改传入的
 * {@link ShotLens} 列表；needRegen 规则只产出 {@link Violation} 供调用方重生成。
 *
 * <p>⚠️ 顺序铁律：本校验器**不碰 durationSec**。调用方须在其之后才执行时长归一化
 * （{@code ensureCoverage → DirectorRuleValidator → normalizeDurations}）。
 */
public final class DirectorRuleValidator {

    private DirectorRuleValidator() {
    }

    /** 违规项。{@code autoFixed=true} 表示已就地修好；false 表示需回炉重生成。 */
    public record Violation(int ruleNo, int lensIndex, String lensTitle, String reason, boolean autoFixed) {
    }

    /** 校验上下文。 */
    public record Ctx(boolean firstShotOfScene, List<String> expectedDialogues) {
        public static Ctx of(boolean firstShotOfScene) {
            return new Ctx(firstShotOfScene, null);
        }
    }

    /** 校验结果：autoFixed 仅供日志，needRegen 需调用方重生成。 */
    public record Result(List<Violation> autoFixed, List<Violation> needRegen) {
    }

    /** 特写配额口径 = 镜头数 / 6（与 v148 prompt 约束一致）。 */
    private static final int CLOSE_UP_DIVISOR = 6;

    /* ================= 入口 ================= */

    public static Result validate(List<ShotLens> lenses, Ctx ctx) {
        List<Violation> fixed = new ArrayList<>();
        List<Violation> regen = new ArrayList<>();
        if (lenses == null || lenses.isEmpty()) {
            return new Result(fixed, regen);
        }
        Ctx c = ctx == null ? Ctx.of(false) : ctx;

        r01CloseUpQuota(lenses, fixed);
        r02ShotSizeRun(lenses, fixed);
        r03MovementRun(lenses, fixed);
        r04PushPullChain(lenses, fixed);
        r05AxisLock(lenses, regen);
        r06AxisJump(lenses, regen);
        r07EstablishingShot(lenses, c.firstShotOfScene(), fixed);
        r08ClimaxNeedsCloseUp(lenses, regen);
        r09ClimaxMovement(lenses, fixed);
        r10DialogueCoverage(lenses, c.expectedDialogues(), regen);
        r11DialogueDedupe(lenses, fixed);
        r12BeatVariety(lenses, c.firstShotOfScene(), regen);

        /* ⚠️ 去重口径：只在「同一镜 + 同一规则」同时命中 autoFix 与回炉时才去重。
           早期实现按「镜头序号」去重，结果 镜3 被 R01（特写超额）自动修好后，同一镜的
           R05（两人对话未锁轴）也被一并抹掉——景别修复根本解决不了轴线问题，属漏判。 */
        Set<String> fixedKeys = new LinkedHashSet<>();
        for (Violation v : fixed) {
            fixedKeys.add(v.ruleNo() + "@" + v.lensIndex());
        }
        if (!fixedKeys.isEmpty()) {
            regen.removeIf(v -> fixedKeys.contains(v.ruleNo() + "@" + v.lensIndex()));
        }
        return new Result(fixed, regen);
    }

    /* ================= 二次校验（回炉后） ================= */

    /**
     * [v154] 回炉是**整镜替换**，可能把已 autoFix 的字段（如景别）改回违规值；
     * 另外第一轮因去重规则也可能漏掉部分自动修。
     *
     * <p>因此回炉完成后须再跑一次校验，但**只应用自动修、不再触发回炉**——
     * 否则会形成「回炉 → 违规 → 回炉」的无限循环与重复计费。
     *
     * @return 本轮新修好的违规（供日志）
     */
    public static List<Violation> revalidateAndFix(List<ShotLens> lenses, Ctx ctx) {
        Result r = validate(lenses, ctx);
        return r.autoFixed();
    }

    /* ================= R01 特写配额（自动修） ================= */

    /**
     * 特写 + 大特写总数 > count/6 → 超出的降级为「近景」。
     * <p>v148 背景：实测整项目 90 镜里特写 + 大特写 18 个、加近景 17 个占 39%，
     * 用户反馈「多了很多无意义的特写」。
     */
    private static void r01CloseUpQuota(List<ShotLens> ls, List<Violation> vs) {
        if (ls.size() <= 1) {
            return;
        }
        int allow = ls.size() / CLOSE_UP_DIVISOR;
        int kept = 0;
        for (int i = 0; i < ls.size(); i++) {
            ShotLens d = ls.get(i);
            if (!isCloseUp(d.getShotSize())) {
                continue;
            }
            if (kept < allow) {
                kept++;
            } else {
                d.setShotSize("近景");
                vs.add(new Violation(1, i, d.getTitle(), "特写超额（配额 " + allow + "/" + ls.size() + "），已降级为近景", true));
            }
        }
    }

    /* ================= R02 景别不连二（自动修） ================= */

    /**
     * 连续两镜同景别 → 后一个改为「中近景」或「中景」打破重复。
     * <p>⚠️ 方案文档写的是「连续 3 镜」，此处**从紧取 2 镜**：v148 的 {@code normalizeShotSizes}
     * 就是 2 镜口径且用户已接受，放宽到 3 会重新出现成对的同景别镜头（回归）。
     */
    private static void r02ShotSizeRun(List<ShotLens> ls, List<Violation> vs) {
        for (int i = 1; i < ls.size(); i++) {
            String prev = nz(ls.get(i - 1).getShotSize()).trim();
            String cur = nz(ls.get(i).getShotSize()).trim();
            if (!cur.isEmpty() && cur.equals(prev)) {
                String alt = "中景".equals(cur) ? "中近景" : "中景";
                ls.get(i).setShotSize(alt);
                vs.add(new Violation(2, i, ls.get(i).getTitle(),
                        "与前镜同为「" + cur + "」，已改为「" + alt + "」", true));
            }
        }
    }

    /* ================= R03 运镜不连二（自动修） ================= */

    /** 连续两镜同运镜（「固定」除外，固定连用是常态）→ 后一个改为「固定」。 */
    private static void r03MovementRun(List<ShotLens> ls, List<Violation> vs) {
        for (int i = 1; i < ls.size(); i++) {
            String prev = nz(ls.get(i - 1).getCameraMovement()).trim();
            String cur = nz(ls.get(i).getCameraMovement()).trim();
            if (cur.isEmpty() || "固定".equals(cur)) {
                continue;
            }
            if (cur.equals(prev)) {
                ls.get(i).setCameraMovement("固定");
                vs.add(new Violation(3, i, ls.get(i).getTitle(),
                        "与前镜同为「" + cur + "」运镜，已改为固定", true));
            }
        }
    }

    /* ================= R04 禁连续推拉（自动修） ================= */

    /** 「推」后紧跟「推/拉」、「拉」后紧跟「拉/推」→ 第 2 镜改「固定」（运动轴连推会晕）。 */
    private static void r04PushPullChain(List<ShotLens> ls, List<Violation> vs) {
        for (int i = 1; i < ls.size(); i++) {
            String prev = nz(ls.get(i - 1).getCameraMovement()).trim();
            String cur = nz(ls.get(i).getCameraMovement()).trim();
            boolean chain = ("推".equals(prev) && ("推".equals(cur) || "拉".equals(cur)))
                    || ("拉".equals(prev) && ("拉".equals(cur) || "推".equals(cur)));
            if (chain) {
                ls.get(i).setCameraMovement("固定");
                vs.add(new Violation(4, i, ls.get(i).getTitle(),
                        "承接前镜「" + prev + "」再「" + cur + "」属连续推拉，已改为固定", true));
            }
        }
    }

    /* ================= R05 正反打锁轴（回炉） ================= */

    /**
     * 相邻两镜**都有台词**且轴线均有效时，轴线应相反（LR ↔ RL）才是正反打。
     * <p>同轴 = 两人对话没做正反打，机位没换边 → 视觉上「对着同一边拍」。
     * <p>若任一镜轴线为「-」则跳过（数据缺失不惩罚，避免误报）。
     */
    private static void r05AxisLock(List<ShotLens> ls, List<Violation> vs) {
        for (int i = 1; i < ls.size(); i++) {
            ShotLens a = ls.get(i - 1);
            ShotLens b = ls.get(i);
            if (!hasDialogue(a) || !hasDialogue(b)) {
                continue;
            }
            String ax = nz(a.getAxis()).trim();
            String bx = nz(b.getAxis()).trim();
            if (ax.isEmpty() || bx.isEmpty() || "-".equals(ax) || "-".equals(bx)) {
                continue;
            }
            if (ax.equals(bx)) {
                vs.add(new Violation(5, i, b.getTitle(),
                        "与前一镜同为轴线 " + ax + "，两人对话未换边（未做正反打），请改为 " + opposite(ax), false));
            }
        }
    }

    /* ================= R06 禁跳轴（回炉） ================= */

    /**
     * 连续对话段（≥3 镜且轴线全部有效）内轴线必须严格交替，不得连续或断裂。
     * <p>出现「LR, -, RL」这类断裂 = 跳轴；出现「LR, LR」由 R05 拦截。此处只处理断裂，
     * 避免与 R05 重复报同一镜。
     */
    private static void r06AxisJump(List<ShotLens> ls, List<Violation> vs) {
        int i = 0;
        while (i < ls.size()) {
            /* 收集一段连续「有台词且轴线有效」的镜头 */
            int j = i;
            while (j < ls.size() && hasDialogue(ls.get(j)) && validAxis(ls.get(j))) {
                j++;
            }
            int len = j - i;
            if (len >= 3) {
                for (int k = 1; k < len; k++) {
                    ShotLens a = ls.get(i + k - 1);
                    ShotLens b = ls.get(i + k);
                    if (nz(a.getAxis()).trim().equals(nz(b.getAxis()).trim())) {
                        vs.add(new Violation(6, i + k, b.getTitle(),
                                "对话段内轴线未交替（与前一镜同为 " + nz(b.getAxis()).trim() + "），判定跳轴", false));
                    }
                }
            }
            /* 跳过本段的结尾镜（可能是「无台词」或「-」）再续扫 */
            i = Math.max(j, i + 1);
        }
    }

    /* ================= R07 幕首建立镜头（自动修） ================= */

    /** 幕内第 1 个分镜的首镜应 ≥「全景」（建立空间）；比全景更近则升为「全景」。 */
    private static void r07EstablishingShot(List<ShotLens> ls, boolean firstShotOfScene, List<Violation> vs) {
        if (!firstShotOfScene || ls.isEmpty()) {
            return;
        }
        ShotLens head = ls.get(0);
        String size = nz(head.getShotSize()).trim();
        if (DirectorDict.closerThan(size, "全景")) {
            head.setShotSize("全景");
            vs.add(new Violation(7, 0, head.getTitle(),
                    "幕首建立镜头原为「" + size + "」过近，已升为全景", true));
        }
    }

    /* ================= R08 爆发必近景（回炉） ================= */

    /** beat=爆发 却是大远景/远景/全景 → 情绪顶不上去，回炉。 */
    private static void r08ClimaxNeedsCloseUp(List<ShotLens> ls, List<Violation> vs) {
        for (int i = 0; i < ls.size(); i++) {
            ShotLens d = ls.get(i);
            if (!"爆发".equals(nz(d.getBeat()).trim())) {
                continue;
            }
            String size = nz(d.getShotSize()).trim();
            if ("大远景".equals(size) || "远景".equals(size) || "全景".equals(size)) {
                vs.add(new Violation(8, i, d.getTitle(),
                        "beat=爆发 但景别为「" + size + "」，情绪顶不上去，请改为近景/特写", false));
            }
        }
    }

    /* ================= R09 爆发运镜限制（自动修） ================= */

    /** beat=爆发 时禁用「升降/环绕」这类缓调运镜 → 改「手持」（爆发的力量感）。 */
    private static void r09ClimaxMovement(List<ShotLens> ls, List<Violation> vs) {
        for (int i = 0; i < ls.size(); i++) {
            ShotLens d = ls.get(i);
            if (!"爆发".equals(nz(d.getBeat()).trim())) {
                continue;
            }
            String mv = nz(d.getCameraMovement()).trim();
            if ("升降".equals(mv) || "环绕".equals(mv)) {
                d.setCameraMovement("手持");
                vs.add(new Violation(9, i, d.getTitle(),
                        "beat=爆发 不宜用「" + mv + "」，已改为手持", true));
            }
        }
    }

    /* ================= R10 台词零丢失（回炉） ================= */

    /** 该分镜剧本片段里的每条台词/旁白都必须分派到某镜，缺一条即回炉。 */
    private static void r10DialogueCoverage(List<ShotLens> ls, List<String> expected, List<Violation> vs) {
        if (expected == null || expected.isEmpty()) {
            return;
        }
        Set<String> have = new LinkedHashSet<>();
        for (ShotLens d : ls) {
            for (String line : nz(d.getOriginalDialogue()).split("\\r?\\n")) {
                String k = normLine(line);
                if (!k.isEmpty()) {
                    have.add(k);
                }
            }
        }
        for (String e : expected) {
            String k = normLine(e);
            if (k.isEmpty() || have.contains(k)) {
                continue;
            }
            /* 命中不到就找包含关系的（LLM 可能把旁白前缀写法略作变化） */
            boolean fuzzy = false;
            for (String h : have) {
                if (h.contains(k) || k.contains(h)) {
                    fuzzy = true;
                    break;
                }
            }
            if (!fuzzy) {
                vs.add(new Violation(10, -1, "(本分镜)", "剧本台词未分派到任何镜头：" + clip(e, 24), false));
            }
        }
    }

    /* ================= R11 台词不重复（自动修） ================= */

    /** 同一条台词只能落在一个镜头；重复的从后续镜剔掉（= v148 dedupeDialogue）。 */
    private static void r11DialogueDedupe(List<ShotLens> ls, List<Violation> vs) {
        if (ls.size() <= 1) {
            return;
        }
        Set<String> seen = new LinkedHashSet<>();
        for (int i = 0; i < ls.size(); i++) {
            ShotLens d = ls.get(i);
            String dlg = nz(d.getOriginalDialogue());
            if (dlg.isBlank()) {
                continue;
            }
            StringBuilder keep = new StringBuilder();
            boolean dropped = false;
            for (String line : dlg.split("\\r?\\n")) {
                String t = line.trim();
                String key = normLine(t);
                if (key.isEmpty()) {
                    continue;
                }
                if (!seen.add(key)) {
                    dropped = true;
                    continue;
                }
                if (keep.length() > 0) {
                    keep.append('\n');
                }
                keep.append(t);
            }
            if (dropped) {
                d.setOriginalDialogue(keep.toString());
                vs.add(new Violation(11, i, d.getTitle(), "存在重复台词，已剔除重复行", true));
            }
        }
    }

    /* ================= R12 节拍变化（回炉，P0 降级版） ================= */

    /**
     * 分镜内节拍全为「铺垫/回落」（无 推进/冲突/爆发）→ 叙事平铺，回炉中间镜。
     * <p>⚠️ 方案文档原文是「整幕节拍无冲突/爆发 → 整幕重生成」。P0 只做**分镜级降级版**
     * （代价可控、不引入整幕重生成链路）；整幕级留到 P1。仅在**首分镜或末分镜**检查，
     * 避免每生成一个分镜都触发回炉造成无谓消耗。
     */
    private static void r12BeatVariety(List<ShotLens> ls, boolean firstShotOfScene, List<Violation> vs) {
        if (ls.size() < 2) {
            return;
        }
        boolean anyBeat = false;
        boolean peak = false;
        for (ShotLens d : ls) {
            String b = nz(d.getBeat()).trim();
            if (!b.isEmpty()) {
                anyBeat = true;
            }
            if ("推进".equals(b) || "冲突".equals(b) || "爆发".equals(b)) {
                peak = true;
            }
        }
        /* 一点节拍都没有 = LLM 没按新字段填，属结构问题，交由 P0-2 归一化兜底后再观测，不在此报违规 */
        if (!anyBeat || peak) {
            return;
        }
        int mid = ls.size() / 2;
        vs.add(new Violation(12, mid, ls.get(mid).getTitle(),
                "本分镜节拍全为铺垫/回落，缺少推进或冲突，叙事平铺，请加入一个情绪推进点", false));
    }

    /* ================= 小工具 ================= */

    private static boolean isCloseUp(String size) {
        String s = nz(size).trim();
        return "特写".equals(s) || "大特写".equals(s);
    }

    private static boolean hasDialogue(ShotLens d) {
        return !nz(d.getOriginalDialogue()).isBlank();
    }

    private static boolean validAxis(ShotLens d) {
        String a = nz(d.getAxis()).trim();
        return "LR".equals(a) || "RL".equals(a);
    }

    /** LR ↔ RL；其余原样返回。 */
    private static String opposite(String axis) {
        if ("LR".equals(axis)) {
            return "RL";
        }
        if ("RL".equals(axis)) {
            return "LR";
        }
        return axis;
    }

    /** 台词行归一化：去标记前缀、去空白与常见标点，用于「同一句」判定。 */
    public static String normLine(String s) {
        String t = nz(s).trim();
        /* 剥 【旁白】【角色名】 等前缀（含旁白前缀「（旁白）」） */
        while (true) {
            if (t.startsWith("（旁白）")) {
                t = t.substring(4).trim();
                continue;
            }
            if (t.startsWith("【")) {
                int c = t.indexOf('】');
                if (c > 0 && c <= 8) {
                    t = t.substring(c + 1).trim();
                    continue;
                }
            }
            break;
        }
        return t.replaceAll("[\\s，。！？；、：·…“”\"'（）()\\[\\]]", "");
    }

    private static String clip(String s, int n) {
        String t = nz(s);
        return t.length() <= n ? t : t.substring(0, n) + "…";
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }
}
