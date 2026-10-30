package com.yingju.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.yingju.common.ApiException;
import com.yingju.dto.Dtos;
import com.yingju.entity.ApiCallLog;
import com.yingju.entity.BillingConfig;
import com.yingju.entity.Episode;
import com.yingju.entity.PointsTransaction;
import com.yingju.entity.Project;
import com.yingju.entity.Scene;
import com.yingju.entity.Script;
import com.yingju.entity.Shot;
import com.yingju.entity.User;
import com.yingju.mapper.ApiCallLogMapper;
import com.yingju.mapper.BillingConfigMapper;
import com.yingju.mapper.EpisodeMapper;
import com.yingju.mapper.PointsTransactionMapper;
import com.yingju.mapper.SceneMapper;
import com.yingju.mapper.ScriptMapper;
import com.yingju.mapper.ShotMapper;
import com.yingju.mapper.UserMapper;
import com.yingju.security.LoginUser;
import com.yingju.util.DocxTemplate;
import com.yingju.util.Secure;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 剧本模板下载 + 剧本导入（B5 批，语义对齐线上 GET /script/template、POST /script/import）：
 *  - template：生成含格式说明与 2 集示例的 .docx（本地极简 OOXML 打包）；
 *  - import：解析 .docx（zip 内 word/document.xml 抽文本）/ .md / .txt（≤5MB），
 *    按行首规则抽取 集(第N集/EP N)/场景/人物/道具/旁白/对白；覆盖导入（删旧集级联幕/分镜）后
 *    逐集逐幕落库（dialogues JSON），写 scripts 快照 + api_call_logs（免费）；
 *    导入完成自动触发三类资产生成调度（失败不影响主流程）。
 */
@Service
@Slf4j
public class ScriptImportService {

    /* [v276] 这几个 Pattern 改为包内可见：AI 路径要复用同一套行级口径回填正文
       （`parseSceneBlock`），各写一份正则必然漂移 —— 表现为「正则导入有旁白配音、AI 导入没有」。 */
    static final Pattern RE_EP = Pattern.compile("^\\s*(?:第\\s*(\\d+)\\s*集|EP\\s*(\\d+)|Episode\\s*(\\d+))\\s*[：:]?\\s*(.*)$", Pattern.CASE_INSENSITIVE);
    static final Pattern RE_SCENE = Pattern.compile("^\\s*(?:场景|Scene)\\s*[：:]\\s*(.+)$", Pattern.CASE_INSENSITIVE);
    static final Pattern RE_CHARS = Pattern.compile("^\\s*人物\\s*[：:]\\s*(.+)$");
    static final Pattern RE_PROPS = Pattern.compile("^\\s*道具\\s*[：:]\\s*(.+)$");
    // [v133g] 添加「系统提示音」等常见剧本括号标注；再加一个宽松兜底：任意（xxx）格式未命中特定关键词也当旁白
    static final Pattern RE_NARR = Pattern.compile("^\\s*[（(]\\s*(?:旁白|画外音|OS|VO|系统提示音|系统提示|内心独白|独白)\\s*[)）]\\s*(.+)$", Pattern.CASE_INSENSITIVE);
    static final Pattern RE_NARR_FALLBACK = Pattern.compile("^\\s*[（(]\\s*([^)）]+)\\s*[)）]\\s*(.+)$", Pattern.CASE_INSENSITIVE);
    /** 旁白兜底需排除的元标注（注/备注/说明 等） */
    static final Pattern RE_NARR_SKIP_KEY = Pattern.compile("^(?:注|备注|说明|提示|Tips?|Note)$", Pattern.CASE_INSENSITIVE);
    static final Pattern RE_DLG = Pattern.compile("^\\s*(?!场景|Scene|人物|道具|第)([^：:]{1,20})\\s*[：:]\\s*(.+)$");
    /** 行含 场景/人物/道具 时不被误判为分集行 */
    static final Pattern RE_EP_SKIP = Pattern.compile("场景|人物|道具");
    /** [v133g] 元标注行（以 | 开头，如 |（注：...）），跳过不解析 */
    static final Pattern RE_META = Pattern.compile("^\\s*\\|");

    /** [v279] 粘贴导入的字数上限：与「文件 ≤5MB」分开算 —— 文字看字数，文件看体积 */
    private static final int MAX_TEXT_CHARS = 200_000;

    private final ProjectService projectService;
    private final EpisodeMapper episodeMapper;
    private final SceneMapper sceneMapper;
    private final ShotMapper shotMapper;
    private final ScriptMapper scriptMapper;
    private final ApiCallLogMapper apiCallLogMapper;
    private final AssetGenService assetGenService;
    private final ScriptAiParser scriptAiParser;
    /* [v275] AI 识别按 token 计费：与「剧本生成」共用同一套计费口径（billing_configs + 原子扣费 + 流水） */
    private final BillingConfigMapper billingConfigMapper;
    private final UserMapper userMapper;
    private final PointsTransactionMapper pointsTransactionMapper;
    /* [v277] 识别结果缓存：同一项目 + 同一份原文重复识别直接复用，**不再扣费**
       （用户真实踩过：识别慢/超时 → 重试三次 → 被扣三次钱，结果一次都没落库） */
    private final JdbcTemplate jdbc;
    private final ObjectMapper om;

    public ScriptImportService(ProjectService projectService, EpisodeMapper episodeMapper,
                               SceneMapper sceneMapper, ShotMapper shotMapper, ScriptMapper scriptMapper,
                               ApiCallLogMapper apiCallLogMapper, AssetGenService assetGenService,
                               ScriptAiParser scriptAiParser, BillingConfigMapper billingConfigMapper,
                               UserMapper userMapper, PointsTransactionMapper pointsTransactionMapper,
                               JdbcTemplate jdbc, ObjectMapper om) {
        this.projectService = projectService;
        this.episodeMapper = episodeMapper;
        this.sceneMapper = sceneMapper;
        this.shotMapper = shotMapper;
        this.scriptMapper = scriptMapper;
        this.apiCallLogMapper = apiCallLogMapper;
        this.assetGenService = assetGenService;
        this.scriptAiParser = scriptAiParser;
        this.billingConfigMapper = billingConfigMapper;
        this.userMapper = userMapper;
        this.pointsTransactionMapper = pointsTransactionMapper;
        this.jdbc = jdbc;
        this.om = om;
    }

    public byte[] templateBytes() {
        return DocxTemplate.build();
    }

    /* ---------------- POST /script/import ---------------- */

    public Dtos.ScriptImportResp importFile(LoginUser user, String projectId, String fname, byte[] data) {
        /* [v255] 原签名保留：剧本页导入维持「导入后自动潜发资产生成」，行为与历史完全一致（零回归）。
           新增的开关只给 AI 助手用 —— 那里生图要花积分，必须由用户在确认卡上显式勾选。 */
        return importFile(user, projectId, fname, data, true);
    }

    /**
     * [v255] 带 autoAssets 开关的导入重载 —— 供 AI 助手「拖入剧本 → 直接生成项目」使用。
     *
     * <p>背景：原实现末尾把 {@code persistParsed(..., true)} 写死，导致助手侧「勾不勾都会生图」。
     * 把开关提到参数上即可，旧签名委托 {@code true}，剧本页不受任何影响。
     */
    public Dtos.ScriptImportResp importFile(LoginUser user, String projectId, String fname, byte[] data,
                                            boolean autoAssets) {
        checkUpload(projectId, fname, data);
        Project project = projectService.requireOwned(projectId, user);
        String raw = extractText(fname, data);
        Parsed parsed = parse(raw);
        if (parsed.episodes.isEmpty()) {
            String first = parsed.errors.isEmpty() ? "" : parsed.errors.get(0).text;
            int firstLine = parsed.errors.isEmpty() ? 1 : parsed.errors.get(0).line;
            throw ApiException.badRequest("未解析到任何分集标记（需「第N集」或「EP N」行首标记）。首条未分类内容在第 "
                    + firstLine + " 行：" + slice(first, 30));
        }
        return persistParsed(user, projectId, parsed, "file-upload", fname,
                buildSnapshot(project.getName(), fname, parsed.episodes), autoAssets);
    }

    /* ---------------- [v275] 两段式导入：先识别预览，再确认落库 ----------------
       设计要点（为什么不是「一个接口带 preview 开关」）：
       1. **不落库就绝不碰库**：预览只读文件、只调模型，一个字节都不写 —— 用户在预览里看到
          「识别成 3 集 12 幕」觉得不对，直接关掉即可，现有剧本毫发无损；
       2. **无服务端会话**：确认时前端把预览返回的 body 原样交回，后端不缓存、
          不依赖单实例，服务重启或多实例部署都不会出现「预览失效」；
       3. **落库仍是同一条链**：commit 把 body 还原成 Parsed 后调 persistParsed，
          episodes/scenes/快照/资产潜发**全部复用**，不存在第二套写库逻辑。 */

