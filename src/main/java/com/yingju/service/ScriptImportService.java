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
import com.yingju.entity.Episode;
import com.yingju.entity.Project;
import com.yingju.entity.Scene;
import com.yingju.entity.Script;
import com.yingju.entity.Shot;
import com.yingju.mapper.ApiCallLogMapper;
import com.yingju.mapper.EpisodeMapper;
import com.yingju.mapper.SceneMapper;
import com.yingju.mapper.ScriptMapper;
import com.yingju.mapper.ShotMapper;
import com.yingju.security.LoginUser;
import com.yingju.util.DocxTemplate;
import com.yingju.util.Secure;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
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

    private static final Pattern RE_EP = Pattern.compile("^\\s*(?:第\\s*(\\d+)\\s*集|EP\\s*(\\d+)|Episode\\s*(\\d+))\\s*[：:]?\\s*(.*)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern RE_SCENE = Pattern.compile("^\\s*(?:场景|Scene)\\s*[：:]\\s*(.+)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern RE_CHARS = Pattern.compile("^\\s*人物\\s*[：:]\\s*(.+)$");
    private static final Pattern RE_PROPS = Pattern.compile("^\\s*道具\\s*[：:]\\s*(.+)$");
    // [v133g] 添加「系统提示音」等常见剧本括号标注；再加一个宽松兜底：任意（xxx）格式未命中特定关键词也当旁白
    private static final Pattern RE_NARR = Pattern.compile("^\\s*[（(]\\s*(?:旁白|画外音|OS|VO|系统提示音|系统提示|内心独白|独白)\\s*[)）]\\s*(.+)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern RE_NARR_FALLBACK = Pattern.compile("^\\s*[（(]\\s*([^)）]+)\\s*[)）]\\s*(.+)$", Pattern.CASE_INSENSITIVE);
    /** 旁白兜底需排除的元标注（注/备注/说明 等） */
    private static final Pattern RE_NARR_SKIP_KEY = Pattern.compile("^(?:注|备注|说明|提示|Tips?|Note)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern RE_DLG = Pattern.compile("^\\s*(?!场景|Scene|人物|道具|第)([^：:]{1,20})\\s*[：:]\\s*(.+)$");
    /** 行含 场景/人物/道具 时不被误判为分集行 */
    private static final Pattern RE_EP_SKIP = Pattern.compile("场景|人物|道具");
    /** [v133g] 元标注行（以 | 开头，如 |（注：...）），跳过不解析 */
    private static final Pattern RE_META = Pattern.compile("^\\s*\\|");

    private final ProjectService projectService;
    private final EpisodeMapper episodeMapper;
    private final SceneMapper sceneMapper;
    private final ShotMapper shotMapper;
    private final ScriptMapper scriptMapper;
    private final ApiCallLogMapper apiCallLogMapper;
    private final AssetGenService assetGenService;
    private final ObjectMapper om;

    public ScriptImportService(ProjectService projectService, EpisodeMapper episodeMapper,
                               SceneMapper sceneMapper, ShotMapper shotMapper, ScriptMapper scriptMapper,
                               ApiCallLogMapper apiCallLogMapper, AssetGenService assetGenService,
                               ObjectMapper om) {
        this.projectService = projectService;
        this.episodeMapper = episodeMapper;
        this.sceneMapper = sceneMapper;
        this.shotMapper = shotMapper;
        this.scriptMapper = scriptMapper;
        this.apiCallLogMapper = apiCallLogMapper;
        this.assetGenService = assetGenService;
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
        if (projectId == null || projectId.isBlank()) {
            throw ApiException.badRequest("缺少 project_id");
        }
        if (fname == null || !fname.toLowerCase(Locale.ROOT).matches(".*\\.(docx|md|txt)$")) {
            throw ApiException.badRequest("仅支持 .docx / .md / .txt 格式");
        }
        if (data == null || data.length == 0) {
            throw ApiException.badRequest("缺少上传文件");
        }
        if (data.length > 5 * 1024 * 1024) {
            throw ApiException.badRequest("文件大小超过 5MB 限制");
        }
        Project project = projectService.requireOwned(projectId, user);
        String lower = fname.toLowerCase(Locale.ROOT);
        String raw;
        try {
            if (lower.endsWith(".docx")) {
                raw = extractDocxText(data);
            } else {
                raw = new String(data, java.nio.charset.StandardCharsets.UTF_8);
            }
        } catch (Exception e) {
            throw ApiException.badRequest("文件解析失败：" + e.getMessage());
        }
        if (raw == null || raw.trim().isEmpty()) {
            throw ApiException.badRequest("未能从文件中解析出文本内容");
        }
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
        String c = sc.content == null ? "" : sc.content;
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
    private static String inferDayNight(String desc, String content) {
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
    private static String inferIndoorOutdoor(String desc, String content) {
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
    private static String deriveTitle(String desc) {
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

    private static String slice(String s, int max) {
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

    public record Parsed(List<ImportedEpisode> episodes, List<Err> errors) {
    }
}
