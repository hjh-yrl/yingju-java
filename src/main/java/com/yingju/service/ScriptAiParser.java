package com.yingju.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yingju.entity.ModelCatalog;
import com.yingju.mapper.ModelCatalogMapper;
import com.yingju.service.ScriptImportService.ImportedEpisode;
import com.yingju.service.ScriptImportService.ImportedScene;
import com.yingju.service.ScriptImportService.Pair;
import com.yingju.service.ScriptImportService.Parsed;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * [v275/v276] 剧本「大模型理解」解析器 —— 行首正则可用的剧本永远走正则，本类只在正则**明显识别失败**时兜底。
 *
 * <p>为什么要有它：原来的 {@code ScriptImportService.parse()} 是 8 条行首正则
 * （{@code 第N集} / {@code 场景：} / {@code 人物：} / {@code 道具：} / {@code （旁白）} /
 * {@code 角色：台词}），只有按模板写的剧本才能吃；用户直接丢一份自由格式的剧本进来，
 * 除了碰巧符合格式的几行，其余全部落进「未分类」，导入结果为 0 集或残缺结构。
 *
 * <p>为什么不做成「纯 AI」：按模板写的剧本正则识别是 100% 确定、零 token、零延迟。
 * 全丢给大模型等于把确定的事变成概率的事 —— 同一份文件今天抽得对、明天抽残一集，
 * 而导入是**按集号覆盖**现有剧本的，抽错的代价很实在。所以定位只有一句话：**兜底，不替代**。
 *
 * <h3>[v276] 关键重构：AI 只输出「结构骨架」，正文由后端从原文切</h3>
 * v275 的做法是让模型把每一行正文抄进 JSON 的 {@code lines} 里，后果实测极其糟糕：
 * <ul>
 *   <li><b>慢</b>：1.6 万字的剧本 → 35988 tokens、<b>190 秒</b>（2 块串行，每块 90 秒）；</li>
 *   <li><b>贵</b>：输出量≈输入量，token 是必要量的 4~5 倍；</li>
 *   <li><b>不可靠</b>：模型「润色」一下就把原文改了，而导入本该是忠实转录。</li>
 * </ul>
 * 现在模型只输出每幕的 {@code title/desc/chars/props} + 一个 {@code anchor}（该幕开头
 * 8~20 个字的原文片段），正文由后端 {@code indexOf(anchor)} 定位后**从原文原样切出**，
 * 再用与正则路径同一套 {@code parseSceneBlock} 归类成 content/dialogues。
 * 收益：输出量降到 1/10（实测 190s → ~20s）、token 降到约 1/4、正文 100% 一字不改。
 *
 * <p>产出与正则路径**完全同构**（{@link Parsed}），落库继续走
 * {@link ScriptImportService#persistParsed}，不存在第二套写库逻辑。
 *
 * <p>失败语义：任何一块失败都返回 {@code null}（调用方降级到正则结果），
 * **绝不抛异常** —— 导入是可回滚的高价值操作，AI 失败不该让用户连规则识别的结果都拿不到。
 */
@Service
@Slf4j
public class ScriptAiParser {

    /** 单块字符数。骨架输出的时代，输入可以放大：4000 字原文 ≈ 输出 300~500 字。 */
    private static final int CHUNK_CHARS = 4000;
    /** 最多处理块数（≈ 2.4 万字）。再长只识别前段并在 warnings 里明确告知，不静默丢内容。 */
    private static final int MAX_CHUNKS = 6;
    /** 单块等待上限（秒）。并发下总耗时≈最慢一块，这个值只防单块吊死。 */
    private static final long CHUNK_TIMEOUT_S = 300L;

    private static final int MAX_EPISODES = 300;
    private static final int MAX_SCENES_PER_EP = 200;
    private static final int MAX_NAMES = 20;
    private static final int MAX_NAME_LEN = 40;

    private final ModelCatalogMapper catalogMapper;
    private final ModelGatewayService gateway;
    private final ObjectMapper om;

    /**
     * [v276] 分块**并发**执行。v275 是串行 for 循环 —— 2 块就是 2×90 秒，
     * 用户实测等到 3 分钟后主动断开连接，导致「钱扣了、什么也没拿到」。
     * 块与块之间本来就完全独立（每块只输出自己的骨架），没有任何理由串行。
     *
     * <p>[v277] 并发度提到 {@link #MAX_CHUNKS}（6）：所有块一次全部发出去 ——
     * 关掉思考后单块只有 10 秒级，剩下的瓶颈就是"分批"，分批在这里没有任何收益。
     * 同 key 并发上限由 KeyGate 控制（默认 10），不会因为这里调大就把上游打挂。
     */
    private final ExecutorService pool = Executors.newFixedThreadPool(MAX_CHUNKS);

    public ScriptAiParser(ModelCatalogMapper catalogMapper, ModelGatewayService gateway, ObjectMapper om) {
        this.catalogMapper = catalogMapper;
        this.gateway = gateway;
        this.om = om;
    }

    @PreDestroy
    void shutdown() {
        pool.shutdownNow();
    }

    /**
     * [v275] 一次 AI 识别的结果 + 计费所需的用量信息。
     *
     * <p>为什么用量要跟着结果一起回：计费必须按**真实 token**结算（多退少补），
     * 而 token 只有模型网关知道；让调用方自己去猜或用字符数估算，就会出现
     * 「实际花了 8000 token、按 3000 收费」的账目偏差。
     */
    public record AiOutcome(Parsed parsed, int tokens, boolean simulated, String modelName,
                            String providerName) {
    }

    /** 本次 AI 识别是否发生了「超出上限被截断」（供预览 warnings 用） */
    private volatile int lastTruncatedChars = 0;

    public int lastTruncatedChars() {
        return lastTruncatedChars;
    }

    /**
     * 用大模型把任意格式的剧本正文解析成「集-幕」结构。
     *
     * @return 解析结果 + 用量；无模型 / 任一块失败 / 结果为空 时返回 {@code null}
     */
    public AiOutcome parse(String raw, String userId) {
        lastTruncatedChars = 0;
        if (raw == null || raw.isBlank()) {
            return null;
        }
        ModelCatalog model = pickChatModel();
        if (model == null) {
            log.warn("[v276] 无启用的 chat 模型，AI 识别跳过");
            return null;
        }
        List<String> chunks = splitChunks(raw);
        if (chunks.isEmpty()) {
            return null;
        }
        int kept = 0;
        for (String c : chunks) {
            kept += c.length();
        }
        if (kept < raw.length()) {
            lastTruncatedChars = raw.length() - kept;
        }

        long t0 = System.currentTimeMillis();
        List<Call> parts = runParallel(model, chunks, userId, t0);
        if (parts == null) {
            return null;
        }

        List<ImportedEpisode> acc = new ArrayList<>();
        List<String> tagAcc = new ArrayList<>();
        int tokens = 0;
        boolean simulated = false;
        String modelName = model.getModelName() == null || model.getModelName().isBlank()
                ? model.getModelCode() : model.getModelName();
        String providerName = "";
        /* 按块序号顺序合并：并发完成顺序是乱的，直接按完成顺序 merge 会把幕顺序打乱
           （后果是剧本正文上下颠倒了但每一幕都「看起来正常」—— 极难被发现） */
        for (Call part : parts) {
            if (part == null || part.episodes() == null) {
                log.warn("[v276] AI 识别有块失败 → 整体回退规则识别");
                return null;
            }
            tokens += Math.max(0, part.tokens());
            simulated = simulated || part.simulated();
            if (part.providerName() != null && !part.providerName().isBlank()) {
                providerName = part.providerName();
            }
            mergeInto(acc, part.episodes());
            /* 标签按块序取第一份非空：第 1 块通常含开篇（交代世界观、人物身份），
               判题材最准；后续块多为中段剧情，容易只冒出「复仇」这种局部情绪词，
               合并多块会堆出一长串互相重复的标签。 */
            if (tagAcc.isEmpty() && part.tags() != null && !part.tags().isEmpty()) {
                tagAcc.addAll(part.tags());
            }
            if (acc.size() > MAX_EPISODES) {
                log.warn("[v276] AI 识别集数超过上限 {}，放弃", MAX_EPISODES);
                return null;
            }
        }
        if (acc.isEmpty()) {
            return null;
        }
        /* tokens=0 但真的调过模型（部分渠道不回 usage）→ 按字符数兜底估一个，
           否则会出现「AI 跑了 6 次、账上一分钱没有」的白嫖漏洞 */
        if (tokens <= 0) {
            tokens = Math.max(1000, (int) (kept * 0.8));
        }
        log.info("[v276] AI 识别完成 chunks={} episodes={} scenes={} tokens={} 耗时={}ms", chunks.size(),
                acc.size(), acc.stream().mapToInt(e -> e.scenes().size()).sum(), tokens,
                System.currentTimeMillis() - t0);
        return new AiOutcome(new Parsed(acc, new ArrayList<>(), tagAcc), tokens, simulated, modelName,
                providerName);
    }

    /* ---------------- 并发执行 ---------------- */

    private List<Call> runParallel(ModelCatalog model, List<String> chunks, String userId, long t0) {
        List<Future<Call>> futures = new ArrayList<>();
        for (int i = 0; i < chunks.size(); i++) {
            final int idx = i;
            final String chunk = chunks.get(i);
            futures.add(pool.submit(() -> callOnce(model, chunk, idx, chunks.size(), userId)));
        }
        List<Call> out = new ArrayList<>();
        try {
            for (Future<Call> f : futures) {
                out.add(f.get(CHUNK_TIMEOUT_S, TimeUnit.SECONDS));
            }
        } catch (Exception e) {
            /* 任一块超时/异常 → 取消其余块（别让它们在后台继续烧 token），整体回退规则识别 */
            for (Future<Call> f : futures) {
                f.cancel(true);
            }
            log.warn("[v276] AI 识别并发执行失败（{}），整体回退规则识别；已耗时 {}ms",
                    e.toString(), System.currentTimeMillis() - t0);
            return null;
        }
        return out;
    }

    /* ---------------- 单块调用 ---------------- */

    /** 单块返回：块内解析出的集 + 该次调用的 token 用量 + 本块能看出的题材标签 */
    private record Call(List<ImportedEpisode> episodes, int tokens, boolean simulated,
                        String providerName, List<String> tags) {
    }

    private Call callOnce(ModelCatalog model, String chunk, int idx, int total, String userId) {
        String prompt = buildPrompt(chunk, idx, total);
        /* [v277] noThinking=true：本节点是「结构抽取」，不是推理任务。
           实测同一份剧本：带思考单块 45~75s、12k completion（其中 10.9k 是 reasoning）；
           关掉后 content 质量不变、token 降一个数量级，这才是「导入要快」的关键。 */
        ModelGatewayService.ChatResult res =
                gateway.invokeChat(model, prompt, userId, "剧本导入理解", null, true);
        if (res == null || !res.ok() || res.content() == null || res.content().isBlank()) {
            log.warn("[v276] 剧本识别无有效返回 reason={}", res == null ? "null" : res.reason());
            return null;
        }
        JsonNode root = readJson(res.content());
        if (root == null) {
            log.warn("[v276] 剧本识别返回非 JSON，前 200 字：{}", ScriptImportService.slice(res.content(), 200));
            return null;
        }
        List<ImportedEpisode> eps = buildEpisodes(root, chunk);
        if (eps.isEmpty()) {
            return null;
        }
        int tokens = res.totalTokens() == null ? 0 : res.totalTokens();
        String pn = res.provider() == null ? "" : res.provider().getName();
        /* [v280] 标签：本块看不出题材就返回空数组，由合并阶段取第一份非空结果 */
        List<String> tags = new ArrayList<>();
        JsonNode tagNode = root.path("tags");
        if (tagNode.isArray()) {
            for (JsonNode t : tagNode) {
                tags.add(t.asText(""));
            }
        }
        return new Call(eps, tokens, res.simulated(), pn, com.yingju.util.ScriptTags.normalize(tags));
    }

    /**
     * [v276] 提示词：**只要结构，不要正文**。
     *
     * <p>anchor 是整个方案的支点：模型只要照抄该幕第一句，后端就能在原文里定位并原样切段。
     * 所以提示词里反复强调「逐字照抄」「不要改写标点」，比要求它输出全文可靠得多，
     * 而且成本低一个数量级。
     */
    private String buildPrompt(String chunk, int idx, int total) {
        String seg = total <= 1 ? ""
                : "注意：这是全剧本的第 " + (idx + 1) + " 段（共 " + total + " 段），可能从某一幕中间开始或结束。"
                + "只分析本段能看到的内容，不要补全前段或后段的剧情。\n";
        return """
                你是影视剧本结构分析助手。分析下面这段剧本原文，输出它的「集 → 幕」结构骨架。

                🔴 最重要的一条：**不要抄写正文**。正文我会自己按你给的 anchor 从原文里切出来。
                你只负责告诉我有几集、每集几幕、每幕从哪一句开始。

                规则：
                1. 分集：原文里**单独占一行、且很短**的标题行是分集标记，例如
                   「第1集」「第一集」「第N章」「EP1」「Episode 1」「【第一夜 · 雨夜】」「一、雨夜」「01 雨夜」。
                   - 看到几个分集标记就输出几集，**不要合并、不要漏掉**；
                   - episodeNo 优先用原文数字（中文数字转阿拉伯数字），原文没有数字就按出现顺序从 1 编；
                   - title 用标记里的标题部分（如「雨夜」），没有就留空字符串；
                   - 整段**一个分集标记都没有**时，才输出单独一集：episodeNo=1、title=""。
                   - 分集标记 vs 幕标题的区别：分集标记带「集/章/回/话/Episode/第一夜/一、」这类**层级序号**；
                     纯地点或时间的小标题（如「面馆 白天」「雨夜车内」）是**幕标题，不是分集标记**，不要因它新建一集。
                2. 幕：一个连续的时空单元算一幕。按地点或时间变化切分；
                   **不要漏掉任何段落**，每一段原文都必须落在某一幕里。
                3. 每一幕输出：
                   - title：幕标题，取场景描述的首个分句，不超过 20 字
                   - desc：场景描述（地点、时间、光线、陈设），只写布景环境，不写人物动作
                   - chars：本幕出场人物名字数组，只取原文出现过的名字，不要编造
                   - props：本幕关键道具数组，没有就给空数组
                   - anchor：**本幕正文的第一句**，从原文里**逐字照抄 8~20 个字**（必须与原文完全一致，
                     包括标点；不要改写、不要省略、不要加空格）。这一句是后端定位本幕的唯一依据，抄错会导致正文错位。
                4. 标签 tags：读完本段后，用 3~7 个**中文短词**概括这个剧本的题材与看点，
                   例如「仙侠」「玄幻」「复仇」「虐恋」「黑化」「甜宠」「悬疑」「逆袭」「年代」「宫廷」。
                   - 只写能从这个剧本本身看出来的，看不出来就别写，宁少不多；
                   - 每个标签 2~6 个字，**不要句子、不要解释、不要 # 号**；
                   - 只写**题材类型 / 情绪基调 / 受众向**（如「悬疑」「虐恋」「爽文」）；
                     **不要写人名、地名、集名、道具名、职位名**（「将军」「借命」「面馆」这类不算标签）；
                   - 「都市」「短剧」这类什么都不限定的词不要写；
                   - 完全看不出题材时输出空数组 []（不要为了凑数硬编）。
                5. 只输出一个 JSON 对象，不要解释，不要 markdown 代码块，不要注释。

                输出格式（严格照此结构，lines 字段不存在）：
                {"tags":["仙侠","复仇","虐恋"],"episodes":[{"episodeNo":1,"title":"","scenes":[{"title":"","desc":"","chars":[],"props":[],"anchor":""}]}]}

                %s剧本原文：
                """.formatted(seg) + chunk;
    }

    /* ---------------- JSON 骨架 → Parsed（正文从原文切） ---------------- */

    /** 一幕的骨架（还没填正文） */
    private record Skel(int index, int epNo, String epTitle, String title, String desc,
                        List<String> chars, List<String> props, String anchor) {
    }

    private List<ImportedEpisode> buildEpisodes(JsonNode root, String chunk) {
        JsonNode eps = root.path("episodes");
        if (!eps.isArray()) {
            return new ArrayList<>();
        }
        /* 1) 先把骨架摊平成一维列表（保持原文顺序），顺便维护集号 */
        List<Skel> flat = new ArrayList<>();
        List<int[]> epOfScene = new ArrayList<>();   // 冗余但便于调试时可读
        int epNo = 0;
        for (JsonNode e : eps) {
            if (e == null || e.isNull()) {
                continue;
            }
            int no = e.path("episodeNo").asInt(0);
            epNo = no > 0 ? no : Math.max(1, epNo + 1);
            String epTitle = text(e.path("title"));
            if (epTitle.isBlank()) {
                epTitle = "第" + epNo + "集";
            }
            JsonNode arr = e.path("scenes");
            if (!arr.isArray()) {
                continue;
            }
            for (JsonNode sc : arr) {
                if (flat.size() >= MAX_EPISODES * MAX_SCENES_PER_EP) {
                    break;
                }
                if (sc == null || sc.isNull()) {
                    continue;
                }
                flat.add(new Skel(flat.size(), epNo, epTitle, text(sc.path("title")),
                        text(sc.path("desc")), nameList(sc.path("chars")),
                        nameList(sc.path("props")), text(sc.path("anchor"))));
                epOfScene.add(new int[]{epNo});
            }
        }
        if (flat.isEmpty()) {
            return new ArrayList<>();
        }

        /* 2) 按 anchor 在原文里定位每幕起点（单调递增） */
        int[] starts = locateAnchors(chunk, flat);
        List<Integer> found = new ArrayList<>();
        for (int i = 0; i < starts.length; i++) {
            if (starts[i] >= 0) {
                found.add(i);
            }
        }
        /* 命中率不足一半 → 模型没老实照抄，anchor 不可信。
           退回「按空行段落均分」这种纯几何的兜底：正文可能切得不精确，但至少不丢内容、不乱序。 */
        if (found.size() * 2 < starts.length) {
            log.warn("[v276] anchor 命中率过低（{}/{}），改为按段落均分切分", found.size(), starts.length);
            starts = fallbackByParagraphs(chunk, starts.length);
        }
        for (int i = 0; i < starts.length; i++) {
            if (starts[i] < 0) {
                starts[i] = i == 0 ? 0 : starts[i - 1];
            }
            if (i > 0 && starts[i] < starts[i - 1]) {
                starts[i] = starts[i - 1];
            }
        }

        /* 3) 切段 → 用与正则路径同一套行级口径归类成 content/dialogues */
        List<ImportedEpisode> out = new ArrayList<>();
        ImportedEpisode cur = null;
        List<ImportedScene> scenes = null;
        for (int i = 0; i < flat.size(); i++) {
            Skel sk = flat.get(i);
            int from = starts[i];
            int to = (i + 1 < starts.length) ? Math.max(starts[i + 1], from) : chunk.length();
            String block = from < to ? chunk.substring(from, to) : "";
            List<Pair> dlg = new ArrayList<>();
            List<String> body = new ArrayList<>();
            ScriptImportService.parseSceneBlock(block, dlg, body);

            String desc = sk.desc().isBlank() ? sk.title() : sk.desc();
            String title = sk.title().isBlank()
                    ? (desc.isBlank() ? "第" + (i + 1) + "幕" : ScriptImportService.deriveTitle(desc))
                    : sk.title();
            StringBuilder content = new StringBuilder();
            if (!desc.isBlank()) {
                content.append("【场景】").append(desc);
            }
            for (String b : body) {
                if (content.length() > 0) {
                    content.append('\n');
                }
                content.append(b);
            }
            String c = content.toString();
            ImportedScene scene = new ImportedScene(scenes == null ? 1 : scenes.size() + 1,
                    ScriptImportService.slice(title, 40),
                    ScriptImportService.inferDayNight(desc, c),
                    ScriptImportService.inferIndoorOutdoor(desc, c),
                    new ArrayList<>(sk.chars()), new ArrayList<>(sk.props()), c, dlg);
            if (cur == null || cur.episodeNo() != sk.epNo()) {
                cur = new ImportedEpisode(sk.epNo(), sk.epTitle(), new ArrayList<>(), new ArrayList<>());
                out.add(cur);
                scenes = cur.scenes();
            }
            if (scenes.size() < MAX_SCENES_PER_EP) {
                scenes.add(scene);
            }
        }
        return out;
    }

    /* ---------------- anchor 定位 ---------------- */

    /**
     * 按 anchor 在原文里找每幕起点，返回**字符下标**（找不到为 -1）。
     *
     * <p>为什么要逐级缩短前缀重试：模型经常在末尾多加一个句号、或把「，」写成「,」，
     * 整串匹配就挂了。从 20 字开始每次砍 4 字重试，比「一次失败就放弃」健壮得多。
     * 同时用 cursor 只往后找 —— 同一段文字在剧本里出现多次时，能保证幕的先后顺序不被打乱。
     */
    private static int[] locateAnchors(String chunk, List<Skel> flat) {
        int[] starts = new int[flat.size()];
        int cursor = 0;
        for (int i = 0; i < flat.size(); i++) {
            String a = flat.get(i).anchor() == null ? "" : flat.get(i).anchor().trim();
            int pos = -1;
            if (a.length() >= 4) {
                int maxLen = Math.min(a.length(), 20);
                for (int len = maxLen; len >= 4 && pos < 0; len -= 4) {
                    pos = chunk.indexOf(a.substring(0, len), cursor);
                }
                /* 前缀都不中，再用中间一段试一次（模型对开头改写、后半照抄的情况） */
                if (pos < 0 && a.length() >= 12) {
                    pos = chunk.indexOf(a.substring(4, 12), cursor);
                }
            } else if (a.length() >= 2) {
                pos = chunk.indexOf(a, cursor);
            }
            starts[i] = pos;
            if (pos >= 0) {
                cursor = pos + 1;
            }
        }
        return starts;
    }

    /** 兜底切分：按空行分段，按幕数等分段落区间。找不到 anchor 时至少保证原文不丢、顺序不乱。 */
    private static int[] fallbackByParagraphs(String chunk, int n) {
        int[] starts = new int[n];
        List<Integer> paraStarts = new ArrayList<>();
        if (!chunk.isEmpty()) {
            paraStarts.add(0);
            for (int i = 1; i < chunk.length(); i++) {
                char prev = chunk.charAt(i - 1);
                char c = chunk.charAt(i);
                if ((prev == '\n' || prev == '\r') && c != '\n' && c != '\r') {
                    /* 段落起点：上一行是空行 */
                    int j = i - 1;
                    while (j > 0 && (chunk.charAt(j) == '\n' || chunk.charAt(j) == '\r')) {
                        j--;
                    }
                    if (j > 0 && (chunk.charAt(j) == '\n' || chunk.charAt(j) == '\r')) {
                        paraStarts.add(i);
                    }
                }
            }
        }
        if (paraStarts.isEmpty()) {
            for (int i = 0; i < n; i++) {
                starts[i] = 0;
            }
            return starts;
        }
        for (int i = 0; i < n; i++) {
            int idx = (int) Math.floor((double) i * paraStarts.size() / n);
            starts[i] = paraStarts.get(Math.min(idx, paraStarts.size() - 1));
        }
        return starts;
    }

    /* ---------------- 分块与合并 ---------------- */

    /** 按行累积切块：优先在「集」边界切（已积累过半时），否则到 CHUNK_CHARS 硬切。
     *  硬切可能落在某一幕中间 —— prompt 里已声明「本段可能从某一幕中间开始」，靠集号合并收口。 */
    static List<String> splitChunks(String raw) {
        String[] lines = raw.split("\\r?\\n");
        List<String> chunks = new ArrayList<>();
        StringBuilder sb = new StringBuilder();
        int len = 0;
        for (String line : lines) {
            String t = line == null ? "" : line.trim();
            boolean epBoundary = ScriptImportService.isEpisodeHeader(t);
            if (epBoundary && len >= CHUNK_CHARS / 2) {
                chunks.add(sb.toString());
                sb.setLength(0);
                len = 0;
            }
            sb.append(line == null ? "" : line).append('\n');
            len += (line == null ? 0 : line.length()) + 1;
            if (len >= CHUNK_CHARS) {
                chunks.add(sb.toString());
                sb.setLength(0);
                len = 0;
            }
        }
        if (sb.length() > 0 && !sb.toString().isBlank()) {
            chunks.add(sb.toString());
        }
        if (chunks.size() > MAX_CHUNKS) {
            return new ArrayList<>(chunks.subList(0, MAX_CHUNKS));
        }
        return chunks;
    }

    /** 把本块结果并进累计结果：同集号 → 幕继续往后编；不同集号 → 直接追加。
     *  返回「下块可用的集号提示」（无集标记的原文靠它接续编号）。 */
    private static int mergeInto(List<ImportedEpisode> acc, List<ImportedEpisode> add) {
        int hint = 1;
        if (add == null) {
            return hint;
        }
        for (ImportedEpisode e : add) {
            hint = Math.max(hint, e.episodeNo());
            ImportedEpisode same = null;
            for (ImportedEpisode x : acc) {
                if (x.episodeNo() == e.episodeNo()) {
                    same = x;
                    break;
                }
            }
            if (same == null) {
                acc.add(e);
                continue;
            }
            int base = same.scenes().size();
            for (int i = 0; i < e.scenes().size(); i++) {
                same.scenes().add(withSceneNo(e.scenes().get(i), base + i + 1));
            }
        }
        return hint;
    }

    private static ImportedScene withSceneNo(ImportedScene s, int no) {
        return new ImportedScene(no, s.title(), s.dayNight(), s.indoorOutdoor(), s.chars(), s.props(),
                s.content(), s.dialogues());
    }

    /* ---------------- 工具 ---------------- */

    private JsonNode readJson(String content) {
        String t = stripFence(content);
        int i = t.indexOf('{');
        int j = t.lastIndexOf('}');
        if (i < 0 || j <= i) {
            return null;
        }
        try {
            return om.readTree(t.substring(i, j + 1));
        } catch (Exception e) {
            return null;
        }
    }

    static String stripFence(String s) {
        if (s == null) {
            return "";
        }
        String t = s.trim();
        if (!t.startsWith("```")) {
            return t;
        }
        int nl = t.indexOf('\n');
        if (nl < 0) {
            return t;
        }
        String rest = t.substring(nl + 1);
        int end = rest.lastIndexOf("```");
        return end >= 0 ? rest.substring(0, end) : rest;
    }

    private static String text(JsonNode n) {
        if (n == null || n.isNull() || n.isMissingNode()) {
            return "";
        }
        return n.asText("").trim();
    }

    private static List<String> nameList(JsonNode arr) {
        List<String> out = new ArrayList<>();
        if (arr == null || !arr.isArray()) {
            return out;
        }
        for (JsonNode n : arr) {
            String s = text(n);
            if (s.isEmpty()) {
                continue;
            }
            if (s.length() > MAX_NAME_LEN) {
                s = ScriptImportService.slice(s, MAX_NAME_LEN);
            }
            if (!out.contains(s)) {
                out.add(s);
            }
            if (out.size() >= MAX_NAMES) {
                break;
            }
        }
        return out;
    }

    /** 取一个可用 chat 模型：优先 is_default，其次任意启用项。
     *  ⚠️ 显式按 model_code 排序：多条 is_default=1 时不能依赖数据库返回顺序
     *  （`users` 表 video 默认值就踩过这个坑）。 */
    private ModelCatalog pickChatModel() {
        ModelCatalog m = catalogMapper.selectOne(new LambdaQueryWrapper<ModelCatalog>()
                .eq(ModelCatalog::getModelType, "chat")
                .eq(ModelCatalog::getStatus, "enabled")
                .eq(ModelCatalog::getIsDefault, 1)
                .orderByAsc(ModelCatalog::getModelCode)
                .last("limit 1"));
        if (m != null) {
            return m;
        }
        return catalogMapper.selectOne(new LambdaQueryWrapper<ModelCatalog>()
                .eq(ModelCatalog::getModelType, "chat")
                .eq(ModelCatalog::getStatus, "enabled")
                .orderByAsc(ModelCatalog::getModelCode)
                .last("limit 1"));
    }
}