    /**
     * 识别预览：正则优先，正则明显失败才用大模型理解。
     *
     * <p>判定「正则是否够用」的口径见 {@link #judgeQuality}：**未分类行占比 < 5% 且有集有幕**才算好。
     * 这一步既是成本闸门也是计费闸门 —— 按模板写的剧本永远走正则（零 token、零积分、结果与历史一致），
     * 只有自由格式的剧本才会真的去调模型并计费。
     *
     * <p><b>计费口径</b>（与剧本生成同一套）：预估 token 先原子预扣 → 按真实 token 结算多退少补；
     * AI 没帮上忙（调用失败 / 结果不比正则好）**全额退款**，一分不收 ——
     * 只有「真的被采用」才收费，用户不会为一次白跑的模型付费。
     */
    public Dtos.ScriptPreviewResp preview(LoginUser user, String projectId, String fname, byte[] data) {
        checkUpload(projectId, fname, data);
        projectService.requireOwned(projectId, user);
        String raw = extractText(fname, data);
        return previewRaw(user, projectId, raw);
    }

    /**
     * [v279] 粘贴文字导入：没有文件，直接把文本框里的内容当原文，走**同一条**识别链。
     *
     * <p>为什么不给 preview 塞个「text 参数」了事：预检口径不一样 ——
     * 文件看体积（≤5MB），文字看字数（≤20 万字）。混在一个入口里必然有一种判错
     * （20 万字纯文本只有 ~600KB，按文件口径放行会把一次几万 token 的识别放进去；
     * 反过来 5MB 的图片版 docx 提取出来可能只有几百字，按字数口径又拦不住）。
     *
     * @param text       粘贴的剧本原文
     * @param sourceName 落库时的来源名（空则用「粘贴文本」）
     */
    public Dtos.ScriptPreviewResp previewText(LoginUser user, String projectId, String text) {
        if (text == null || text.isBlank()) {
            throw ApiException.badRequest("粘贴的内容是空的");
        }
        projectService.requireOwned(projectId, user);
        if (text.length() > MAX_TEXT_CHARS) {
            throw ApiException.badRequest("粘贴的内容太长（" + text.length() + " 字），"
                    + "超过 " + MAX_TEXT_CHARS + " 字上限，请分成多份分别导入");
        }
        return previewRaw(user, projectId, text);
    }

    /** 识别预览主体：文件路径与粘贴路径共用（只有一个真相，没有第二套识别逻辑） */
    private Dtos.ScriptPreviewResp previewRaw(LoginUser user, String projectId, String raw) {
        Parsed regexParsed = parse(raw);
        Quality qr = judgeQuality(regexParsed, raw);
        Parsed best = regexParsed;
        String engine = "regex";
        String aiNote = "";
        List<String> warnings = new ArrayList<>();
        int aiTokens = 0;
        int aiCredits = 0;
        int balance = currentBalance(user.id());

        if (!qr.good()) {
            /* [v277] 同一项目 + 同一份原文 → 复用上次的 AI 识别结果：秒回、且**不再扣费**。
               只缓存「AI 结果真的被采用」的那一次；命中即视为已付过费。
               （用户真实踩过：识别慢 → 反复重试 → 每次都被预扣+结算，一分钱没少收） */
            String rawHash = md5(raw);
            Dtos.ScriptBodyDto hit = cacheLookup(projectId, rawHash);
            if (hit != null) {
                Parsed cp = fromBody(hit);
                if (!cp.episodes.isEmpty()) {
                    best = cp;
                    engine = "ai";
                    qr = judgeQuality(cp, raw);
                    aiNote = "这份剧本在本项目已经识别过，直接复用了上次的结果（本次不重复计费）。";
                }
            }
            if (best == regexParsed) {
            BillingConfig rule = billingRule();
            BigDecimal mul = rule == null || rule.getTokenMultiplier() == null
                    ? new BigDecimal("1.2") : rule.getTokenMultiplier();
            BigDecimal t2c = rule == null || rule.getTokenToCredit() == null
                    ? new BigDecimal("0.001") : rule.getTokenToCredit();
            /* 预估预扣：中文 1 字 ≈ 1 token，输出 JSON 与输入同量级 → 按 2 倍字数估。
               预扣不是目的，真正的目的是「余额不够就别白跑一次模型」；最终按真实 token 结算。 */
            int estCost = roundCost(estimateTokens(raw.length()), mul, t2c);
            deductOrThrow(user.id(), estCost);

            long t0 = System.currentTimeMillis();
            ScriptAiParser.AiOutcome outcome;
            try {
                outcome = scriptAiParser.parse(raw, user.id());
            } catch (RuntimeException e) {
                /* 兜底：本类对 parse 的约定是「失败返回 null」，但预扣已经发生，
                   任何意外异常都必须先把钱退回去，再把异常抛给上层 —— 否则就是「点了没结果还扣钱」 */
                refundAll(user.id(), projectId, estCost, "剧本识别异常");
                throw e;
            }
            int durationMs = (int) Math.max(1, System.currentTimeMillis() - t0);
            aiTokens = outcome == null ? 0 : Math.max(0, outcome.tokens());
            int truncated = scriptAiParser.lastTruncatedChars();
            if (truncated > 0) {
                warnings.add("剧本较长（约 " + raw.length() + " 字），本次只识别了前 "
                        + (raw.length() - truncated) + " 字，剩余 " + truncated
                        + " 字未纳入。如需完整导入，请把剧本拆成多份分别导入。");
            }

            boolean used = false;
            Quality qa = null;
            if (outcome != null) {
                qa = judgeQuality(outcome.parsed(), raw);
                used = qa.betterThan(qr);
            }
            if (outcome == null) {
                balance = refundAll(user.id(), projectId, estCost, "剧本智能识别未取得可用结果");
                aiNote = "规则识别只认出 " + qr.summary() + "，也尝试了大模型理解但没拿到可用结果，"
                        + "下面仍是规则识别的结果（本次智能识别未收费）。";
            } else if (used) {
                int realCost = outcome.simulated() ? 0 : roundCost(aiTokens, mul, t2c);
                balance = settle(user.id(), projectId, estCost, realCost, aiTokens, outcome, durationMs);
                aiCredits = realCost;
                best = outcome.parsed();
                engine = "ai";
                aiNote = "规则识别只认出 " + qr.summary() + "，已改用大模型理解剧本（识别出 "
                        + qa.summary() + "）。";
                /* [v277] 只有「AI 结果真的被采用」才写缓存 —— 缓存写成功与否绝不影响本次返回 */
                cacheStore(projectId, rawHash, best, aiTokens);
            } else {
                balance = refundAll(user.id(), projectId, estCost, "大模型结果未优于规则识别");
                aiNote = "大模型识别结果（" + qa.summary() + "）不比规则识别（" + qr.summary()
                        + "）更完整，已沿用规则识别（本次智能识别未收费）。";
            }
            }
        }

        if (best.episodes.isEmpty()) {
            String first = best.errors.isEmpty() ? "" : best.errors.get(0).text;
            throw ApiException.badRequest("没能识别出任何分集内容。"
                    + (aiNote.isEmpty() ? "" : aiNote + " ")
                    + "请检查文件是否为空或不是剧本文本"
                    + (first.isEmpty() ? "" : "（首个未能理解的内容片段：" + slice(first, 30) + "）"));
        }
        Quality q = judgeQuality(best, raw);
        List<Dtos.ImportError> errors = new ArrayList<>();
        for (int i = 0; i < Math.min(50, best.errors.size()); i++) {
            Err e = best.errors.get(i);
            errors.add(new Dtos.ImportError(e.line, e.reason));
        }
        return new Dtos.ScriptPreviewResp(engine, aiNote, best.episodes.size(), q.scenes, q.dialogues,
                q.chars, q.props, q.unclassified, q.lines, errors, warnings, aiTokens, aiCredits,
                balance, toBody(best));
    }

