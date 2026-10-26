package com.yingju.service.director;

import java.util.List;

/**
 * [v154 导演表 v1] 字段枚举字典 —— 与前端 Select 选项保持同一份定义。
 *
 * <p>背景：LLM 在自由文本下会自创值。实测库里 shot_size 出现「特写眼睛」「面部特写」
 * 「双人中景」「中全景」，camera_movement 出现「缓慢推进」「固定镜头」「摇摄」「缓推」，
 * camera_position 全是一整句（「正面偏右」「侧面45度」「工人正面，略仰，背景虚化」）。
 * 这些值**无法校验、无法统计、无法复用**，是「镜头语言差」的根因之一。
 *
 * <p>本类负责两件事：
 * <ol>
 *   <li>给出**合法值域**（用于 prompt 约束 + 前端下拉）；</li>
 *   <li>把 LLM 的脏值**归一化**到最近的合法值（{@link #normShotSize} 等）。</li>
 * </ol>
 */
public final class DirectorDict {

    private DirectorDict() {
    }

    /* ---------------- 合法值域 ---------------- */

    /** 景别（8 级，由远及近） */
    public static final List<String> SHOT_SIZE = List.of(
            "大远景", "远景", "全景", "中景", "中近景", "近景", "特写", "大特写");

    /** 机位角度（6 种）。camera_position 列存这个，不再是句子。 */
    public static final List<String> ANGLE = List.of(
            "平视", "俯拍", "仰拍", "过肩", "主观POV", "侧拍");

    /** 运镜（9 种；除「固定」外都算运动镜头） */
    public static final List<String> MOVEMENT = List.of(
            "固定", "推", "拉", "摇", "移", "跟", "升降", "手持", "环绕");

    /** 轴线（正反打锁轴用）：LR = 画面内主体从左向右，RL = 从右向左，- = 无轴线关系 */
    public static final List<String> AXIS = List.of("LR", "RL", "-");

    /** 情绪节拍（5 级） */
    public static final List<String> BEAT = List.of("铺垫", "推进", "冲突", "爆发", "回落");

    /** 声音设计 */
    public static final List<String> SOUND = List.of("环境声", "音效为主", "静场", "无");

    /* ---------------- 归一化关键词表（有序：先具体、后笼统） ---------------- */

    /** ⚠️ 顺序即优先级：「中近景」必须在「近景」之前，「大远景」必须在「远景」之前，否则会被短词抢走。 */
    private static final String[][] SIZE_KEYS = {
            {"大特写", "大特写"},
            {"特写", "特写"},          /* 吸收「特写眼睛」「面部特写」「特写（手部）」 */
            {"中近景", "中近景"},
            {"近景", "近景"},
            {"大远景", "大远景"},
            {"远景", "远景"},
            {"全景", "全景"},          /* 「中全景」含「全景」→ 归全景 */
            {"中景", "中景"},          /* 「双人中景」→ 中景 */
    };

    /** ⚠️ 「升降」须在「摇」「移」之前；「手持」须在最前（「手持跟拍」应归手持）。 */
    private static final String[][] MOVEMENT_KEYS = {
            {"手持", "手持"},
            {"环绕", "环绕"},
            {"旋转", "环绕"},
            {"围绕", "环绕"},
            {"升降", "升降"},
            {"上升", "升降"},
            {"下降", "升降"},
            {"升起", "升降"},
            {"下降", "升降"},
            {"跟", "跟"},              /* 跟随 / 跟拍 / 缓跟 */
            {"摇", "摇"},              /* 摇摄 / 横摇 / 上摇 / 下摇 */
            {"平移", "移"},
            {"横移", "移"},
            {"挪", "移"},
            {"推", "推"},              /* 推进 / 推近 / 缓推 / 急推 */
            {"拉", "拉"},              /* 拉远 / 后拉 / 拉回 */
            {"固定", "固定"},
            {"定机位", "固定"},
            {"静止", "固定"},
            {"不动", "固定"},
    };

    private static final String[][] ANGLE_KEYS = {
            {"过肩", "过肩"},
            {"主观", "主观POV"},
            {"POV", "主观POV"},
            {"第一人称", "主观POV"},
            {"仰", "仰拍"},
            {"俯", "俯拍"},
            {"侧", "侧拍"},
            {"正面", "平视"},
            {"平视", "平视"},
    };

    private static final String[][] BEAT_KEYS = {
            {"铺垫", "铺垫"},
            {"推进", "推进"},
            {"冲突", "冲突"},
            {"对抗", "冲突"},
            {"爆发", "爆发"},
            {"高潮", "爆发"},
            {"回落", "回落"},
            {"收束", "回落"},
    };

    private static final String[][] SOUND_KEYS = {
            {"音效", "音效为主"},
            {"静场", "静场"},
            {"无声", "无"},
            {"环境", "环境声"},
    };

    /* ---------------- 归一化入口 ---------------- */

    /** 景别归一化；识别不了按「中景」（与旧 orderOf 兜底口径一致） */
    public static String normShotSize(String raw) {
        return match(raw, SIZE_KEYS, SHOT_SIZE, "中景");
    }

    /** 运镜归一化；识别不了按「固定」（比乱造一个「缓慢推进」更安全） */
    public static String normMovement(String raw) {
        return match(raw, MOVEMENT_KEYS, MOVEMENT, "固定");
    }

    /** 机位角度归一化（输入可以是整句 camera_position）；识别不了按「平视」 */
    public static String normAngle(String raw) {
        return match(raw, ANGLE_KEYS, ANGLE, "平视");
    }

    /** 轴线归一化；识别不了按 -（无轴线） */
    public static String normAxis(String raw) {
        String s = nz(raw).trim();
        if (AXIS.contains(s)) {
            return s;
        }
        if (s.contains("左到右") || s.contains("从左往右") || "LR".equalsIgnoreCase(s)) {
            return "LR";
        }
        if (s.contains("右到左") || s.contains("从右往左") || "RL".equalsIgnoreCase(s)) {
            return "RL";
        }
        return "-";
    }

    /** 节拍归一化；识别不了按「推进」 */
    public static String normBeat(String raw) {
        return match(raw, BEAT_KEYS, BEAT, "推进");
    }

    /** 声音设计归一化；识别不了按「环境声」 */
    public static String normSound(String raw) {
        return match(raw, SOUND_KEYS, SOUND, "环境声");
    }

    /** 景别序数（0 = 最大远景，7 = 大特写）；未识别按「中景」= 3 */
    public static int sizeOrder(String size) {
        int i = SHOT_SIZE.indexOf(nz(size).trim());
        return i < 0 ? 3 : i;
    }

    /** 是否比「全景」更近（更小）。R07 幕首建立镜头用。 */
    public static boolean closerThan(String size, String base) {
        return sizeOrder(size) > sizeOrder(base);
    }

    /* ---------------- 内部：通用匹配 ---------------- */

    /**
     * 先精确命中合法值域；否则按关键词表扫一遍（contains）；都不中则回退。
     * 这是「句子 → 枚举」归一化的唯一实现，6 个字段共用。
     */
    private static String match(String raw, String[][] keys, List<String> allowed, String fallback) {
        String s = nz(raw).trim();
        if (s.isEmpty()) {
            return fallback;
        }
        if (allowed.contains(s)) {
            return s;
        }
        for (String[] kv : keys) {
            if (s.contains(kv[0])) {
                return kv[1];
            }
        }
        return fallback;
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    /** 供 buildPrompt 拼装「候选值」提示：A/B/C */
    public static String join(List<String> values) {
        return String.join(" / ", values);
    }
}
