package com.yingju.service.workflow;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * [v184-剧本五阶段工作流] 各阶段产物的结构化记录类型。
 *
 * <p>为什么单独定义而不复用 {@code ScriptGenService.Sc} / {@code Ep}：
 * 那些是「一次调用出全部集」路径的 DTO，字段语义与该路径绑定；五阶段路径每步的产物
 * 完全不同（Step0 是走向集合、Step1 是大纲文本、Step2 是分集规划、Step3 是单集幕列表、
 * Step4 是幕+精修四产物）。放一起会让两边都被迫迁就对方。
 */
public final class WorkflowModels {

    private WorkflowModels() {
    }

    /** Step0 脑洞重构：一个故事走向 */
    public record BrainstormOption(String name, String coreConflict, String highlight, String emotion) {
    }

    /** Step0 产物：核心概念 + 3 个走向 + 推荐项 + 主题内核 */
    public record Brainstorm(String concept, List<BrainstormOption> options, String recommended,
                             String theme, String protagonistWant, String protagonistFear) {

        /** 取推荐走向：recommended 能在 options 里按名字命中就用它，否则退回第一个（模型没标推荐时的兜底）。 */
        public BrainstormOption picked() {
            if (options == null || options.isEmpty()) {
                return null;
            }
            if (recommended != null && !recommended.isBlank()) {
                for (BrainstormOption o : options) {
                    if (o.name() != null && (o.name().equals(recommended.trim())
                            || recommended.contains(o.name()) || o.name().contains(recommended.trim()))) {
                        return o;
                    }
                }
            }
            return options.get(0);
        }

        /** 落进 prompts 的文本块（供后续阶段消费；含被选中的走向与落选走向的梗概） */
        public String asText() {
            StringBuilder sb = new StringBuilder();
            if (concept != null && !concept.isBlank()) {
                sb.append("核心概念：").append(concept.trim()).append('\n');
            }
            BrainstormOption p = picked();
            if (p != null) {
                sb.append("【选定走向】").append(nz(p.name())).append('\n')
                        .append("核心冲突：").append(nz(p.coreConflict())).append('\n')
                        .append("差异化看点：").append(nz(p.highlight())).append('\n')
                        .append("受众情绪：").append(nz(p.emotion())).append('\n');
            }
            if (options != null && options.size() > 1) {
                sb.append("【备选走向（不要采用，仅供理解故事边界）】\n");
                for (BrainstormOption o : options) {
                    if (p != null && o == p) {
                        continue;
                    }
                    sb.append("- ").append(nz(o.name())).append("：").append(nz(o.coreConflict())).append('\n');
                }
            }
            if (theme != null && !theme.isBlank()) {
                sb.append("主题内核：").append(theme.trim()).append('\n');
            }
            if (protagonistWant != null && !protagonistWant.isBlank()) {
                sb.append("主角核心欲望：").append(protagonistWant.trim()).append('\n');
            }
            if (protagonistFear != null && !protagonistFear.isBlank()) {
                sb.append("主角最大恐惧：").append(protagonistFear.trim()).append('\n');
            }
            return sb.toString().trim();
        }

        private static String nz(String s) {
            return s == null ? "" : s;
        }
    }

    /** Step2 分集规划：一集的规划行 */
    public record BeatEpisode(int episodeNo, String title, String emotion, String hook,
                              String coreConflict, String intro) {
    }

    /** Step2 产物：全部分集规划（按集号升序） */
    public record BeatSheet(List<BeatEpisode> episodes) {

        public BeatEpisode byNo(int no) {
            if (episodes == null) {
                return null;
            }
            for (BeatEpisode b : episodes) {
                if (b.episodeNo() == no) {
                    return b;
                }
            }
            return null;
        }

        /** 某集的规划文本块（喂给 Step3；后面接全剧规划摘要便于保持连贯） */
        public String planText(int no) {
            BeatEpisode b = byNo(no);
            StringBuilder sb = new StringBuilder();
            if (b == null) {
                sb.append("（本集无单独规划，请依全剧大纲与前后集脉络自行安排）\n");
            } else {
                sb.append("集标题：").append(nz(b.title())).append('\n')
                        .append("情绪走势：").append(nz(b.emotion())).append('\n')
                        .append("核心冲突：").append(nz(b.coreConflict())).append('\n')
                        .append("本集简介：").append(nz(b.intro())).append('\n')
                        .append("结尾悬念钩子（必须演出来）：").append(nz(b.hook())).append('\n');
            }
            return sb.toString();
        }

        /** 全部分集规划的精简清单（喂给 Step3，让本集不脱离全剧节奏） */
        public String overviewText(int aroundNo, int radius) {
            if (episodes == null || episodes.isEmpty()) {
                return "";
            }
            StringBuilder sb = new StringBuilder();
            for (BeatEpisode b : episodes) {
                boolean near = Math.abs(b.episodeNo() - aroundNo) <= radius;
                sb.append("第").append(b.episodeNo()).append("集《").append(nz(b.title())).append("》 ")
                        .append(nz(b.emotion())).append(" | ").append(nz(b.coreConflict()));
                if (near) {
                    sb.append(" | 钩子：").append(nz(b.hook()));
                }
                sb.append('\n');
            }
            return sb.toString().trim();
        }