    /**
     * 确认导入：把预览返回的结构落库。
     *
     * <p>{@code body} 来自前端原样交回的预览结果，因此**必须当成不可信输入**校验
     * （集数/幕数/名字长度/对白条数全部截断），否则前端一个手改就能往库里塞 500 幕。
     * dn/io（日/夜、内/外）不接受前端传入，一律按 content 重新推断 ——
     * 这两个值会直接影响分镜生成与环境图，不能让前端伪造。
     */
    public Dtos.ScriptImportResp commit(LoginUser user, Dtos.ScriptCommitReq req) {
        if (req == null) {
            throw ApiException.badRequest("缺少请求体");
        }
        String projectId = req.projectId();
        if (projectId == null || projectId.isBlank()) {
            throw ApiException.badRequest("缺少 projectId");
        }
        Project project = projectService.requireOwned(projectId, user);
        Parsed parsed = fromBody(req.body());
        if (parsed.episodes.isEmpty()) {
            throw ApiException.badRequest("没有可导入的内容");
        }
        String sourceName = req.sourceName() == null || req.sourceName().isBlank()
                ? "剧本导入" : req.sourceName();
        boolean ai = "ai".equalsIgnoreCase(req.engine());
        boolean autoAssets = req.autoAssets() == null || req.autoAssets();
        return persistParsed(user, projectId, parsed, ai ? "ai-import" : "file-upload", sourceName,
                buildSnapshot(project.getName(), sourceName, parsed.episodes), autoAssets);
    }

    /* ---------------- [v275] 预览/确认的辅助实现 ---------------- */

    /* ---------------- [v275] AI 识别计费（口径与剧本生成一致） ----------------
       铁律（踩过的坑，别改回「读旧值再写回」）：
       1. 扣费/退款**必须**是 `credits = credits ± N` 原子运算 + `ge(credits, N)` 判定；
          0 行 = 余额不足。写成「读旧值 → 算新值 → 整值写回」在并发下会把别人的扣费抹掉。
       2. 扣/退之后**必须回读**余额，流水里的 balance_after 只能用回读值，不能用估算值。
       3. 退款方法**永不抛异常**：它已经在错误处理路径上，抛出会把「已退款」的提示变成 500。
       4. **余额没回补就别写退款流水** —— 否则账上有退款记录、钱却没回来，对账永远平不了。 */

    /** 计费规则：优先脚本智能识别自己的行，没有就退回剧本行（V42 迁移保证这行存在） */
    private BillingConfig billingRule() {
        BillingConfig r = billingConfigMapper.selectById("script_import");
        return r != null ? r : billingConfigMapper.selectById("script");
    }

    /* ---------------- [v277] 识别结果缓存 ----------------
       目的只有一个：**同一份剧本重复识别不该重复收费**。
       识别一次要几十秒，用户等不及会重试、会刷新、会关掉重开；
       不缓存的话每一次重试都是一次真实计费，而用户手里可能一次结果都没拿到。 */

    /** 原文指纹（md5 十六进制）：缓存键的一半，另一半是 projectId */
    private static String md5(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] d = md.digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(32);
            for (byte b : d) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    /** 命中返回上次的 body；未命中/读失败一律返回 null（缓存故障绝不能挡住导入） */
    private Dtos.ScriptBodyDto cacheLookup(String projectId, String hash) {
        if (hash == null || hash.isEmpty()) {
            return null;
        }
        try {
            List<String> rows = jdbc.queryForList(
                    "SELECT body_json FROM script_parse_cache WHERE project_id = ? AND file_hash = ?"
                            + " ORDER BY created_at DESC LIMIT 1", String.class, projectId, hash);
            if (rows.isEmpty() || rows.get(0) == null) {
                return null;
            }
            return om.readValue(rows.get(0), Dtos.ScriptBodyDto.class);
        } catch (Exception e) {
            log.warn("[script-import] 读识别缓存失败（忽略，继续走识别）project={} err={}",
                    projectId, e.toString());
            return null;
        }
    }

    /** 写缓存：同一 (项目, 指纹) 只留一行，写失败只记日志 */
    private void cacheStore(String projectId, String hash, Parsed parsed, int tokens) {
        if (hash == null || hash.isEmpty()) {
            return;
        }
        try {
            String json = om.writeValueAsString(toBody(parsed));
            jdbc.update("DELETE FROM script_parse_cache WHERE project_id = ? AND file_hash = ?",
                    projectId, hash);
            jdbc.update("INSERT INTO script_parse_cache (id, project_id, file_hash, engine,"
                            + " body_json, tokens, created_at) VALUES (?,?,?,?,?,?,?)",
                    UUID.randomUUID().toString(), projectId, hash, "ai", json, tokens,
                    new java.sql.Timestamp(System.currentTimeMillis()));
        } catch (Exception e) {
            log.warn("[script-import] 写识别缓存失败（忽略）project={} err={}",
                    projectId, e.toString());
        }
    }

    /** 预扣用的 token 估算：中文 1 字 ≈ 1 token，进出同量级 → 2 倍字数，夹在 [2000, 12w] */
    private static int estimateTokens(int chars) {
        long v = Math.max(2000L, (long) chars * 2L);
        return (int) Math.min(120_000L, v);
    }

    private static int roundCost(int tokens, BigDecimal mul, BigDecimal t2c) {
        BigDecimal cost = BigDecimal.valueOf(tokens).multiply(mul).multiply(t2c)
                .setScale(0, RoundingMode.HALF_UP);
        return Math.max(1, cost.intValue());
    }

    private int currentBalance(String userId) {
        User u = userMapper.selectById(userId);
        return u == null || u.getCredits() == null ? 0 : u.getCredits();
    }

    /** 原子预扣；0 行 = 余额不足（不是「冲突」，别报成可重试的错） */
    private void deductOrThrow(String userId, int cost) {
        if (cost <= 0) {
            return;
        }
        int n = userMapper.update(null, new LambdaUpdateWrapper<User>()
                .setSql("credits = credits - " + cost)
                .eq(User::getId, userId)
                .ge(User::getCredits, cost));
        if (n == 0) {
            throw ApiException.badRequest("积分不足（本次智能识别约需 " + cost + " 积分），请先充值。"
                    + "提示：按模板格式写的剧本走规则识别，不消耗积分。");
        }
    }

    /** 全额退款 + refund 流水 + failed 调用日志；返回退款后的真实余额。**永不抛异常。** */
    private int refundAll(String userId, String projectId, int estCost, String reason) {
        int balance = currentBalance(userId);
        try {
            int n = userMapper.update(null, new LambdaUpdateWrapper<User>()
                    .setSql("credits = credits + " + estCost)
                    .eq(User::getId, userId));
            if (n == 0) {
                /* 用户行都不存在时不能写流水（钱没回去却留了记录，对账会平不了） */
                log.error("[v275] 🔴 剧本识别退款未命中用户行，未写流水 user={} cost={}", userId, estCost);
                return balance;
            }
            balance = currentBalance(userId);
            writePointsTx(userId, projectId, "refund", estCost, balance, "剧本智能识别-退款",
                    reason, 0);
            writeCallLog(userId, "", "", 0, 0, 0, "failed", reason);
        } catch (Exception e) {
            log.error("[v275] 🔴 剧本识别退款未回补积分，需人工核对 user={} cost={} err={}",
                    userId, estCost, e.toString());
        }
        return balance;
    }

    /** 真实用量结算（多退少补）+ consume 流水 + success 调用日志；返回结算后真实余额。 */
    private int settle(String userId, String projectId, int estCost, int realCost, int tokens,
                       ScriptAiParser.AiOutcome outcome, int durationMs) {
        int balance = currentBalance(userId);
        try {
            int delta = estCost - realCost;
            if (delta > 0) {
                userMapper.update(null, new LambdaUpdateWrapper<User>()
                        .setSql("credits = credits + " + delta)
                        .eq(User::getId, userId));
            } else if (delta < 0) {
                int need = -delta;
                int paid = userMapper.update(null, new LambdaUpdateWrapper<User>()
                        .setSql("credits = credits - " + need)
                        .eq(User::getId, userId)
                        .ge(User::getCredits, need));
                if (paid == 0) {
                    /* 不赊账：算力已经真实消耗，不可能回滚产物，扣到 0 为止 */
                    userMapper.update(null, new LambdaUpdateWrapper<User>()
                            .setSql("credits = 0")
                            .eq(User::getId, userId));
                    log.warn("[v275] 剧本识别结算补扣余额不足，已扣至 0 user={} need={}", userId, need);
                }
            }
            balance = currentBalance(userId);
            String provider = outcome.providerName() == null ? "" : outcome.providerName();
            String model = outcome.modelName() == null ? "" : outcome.modelName();
            writePointsTx(userId, projectId, "consume", realCost, balance, "剧本智能识别",
                    model + (outcome.simulated() ? "（演示）" : ""), tokens);
            writeCallLog(userId, provider, model, tokens, realCost, durationMs, "success", null);
        } catch (Exception e) {
            log.error("[v275] 🔴 剧本识别结算失败，账目需人工核对 user={} est={} real={} err={}",
                    userId, estCost, realCost, e.toString());
        }
        return balance;
    }