        private static String nz(String s) {
            return s == null ? "" : s;
        }
    }

    /** Step3/Step4 的一幕
     *  <p>[v193-需求1] 新增 {@code place}（场景地点）：LLM 直接给出**地名**，
     *  不再让下游拿 {@code title}（叙事标题）当地名用。老数据 place 为 null，
     *  读取侧回落 title。 */
    public record WSc(int sceneNo, String title, String place, String dn, String io,
                      List<String> chars, List<String> props, String content,
                      String summary, String endState, String shootNotes, List<String> dialogues) {
    }

    /** Step3/Step4 一集 */
    public record WEp(int episodeNo, String title, String logline, String coreConflict,
                      String positioning, List<WSc> scenes) {
    }

    /* ================= [v185] Step6 角色描绘 ================= */

    /**
     * Step6 角色描绘：一个角色的设定行。
     *
     * <p>{@code role} 只允许四个值（{@link #ROLE_MALE_LEAD} / {@link #ROLE_FEMALE_LEAD} /
     * {@link #ROLE_MALE_SUPPORT} / {@link #ROLE_FEMALE_SUPPORT}）——用户要的是「男主角/女主角」标签，
     * 留两个配角档兜底，避免配角无处可归。
     */
    public record CastMember(String name, String role, String gender, String age, String description) {
    }

    public static final String ROLE_MALE_LEAD = "男主角";
    public static final String ROLE_FEMALE_LEAD = "女主角";
    public static final String ROLE_MALE_SUPPORT = "男配";
    public static final String ROLE_FEMALE_SUPPORT = "女配";

    /**
     * Step6 产物：全剧角色描绘表。
     *
     * <p>两个下游契约（都写进 {@code scripts.content}，供资产侧按角色名匹配）：
     * <ul>
     *   <li>{@link #descMap()} → {@code characterDescriptions}（v69 老字段，出图提示词就读它）；</li>
     *   <li>{@link #roleMap()} → {@code characterRoles}（v185 新字段，男主角/女主角标签）。</li>
     * </ul>
     */
    public record CastSheet(List<CastMember> members) {

        /**
         * 角色名 → 描述（空名/空描述的行丢弃；后者若写进去会把资产提示词洗成空串）。
         *
         * <p>⚠️ 「主角唯一」在这里兜底：模型偶尔会给出两个男主角（或两个女主角）。
         * 只认**第一个**，多余的降级成对应性别的配角 —— 前端标签是单选语义，
         * 出现两个「男主角」会让用户以为系统坏了。<b>判据不能只靠提示词约束</b>，
         * 模型不遵守时必须在落库前纠正。
         */
        public Map<String, String> descMap() {
            Map<String, String> out = new LinkedHashMap<>();
            if (members == null) {
                return out;
            }
            for (CastMember m : members) {
                String n = m == null ? "" : nz(m.name()).trim();
                String d = m == null ? "" : nz(m.description()).trim();
                if (!n.isEmpty() && !d.isEmpty() && !out.containsKey(n)) {
                    out.put(n, d);
                }
            }
            return out;
        }

        /** 角色名 → 定位（男主角/女主角/男配/女配），已做「主角唯一」纠正与取值归一。 */
        public Map<String, String> roleMap() {
            Map<String, String> out = new LinkedHashMap<>();
            if (members == null) {
                return out;
            }
            boolean maleLeadTaken = false;
            boolean femaleLeadTaken = false;
            for (CastMember m : members) {
                if (m == null) {
                    continue;
                }
                String n = nz(m.name()).trim();
                if (n.isEmpty() || out.containsKey(n)) {
                    continue;
                }
                String role = normalizeRole(m.role(), m.gender());
                if (ROLE_MALE_LEAD.equals(role)) {
                    if (maleLeadTaken) {
                        role = ROLE_MALE_SUPPORT;   /* 第二个「男主角」→ 降为男配 */
                    } else {
                        maleLeadTaken = true;
                    }
                } else if (ROLE_FEMALE_LEAD.equals(role)) {
                    if (femaleLeadTaken) {
                        role = ROLE_FEMALE_SUPPORT;
                    } else {
                        femaleLeadTaken = true;
                    }
                }
                out.put(n, role);
            }
            return out;
        }

        /**
         * 把模型给的宽松定位收敛到四个合法值。
         *
         * <p>为什么不能直接用原值：模型会写「男主」「女一号」「第一男主」「反派」「配角」「群演」
         * 各种说法。前端标签是固定枚举，落库前不收口就会出现「男主角」与「男主」两个标签并存 ——
         * 用户看到同一部剧里标签样式不一致。性别只用于配角档兜底（男主/女主已经写明性别）。
         */
        public static String normalizeRole(String role, String gender) {
            String r = nz(role).trim();
            if (r.contains("女主") || r.contains("女一")) {
                return ROLE_FEMALE_LEAD;
            }
            if (r.contains("男主") || r.contains("男一")) {
                return ROLE_MALE_LEAD;
            }
            String g = nz(gender).trim();
            if (g.contains("女")) {
                return ROLE_FEMALE_SUPPORT;
            }
            return ROLE_MALE_SUPPORT;
        }

        /** 压缩成一段文本（日志与排查用，不参与下游契约）。 */
        public String asText() {
            if (members == null || members.isEmpty()) {
                return "";
            }
            StringBuilder sb = new StringBuilder();
            for (CastMember m : members) {
                if (m == null || nz(m.name()).isBlank()) {
                    continue;
                }
                sb.append(nz(m.name()).trim()).append('（')
                        .append(normalizeRole(m.role(), m.gender()))
                        .append('/').append(nz(m.gender())).append('/').append(nz(m.age()))
                        .append("）：").append(nz(m.description()).trim()).append('\n');
            }
            return sb.toString().trim();
        }

        private static String nz(String s) {
            return s == null ? "" : s;
        }
    }

    /**
     * 【必须处理】把「逐集规划清单」压到指定字符预算内 —— 只保留与本集相邻的若干集。
     *
     * <p>为什么必须做：Step3 的 prompt = 项目设定 + 大纲摘要 + 本集规划 + 人物关系，
     * 其中「大纲摘要」在 50 集场景下是 50 行、每行可能上百字（实测该技能的「钩子链」写作要求
     * 就是每集一条），光这一项就能到 5000+ 字。而模型输出/输入超限会导致**返回被截断**，
     * 进而第一集内容丢失（历史踩过「第一集像没生成」的坑）。
     *
     * <p>截断策略：优先保住「与当前集邻近的 ±radius 集」，多余部分按「从头删」的顺序丢弃
     * ——因为当前集的直接前后文比第 1 集的钩子更重要。
     */
    public static String clampByLines(String text, int maxChars, int keepHeadLines) {
        if (text == null) {
            return "";
        }
        String t = text.trim();
        if (t.length() <= maxChars) {
            return t;
        }
        String[] lines = t.split("\\r?\\n");
        List<String> head = new ArrayList<>();
        for (int i = 0; i < lines.length && i < keepHeadLines; i++) {
            if (!lines[i].isBlank()) {
                head.add(lines[i]);
            }
        }
        StringBuilder headSb = new StringBuilder(String.join("\n", head));
        if (headSb.length() >= maxChars) {
            return headSb.substring(0, maxChars) + "\n（后文过长已省略）";
        }
        StringBuilder tail = new StringBuilder();
        for (int i = lines.length - 1; i >= keepHeadLines; i--) {
            String ln = lines[i];
            if (ln.isBlank()) {
                continue;
            }
            if (headSb.length() + tail.length() + ln.length() + 2 > maxChars) {
                break;
            }
            tail.insert(0, ln + "\n");
        }
        return headSb + "\n（中间部分为控制篇幅已省略）\n" + tail;
    }

    /** 取文本前 n 个字符（模型没按数量返回时的兜底） */
    public static String cut(String s, int n) {
        if (s == null) {
            return "";
        }
        String t = s.trim();
        return t.length() <= n ? t : t.substring(0, n);
    }

    /**
     * [v185] 从「用户原话 + AI 走向」的合并值里剥掉 AI 段，只留用户原话。
     *
     * <p>以「【选定走向】」「主题内核：」「主角核心欲望：」「主角最大恐惧：」为**行首**的行
     * 及其后续整体截断 —— AI 段是连续追加在尾部的（见 {@code []applyBrainstormToProject}）。
     * 这些标记只由本项目的 AI 回写产生，用户手写极少以它们开头，故误伤风险极低。
     *
     * <p>两处调用：
     * <ol>
     *   <li>{@code ScriptWorkflowService.applyBrainstormToProject}：老项目无 original 列时兜底捞原话；</li>
     *   <li>{@code ProjectService.create/update}：用户保存项目表单时，把「可能混着 AI 段」的输入
     *       剥成纯原话写进 {@code *_original} —— 否则用户一编辑表单，AI 段就被当成原话沉淀，
     *       下一轮生成时原话变成一大坨 AI 内容（滚雪球的另一条路径）。</li>
     * </ol>
     */
    public static String stripAiSections(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        StringBuilder out = new StringBuilder();
        for (String line : raw.split("\n", -1)) {
            String t = line.trim();
            if (t.startsWith("【选定走向】") || t.startsWith("主题内核：") || t.startsWith("主题内核:")
                    || t.startsWith("主角核心欲望：") || t.startsWith("主角核心欲望:")
                    || t.startsWith("主角最大恐惧：") || t.startsWith("主角最大恐惧:")) {
                break;   /* AI 段连续追加在尾部，遇第一个标记即可整体截断 */
            }
            out.append(line).append('\n');
        }
        return out.toString().trim();
    }
}