    private void writePointsTx(String userId, String projectId, String type, int credits,
                               int balanceAfter, String nodeName, String modelName, int tokens) {
        try {
            PointsTransaction tx = new PointsTransaction();
            tx.setId(Secure.uuid());
            tx.setUserId(userId);
            tx.setType(type);
            tx.setCredits(BigDecimal.valueOf(credits));
            tx.setBalanceAfter(BigDecimal.valueOf(balanceAfter));
            tx.setProjectId(projectId);
            tx.setNodeName(nodeName);
            tx.setModelName(modelName);
            tx.setTokens(tokens);
            tx.setStatus("success");
            tx.setCreatedAt(new Date());
            pointsTransactionMapper.insert(tx);
        } catch (Exception e) {
            log.error("[v275] 剧本识别积分流水写入失败 user={} type={} credits={} err={}", userId, type,
                    credits, e.toString());
        }
    }

    private void writeCallLog(String userId, String providerName, String modelName, int tokens,
                              int credits, int durationMs, String status, String error) {
        try {
            ApiCallLog l = new ApiCallLog();
            l.setId(Secure.uuid());
            l.setUserId(userId);
            l.setNodeId("script_import");
            l.setNodeName("剧本智能识别");
            l.setProviderName(providerName);
            l.setModelName(modelName);
            l.setStatus(status);
            l.setDuration(durationMs);
            l.setTokens(tokens);
            l.setCredits(BigDecimal.valueOf(credits));
            l.setRetryCount(0);
            l.setError(error);
            l.setCreatedAt(new Date());
            apiCallLogMapper.insert(l);
        } catch (Exception e) {
            log.error("[v275] 剧本识别调用日志写入失败 user={} err={}", userId, e.toString());
        }
    }

    /** 上传前置校验（旧 importFile 与新 preview 共用，保证两条入口的报错文案与接受格式一致） */
    private void checkUpload(String projectId, String fname, byte[] data) {
        if (projectId == null || projectId.isBlank()) {
            throw ApiException.badRequest("缺少 project_id");
        }
        /* 只支持 .docx / .md / .txt + 粘贴文字。PDF 明确不做（用户 2026-10-29 拍板「不用支持PDF」）：
           PDF 里有一半是扫描件，抽不出文字；能抽的那些，让用户另存为 .docx 或直接粘贴更快。 */
        if (fname == null || !fname.toLowerCase(Locale.ROOT).matches(".*\\.(docx|md|txt)$")) {
            throw ApiException.badRequest("仅支持 .docx / .md / .txt 格式，也可以直接粘贴剧本文字");
        }
        if (data == null || data.length == 0) {
            throw ApiException.badRequest("缺少上传文件");
        }
        if (data.length > 5 * 1024 * 1024) {
            throw ApiException.badRequest("文件大小超过 5MB 限制");
        }
    }

    /** 抽纯文本（docx 走 zip 内 document.xml，其余按文本编码解码） */
    private String extractText(String fname, byte[] data) {
        String lower = fname.toLowerCase(Locale.ROOT);
        String raw;
        try {
            if (lower.endsWith(".docx")) {
                raw = extractDocxText(data);
            } else {
                raw = decodeText(data);
            }
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            throw ApiException.badRequest("文件解析失败：" + e.getMessage());
        }
        if (raw == null || raw.trim().isEmpty()) {
            throw ApiException.badRequest("未能从文件中解析出文本内容，也可以直接把剧本文字粘贴进来导入");
        }
        return raw;
    }

    /**
     * [v279] 文本文件解码：先按 UTF-8 **严格**解码，失败再按 GBK。
     *
     * <p>踩过的坑（中文场景高频）：Windows 记事本默认存 ANSI(GBK)，直接按 UTF-8 读会得到一串
     * 「锟斤拷」——识别结果为空，用户却以为「导入功能坏了」。严格解码能把这种情况分开
     * （UTF-8 解码器遇到非法字节序列会抛，而 GBK 对任意字节都能解出东西，所以顺序必须是 UTF-8 优先）。
     */
    private static String decodeText(byte[] data) {
        String s;
        try {
            java.nio.charset.CharsetDecoder dec = java.nio.charset.StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT);
            s = dec.decode(java.nio.ByteBuffer.wrap(data)).toString();
        } catch (Exception notUtf8) {
            try {
                s = new String(data, java.nio.charset.Charset.forName("GBK"));
            } catch (Exception e) {
                s = new String(data, java.nio.charset.StandardCharsets.UTF_8);
            }
        }
        /* 去掉 BOM：否则第一行会带不可见字符，导致「第1集」匹配不上正则 */
        return s.startsWith("\uFEFF") ? s.substring(1) : s;
    }

    /** 识别质量：正则到底「够不够用」的量化口径，也是决定要不要花钱调模型的闸门。
     *
     *  <p>为什么用「未分类行占比」当主判据：正则的失败模式很集中 ——
     *  自由格式剧本里除碰巧符合格式的几行外，其余全部落进未分类。
     *  所以「有集、有幕、未分类极少」三条同时成立，才认定正则吃下了这份剧本。
     *
     *  <p>score 用于正则与 AI 结果二选一：宁可留正则（确定性优先），
     *  只在 AI 明显更完整（多出幕或对白）时才换成 AI。 */
    private static Quality judgeQuality(Parsed p, String raw) {
        int eps = p.episodes.size();
        int scenes = 0;
        int dialogues = 0;
        int unclassified = p.errors.size();
        java.util.Set<String> chars = new java.util.LinkedHashSet<>();
        java.util.Set<String> props = new java.util.LinkedHashSet<>();
        for (ImportedEpisode e : p.episodes) {
            scenes += e.scenes.size();
            for (ImportedScene s : e.scenes) {
                dialogues += s.dialogues.size();
                chars.addAll(s.chars);
                props.addAll(s.props);
            }
        }
        int lines = 0;
        for (String l : raw.split("\\r?\\n")) {
            if (!l.isBlank()) {
                lines++;
            }
        }
        return new Quality(eps, scenes, dialogues, unclassified, chars.size(), props.size(), lines);
    }

    private record Quality(int eps, int scenes, int dialogues, int unclassified, int chars, int props,
                           int lines) {
        boolean good() {
            if (eps < 1 || scenes < 1) {
                return false;
            }
            /* 每集至少一幕：集数比幕数还多说明只认出了集标题、内容全丢 */
            if (scenes < eps) {
                return false;
            }
            return lines > 0 && (long) unclassified * 100L <= (long) lines * 5L;
        }

        long score() {
            return (long) eps * 100L + (long) scenes * 10L + dialogues - (long) unclassified * 3L;
        }

        boolean betterThan(Quality o) {
            return score() > o.score();
        }

        String summary() {
            return eps + " 集 / " + scenes + " 幕 / " + dialogues + " 条对白";
        }
    }

    /** Parsed → 对前端的结构（PreviewResp 与 commit 契约同构） */
    private static Dtos.ScriptBodyDto toBody(Parsed p) {
        List<Dtos.ScriptEpDto> eps = new ArrayList<>();
        for (ImportedEpisode e : p.episodes) {
            List<Dtos.ScriptSceneDto> scs = new ArrayList<>();
            for (ImportedScene s : e.scenes) {
                List<Dtos.ScriptDialogueDto> dlg = new ArrayList<>();
                for (Pair pr : s.dialogues) {
                    dlg.add(new Dtos.ScriptDialogueDto(pr.speaker(), pr.line()));
                }
                scs.add(new Dtos.ScriptSceneDto(s.title, s.content, new ArrayList<>(s.chars),
                        new ArrayList<>(s.props), dlg));
            }
            eps.add(new Dtos.ScriptEpDto(e.episodeNo, e.title, scs));
        }
        return new Dtos.ScriptBodyDto(eps, com.yingju.util.ScriptTags.normalize(p.tags));
    }

    /** 前端交回的结构 → Parsed（**不可信输入**：全部截断 + 重编号 + dn/io 重新推断） */
    private static Parsed fromBody(Dtos.ScriptBodyDto body) {
        if (body == null || body.episodes() == null || body.episodes().isEmpty()) {
            throw ApiException.badRequest("缺少解析结果（body.episodes 为空）");
        }
        if (body.episodes().size() > 300) {
            throw ApiException.badRequest("集数超过 300，请拆分后导入");
        }
        List<ImportedEpisode> eps = new ArrayList<>();
        int lastNo = 0;
        for (Dtos.ScriptEpDto e : body.episodes()) {
            if (e == null) {
                continue;
            }
            lastNo = (e.episodeNo() == null || e.episodeNo() <= 0) ? lastNo + 1 : e.episodeNo();
            String epTitle = e.title() == null || e.title().isBlank()
                    ? "第" + lastNo + "集" : slice(e.title().trim(), 40);
            List<ImportedScene> scs = new ArrayList<>();
            if (e.scenes() != null) {
                for (Dtos.ScriptSceneDto s : e.scenes()) {
                    if (s == null || scs.size() >= 200) {
                        continue;
                    }
                    String content = s.content() == null ? "" : s.content();
                    String desc = descOfContent(content);
                    String title = s.title() == null || s.title().isBlank()
                            ? deriveTitle(desc) : slice(s.title().trim(), 60);
                    List<Pair> dlg = new ArrayList<>();
                    if (s.dialogues() != null) {
                        for (Dtos.ScriptDialogueDto d : s.dialogues()) {
                            if (dlg.size() >= 400) {
                                break;
                            }
                            if (d == null || d.speaker() == null || d.speaker().isBlank()
                                    || d.line() == null || d.line().isBlank()) {
                                continue;
                            }
                            dlg.add(new Pair(slice(d.speaker().trim(), 20), d.line()));
                        }
                    }
                    scs.add(new ImportedScene(scs.size() + 1, title,
                            inferDayNight(desc, content), inferIndoorOutdoor(desc, content),
                            cleanNames(s.chars()), cleanNames(s.props()), content, dlg));
                }
            }
            eps.add(new ImportedEpisode(lastNo, epTitle, scs, new ArrayList<>()));
        }
        /* [v280] 标签不在 fromBody 里重新推断 —— 直接沿用前端交回的值（用户可能在预览里改过） */
        return new Parsed(eps, new ArrayList<>(), com.yingju.util.ScriptTags.normalize(body.tags()));
    }

    private static List<String> cleanNames(List<String> in) {
        List<String> out = new ArrayList<>();
        if (in == null) {
            return out;
        }
        for (String s : in) {
            if (s == null || s.isBlank()) {
                continue;
            }
            String v = slice(s.trim(), 40);
            if (!out.contains(v)) {
                out.add(v);
            }
            if (out.size() >= 20) {
                break;
            }
        }
        return out;
    }

    /**
     * [B6] 落库链：把「集-幕」结构写入 episodes / scenes / script 快照 + 记日志 + 自动潜发资产生成。
     * 从 {@link #importFile} 后半段抽出，供视频拆解（VideoReverseService）复用——两者产出同构，
     * 唯一区别是来源标签（sourceName/providerName）与快照文案。
     *
     * @param user            操作人
     * @param projectId       目标项目（调用方须已校验归属）
     * @param parsed          集-幕结构
     * @param providerName    日志里的来源标识（file-upload / video-reverse）
     * @param sourceName      日志里的「模型名」位（原文件名 / 视频链接）
     * @param snapshotContent script 快照正文
     * @param autoAssets      是否自动潜发资产生成（文件导入为 true；视频拆解已有资产清单故传 false）
     * @return 与 {@link #importFile} 同构的响应
     */
    public Dtos.ScriptImportResp persistParsed(LoginUser user, String projectId, Parsed parsed,
                                               String providerName, String sourceName,
                                               String snapshotContent, boolean autoAssets) {
        return persistParsed(user, projectId, parsed, providerName, sourceName, snapshotContent,
                autoAssets, null);
    }

    /**
     * [v162d] 重载：带 `assetCandidates` —— 供「视频拆解」把拆出的资产清单直接喂给生图任务。
     *
     * 背景（用户优化点2）：「导入视频的时候自动新建资产的同时，然后自动生成资产图片」。
     * 视频拆解此前传 `autoAssets=false`（因为拆解链路自己建了 assets 草稿行，怕 `schedule` 的
     * `extractCandidates` 再从 scenes 抽一遍导致重复）。但结果是**只建了空壳资产、永远没有图**。
     *
     * 现在改为：把拆解出的资产清单（kind/name/desc）作为 candidates 传给 `schedule`。
     * `schedule` 对 candidates 分支**跳过 `extractCandidates`**（那条只在 candidates 为空时才走），
     * 且 `generateOneImage` 内部按「同项目 + 同名 + 同 kind」查已有资产、命中就复用 id 追加图片历史
     * → 与落库时已建的草稿资产**天然合并不重复建行**。
     */
    public Dtos.ScriptImportResp persistParsed(LoginUser user, String projectId, Parsed parsed,
                                               String providerName, String sourceName,
                                               String snapshotContent, boolean autoAssets,
                                               List<Dtos.BatchCandidate> assetCandidates) {
        return persistParsed(user, projectId, parsed, providerName, sourceName, snapshotContent,
                autoAssets, assetCandidates, false);
    }

    /**
     * [v163-需求2] 完整版：`appendEpisodes=true` 时不删旧集，改为**追加新集**。
     *
     * <p>背景（用户原话）：「在已有的剧本导入视频的时候，需要新建一集，不能覆盖掉之前的」。
     * 原先本方法无条件 {@link #deleteEpisodesCascade(String)}（覆盖导入语义，服务「导入剧本文件 =
     * 整篇替换」），导致往已有项目导入视频拆解结果时，该项目原有的集 / 幕 / 分镜连同视频一并被删。
     * 现按调用方语义分流：
     * <ul>
     *   <li>{@code false}（默认）：覆盖导入 —— 先删旧集再写（文件导入 {@link #importFile} 维持原行为）；</li>
     *   <li>{@code true}：追加导入 —— 保留旧集 / 幕 / 分镜，新增集的 {@code episode_no}
     *       从现有最大集号之后继续编号（见 {@link #nextEpisodeBase}）。</li>
     * </ul>
     *
     * <p>⚠️ 追加模式下**不能**只把 deleteEpisodesCascade 的调用去掉就完事 ——
     * 该方法的 shots 段里还有一条 {@code shotMapper.delete(按 projectId 全量)}，
     * 属于同一段覆盖逻辑；两者必须一起跳过，否则旧集虽然活着、分镜却已被清空。
     */
    public Dtos.ScriptImportResp persistParsed(LoginUser user, String projectId, Parsed parsed,
                                               String providerName, String sourceName,
                                               String snapshotContent, boolean autoAssets,
                                               List<Dtos.BatchCandidate> assetCandidates,
                                               boolean appendEpisodes) {
        /* [v163-需求2] 覆盖导入：删旧集（级联幕 -> 分镜）；追加导入：整段跳过，旧内容原样保留 */
        if (!appendEpisodes) {
            deleteEpisodesCascade(projectId);
        }
        /* [v163-需求2] 追加导入时的集号基准：现有最大 episode_no，新增集顺延编号，
           避免与旧集撞号（前端按 episode_no 排序，撞号会让「第1集」出现两条）。 */
        int epBase = appendEpisodes ? nextEpisodeBase(projectId) : 0;
        int totalScenes = 0;
        Date now = new Date();
        for (ImportedEpisode ep : parsed.episodes) {
            String epId = Secure.uuid();
            Episode row = new Episode();
            row.setId(epId);
            row.setProjectId(projectId);
            row.setEpisodeNo(ep.episodeNo + epBase);
            row.setTitle(slice(ep.title, 40));
            row.setLogline("");
            row.setCoreConflict("");
            row.setPositioning("");
            row.setCreatedAt(now);
            row.setUpdatedAt(now);
            episodeMapper.insert(row);
            List<ImportedScene> scs = ep.scenes;
            if (scs.isEmpty()) {
                ImportedScene def = new ImportedScene(1, "第1幕", "day", "indoor", new ArrayList<>(),
                        new ArrayList<>(), String.join("\n", ep.unclassified), new ArrayList<>());
                scs = List.of(def);
            }
            for (ImportedScene sc : scs) {
                totalScenes++;
                Scene s = new Scene();
                s.setId(Secure.uuid());
                s.setEpisodeId(epId);
                s.setSceneNo(sc.sceneNo);
                s.setTitle(slice(sc.title, 60));
                s.setDayNight(sc.dn);
                s.setIndoorOutdoor(sc.io);
                s.setSummary("");
                s.setCharacters(toStringsJson(sc.chars));
                s.setProps(toStringsJson(sc.props));
                s.setContent(sc.content == null ? "" : sc.content);
                s.setDialogues(dialoguesJson(sc.dialogues));
                s.setEndState("");
                s.setShootNotes("");
                s.setCreatedAt(now);
                s.setUpdatedAt(now);
                sceneMapper.insert(s);
            }
        }
        // 剧本快照
        /* [v163-需求2] 追加导入时快照要**合并到原快照里**，且集数取项目实际总集数 ——
           否则导入第 2 条视频会把快照整段替换成新集内容，剧本页看不到原有的第 1 集。
           ⚠️ **不能**把两段 JSON 用字符串拼接（`prev + "\n\n" + next`）——`scripts.content` 是
           MySQL **JSON 列**，拼接后成为「两个 JSON 根」→ 报
           `Data truncation: Invalid JSON text: "The document root must not be followed by other values."`
           整个 commit 事务回滚（实测 HTTP 503）。
           正确做法：解析出旧快照的 `episodes` 数组，与本次新集的条目**合并成一个合法 JSON 对象**。 */
        int epTotal = appendEpisodes ? Math.max(epBase + parsed.episodes.size(), countEpisodes(projectId))
                : parsed.episodes.size();
        String mergedSnapshot = snapshotContent;
        Script script = scriptMapper.selectById(projectId);
        if (script != null && appendEpisodes) {
            mergedSnapshot = mergeScriptSnapshot(script.getContent(), snapshotContent);
        }
        if (script == null) {
            script = new Script();
            script.setProjectId(projectId);
            script.setContent(mergedSnapshot);
            script.setTotalEpisodes(epTotal);
            script.setActualEpisodes(epTotal);
            script.setUpdatedAt(now);
            scriptMapper.insert(script);
        } else {
            script.setContent(mergedSnapshot);
            script.setTotalEpisodes(epTotal);
            script.setActualEpisodes(epTotal);
            script.setUpdatedAt(now);
            scriptMapper.updateById(script);
        }
        /* [v280] 剧本标签：**覆盖写**。
           为什么覆盖而不是合并：导入 = 换了一份剧本，旧剧本的题材标签（比如「都市」）留着
           会和新剧本（「仙侠」）打架，而标签是要喂给 AI 判方向的 —— 错标签比没标签更坏。
           标签为空（规则识别 / 视频拆解产出）时不动库，避免把用户手填的标签清掉。 */
        if (parsed.tags != null && !parsed.tags.isEmpty()) {
            projectService.replaceTags(projectId, parsed.tags);
        }
        // 免费操作，仅记日志
        ApiCallLog l = new ApiCallLog();
        l.setId(Secure.uuid());
        l.setUserId(user.id());
        l.setNodeId("script");
        l.setNodeName("剧本导入");
        l.setProviderName(providerName);
        l.setModelName(sourceName);
        l.setStatus("success");
        l.setDuration(0);
        l.setTokens(0);
        l.setCredits(java.math.BigDecimal.ZERO);
        l.setRetryCount(0);
        l.setError(null);
        l.setCreatedAt(now);
        apiCallLogMapper.insert(l);
        // 自动资产生成（失败不影响主流程）
        boolean autoStarted = false;
        String autoWarning = "";
        if (autoAssets) {
            try {
                /* [v162d] candidates 非空时（视频拆解路径）直接用它，跳过从 scenes 重新抽取 ——
                   拆解结果里的资产清单就是权威来源，且 desc 是视觉模型给的画面描述，
                   比 extractCandidates 的「名称即描述」丰富得多。 */
                AssetGenService.ScheduleResult auto = assetGenService.schedule(user, projectId, null, null,
                        assetCandidates == null || assetCandidates.isEmpty() ? null : assetCandidates);
                autoStarted = auto.started();
                autoWarning = auto.warning();
            } catch (Exception ignored) {
                autoStarted = false;
                autoWarning = "";
            }
        }
        List<Dtos.ImportError> errors = new ArrayList<>();
        int cap = Math.min(50, parsed.errors.size());
        for (int i = 0; i < cap; i++) {
            Err e = parsed.errors.get(i);
            errors.add(new Dtos.ImportError(e.line, e.reason));
        }
        List<Dtos.EpisodeDto> episodes = projectService.listEpisodes(projectId, user).episodes();
        return new Dtos.ScriptImportResp(true, parsed.episodes.size(), totalScenes, episodes, errors,
                autoStarted, autoWarning);
    }

    /* ---------------- docx 文本抽取 ---------------- */

    private String extractDocxText(byte[] data) throws Exception {
        StringBuilder text = new StringBuilder();
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(data))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                if ("word/document.xml".equals(entry.getName())) {
                    byte[] buf = zis.readAllBytes();
                    String xml = new String(buf, java.nio.charset.StandardCharsets.UTF_8);
                    xml = xml.replaceAll("</w:p>", "\n").replaceAll("<w:tab[^>]*/>", "\t")
                            .replaceAll("<[^>]+>", "");
                    text.append(xml);
                    break;
                }
            }
        }
        return text.toString();
    }

    /* ---------------- 行首规则解析（对齐线上 parseImportedScript） ---------------- */

    private Parsed parse(String raw) {
        String[] lines = raw.split("\\r?\\n");
        List<ImportedEpisode> episodes = new ArrayList<>();
        List<Err> errors = new ArrayList<>();
        ImportedEpisode curEp = null;
        ImportedScene curScene = null;
        int sceneCounter = 0;
        // [v133g] 缓冲区：人物/道具在场景之前出现时暂存，等下一个场景创建时转入
        List<String> pendingChars = new ArrayList<>();
        List<String> pendingProps = new ArrayList<>();
        for (int i = 0; i < lines.length; i++) {
            String trimmed = lines[i].trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            int n = i + 1;
            Matcher mEp = RE_EP.matcher(trimmed);
            if (mEp.find() && !RE_EP_SKIP.matcher(trimmed).find()) {
                int no = 0;
                if (mEp.group(1) != null) {
                    no = parseInt(mEp.group(1));
                } else if (mEp.group(2) != null) {
                    no = parseInt(mEp.group(2));
                } else if (mEp.group(3) != null) {
                    no = parseInt(mEp.group(3));
                }
                if (no <= 0) {
                    no = episodes.size() + 1;
                }
                String title = (mEp.group(4) == null ? "" : mEp.group(4).trim());
                if (title.isEmpty()) {
                    title = "第" + no + "集";
                }
                curEp = new ImportedEpisode(no, title, new ArrayList<>(), new ArrayList<>());
                episodes.add(curEp);
                curScene = null;
                sceneCounter = 0;
                pendingChars.clear();
                pendingProps.clear();
                continue;
            }
            if (curEp == null) {
                errors.add(new Err(n, "未识别（缺少分集标记）", trimmed));
                continue;
            }
            Matcher mSc = RE_SCENE.matcher(trimmed);
            if (mSc.find()) {
                sceneCounter++;
                String title = mSc.group(1).trim();
                // [v133g] 场景行内可能夹带「道具：xxx」，拆出来（不用 ^ 正则，直接 indexOf）
                String propsFromLine = "";
                int propIdx = title.indexOf("道具：");
                if (propIdx < 0) propIdx = title.indexOf("道具:");
                if (propIdx >= 0) {
                    propsFromLine = title.substring(propIdx).replaceFirst("^道具[：:]\\s*", "");
                    title = title.substring(0, propIdx).trim();
                }
                // [v133g] 枚举口径对齐全系统契约：day/night + indoor/outdoor
                // （前端 DayNight='day'|'night'、RadioPills value，以及 ShotGenService/AssetService 均按英文判断）
                String dn = title.contains("夜") || title.contains("晚") ? "night" : "day";
                String io = title.contains("室内") || title.contains("内景") || title.contains("屋")
                        || title.contains("厅") || title.contains("店") ? "indoor" : "outdoor";
                List<String> sceneChars = new ArrayList<>(pendingChars);
                List<String> sceneProps = new ArrayList<>(pendingProps);
                if (!propsFromLine.isEmpty()) {
                    sceneProps.addAll(splitNames(propsFromLine));
                }
                // [v133g] content = 场景/旁白/对白全文：对齐 UI 标签「内容（场景 / 动作 / 对白 / 旁白 / 字幕）」，
                // 且 ShotGenService 只读 content 拆镜头（此前对白写进无人读取的 dialogues 列 → 内容为空、分镜丢失对白）
                // ⚠️ 首行是「场景」不是「动作」：`场景：` 行描述的是布景/环境（地点、材质、光线、陈设），
                //    与角色动作无关，标成 【动作】会误导分镜生成
                curScene = new ImportedScene(sceneCounter, deriveTitle(title), dn, io,
                        sceneChars, sceneProps, "【场景】" + title, new ArrayList<>());
                curEp.scenes.add(curScene);
                // [v133g] 清空缓冲区，物归原主
                pendingChars.clear();
                pendingProps.clear();
                continue;
            }
            Matcher mCh = RE_CHARS.matcher(trimmed);
            if (mCh.find()) {
                List<String> arr = splitNames(mCh.group(1));
                if (curScene != null) {
                    curScene.chars.addAll(arr);
                } else {
                    // [v133g] 场景尚未创建，暂存缓冲区，等下个场景取用
                    pendingChars.addAll(arr);
                }
                continue;
            }
            Matcher mPr = RE_PROPS.matcher(trimmed);
            if (mPr.find()) {
                List<String> arr = splitNames(mPr.group(1));
                if (curScene != null) {
                    curScene.props.addAll(arr);
                } else {
                    // [v133g] 场景尚未创建，暂存缓冲区
                    pendingProps.addAll(arr);
                }
                continue;
            }
            // [v133g] 旁白匹配：精确关键词 → 兜底（任意括号且非元标注）
            Matcher mNa = RE_NARR.matcher(trimmed);
            boolean isNarr = mNa.find();
            if (!isNarr) {
                Matcher mNaFb = RE_NARR_FALLBACK.matcher(trimmed);
                if (mNaFb.find() && !RE_NARR_SKIP_KEY.matcher(mNaFb.group(1).trim()).find()) {
                    // 兜底匹配，把 group(2) 当作旁白内容
                    mNa = mNaFb;
                    isNarr = true;
                }
            }
            if (isNarr) {
                if (curScene != null) {
                    // [v133g] RE_NARR 1个group / RE_NARR_FALLBACK 2个group（内容在最后一个）
                    String narr = mNa.group(mNa.groupCount()).trim();
                    curScene.dialogues.add(new Pair("旁白", narr));
                    // [v133g] 同步进 content（UI 展示 + 分镜生成的唯一输入）
                    curScene.appendContent("【旁白】" + narr);
                } else {
                    curEp.unclassified.add(trimmed);
                }
                continue;
            }
            // [v133g] 元标注行（|（注：...）等）直接跳过
            if (RE_META.matcher(trimmed).find()) {
                continue;
            }
            Matcher mDl = RE_DLG.matcher(trimmed);
            if (mDl.find() && curScene != null) {
                String spk = mDl.group(1).trim();
                String dlg = mDl.group(2).trim();
                curScene.dialogues.add(new Pair(spk, dlg));
                // [v133g] 同步进 content（与 UI 占位符「角色：「对白」」一致）
                curScene.appendContent(spk + "：" + dlg);
                continue;
            }
            if (curScene != null) {
                curScene.appendContent(trimmed);
            } else {
                curEp.unclassified.add(trimmed);
            }
            errors.add(new Err(n, "未分类", slice(trimmed, 60)));
        }
        // [v133g] 日/夜、内/外 二次推断：场景描述行常只写地点，时间信息在首句旁白里
        // （如「2147 年深夜」），描述无信号时回退扫描整幕内容，避免夜戏被判成日戏
        for (ImportedEpisode ep : episodes) {
            for (ImportedScene sc : ep.scenes) {
                String desc = descOf(sc);
                sc.dn = inferDayNight(desc, sc.content);
                sc.io = inferIndoorOutdoor(desc, sc.content);
            }
        }
        return new Parsed(episodes, errors);
    }

    /** content 首行即「【场景】<布景描述>」，取出描述用于环境推断（兼容早期落库的「【动作】」前缀） */
    private static String descOf(ImportedScene sc) {
        return descOfContent(sc.content);
    }

    /** [v275] 抽成「按 content 文本取描述」的版本：AI 链路在构造 ImportedScene 之前就要算 dn/io，
     *  不能只认 ImportedScene。两处共用一份实现，避免「正则路径改了、AI 路径没改」的漂移。 */
    static String descOfContent(String content) {
        String c = content == null ? "" : content;
        int nl = c.indexOf('\n');
        String first = nl >= 0 ? c.substring(0, nl) : c;
        for (String p : new String[]{"【场景】", "【动作】"}) {
            if (first.startsWith(p)) {
                return first.substring(p.length()).trim();
            }
        }
        return first.trim();
    }

    /** 日/夜：描述优先；描述无时间信号时回退扫内容（只认强特征词，避免「昨晚」这类误判） */
    static String inferDayNight(String desc, String content) {
        String d = desc == null ? "" : desc;
        if (d.contains("夜") || d.contains("晚")) {
            return "night";
        }
        if (d.contains("日") || d.contains("白天") || d.contains("晨") || d.contains("午")) {
            return "day";
        }
        String c = content == null ? "" : content;
        if (c.contains("深夜") || c.contains("夜晚") || c.contains("夜色") || c.contains("半夜")
                || c.contains("凌晨")) {
            return "night";
        }
        return "day";
    }

    /** 内/外：描述优先；回退扫内容 */
    static String inferIndoorOutdoor(String desc, String content) {
        String d = desc == null ? "" : desc;
        if (d.contains("室内") || d.contains("内景") || d.contains("屋") || d.contains("厅")
                || d.contains("店") || d.contains("房")) {
            return "indoor";
        }
        if (d.contains("室外") || d.contains("外景") || d.contains("街") || d.contains("广场")) {
            return "outdoor";
        }
        String c = content == null ? "" : content;
        if (c.contains("室内") || c.contains("密室") || c.contains("房间")) {
            return "indoor";
        }
        return "outdoor";
    }

    /** [v133g] 从场景描述派生短标题：取首个分句（避逗号），避免 60 字截断成半句 */
    static String deriveTitle(String desc) {
        if (desc == null || desc.isBlank()) {
            return "第1幕";
        }
        String t = desc.trim();
        int cut = -1;
        int scan = Math.min(t.length(), 24);
        for (int i = 0; i < scan; i++) {
            char c = t.charAt(i);
            if (c == '，' || c == ',' || c == '。' || c == '、' || c == '；' || c == ';'
                    || c == '（' || c == '(') {
                cut = i;
                break;
            }
        }
        if (cut >= 2) {
            t = t.substring(0, cut).trim();
        }
        return slice(t, 40);
    }

    private static List<String> splitNames(String s) {
        List<String> out = new ArrayList<>();
        for (String part : s.split("[,，、\\s]+")) {
            part = part.trim();
            if (!part.isEmpty()) {
                out.add(part);
            }
        }
        return out;
    }

    /** [v275] 判断一行是否为分集标记（第N集 / EP N）。
     *  AI 分块拿它当优先切分点；口径**必须**与 parse() 一致（同样要排除含场景/人物/道具的行），
     *  否则会把「场景：人物：…」这种行当成集边界，切出半集。 */
    static boolean isEpisodeHeader(String trimmed) {
        return trimmed != null && !trimmed.isEmpty()
                && RE_EP.matcher(trimmed).find() && !RE_EP_SKIP.matcher(trimmed).find();
    }

    /**
     * [v276] 把一段「幕原文」按行归类成 对白 + content 行。
     *
     * <p>为什么需要它：AI 路径改造后**不再让模型抄正文**（抄一遍 = 输出量等于输入量 = 慢 10 倍、贵 4 倍），
     * 模型只给「幕骨架 + 该幕第一句 anchor」，正文由后端按 anchor 从原文切出来。
     * 切出来的原文要变成 content 与 dialogues，这里复用与 {@link #parse} 完全一致的行级口径：
     * <ul>
     *   <li>（旁白）/（画外音）… → dialogues 记 (旁白, 内容)，content 写「【旁白】内容」；</li>
     *   <li>「角色：台词」 → dialogues 记 (角色, 台词)，content 同样写进去；</li>
     *   <li>其余 → content 原样保留（动作、走位、画面描述）；</li>
     *   <li>以 | 开头的元标注 → 丢弃。</li>
     * </ul>
     * 两条链路必须共用这一份实现：各写一份的结果是「正则导入的旁白有配音、AI 导入的漏配」。
     */
    static void parseSceneBlock(String block, List<Pair> dialogues, List<String> bodyLines) {
        if (block == null || block.isEmpty()) {
            return;
        }
        for (String line : block.split("\\r?\\n")) {
            String t = line == null ? "" : line.trim();
            if (t.isEmpty()) {
                continue;
            }
            Matcher mNa = RE_NARR.matcher(t);
            boolean isNarr = mNa.find();
            if (!isNarr) {
                Matcher fb = RE_NARR_FALLBACK.matcher(t);
                if (fb.find() && !RE_NARR_SKIP_KEY.matcher(fb.group(1).trim()).find()) {
                    mNa = fb;
                    isNarr = true;
                }
            }
            if (isNarr) {
                String narr = mNa.group(mNa.groupCount()).trim();
                dialogues.add(new Pair("旁白", narr));
                bodyLines.add("【旁白】" + narr);
                continue;
            }
            if (RE_META.matcher(t).find()) {
                continue;
            }
            Matcher mDl = RE_DLG.matcher(t);
            if (mDl.find()) {
                String spk = mDl.group(1).trim();
                String dlg = mDl.group(2).trim();
                dialogues.add(new Pair(spk, dlg));
                bodyLines.add(spk + "：" + dlg);
                continue;
            }
            bodyLines.add(t);
        }
    }

    private static int parseInt(String s) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Exception e) {
            return 0;
        }
    }

    /* ---------------- 内部 ---------------- */

    /**
     * [v163-需求2] 追加导入时的集号基准：现有最大 {@code episode_no}（空项目返回 0）。
     * <p>新增集号 = 模型给出的集号 + 该基准，保证与既有集顺延不撞号。
     */
    private int nextEpisodeBase(String projectId) {
        List<Episode> eps = episodeMapper.selectList(
                new LambdaQueryWrapper<Episode>().eq(Episode::getProjectId, projectId));
        int max = 0;
        for (Episode e : eps) {
            if (e.getEpisodeNo() != null && e.getEpisodeNo() > max) {
                max = e.getEpisodeNo();
            }
        }
        return max;
    }

    /** [v163-需求2] 项目当前集数（脚本快照的 total/actual 用） */
    private int countEpisodes(String projectId) {
        Long n = episodeMapper.selectCount(
                new LambdaQueryWrapper<Episode>().eq(Episode::getProjectId, projectId));
        return n == null ? 0 : n.intValue();
    }

    /**
     * [v163-需求2] 追加导入时合并两段剧本快照为一个**合法 JSON 对象**。
     *
     * <p>⚠️ 千万不能用字符串拼接：`scripts.content` 是 MySQL **JSON 列**，拼接后会出现两个 JSON 根
     * （`{"..."}{"..."}` 或中间夹 `\n\n`），MySQL 直接报
     * {@code Invalid JSON text: "The document root must not be followed by other values."}，
     * 整个 commit 事务回滚 → 接口 503（v163 实测踩过）。
     *
     * <p>合并策略：以**新快照**为主对象（保留本次的 title/logline/summary/visualStyle 等元信息），
     * 只把旧快照的 `episodes` 数组**前置**拼到新快照的 `episodes` 之前 —— 旧集在剧本页仍排在前面，
     * 与 `episodes.episode_no` 的展示顺序一致。
     *
     * <p>容错：旧内容不是合法 JSON（历史脏数据 / 空）时直接返回新快照，绝不因为合并失败而阻断导入。
     */
    private String mergeScriptSnapshot(String oldContent, String newContent) {
        String next = newContent == null ? "" : newContent.trim();
        String prev = oldContent == null ? "" : oldContent.trim();
        if (prev.isEmpty()) {
            return next;
        }
        try {
            JsonNode oldRoot = om.readTree(prev);
            JsonNode newRoot = om.readTree(next.isEmpty() ? "{}" : next);
            if (oldRoot == null || !oldRoot.isObject() || newRoot == null || !newRoot.isObject()) {
                return next;
            }
            ObjectNode merged = ((ObjectNode) newRoot).deepCopy();
            ArrayNode eps = om.createArrayNode();
            JsonNode oldEps = oldRoot.path("episodes");
            if (oldEps.isArray()) {
                for (JsonNode e : oldEps) {
                    eps.add(e);
                }
            }
            JsonNode newEps = merged.path("episodes");
            if (newEps.isArray()) {
                for (JsonNode e : newEps) {
                    eps.add(e);
                }
            }
            merged.set("episodes", eps);
            /* 原有集数取合并后的实际条数，避免前端按 old+new 重复计数 */
            merged.put("totalEpisodes", eps.size());
            return om.writeValueAsString(merged);
        } catch (Exception ex) {
            /* 合并失败不阻断导入：退回本次快照（宁可丢旧的快照元信息，也不能让整单导入失败） */
            log.warn("[v163-需求2] 剧本快照合并失败，退回本次快照: {}", ex.toString());
            return next;
        }
    }

    private void deleteEpisodesCascade(String projectId) {
        List<Episode> eps = episodeMapper.selectList(new LambdaQueryWrapper<Episode>().eq(Episode::getProjectId, projectId));
        List<String> epIds = new ArrayList<>();
        for (Episode e : eps) {
            epIds.add(e.getId());
        }
        if (!epIds.isEmpty()) {
            List<Scene> scenes = sceneMapper.selectList(new LambdaQueryWrapper<Scene>().in(Scene::getEpisodeId, epIds));
            List<String> sceneIds = new ArrayList<>();
            for (Scene s : scenes) {
                sceneIds.add(s.getId());
            }
            if (!sceneIds.isEmpty()) {
                projectService.deleteShotsStorage(new LambdaQueryWrapper<Shot>().in(Shot::getSceneId, sceneIds));
                shotMapper.delete(new LambdaQueryWrapper<Shot>().in(Shot::getSceneId, sceneIds));
            }
            sceneMapper.delete(new LambdaQueryWrapper<Scene>().in(Scene::getEpisodeId, epIds));
        }
        projectService.deleteShotsStorage(new LambdaQueryWrapper<Shot>().eq(Shot::getProjectId, projectId));
        shotMapper.delete(new LambdaQueryWrapper<Shot>().eq(Shot::getProjectId, projectId));
        episodeMapper.delete(new LambdaQueryWrapper<Episode>().eq(Episode::getProjectId, projectId));
    }

    private String buildSnapshot(String projectName, String fileName, List<ImportedEpisode> eps) {
        ObjectNode content = om.createObjectNode();
        content.put("title", projectName + "·导入剧本");
        content.put("logline", "导入自文件「" + fileName + "」，共 " + eps.size() + " 集。");
        ArrayNode arr = content.putArray("episodes");
        for (ImportedEpisode e : eps) {
            ObjectNode o = arr.addObject();
            o.put("episodeNo", e.episodeNo);
            o.put("title", e.title);
            o.put("logline", "");
            o.put("scenes", e.scenes.size());
        }
        return content.toString();
    }

    private String toStringsJson(List<String> list) {
        ArrayNode arr = om.createArrayNode();
        for (String s : list) {
            arr.add(s);
        }
        return arr.toString();
    }

    private String dialoguesJson(List<Pair> dialogues) {
        ArrayNode arr = om.createArrayNode();
        for (Pair p : dialogues) {
            ObjectNode o = arr.addObject();
            o.put("speaker", p.speaker);
            o.put("line", p.line);
        }
        return arr.toString();
    }

    static String slice(String s, int max) {
        if (s == null) {
            return "";
        }
        int[] cps = s.codePoints().limit(max).toArray();
        return new String(cps, 0, cps.length);
    }

    /* ---------------- 内部结构 ----------------
       [B6] 由 private 提升为 public：视频拆解（VideoReverseService）产出的「集-幕」层级
       直接复用这套结构 + persistParsed 落库链，避免再写第二份 episodes/scenes 写入逻辑。 */

    public record Pair(String speaker, String line) {
    }

    public record ImportedEpisode(int episodeNo, String title, List<ImportedScene> scenes,
                                  List<String> unclassified) {
    }

    /** 可变 content（解析期按行序累积动作/旁白/对白）、可变 dn/io（解析完按整段内容二次推断） */
    public static final class ImportedScene {
        final int sceneNo;
        final String title;
        String dn;
        String io;
        final List<String> chars;
        final List<String> props;
        String content;
        final List<Pair> dialogues;

        public ImportedScene(int sceneNo, String title, String dn, String io, List<String> chars,
                             List<String> props, String content, List<Pair> dialogues) {
            this.sceneNo = sceneNo;
            this.title = title;
            this.dn = dn;
            this.io = io;
            this.chars = chars;
            this.props = props;
            this.content = content;
            this.dialogues = dialogues;
        }

        /** [v133g] 按行序追加内容（动作/旁白/对白统一进 content） */
        void appendContent(String line) {
            if (line == null || line.isEmpty()) {
                return;
            }
            this.content = (this.content == null || this.content.isEmpty())
                    ? line : this.content + "\n" + line;
        }

        public int sceneNo() {
            return sceneNo;
        }

        public String title() {
            return title;
        }

        public String dayNight() {
            return dn;
        }

        public String indoorOutdoor() {
            return io;
        }

        public List<String> chars() {
            return chars;
        }

        public List<String> props() {
            return props;
        }

        public String content() {
            return content;
        }

        public List<Pair> dialogues() {
            return dialogues;
        }
    }

    public record Err(int line, String reason, String text) {
    }

    public record Parsed(List<ImportedEpisode> episodes, List<Err> errors,
                         /* [v280] 标签：只有 AI 识别会给；正则识别 + 视频拆解恒为空 */
                         List<String> tags) {
        /** 兼容构造：不产出标签的调用点（正则识别 / 视频拆解）不用改 */
        public Parsed(List<ImportedEpisode> episodes, List<Err> errors) {
            this(episodes, errors, new ArrayList<>());
        }
    }
}
