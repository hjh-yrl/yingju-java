package com.yingju.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.yingju.common.ApiException;
import com.yingju.dto.Dtos;
import com.yingju.entity.ApiCallLog;
import com.yingju.entity.Asset;
import com.yingju.entity.AssetGenerationTask;
import com.yingju.entity.AssetGenerationTaskItem;
import com.yingju.entity.AssetImage;
import com.yingju.entity.BillingConfig;
import com.yingju.entity.Episode;
import com.yingju.entity.ModelCatalog;
import com.yingju.entity.PointsTransaction;
import com.yingju.entity.Project;   // [v174] 需求8：富化时注入项目设定（名称/背景/类型）
import com.yingju.entity.Scene;
import com.yingju.entity.Tenant;
import com.yingju.entity.ThirdPartyCallLog;
import com.yingju.entity.User;
import com.yingju.mapper.ApiCallLogMapper;
import com.yingju.mapper.AssetGenerationTaskItemMapper;
import com.yingju.mapper.AssetGenerationTaskMapper;
import com.yingju.mapper.AssetImageMapper;
import com.yingju.mapper.AssetMapper;
import com.yingju.mapper.BillingConfigMapper;
import com.yingju.mapper.EpisodeMapper;
import com.yingju.mapper.ModelCatalogMapper;
import com.yingju.mapper.PointsTransactionMapper;
import com.yingju.mapper.ProjectMapper;   // [v174] 需求8
import com.yingju.mapper.SceneMapper;
import com.yingju.mapper.TenantMapper;
import com.yingju.mapper.ThirdPartyCallLogMapper;
import com.yingju.mapper.UserMapper;
import com.yingju.security.LoginUser;
import com.yingju.storage.StorageService;
import com.yingju.util.AssetImages;
import com.yingju.util.Secure;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
// [v162e-4] 弹性线程池（替代原 ExecutorService/Executors 固定池，支持运行期改并发度）
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger; // [v162] 并发生图计数器
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
/* [v230] 造型反推任务化：合并 ref_images 需要这三个节点类型 + Mappers.objectNode
   （🔴 不能用 Mappers.parseMap：它把数组字段读成空串，回写等于清空用户所有参考图） */
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.yingju.dto.Mappers;

/**
 * 资产生成任务引擎（B3 批，语义对齐线上 scheduleAssetGeneration / runAssetGenerationTask /
 * advanceAssetGenerationTask / persistImageToStorage + 单张生成分支）：
 *  - 调度：候选（前端勾选或从剧本 scenes 提取人物/场地/道具）-> 图像模型解析（显式 > 默认 > 首个）-> 积分预检
 *    -> 建 asset_generation_tasks + items（running），随即触发一轮续跑；
 *  - 续跑：无后台驻留。前端轮询 generation-task/{id} 或 generation-tasks 作为触发器调用 tryResume(taskId)；
 *    单飞锁 + 每轮最多推进 N 张（N 读系统配置 asset.image.batchSize，默认 20，后台可改热生效；
 *    原为硬编码常量 3）+ 原子 pending->running 占位防双扣费；
 *    成功推进 -> 5s 快速续跑；空转/并发冲突 -> 指数退避 30s→60s→120s→300s 封顶（DB next_resume_at 节流）；
 *    运行中超 10min 的明细（冻结遗留、已扣费未回写）退款置 failed；任务行超 30min 无推进由查询侧收口 failed；
 *  - 计费：image 节点 tokenMultiplier x tokenToCredit x 100000 tokens；逐张乐观锁预扣 -> 成功 consume / 失败全额退款；
 *    演示渠道（无 key）模拟占位图 0 计费（已扣即退）；
 *  - 转存：图片 URL / dataURL / 裸 base64 -> 本地 Storage（assets/{assetId}_{taskId前12}.png），失败回退原 URL。
 */
@Service
public class AssetGenService {

    private static final Logger log = LoggerFactory.getLogger(AssetGenService.class);
    /** [v162] 每轮最多推进张数。
     *  用户反馈（优化点5）：「资产生图图片改成并发执行，不要一个个的去生成」——
     *  原先固定 1 张/轮，一条 12 个资产的剧本要「前端轮询 4s × 12 轮 ≈ 1 分钟起」才出完图，
     *  体感就是「一张一张慢慢刷」。现改为每轮并行推进多张。
     *
     *  🔴 [v162e-4] 该值**不再是常量来源**，改为读系统配置（后台可改、热生效，默认 20）。
     *  见 {@link #batchSize()} / SysConfigService#KEY_IMAGE_BATCH_SIZE。
     *  注意：仅「把线程池调大」并不够 —— 改前实测 4 张图「同时起跑却耗时 39.7→69.7→124.8 累加」，
     *  真凶是同 key 请求在 {@link com.yingju.util.KeyGate} 处被排成一队（原硬编码并发=1）。
     *  所以本值（提交侧）与 KeyGate 并发（出网侧）必须**同时**放开，缺一不可。 */
    private static final int RESUME_BATCH_SIZE_FALLBACK = 20;
    /** [v162] 单请求最多并发续跑任务数。🔴 [v162e-4] 改为读配置，此处仅作读配置失败时的兜底。 */
    private static final int MAX_CONCURRENT_RESUMES_FALLBACK = 3;
    /** running 明细超过该时长视为执行中断（环境冻结），退款置 failed */
    private static final long STUCK_ITEM_MS = 10L * 60 * 1000;
    /** [v162e] 明细 `error` 字段的内部哨兵：表示「本张已真实扣费」。
     *  僵尸清理据此跳过退款，避免「出网挂住→清理」把已扣的钱再退一遍（等于白送一张图）。
     *  以 U+0001 开头，正常错误文案不可能撞上；最终态会被真实中文原因覆盖，不外泄给用户。 */
    private static final String PAID_MARK = "\u0001paid";
    private static final int IMG_EST_TOKENS = 100000;
    /** [v162e-6] 后台提示词富化的**兜底**独占窗口（next_resume_at 前移量）。
     *  ⚠️ [v170] 这只是**兜底**，不再是主闸门 —— 主闸门是内存状态 {@link #enriching}。
     *  详见 {@link #ENRICH_HARD_CAP_MS} 的说明（keep-alive 刷新该时刻即可随时延长，
     *  所以主闸门必须能在富化进行中不断续期，而 next_resume_at 做不到）。 */
    private static final long ENRICH_WINDOW_MS = 45L * 1000;
    /** [v170] 富化的**硬上限**：单个任务最多独占这么久，超时必然放行。
     *  为什么需要它：主闸门 {@link #enriching} 是内存状态，加了「每轮刷新 next_resume_at」
     *  的续期机制后，万一富化线程卡死/异常未清理，必须有硬上限兜底，绝不能让任务永久卡住
     *  （宁可退化为「名称兜底出图」，也不能不推进）。 */
    private static final long ENRICH_HARD_CAP_MS = 180L * 1000;
    private static final long MAX_IMG_BYTES = 20L * 1024 * 1024;
    private static final Pattern DATA_URL = Pattern.compile("^data:image/(\\w+);base64,");
    private static final Pattern B64_LIKE = Pattern.compile("^[A-Za-z0-9+/=\\s]+$");

    private final AssetMapper assetMapper;
    private final AssetGenerationTaskMapper taskMapper;
    private final AssetGenerationTaskItemMapper itemMapper;
    private final UserMapper userMapper;
    private final TenantMapper tenantMapper;
    private final BillingConfigMapper billingConfigMapper;
    private final ModelCatalogMapper catalogMapper;
    private final ApiCallLogMapper apiCallLogMapper;
    private final PointsTransactionMapper txMapper;
    private final ThirdPartyCallLogMapper thirdPartyLogMapper;
    private final EpisodeMapper episodeMapper;
    private final SceneMapper sceneMapper;
    private final ModelGatewayService gateway;
    private final StorageService storage;
    /** [v73] 资产图片历史（自动生成的资产同样留图，便于多图查看与审核） */
    private final AssetImageMapper imageMapper;
    /** [v77] 视觉风格：批量生成时按项目所选风格追加风格定义 */
    private final VisualStyleService visualStyleService;
    /** [v174] 需求8：提示词提取时读取项目「剧本设定」（名称/一句话简介/背景/类型/比例），
     *  让生成的资产提示词贴合剧本世界观，而不是只看零散的角色名。 */
    private final ProjectMapper projectMapper;
    /** [v78] 任务提示词模板：资产生图按 admin 模板渲染（无启用模板回退内置拼接） */
    private final PromptTemplateService promptTemplateService;
    /** [B6-需求3] 火山虚拟人像库同步 */
    private final VolcAssetService volcAssetService;

    /** [v162e-4] 单张图的并行执行池：让同一条任务的 N 张图同时生成（不再串行等前一张出图）。
     *  与 resumeExecutor 分离，避免「任务级并发」和「图片级并发」互相挤占。
     *
     *  🔴 [v162e-4] 改为**弹性池**（原为 newFixedThreadPool(RESUME_BATCH_SIZE)）。
     *  原写法把池大小钉死在构造时的常量上，运行期改配置也不生效（必须重启），
     *  且当时常量只有 3 —— 用户明确要求「至少 20，最好后台可配」。
     *  现用 SynchronousQueue + 上限 {@link #IMAGE_POOL_MAX} 的弹性池：
     *  提交多少张就地起多少线程（上限内），batchSize 配置改大后**无需重启**立刻生效。
     *  ⚠️ 上限仍是硬顶（64），防止管理员把 batchSize 填成天文数字后线程爆表把机器打挂；
     *  SysConfigService.imageBatchSize() 已同步夹在 [1,64]。 */
    private static final int IMAGE_POOL_MAX = 64;
    private final ThreadPoolExecutor imageExecutor = new ThreadPoolExecutor(
            0, IMAGE_POOL_MAX, 60L, TimeUnit.SECONDS, new SynchronousQueue<>(), r -> {
                Thread t = new Thread(r, "asset-image-gen");
                t.setDaemon(true);
                return t;
            }, new ThreadPoolExecutor.CallerRunsPolicy());
    /** [v162e-4] 任务级续跑池：同样改为弹性（上限 {@link #RESUME_POOL_MAX}），随 taskConcurrency 配置变化。 */
    private static final int RESUME_POOL_MAX = 16;
    private final ThreadPoolExecutor resumeExecutor = new ThreadPoolExecutor(
            0, RESUME_POOL_MAX, 60L, TimeUnit.SECONDS, new SynchronousQueue<>(), r -> {
                Thread t = new Thread(r, "asset-task-resume");
                t.setDaemon(true);
                return t;
            }, new ThreadPoolExecutor.CallerRunsPolicy());
    /** [v162e-6] 提示词富化专用池（LLM 调用）。
     *  🔴 为什么必须独立成池：`POST /assets/generate-batch` 原先在**请求线程**里同步跑
     *  {@link #enrichPrompts}（一次 chat 调用，实测 **28.8s**）→ 前端 `await` 被卡住 28 秒，
     *  弹窗不关、任务不出现在列表 —— 用户报的「点了没反应 / 任务列表没立刻加上」就是它。
     *  现在改为：**先落库、立刻返回 taskId**，LLM 富化丢到这个池里跑，跑完再回写明细 desc_hint。
     *  用 SynchronousQueue + 上限 8（每次提交就是一个任务，8 个任务同时在富化足够；
     *  满了走 CallerRunsPolicy 退化为同步，不会丢任务）。 */
    private static final int ENRICH_POOL_MAX = 8;
    private final ThreadPoolExecutor enrichExecutor = new ThreadPoolExecutor(
            0, ENRICH_POOL_MAX, 60L, TimeUnit.SECONDS, new SynchronousQueue<>(), r -> {
                Thread t = new Thread(r, "asset-enrich-prompt");
                t.setDaemon(true);
                return t;
            }, new ThreadPoolExecutor.CallerRunsPolicy());
    /** [v162e-4] 系统配置（生图并发度 / 上游密钥并发度均由此读取，后台可改、热生效）。 */
    private final SysConfigService sysConfig;
    /** 单飞锁：taskId -> 进行中的续跑协程 */
    private final Set<String> inFlight = ConcurrentHashMap.newKeySet();
    /** [v170] 富化独占窗口（taskId -> 窗口截止时刻，毫秒）。
     *
     *  <p>🔴 为什么必须新增它（用户 2026-10-14 报障：「导入剧本自动生成资产时，
     *  角色资产和场地资产没有提取角色提示词再去生成，道具资产反而是有的」）：
     *  <p>原先「富化期间不许出图」**只靠** `task.next_resume_at = now + 45s` 一道闸门，
     *  而它有两个致命弱点：
     *  <ol>
     *    <li>{@link #tryResume} **故意不看 nextResumeAt**（它的语义是「无视节流、立即推一轮」），
     *        闸门只在 {@code AssetService} 的查询侧 `isDue()` 生效 —— 任何服务端内部直调都能绕过
     *        （此类坑本项目已有前车之鉴，见 {@link #notDueYet} 的注释）。</li>
     *    <li><b>实测富化耗时 ≥ 窗口时长</b>：富化走 chat 出网，与分镜/镜头生成**共用同一个
     *        provider key**，在 {@link com.yingju.util.KeyGate} 处排同一条队 → 实测某次
     *        schedule 于 11:45:20 建立（窗口至 11:46:05），而富化请求 11:46:09 才发出、
     *        11:46:28 才开始出图。窗口一过，查询侧轮询立刻取满 `batchSize`(20) 张并
     *        在富化**之前**就把任务快跑完了 —— 这 20 张拿的是「名称」兜底当提示词，
     *        富化结果事后才写回，且只写到**仍是 pending** 的行。
     *        <br>实测现场：47 条明细中前 20 条（13 人物 + 7 场地）desc_hint == 名称，
     *        后 27 条（5 场地 + 22 道具）正常 —— <b>与 batchSize=20 严格吻合</b>，
     *        这正是否定「按类型分流」的决定性证据（用户看到的「角色/场地没有、道具有」
     *        只是「前 20 条恰好都是人物+场地」的巧合）。</li>
     *  </ol>
     *  <p>所以主闸门改为内存显式状态：富化**开始前置位**（在请求线程里同步置，
     *  杜绝「HTTP 还没发出就已被轮询绕过」的窄窗），**结束后移除**，且期间每轮刷新
     *  `next_resume_at` 续期 → 窗口随富化真实耗时自适应延长，不再受 45s 定长限制。
     *  <p>兜底：即便状态因异常未清理，也有 {@link #ENRICH_HARD_CAP_MS} 硬上限 / 进程重启
     *  （内存态归零）放行 —— 最坏退化为「名称兜底出图」，绝不卡死。
     *  <p>跨重启丢失内存态的代价可接受：stale 的 `next_resume_at`（残留的富化窗口）本身
     *  仍会在下一轮查询时被 `isDue()` 挡到窗口结束，两套闸门叠加而非互斥。 */
    private final Map<String, Long> enriching = new ConcurrentHashMap<>();

    /**
     * [v185] 剧本表 reader —— 只为读 {@code scripts.content.characterDescriptions}。
     *
     * <p>为什么要读它当出图提示词：本类原先的人物候选提示词**直接取角色名**
     * （{@code charSeen.put(name, name)}，v135 的做法），模型只能靠名字猜形象，
     * 与剧本完全脱节 —— 而 {@link AssetService} 的候选提取早已用「剧本角色描述」当提示词
     * （v118）。两条路径口径不一致，导致「同一批角色，从资产页生成比从剧本自动生成更像」。
     * 剧本第 6 步「角色描绘」会把这些描述**在剧本生成时**就写好，此处对齐即可直接受益。
     */
    private final com.yingju.mapper.ScriptMapper scriptMapper;
    /** [v185] 解析剧本快照 JSON（ObjectMapper 的 readTree 线程安全，可复用） */
    private static final ObjectMapper OM = new ObjectMapper();

    public AssetGenService(AssetMapper assetMapper, AssetGenerationTaskMapper taskMapper,
                           AssetGenerationTaskItemMapper itemMapper, UserMapper userMapper,
                           TenantMapper tenantMapper, BillingConfigMapper billingConfigMapper,
                           ModelCatalogMapper catalogMapper, ApiCallLogMapper apiCallLogMapper,
                           PointsTransactionMapper txMapper, ThirdPartyCallLogMapper thirdPartyLogMapper,
                           EpisodeMapper episodeMapper, SceneMapper sceneMapper,
                           ModelGatewayService gateway, StorageService storage,
                           AssetImageMapper imageMapper, VisualStyleService visualStyleService,
                           PromptTemplateService promptTemplateService, VolcAssetService volcAssetService,
                           SysConfigService sysConfig, ProjectMapper projectMapper,
                           com.yingju.mapper.ScriptMapper scriptMapper) {
        this.assetMapper = assetMapper;
        this.taskMapper = taskMapper;
        this.itemMapper = itemMapper;
        this.userMapper = userMapper;
        this.tenantMapper = tenantMapper;
        this.billingConfigMapper = billingConfigMapper;
        this.catalogMapper = catalogMapper;
        this.apiCallLogMapper = apiCallLogMapper;
        this.txMapper = txMapper;
        this.thirdPartyLogMapper = thirdPartyLogMapper;
        this.episodeMapper = episodeMapper;
        this.sceneMapper = sceneMapper;
        this.gateway = gateway;
        this.storage = storage;
        this.imageMapper = imageMapper;
        this.visualStyleService = visualStyleService;
        this.projectMapper = projectMapper;   // [v174] 需求8
        this.scriptMapper = scriptMapper;     // [v185] 读剧本角色描绘当出图提示词
        this.promptTemplateService = promptTemplateService;
        this.volcAssetService = volcAssetService;
        this.sysConfig = sysConfig;
    }

    /** [v162e-4] 本轮并行张数：优先读系统配置（后台可改、热生效），异常时兜底常量。 */
    private int batchSize() {
        try {
            return sysConfig.imageBatchSize();
        } catch (Exception e) {
            return RESUME_BATCH_SIZE_FALLBACK;
        }
    }

    /** [v162e-4] 同时续跑的任务数：优先读系统配置，异常时兜底常量。 */
    private int taskConcurrency() {
        try {
            return sysConfig.imageTaskConcurrency();
        } catch (Exception e) {
            return MAX_CONCURRENT_RESUMES_FALLBACK;
        }
    }

    /** [v162e-5] 新增 createdAt / children：
     *  createdAt 让前端提交成功后**立刻乐观插入任务树**（毫秒级出现，不等轮询）；
     *  children 是本次要生成的资产清单（前端勾选的候选），前端直接拿它渲染树的第一层子项。 */
    public record ScheduleResult(boolean started, String warning, String taskId, int total,
                                 String createdAt, List<Dtos.BatchGenChild> children) {
        /* 兼容旧调用点：不带 createdAt/children 时按空处理 */
        public ScheduleResult(boolean started, String warning, String taskId, int total) {
            this(started, warning, taskId, total, "", new ArrayList<>());
        }
    }

    public record SingleGenResult(String imageUrl, boolean simulated) {
    }

    /* ================= 调度：generate-batch ================= */

    public ScheduleResult schedule(LoginUser user, String projectId, String modelCodeRaw,
                                   String assetTypesRaw, List<Dtos.BatchCandidate> candidates) {
        Map<String, String> typeMap = Map.of("character", "人物", "location", "场地", "prop", "道具");
        List<String> types = new ArrayList<>();
        String raw = assetTypesRaw == null || assetTypesRaw.isBlank() ? "character,location,prop" : assetTypesRaw;
        for (String s : raw.split(",")) {
            s = s.trim();
            if (typeMap.containsKey(s)) {
                types.add(s);
            }
        }
        if (types.isEmpty()) {
            return new ScheduleResult(false, "未指定有效的资产类型", "", 0);
        }
        List<Dtos.CandidateDto> jobs = new ArrayList<>();
        if (candidates != null && !candidates.isEmpty()) {
            /* [v173-需求3] 🔴 删除原 `cap >= 50` 硬编码截断。
               用户报障：「测试项目 123 自动生成列表里面有一百多个资产，但是我点击自动生成的时候
               最多才五十个进任务」—— 真因就是这里：候选列表（autoCandidates）不设上限、
               前端默认全选（实测 107 个），但提交到本方法后被 `if (cap >= 50) break;` 砍到 50，
               于是「列表 107 个、进任务只有 50 个」，用户看到的数字对不上。
               现改为**不截断**，前端勾选了多少就建多少条明细。
               ⚠️ 代价说明：明细数 = 出图张数 × 单价（image 节点 200 积分/张），
               107 项即 21400 积分。下方 `balance < totalNeed` 已做整批余额校验，
               余额不足会**整体拒绝并明确回报所需/当前积分**，不会出现「扣一半停住」。
               并发上限由 batchSize（每轮张数，默认 20）与 imageExecutor(64) 控制，与候选总数无关。 */
            for (Dtos.BatchCandidate c : candidates) {
                String n = c.name() == null ? "" : c.name().trim();
                if (n.isEmpty()) {
                    continue;
                }
                String kind = c.kind() == null || c.kind().isBlank() ? "道具" : c.kind();
                String desc = c.desc() == null || c.desc().isBlank() ? n : c.desc().trim();
                jobs.add(new Dtos.CandidateDto(kind, cut(n, 40), desc, false));
            }
        }
        if (jobs.isEmpty()) {
            jobs = extractCandidates(projectId, types);
        }
        if (jobs.isEmpty()) {
            return new ScheduleResult(false, "未能从剧本中提取到可生成的资产", "", 0);
        }
        /* [v162e-6] 🔴 LLM 提示词富化**移出请求线程**（原先在这里同步跑，实测 28.8s → 前端 await
           被卡死 28 秒，弹窗不关、任务不出现）。现在：先用「名称」当兜底 desc 落库并立刻返回，
           LLM 富化丢后台跑，跑完回写 desc_hint，不阻塞提交响应。
           兜底 desc = 名称，与原先 enrich 失败时的回退行为一致，出图质量不降级。
           [v170] 🔴 富化期间挡出图的闸门在任务行落库之后置位（见下方 beginEnrich 调用点）。 */
        final List<Dtos.CandidateDto> jobsForEnrich = new ArrayList<>(jobs);
        // 图像模型：参数 > image 默认 > 首个可用
        ModelCatalog modelRow = null;
        String mc = modelCodeRaw == null ? "" : modelCodeRaw.trim();
        if (!mc.isEmpty()) {
            modelRow = catalogMapper.selectOne(new LambdaQueryWrapper<ModelCatalog>()
                    .eq(ModelCatalog::getModelCode, mc)
                    .eq(ModelCatalog::getStatus, "enabled")
                    .last("limit 1"));
        }
        if (modelRow == null) {
            modelRow = catalogMapper.selectOne(new LambdaQueryWrapper<ModelCatalog>()
                    .eq(ModelCatalog::getModelType, "image")
                    .eq(ModelCatalog::getStatus, "enabled")
                    .eq(ModelCatalog::getIsDefault, 1)
                    .last("limit 1"));
        }
        if (modelRow == null) {
            modelRow = catalogMapper.selectOne(new LambdaQueryWrapper<ModelCatalog>()
                    .eq(ModelCatalog::getModelType, "image")
                    .eq(ModelCatalog::getStatus, "enabled")
                    .last("limit 1"));
        }
        if (modelRow == null) {
            return new ScheduleResult(false, "暂无可用图像模型，已跳过自动资产生成（可在模型目录配置）", "", 0);
        }
        String modelCodeUsed = modelRow.getModelCode() == null ? "" : modelRow.getModelCode();
        String modelNameUsed = modelRow.getModelName() == null || modelRow.getModelName().isBlank()
                ? modelCodeUsed : modelRow.getModelName();
        int imgCost = imageCost();
        User fresh = userMapper.selectById(user.id());
        int balance = fresh == null || fresh.getCredits() == null ? 0 : fresh.getCredits();
        int totalNeed = imgCost * jobs.size();
        if (balance < totalNeed) {
            return new ScheduleResult(false,
                    "积分不足以自动生成资产（需 " + totalNeed + "，当前 " + balance + "），请充值后在资产库手动触发", "", 0);
        }
        /* [v174-需求7] 🔴 顺序固化：① 资产新建 → ② 提示词提取 → ③ 资产生成。
           这里先为每个候选把**资产行**落库（同名同类型已存在则复用，不重复建），于是：
             · 资产库里立刻出现「已建立、待生成」的条目 —— 用户在出图前就能看到资产已经新建了；
             · 富化结束由 writeBackDescHints 回写该行的 description（= 提示词提取的产物）；
             · 最后 generateOneImage 按 (project_id, name, kind) 命中本行复用，只把图写进 image_url。
           为什么提前建行不会产生重复资产：出图侧本来就有同名去重（v137），这里只是把它提前。
           ⚠️ review_status 必须与 generateOneImage 的 isNew 分支一致（approved），
              否则「外层列表显示草稿、图片历史显示已批准」两处自相矛盾（v163-需求1 踩过）。 */
        Map<String, String> assetIdByKey = new LinkedHashMap<>();
        Date assetCreatedAt = new Date();
        for (Dtos.CandidateDto j : jobs) {
            String seedKind = j.kind() == null || j.kind().isBlank() ? "道具" : j.kind();
            String seedName = cut(nz(j.name()), 40);
            if (seedName.isBlank()) {
                continue;
            }
            String seedKey = seedKind + "\u0000" + seedName;
            if (assetIdByKey.containsKey(seedKey)) {
                continue;   // 同批内重名（视频拆解清单里很常见）只建一行
            }
            Asset seeded = assetMapper.selectOne(new LambdaQueryWrapper<Asset>()
                    .eq(Asset::getProjectId, projectId)
                    .eq(Asset::getName, seedName)
                    .eq(Asset::getKind, seedKind)
                    .last("limit 1"));
            if (seeded != null) {
                assetIdByKey.put(seedKey, seeded.getId());
                continue;
            }
            Asset draft = new Asset();
            draft.setId(Secure.uuid());
            draft.setUserId(user.id());
            draft.setProjectId(projectId);
            draft.setKind(seedKind);
            draft.setName(seedName);
            /* description 先留空：等提示词提取完成由 writeBackDescHints 回填（需求7 的第 ② 步） */
            draft.setDescription("");
            draft.setImageUrl("");
            draft.setStatus("pending");
            draft.setTags("[\"自动生成\"]");
            draft.setVisibility("private");
            draft.setPublicStatus("private");
            draft.setRejectReason("");
            draft.setReviewStatus("approved");
            draft.setCreatedAt(assetCreatedAt);
            assetMapper.insert(draft);
            assetIdByKey.put(seedKey, draft.getId());
        }

        Date now = new Date();
        String taskId = Secure.uuid();
        AssetGenerationTask task = new AssetGenerationTask();
        task.setId(taskId);
        task.setUserId(user.id());
        task.setProjectId(projectId);
        task.setModelCode(modelCodeUsed);
        task.setModelName(modelNameUsed);
        task.setAssetTypes(String.join(",", types));
        task.setTotal(jobs.size());
        task.setDone(0);
        task.setFailed(0);
        /* [v174-需求7] 🔴 状态机闸门：建任务时先落 `enriching`（提示词提取中），
           富化线程跑完才 CAS 成 `running` 放行出图。
           为什么用状态而不是继续加长时间窗：tryResume/advance 都只认 `running`，
           所以只要还是 enriching，**任何实例**（包括并行的第二个后端进程）都推进不了 ——
           这是 v170 的内存闸门做不到的（进程级状态，跨实例会被穿透，见 §28a 实测）。
           前端看到的是「资产生成 · 提示词提取中」，阶段对用户可见（所见即所得）。 */
        task.setStatus("enriching");
        task.setError("");
        task.setCreditsTotal(0);
        task.setResumeAttempts(0);
        /* [v162e-6] 🔴 nextResumeAt 前移一个「富化窗口」，挡住查询侧轮询在这期间触发首轮出图。
           为什么必须挡：富化在后台线程跑（约 30s），若轮询侧此刻就 tryResume，图片会拿
           兜底的「名称」当提示词出图 → 质量降级。窗口内先由富化任务独占，跑完立刻回拨 now 推进。
           窗口结束未跑完（进程崩溃等）→ 轮询自然接管，退化为「名称兜底」出图，不会永久卡死。 */
        task.setNextResumeAt(new Date(now.getTime() + ENRICH_WINDOW_MS));
        task.setCreatedAt(now);
        task.setUpdatedAt(now);
        taskMapper.insert(task);
        int seq = 0;
        for (Dtos.CandidateDto j : jobs) {
            AssetGenerationTaskItem item = new AssetGenerationTaskItem();
            item.setId(Secure.uuid());
            item.setTaskId(taskId);
            /* [v174-需求7] kind/name 与上面预建的资产行**同一口径**（kind 兜底「道具」、name 截断 40），
               并把刚建好的资产行 id 直接关联到明细 —— 出图时按此复用，不再新建第二行。 */
            String itemKind = j.kind() == null || j.kind().isBlank() ? "道具" : j.kind();
            String itemNameKey = cut(nz(j.name()), 40);
            item.setKind(itemKind);
            item.setName(j.name());
            item.setDescHint(j.desc() == null ? j.name() : j.desc());
            item.setStatus("pending");
            item.setImageUrl("");
            item.setError("");
            item.setAssetId(assetIdByKey.getOrDefault(itemKind + "\u0000" + itemNameKey, ""));
            /* [v162-2] created_at 按候选顺序**递增 1ms**，而不是全部写同一个 now。
               原因有两条，都必须保证明细顺序 ≠ 随机：
               ① 「一键生成的首个资产 = 第 1 个候选」这个语义要能被稳定查出来
                  （advance() 用 `orderByAsc(createdAt)` 取首条明细来置 approved）。
                  若全部同毫秒，MySQL 排序退化成物理顺序/UUID 随机序 → 被判为「首个」的可能
                  是任何一张图（实测同一 now 下按 id 排序得到的是随机候选）。UUID 是随机的，
                  靠 id 兜底同样不稳定。
               ② 分轮取 pending（limit RESUME_BATCH_SIZE）也依赖该顺序，
                  递增后「第一批 = 前 3 个候选」，批次与候选顺序严格一致。 */
            item.setCreatedAt(new Date(now.getTime() + seq));
            item.setUpdatedAt(now);
            itemMapper.insert(item);
            seq++;
        }
        // [v162e-6] fire-and-forget：后台先做 LLM 提示词富化，回写 desc_hint 后再推进首轮出图。
        // 顺序不能反 —— 先出图会拿「名称」当提示词，质量降级（详见 ENRICH_WINDOW_MS 注释）。
        /* [v170] 🔴 现在**同步置位富化闸门**，把「落库 → 富化请求真正发出」这段窄窗也挡住。
        用户报障（v170）：角色/场地拿不到提示词、道具却有 —— 实测是富化落库后过了 49s 才
        真发出 HTTP（与分镜/镜头共用 provider key，在 KeyGate 排队），而闸门只有
        next_resume_at=now+45s，且 tryResume 故意不看它 → 窗口一过轮询立刻取满
        batchSize(20) 张并在富化之前跑完，这 20 张的全是「名称」兜底（实测前 20 条 == 名称，
        与 batchSize 严丝合缝）。beginEnrich 放在此处而非更早，是因为它要操作刚 insert 的任务行；
        但仍在**请求线程**内、且在返回 ScheduleResult 之前 → 前端拿到 taskId 时闸门已就位。 */
        beginEnrich(taskId);
        final String taskIdForEnrich = taskId;
        final String projectIdForEnrich = projectId;
        final LoginUser userForEnrich = user;
        enrichExecutor.submit(() -> {
            try {
                enrichPrompts(userForEnrich, projectIdForEnrich, jobsForEnrich);
                // 富化结果回写明细 desc_hint（按候选顺序与明细 createdAt 递增 1ms 对齐）
                writeBackDescHints(taskIdForEnrich, jobsForEnrich);
            } catch (Exception e) {
                log.warn("[v162e-6] 后台提示词富化失败 task={} err={}", taskIdForEnrich, e.toString());
            } finally {
                /* [v170] 先解除富化闸门（必须在回拨 next_resume_at 之前 —— 否则那一瞬间
                   闸门还在，tryResume 会被自己挡住，任务只能等下一次轮询，白白多等一轮）。 */
                endEnrich(taskIdForEnrich);
                /* [v174-需求7] 富化结束 → 把任务从 `enriching` **CAS** 推进到 `running`，
                   出图闸门到此才真正放行（需求7 的第 ③ 步）。
                   用 CAS（带 status 条件）保证并发/重复调用下只推进一次；
                   若任务已被取消或已被僵尸收口，CAS 命中 0 行、保持原状。
                   无论成败都要回拨 nextResumeAt 并触发首轮推进，否则任务会空转到窗口结束
                   （用户感知为「卡住」）。富化失败时 desc_hint 保持「名称」兜底，不阻塞出图。 */
                taskMapper.update(null, new LambdaUpdateWrapper<AssetGenerationTask>()
                        .set(AssetGenerationTask::getStatus, "running")
                        .set(AssetGenerationTask::getNextResumeAt, new Date())
                        .set(AssetGenerationTask::getUpdatedAt, new Date())
                        .eq(AssetGenerationTask::getId, taskIdForEnrich)
                        .eq(AssetGenerationTask::getStatus, "enriching"));
                tryResume(taskIdForEnrich);
            }
        });
        /* [v162e-5] 回传 createdAt + 子项清单，供前端毫秒级乐观插入任务树 */
        List<Dtos.BatchGenChild> seedChildren = new ArrayList<>();
        for (Dtos.CandidateDto j : jobs) {
            seedChildren.add(new Dtos.BatchGenChild(j.kind(), j.name()));
        }
        return new ScheduleResult(true, "", taskId, jobs.size(), Secure.fmtCn(now), seedChildren);
    }

    /* ================= 单飞续跑入口（由查询侧轮询触发） ================= */

    /**
     * [v162e] 任务级僵尸收口（由 AssetService 在查看任务详情/列表时调用）。
     * <p>为什么必须放在本类：只有这里持有 {@link #refund} 与 {@link #imageCost()}。
     * 原先由 AssetService 直接「置 failed」收口，有两个真实缺陷：
     * <ol>
     *   <li><b>吞钱</b>：置 failed 时既不退款也不清 running 明细 —— 已经真扣过费的图，
     *       钱直接消失（用户既拿不到图也拿不回积分）。</li>
     *   <li><b>残留孤儿明细</b>：它只把 <code>pending</code> 明细置 failed，卡住的
     *       <code>running</code> 明细原地保留；而任务一旦变 failed，{@link #advance} 会
     *       立刻 return，僵死清理再也跑不到 → 明细永久停在 running。</li>
     * </ol>
     * 本方法按明细的 PAID_MARK 哨兵分流：真扣过费的退款，没扣过的只置失败，
     * 并把 <b>pending + running 两类</b>明细全部收口，不留孤儿。
     * 幂等：调用方需先确认任务未收口（status=running 且已超时），收口后任务变 failed 即不再进入。
     */
    public void settleZombieTask(String taskId) {
        settleOpenItems(taskId, "failed", "failed",
                "执行中断（长时间无响应），已退款", "任务已终止", "资产生成-中断退款", "僵尸任务");
    }

    /**
     * [v187][bugfix-问题2] 用户取消任务时收口**未终结的全部明细**（含 running）。
     *
     * <p>🔴 原 `AssetService.cancelTask` 只把 `pending` 明细置 canceled，**running 的原地不动**：
     * 真机证据（task 16fed76a）：用户 10:22 取消后，明细「亲戚甲」仍是
     * `status=running + error=<PAID_MARK>`、无图、钱已扣且**永远不退** —— 因为任务已 canceled，
     * 后续任何推进/清理都进不去（advance 只认 running 的任务）。用户看到的是
     * 「我取消了，但它一直挂在那，积分也没回来」。
     */
    public void settleCanceledTask(String taskId) {
        settleOpenItems(taskId, "canceled", "failed",
                "已取消，已退款", "已取消", "资产生成-取消退款", "取消任务");
    }

    /**
     * 收口任务下所有未终结明细（pending + running）。真扣过费（PAID_MARK）的退款，没扣过的只改状态。
     *
     * @param pendingStatus pending 明细的目标状态（僵尸=failed / 取消=canceled）
     * @param runningStatus running 明细的目标状态（恒 failed：它代表一次真实执行被中断）
     */
    private void settleOpenItems(String taskId, String pendingStatus, String runningStatus,
                                 String paidReason, String freeReason, String refundNode, String tag) {
        AssetGenerationTask task = taskMapper.selectById(taskId);
        if (task == null) {
            return;
        }
        String userId = task.getUserId();
        List<AssetGenerationTaskItem> open = itemMapper.selectList(new LambdaQueryWrapper<AssetGenerationTaskItem>()
                .eq(AssetGenerationTaskItem::getTaskId, taskId)
                .in(AssetGenerationTaskItem::getStatus, List.of("pending", "running")));
        for (AssetGenerationTaskItem it : open) {
            boolean paid = "running".equals(it.getStatus()) && PAID_MARK.equals(it.getError());
            /* 带原 status 条件，保证并发下只有一方退款 */
            int rows = itemMapper.update(null, new LambdaUpdateWrapper<AssetGenerationTaskItem>()
                    .set(AssetGenerationTaskItem::getStatus, "running".equals(it.getStatus()) ? runningStatus : pendingStatus)
                    .set(AssetGenerationTaskItem::getError, paid ? paidReason : freeReason)
                    .set(AssetGenerationTaskItem::getUpdatedAt, new Date())
                    .eq(AssetGenerationTaskItem::getId, it.getId())
                    .eq(AssetGenerationTaskItem::getStatus, it.getStatus()));
            if (rows > 0 && paid) {
                refund(userId, task.getProjectId(), task.getModelCode(), imageCost(), refundNode);
                log.warn("[asset] {}退款 task={} item={} cost={}", tag, taskId, it.getName(), imageCost());
            }
        }
    }

    /**
     * [v166] 是否是「还没到续跑时间」的任务（富化窗口内 / 退避期内）。
     *
     * <p>存在的意义：{@link #tryResume} **故意不看 nextResumeAt**（它的历史语义就是
     * 「无视节流、立即推一轮」，前端轮询侧靠 {@code AssetService} 里的 isDue 自己过滤），
     * 这本身没错。但**服务端内部**（如流水线资产阶段）直接调 tryResume 就会绕过
     * nextResumeAt 这道节流 —— 于是 {@code schedule} 里那个「富化窗口」
     * （{@link #ENRICH_WINDOW_MS}）形同虚设：那个窗口的唯一作用就是挡住轮询侧在这 ~45s
     * 内触发首轮出图，一旦被绕过，图片会拿兜底的「名称」当提示词直接出图 → 画质降级。
     *
     * <p>判据：任务 {@code nextResumeAt > now} 即视为「未到期」。
     */
    /**
     * [v187][bugfix-问题2] 是否还有「僵死的 running 明细」需要收口。
     *
     * <p>为什么要有这个方法：{@link AssetService} 的续跑闸门原先只认
     * 「还有 pending 明细」，而 {@link #advance} 是**唯一**会执行僵死清理（{@link #STUCK_ITEM_MS}）
     * 的地方 —— 于是出现一个死结：某批次的所有明细一次性全部占位成 running（没有 pending），
     * 其中几张出网超时后明细留在 running → 闸门永远不放行 → 清理代码一次都跑不到 →
     * 任务永久 running、前端一直转圈，只能等 30 分钟的整任务僵尸收口（用户实测就是这样）。
     *
     * <p>判据与 {@link #advance} 里的清理口径**严格一致**（updated_at 超 {@link #STUCK_ITEM_MS}），
     * 否则会出现「闸门放行了但 advance 什么都不做」的空转。
     */
    public boolean hasStaleRunningItems(String taskId) {
        if (taskId == null) {
            return false;
        }
        List<AssetGenerationTaskItem> running = itemMapper.selectList(new LambdaQueryWrapper<AssetGenerationTaskItem>()
                .eq(AssetGenerationTaskItem::getTaskId, taskId)
                .eq(AssetGenerationTaskItem::getStatus, "running"));
        long nowMs = System.currentTimeMillis();
        for (AssetGenerationTaskItem it : running) {
            Date anchor = it.getUpdatedAt() == null ? it.getCreatedAt() : it.getUpdatedAt();
            if (anchor != null && nowMs - anchor.getTime() > STUCK_ITEM_MS) {
                return true;
            }
        }
        return false;
    }

    public boolean notDueYet(String taskId) {
        if (taskId == null) {
            return false;
        }
        AssetGenerationTask t = taskMapper.selectById(taskId);
        if (t == null) {
            return false;
        }
        Date due = t.getNextResumeAt();
        return due != null && due.after(new Date());
    }

    /** 触发一轮续跑：running + 单飞锁 + 线程池异步推进 */
    public void tryResume(String taskId) {
        if (taskId == null) {
            return;
        }
        /* [v170] 富化独占闸门（详细成因见 {@link #enriching} 的字段注释）。
           这是**主闸门**：富化期间一律不许出图，否则该批图会拿兜底的「名称」当提示词 →
           画质降级（实测 47 条里前 20 条中招，与 batchSize 严格吻合）。
           兜底：超过 ENRICH_HARD_CAP_MS 仍放行，防止富化线程卡死后任务永久不推进。 */
        if (inEnrichWindow(taskId)) {
            return;
        }
        AssetGenerationTask t = taskMapper.selectById(taskId);
        if (t == null || !"running".equals(t.getStatus())) {
            return;
        }
        /* [v230] 造型反推任务走**自己的派发**，绝不进资产出图分支：
           advance() 按 kind=人物/场地/道具 找资产行，反推的 kind 是「服饰/发型/鞋子」→ 必错。
           派发本身幂等（明细级 pending→running 原子占位），轮询侧重复触发安全；
           进程重启后残留的 pending 明细也正是靠这里续跑（不需要额外 daemon）。 */
        if (isReverseLookTask(t)) {
            dispatchReverseItems(taskId);
            return;
        }
        if (inFlight.size() >= taskConcurrency()) {
            return;
        }
        if (!inFlight.add(taskId)) {
            return;
        }
        resumeExecutor.submit(() -> {
            try {
                advance(taskId);
            } catch (Exception e) {
                log.warn("asset task advance error task={}: {}", taskId, e.getMessage());
            } finally {
                inFlight.remove(taskId);
            }
        });
    }

    /**
     * [v170] 富化期间**暂停出图（keep-alive）**：判断 + 续期一体，见 {@link #enriching}。
     *
     * <p>为什么用「读一次 + 顺手续期」而不是单独查一次：富化耗时受 {@link com.yingju.util.KeyGate}
     * 排队影响**不确定**（实测 28.8s ~ 49s），固定窗口挡不住。每次被查询侧轮询问到就
     * 把 next_resume_at 往后推，窗口便随富化的真实耗时自适应延长。
     *
     * @return true = 仍在富化中，**不要出图**
     */
    private boolean inEnrichWindow(String taskId) {
        Long until = enriching.get(taskId);
        if (until == null) {
            return false;
        }
        long nowMs = System.currentTimeMillis();
        if (nowMs > until) {
            /* 超硬上限：异常兜底，放行。
               ⚠️ 刻意不移除标记 —— 富化线程的 finally 才是唯一移除点，
               这里移除会让「卡死的富化线程」把标记永久留下（直到进程重启），
               反而是更差的结果；放行而不清理则是「退化为名称兜底出图」，可接受。 */
            log.warn("[v170] 富化超硬上限({}s)已过仍未见结束，放行出图（退化为名称兜底） task={}",
                    ENRICH_HARD_CAP_MS / 1000, taskId);
            return false;
        }
        /* [v170] 这行就是**原 bug 的现场证据**：一旦打印，说明富化耗时已超过 ENRICH_WINDOW_MS(45s)、
           DB 闸门已过期，是内存闸门在拦住「拿名称兜底出图」。修复前走的就是这条路径且直接放行。 */
        log.info("[v170] 富化进行中，挡住一轮出图 task={} 闸门剩余≈{}ms", taskId, until - nowMs);
        /* keep-alive：把 DB 上的窗口续到「本标记的有效期内」，让查询侧的 isDue() 与
           本内存闸门口径一致（否则 isDue 先到期、反复询问，虽不会出图但会空转打日志）。 */
        taskMapper.update(null, new LambdaUpdateWrapper<AssetGenerationTask>()
                .set(AssetGenerationTask::getNextResumeAt, new Date(until))
                .eq(AssetGenerationTask::getId, taskId));
        return true;
    }

    /** [v170] 富化占位/移除（独占窗口），与 {@link #inEnrichWindow} 配对。 */
    private void beginEnrich(String taskId) {
        enriching.put(taskId, System.currentTimeMillis() + ENRICH_HARD_CAP_MS);
    }

    private void endEnrich(String taskId) {
        enriching.remove(taskId);
    }

    /** 单轮受控推进：最多 {@link #batchSize()} 张（默认 20，后台可配）；剩余由前端轮询驱动下一轮 */
    void advance(String taskId) {
        AssetGenerationTask task = taskMapper.selectById(taskId);
        if (task == null || !"running".equals(task.getStatus())) {
            return;
        }
        String userId = task.getUserId();
        /* [v162e] 僵死明细清理（两大类，处置不同，务必区分）：
           ⓐ 已**真实扣费**但出网挂死 / 协程被冻结（error 带 PAID_MARK）→ 钱已花出去：
              置 failed 并**退款**，用户不白花钱。
           ⓑ 尚未扣费就卡住的（过期占位、进程崩溃留下）→ 直接置 failed，**不能退款**：
              本来就没扣过，退了就是凭空多给钱（错误信息与 ⓐ 区分，便于对账）。
           判定依据是 error 的哨兵，而不是「running + 超时」这个粗条件。 */
        List<AssetGenerationTaskItem> stuck = itemMapper.selectList(new LambdaQueryWrapper<AssetGenerationTaskItem>()
                .eq(AssetGenerationTaskItem::getTaskId, taskId)
                .eq(AssetGenerationTaskItem::getStatus, "running"));
        for (AssetGenerationTaskItem si : stuck) {
            Date anchor = si.getUpdatedAt() == null ? si.getCreatedAt() : si.getUpdatedAt();
            if (anchor == null || System.currentTimeMillis() - anchor.getTime() <= STUCK_ITEM_MS) {
                continue;
            }
            boolean paid = PAID_MARK.equals(si.getError());
            itemMapper.update(null, new LambdaUpdateWrapper<AssetGenerationTaskItem>()
                    .set(AssetGenerationTaskItem::getStatus, "failed")
                    .set(AssetGenerationTaskItem::getError, paid ? "执行中断（长时间无响应），已退款"
                            : "执行中断（未产生费用）")
                    .eq(AssetGenerationTaskItem::getId, si.getId()));
            if (paid) {
                refund(userId, task.getProjectId(), task.getModelCode(), imageCost(), "资产生成-中断退款");
            }
        }
        /* [v173-需求4-fix] 🔴 动态补位下的「只补空位」取批（修正并发翻倍）。
           原实现每轮恒取 batchSize（默认 20）张 pending 播种；而补位链是**异步级联**的，
           其 future 不在本方法 join 的 futures 列表里 —— 于是 join 只等首轮那批，
           join 返回后只要 DB 里还有 pending，就会**再播种一整批 20 张**，与仍活着的
           补位链叠加：实际并发从 batchSize 涨到 2×batchSize（用户有 8api P0 429 限流史，
           这个放大必须收敛）。
           现改为「取批上限 = batchSize - 当前 running 明细数」（只补空位）：
             · 补位链健康 → running≈batchSize → room=0 → 不再播种（补位链自己会填满）；
             · 补位链断了 / 进程刚重启（running 已被僵死清理归零）→ room=batchSize → 满血重启。
           ⚠️ room=0 时 `limit 0` 返回空集，直接落到下面「排下一轮」的兜底分支，
              由轮询持续观察，直到补位链跑完（leftPending/leftRunning 归零）才收尾。 */
        Long busyRunning = itemMapper.selectCount(new LambdaQueryWrapper<AssetGenerationTaskItem>()
                .eq(AssetGenerationTaskItem::getTaskId, taskId)
                .eq(AssetGenerationTaskItem::getStatus, "running"));
        int room = batchSize() - (busyRunning == null ? 0 : busyRunning.intValue());
        List<AssetGenerationTaskItem> items = itemMapper.selectList(new LambdaQueryWrapper<AssetGenerationTaskItem>()
                .eq(AssetGenerationTaskItem::getTaskId, taskId)
                .eq(AssetGenerationTaskItem::getStatus, "pending")
                .orderByAsc(AssetGenerationTaskItem::getCreatedAt)
                .last("limit " + Math.max(room, 0)));
        ModelCatalog modelRow = catalogMapper.selectOne(new LambdaQueryWrapper<ModelCatalog>()
                .eq(ModelCatalog::getModelCode, task.getModelCode())
                .last("limit 1"));
        if (modelRow == null) {
            taskMapper.update(null, new LambdaUpdateWrapper<AssetGenerationTask>()
                    .set(AssetGenerationTask::getStatus, "failed")
                    .set(AssetGenerationTask::getError, "模型不可用")
                    .eq(AssetGenerationTask::getId, taskId));
            return;
        }
        int imgCost = imageCost();
        /* [v162] 并发改造：原先此处是 `for (item : items) { ...同步 invokeImage 22-58s... }`，
           逐张串行 → 10 张图要 4-10 分钟。现在把每张图的处理丢进 imageExecutor 并行跑，
           advance() 只负责等待本轮全部完成后再统一重算结束判定。
           ⚠️ 以下三处并发安全点必须保留：
             ① pending→running 用「带 status 条件的 update」原子占位，0 行 = 已被占用 → 跳过，防双扣费；
             ② [v162e] 扣费用**单条原子 SQL** `credits = credits - cost where credits >= cost`，
                ⚠️ 不要退回「读一次值再按值比较」的乐观锁 —— 同轮 N 个协程会读到同一个旧值，
                只有一个能更新成功，其余返回 0 行被丢弃 → 明细永久卡在 running（实测踩到）；
             ③ 每张独立的 done/failed 累加改为 AtomicInteger，避免多线程丢更新。 */
        AtomicInteger doneC = new AtomicInteger(nvl(task.getDone()));
        AtomicInteger failedC = new AtomicInteger(nvl(task.getFailed()));
        AtomicInteger creditsC = new AtomicInteger(nvl(task.getCreditsTotal()));
        /* [v162-2] 「一键自动生成的首个资产，第一张图默认已批准」。本任务的**首个明细**
           （createdAt 最早，同刻按 id 兜底保证确定性）= 用户口中的「第一个资产」。
           [v162e-3] ⚠️ 该「首个」判定已**不再被审核逻辑使用**（现所有自动生成资产一律 approved），
           但 `firstItemId` 仍保留：它是「任务内候选顺序」的稳定口径，
           v162e-2 起 `insertTaskRecord`/明细分批都依赖 createdAt 递增来保证批次与候选顺序一致。 */
        AssetGenerationTaskItem firstItem = itemMapper.selectOne(new LambdaQueryWrapper<AssetGenerationTaskItem>()
                .eq(AssetGenerationTaskItem::getTaskId, taskId)
                .orderByAsc(AssetGenerationTaskItem::getCreatedAt)
                .orderByAsc(AssetGenerationTaskItem::getId)
                .last("limit 1"));
        String firstItemId = firstItem == null ? null : firstItem.getId();
        /* [v173-需求4] 🔴 动态补位（原为「等本轮全部完成才进下一轮」）。
           用户要求：「任务列表资产的批量生成不用等一批全部完成之后再才继续生成，
           而是哪个生成完成了下一个直接跟上，做成这种动态的」。
           原实现的体感问题：一轮取 batchSize(20) 张并行跑，**必须 join 完全部 20 张**
           才重算下一轮 —— 出图耗时差异极大（实测 21s ~ 220s），一轮里只要有一张慢图，
           其余 19 个线程早就空转了，后面的候选（107 个里的第 21~107 个）却还没开始，
           总耗时被「最慢的那一张 × 轮数」拖长。
           现改为**完成一张立即补一张**：每张图跑完后（成功/失败/退款任何终态）回调
           {@link #submitNextPending} 尝试再取一张 pending 补进池子，池子始终保持满载，
           直到没有 pending 可补为止。
           ⚠️ 并发安全：
             ① 明细的 pending→running 仍是**带 status 条件的原子 update**（在 generateOneImage
                里），所以「同一张被两条补位链同时取到」不可能发生 —— 补位方只是**候选提供者**，
                真正的占位由数据库行锁裁决，0 行即放弃（不重试，交回池子让别的补位再取）。
             ② 每张图只回调一次（在 finally 里），不会重复补位。
             ③ 任务被取消/失败时补位立即停止（下面的 tNow 状态检查）。 */
        List<CompletableFuture<Void>> futures = new ArrayList<>();
        final int initialBatch = items.size();
        for (AssetGenerationTaskItem item : items) {
            // 任务已被取消/失败 -> 停止（提交前再查一次，避免取消后仍继续开新张）
            AssetGenerationTask tNow = taskMapper.selectById(taskId);
            if (tNow == null || !"running".equals(tNow.getStatus())) {
                break;
            }
            boolean taskFirst = item.getId().equals(firstItemId);
            futures.add(submitOne(taskId, userId, task, modelRow, item, imgCost,
                    doneC, failedC, creditsC, taskFirst));
        }
        log.info("[v173] 动态补位首轮已提交 task={} 张数={}（pending 总数见任务行 total）", taskId, initialBatch);
        // 等本轮全部图片跑完（每张已各自原子占位，不会重复提交）
        // ⚠️ 动态补位下这里 join 的只是**首轮 + 补位链上挂到 futures 的**协程；
        //    补位是异步级联的，故最终结束判定改用「DB 里是否还有 pending/running」为准（见下）。
        for (CompletableFuture<Void> f : futures) {
            try {
                f.get();
            } catch (Exception e) {
                log.warn("[asset] 单张生成协程异常 task={} err={}", taskId, e.toString());
            }
        }
        /* [v173-需求4-fix] 🔴 删掉了原先这里的一次「用内存计数器落库」。
           它写的是 doneC/failedC/creditsC —— 在动态补位下这是**残缺快照**
           （补位链异步级联，future 不在 futures 里），会先把进度写成小值，
           紧接着又被下面的 DB 聚合值覆盖 → 前端进度条来回跳。
           现只保留一次落库入口（见下方 DB 聚合），口径唯一。 */
        // 结束判定重算：仍有 pending/running -> 安排下轮（成功推进 5s，空转指数退避）
        Long leftPending = itemMapper.selectCount(new LambdaQueryWrapper<AssetGenerationTaskItem>()
                .eq(AssetGenerationTaskItem::getTaskId, taskId)
                .eq(AssetGenerationTaskItem::getStatus, "pending"));
        Long leftRunning = itemMapper.selectCount(new LambdaQueryWrapper<AssetGenerationTaskItem>()
                .eq(AssetGenerationTaskItem::getTaskId, taskId)
                .eq(AssetGenerationTaskItem::getStatus, "running"));
        /* [v173-需求4-fix] 🔴 进度改为「以 DB 明细为权威口径」，不再用内存计数器当终值。
           成因：动态补位下补位链是**异步级联**的（submitNextPending → submitOne → 再回调），
           它的 future 从未被 add 进上面的 futures 列表 —— 所以 join 只等首轮那批，
           此时 doneC/failedC/creditsC 只是**残缺快照**。用它们落库会让：
             · 进度条长期少算（实测会卡在 106/107 不动）；
             · `progressed` 判定失真（误判没进展 → 触发空转退避 → 任务被拖慢）。
           故终值一律从明细行聚合（done/failed 计数、成功挂到图上的张数 × 单价）。
           ⚠️ 唯一口径：`status='done'` 且 `image_url` 非空才算「出图成功」；
              失败按 `status='failed'` 计数。两者互斥，不必再减去僵死清理的脏数据。
           ⚠️ 内存计数器仍保留：它只用于「本进程内已提交几张」的日志与早退判断，
              不再作为对外进度值。 */
        Long cDone = itemMapper.selectCount(new LambdaQueryWrapper<AssetGenerationTaskItem>()
                .eq(AssetGenerationTaskItem::getTaskId, taskId)
                .eq(AssetGenerationTaskItem::getStatus, "done"));
        Long cFailed = itemMapper.selectCount(new LambdaQueryWrapper<AssetGenerationTaskItem>()
                .eq(AssetGenerationTaskItem::getTaskId, taskId)
                .eq(AssetGenerationTaskItem::getStatus, "failed"));
        int fDone = cDone == null ? 0 : cDone.intValue();
        int fFailed = cFailed == null ? 0 : cFailed.intValue();
        /* 🔴 已花积分必须用 creditsC，**不能**写成 `fDone * imgCost`：
           演示渠道下 spend=0（见 generateOneImage 的 `int spend = simulated ? 0 : imgCost`），
           而当前图像分组 key 全 503、很可能降级到演示渠道 —— 用单价乘张数会凭空报出
           「消耗了 N×200 积分」的假账（用户对账只信 users.credits，这种假账最要命）。
           creditsC 的 addAndGet 位于「明细置 done 的 update」**之前**，故 DB 一旦显示 done，
           该张的 spend 必已计入 → 无竞态、无少算。 */
        int fCredits = creditsC.get();
        Date now = new Date();
        if ((leftPending != null && leftPending > 0) || (leftRunning != null && leftRunning > 0)) {
            int attempts = nvl(task.getResumeAttempts()) + 1;
            boolean progressed = (fDone + fFailed) > (nvl(task.getDone()) + nvl(task.getFailed()));
            long backoffMs = progressed ? 5000
                    : Math.min(300, (long) (30 * Math.pow(2, Math.min(attempts, 4) - 1))) * 1000;
            taskMapper.update(null, new LambdaUpdateWrapper<AssetGenerationTask>()
                    .set(AssetGenerationTask::getDone, fDone)
                    .set(AssetGenerationTask::getFailed, fFailed)
                    .set(AssetGenerationTask::getCreditsTotal, fCredits)
                    .set(AssetGenerationTask::getResumeAttempts, attempts)
                    .set(AssetGenerationTask::getNextResumeAt, new Date(System.currentTimeMillis() + backoffMs))
                    .set(AssetGenerationTask::getUpdatedAt, now)
                    .eq(AssetGenerationTask::getId, taskId));
            return;
        }
        taskMapper.update(null, new LambdaUpdateWrapper<AssetGenerationTask>()
                .set(AssetGenerationTask::getStatus, fFailed > 0 ? "failed" : "done")
                .set(AssetGenerationTask::getDone, fDone)
                .set(AssetGenerationTask::getFailed, fFailed)
                .set(AssetGenerationTask::getCreditsTotal, fCredits)
                .set(AssetGenerationTask::getError, fFailed > 0 ? "完成 " + fDone + " 张，失败 " + fFailed + " 张" : "")
                .set(AssetGenerationTask::getNextResumeAt, now)
                .set(AssetGenerationTask::getUpdatedAt, now)
                .eq(AssetGenerationTask::getId, taskId));
    }

    /**
     * [v173-需求4] 提交单张图到生图池，并在该张**跑完任终态后**尝试补位下一张 pending。
     *
     * <p>「动态补位」的实现要点：补位发生在 {@code f.whenComplete} 里而不是等整轮 join，
     * 所以一张图刚出完，下一个候选立刻占住这个线程位 —— 池子始终满载。
     * <p>补位协程自身也走 {@link #submitOne} 递归提交，故整条链是自驱动的；
     * 无 pending 可补时链路自然终止。
     */
    private CompletableFuture<Void> submitOne(String taskId, String userId, AssetGenerationTask task,
                                              ModelCatalog modelRow, AssetGenerationTaskItem item, int imgCost,
                                              AtomicInteger doneC, AtomicInteger failedC, AtomicInteger creditsC,
                                              boolean taskFirst) {
        return CompletableFuture.runAsync(() -> {
            try {
                generateOneImage(taskId, userId, task, modelRow, item, imgCost,
                        doneC, failedC, creditsC, taskFirst);
            } catch (Exception ex) {
                /* [v187][bugfix-问题2] 第二道兜底：generateOneImage 内部已兜住「出网段」的异常，
                   但**占位/扣费那几行**（原子 update、余额 SQL、PAID_MARK 回写）也可能抛
                   （如 DB 连接被抢空）。只要明细已占位成 running 就必须收口，否则又是永久 running。
                   settleImageFailure 自带「status=running 才算数」的条件，未占位的明细 0 行、
                   不会误退款，所以这里无条件调用是安全的。 */
                settleImageFailure(taskId, userId, task, item, imgCost, failedC, ex);
            } finally {
                /* 无论成功、失败、余额不足还是被并发占用（0 行放弃），都要尝试补位 —— 
                   否则一张失败就把整条链掐断，后面的 pending 再也没人领。 */
                submitNextPending(taskId, userId, task, modelRow, imgCost, doneC, failedC, creditsC);
            }
        }, imageExecutor);
    }

    /**
     * [v173-需求4] 取一条 pending 明细，补进生图池（「完成一张补一张」）。
     *
     * <p>为什么用 `limit 1` + 原子占位而不是「一次取 N 张」：补位是**逐张触发**的
     * （每张图结束时调一次），取多张会重复填池；真正的并发上限由
     * {@link #imageExecutor}（IMAGE_POOL_MAX=64，SynchronousQueue 满载即 CallerRuns）
     * 与 batchSize 共同约束，这里只需保证「有空位就补一张」。
     *
     * <p>取不到（无 pending / 任务已结束）即静默返回 —— 这是**正常的链尾**，不打日志免得刷屏。
     */
    private void submitNextPending(String taskId, String userId, AssetGenerationTask task,
                                   ModelCatalog modelRow, int imgCost,
                                   AtomicInteger doneC, AtomicInteger failedC, AtomicInteger creditsC) {
        try {
            AssetGenerationTask tNow = taskMapper.selectById(taskId);
            if (tNow == null || !"running".equals(tNow.getStatus())) {
                return;   // 任务已取消/已收尾 → 停止补位
            }
            List<AssetGenerationTaskItem> next = itemMapper.selectList(new LambdaQueryWrapper<AssetGenerationTaskItem>()
                    .eq(AssetGenerationTaskItem::getTaskId, taskId)
                    .eq(AssetGenerationTaskItem::getStatus, "pending")
                    .orderByAsc(AssetGenerationTaskItem::getCreatedAt)
                    .last("limit 1"));
            if (next.isEmpty()) {
                return;   // 没有待生成的候选了 → 链尾
            }
            AssetGenerationTaskItem ni = next.get(0);
            /* 非首个明细：taskFirst 只在首轮由 advance() 判定（它才是「任务首个资产」）。
               补位的都不是首个，恒传 false。 */
            submitOne(taskId, userId, task, modelRow, ni, imgCost, doneC, failedC, creditsC, false);
        } catch (Exception e) {
            log.warn("[v173] 动态补位失败（不影响已提交的张）task={} err={}", taskId, e.toString());
        }
    }

    /**
     * [v162] 生成单张资产图（并发执行单元）。
     * 本方法由 advance() 通过 imageExecutor 并行提交，每张图独立完成
     * 「原子占位 → 乐观扣费 → 调图像模型 → 转存 → 落 asset/asset_images → 写流水/日志 → 置 done」。
     *
     * ⚠️ 并发安全（三处，改这里务必保留）：
     *   ① 占位用「带 status 条件的 update」，0 行 = 已被其他协程占用 → 直接 return，防双扣费；
     *   ② 扣费用 `eq(credits, 观察值)` 乐观锁，冲突 → return 留待下轮，防超扣；
     *   ③ 进度累加走 AtomicInteger（doneC/failedC/creditsC），避免多线程丢更新。
     * 注意：本方法内**不要**再调 updateTaskProgress(..., false) 逐张刷任务级进度，
     * 那会让并发写的 done 互相覆盖；改为累加计数器，由 advance() 在每轮收尾统一落库。
     */
    private void generateOneImage(String taskId, String userId, AssetGenerationTask task,
                                  ModelCatalog modelRow, AssetGenerationTaskItem item, int imgCost,
                                  AtomicInteger doneC, AtomicInteger failedC, AtomicInteger creditsC) {
        generateOneImage(taskId, userId, task, modelRow, item, imgCost, doneC, failedC, creditsC, false);
    }

    /** [v162-2] 带 taskFirst 的重载：`taskFirst=true` 表示本张图是一键任务里**第一个资产的首张图**。
     *
     *  <p>[v162e-3] 口径升级后本参数**已不再参与审核判定**（所有自动生成资产一律 approved），
     *  保留它只为「首张图」这一语义在日志/后续扩展里可辨识；调用方仍按明细顺序传入。
     *  <p>为什么无需额外查重：`isNew` 已经表达「该资产此前不存在」，与本方法只生成一张图一起
     *  构成「首个资产的第一张图」这一唯一条件。 */
    private void generateOneImage(String taskId, String userId, AssetGenerationTask task,
                                  ModelCatalog modelRow, AssetGenerationTaskItem item, int imgCost,
                                  AtomicInteger doneC, AtomicInteger failedC, AtomicInteger creditsC,
                                  boolean taskFirst) {
        // 原子占位 pending->running（0 行说明已被并发协程占用，跳过防双扣费）
        int claimed = itemMapper.update(null, new LambdaUpdateWrapper<AssetGenerationTaskItem>()
                .set(AssetGenerationTaskItem::getStatus, "running")
                .set(AssetGenerationTaskItem::getUpdatedAt, new Date())
                .eq(AssetGenerationTaskItem::getId, item.getId())
                .eq(AssetGenerationTaskItem::getStatus, "pending"));
        if (claimed == 0) {
            return;
        }
        /* [v162e] 🔴 并发扣费缺陷修复（v162 并发改造引入的真 bug）。
           原写法是「先 select 读余额 V → set(V-cost) ... where credits = V」的乐观锁。
           它在**串行**下正确，但在并发下是**失效的**：同一轮的多个协程会读到**同一个**旧值 V，
           先执行者把余额改成 V-cost，后执行者那条 `where credits = V` 就不再命中 → update 返回 0 行。
           而 0 行分支只写了 `return`（注释写「下轮重试」）——但此刻明细已被上面原子占位成 `running`，
           下一轮查的是 `status=pending`，**永远取不到它** → 该张图永久卡在 running
           （只有 10 分钟僵尸清理才会以「失败退款」收口，图白丢）。
           实测（v162d 验证脚本）：2 张并发生成只扣了 1 张的钱（141334→141134 只减 200），
           明细 1 done + 1 running 僵死、只有 1 条 image 出网日志。
           正确做法是**把余额运算下沉到 SQL**，交给 InnoDB 行锁保证原子：
             `set credits = credits - {cost} where credits >= {cost}`
           N 个协程在行锁上排队，各自减各自的，谁都不会因「读到旧值」而丢单。
           ⚠️ 不要退回「读一次再按值比较」的写法，并发下必错。 */
        int deducted = userMapper.update(null, new LambdaUpdateWrapper<User>()
                .setSql("credits = credits - " + imgCost)
                .eq(User::getId, userId)
                .ge(User::getCredits, imgCost));
        if (deducted == 0) {
            // 0 行 = 余额不足（不再代表并发冲突），据实标失败
            itemMapper.update(null, new LambdaUpdateWrapper<AssetGenerationTaskItem>()
                    .set(AssetGenerationTaskItem::getStatus, "failed")
                    .set(AssetGenerationTaskItem::getError, "积分不足（需 " + imgCost + "）")
                    .eq(AssetGenerationTaskItem::getId, item.getId()));
            failedC.incrementAndGet();
            return;
        }
        /* [v162e] 扣费成功的**真值必须回读**：原先 `newBal` 是用旧快照自减算的，
           并发下该值往往已经过时，写进 consume 流水的 `balance_after` 会对不上 users.credits。
           ⚠️ 这只是给流水展示用的近似值（回读瞬间可能又被别的协程改过）；
           余额的权威判定永远只认 users.credits，不要用 balance_after 对账。 */
        User paid = userMapper.selectById(userId);
        int newBal = paid == null || paid.getCredits() == null ? 0 : paid.getCredits();
        /* [v134] 预扣即落 consume 流水：此前只改 users.credits 不写流水，而失败/中断/演示
           退款都写 refund，导致「流水净额」比「实际余额」恒偏高（实测差 7290），账目无法审计。
           现在扣减与退款两端对称：成功只留这一条 consume，失败由 refund 冲正（净 0）。 */
        addTx(userId, "consume", imgCost, newBal, task.getProjectId(), "资产生成",
                task.getModelCode() + " 自动", 0, "success", null);
        /* [v162e] 标记「钱已真扣」。僵尸清理据此跳过——否则一张图出网挂了 10 分钟，
           清理逻辑会按「已扣费未回写」再退一次款，等于**白送一张图的钱**。
           ⚠️ 这里刻意**复用 `error` 字段**而不是新增 DB 列：本项目的 schema 漂移是高频事故源
           （v160：4 个列只在本地库存在 → 生产 1054 → 全局处理器转 503）。零 DDL 是底线。
           `running` 期间前端不展示 error（只显示「生成中」），僵尸清理会把它覆盖成中文原因，
           所以这个内部标记不会泄漏给用户。 */
        itemMapper.update(null, new LambdaUpdateWrapper<AssetGenerationTaskItem>()
                .set(AssetGenerationTaskItem::getError, PAID_MARK)
                .eq(AssetGenerationTaskItem::getId, item.getId()));
        /* [v187][bugfix-问题2] 🔴 本段必须整体兜异常，否则「出网超时」= 明细永久 running。
           真机证据（2026-10-16 10:08~10:18，task 16fed76a，明细「亲戚甲」）：
             · api_call_logs：`资产生成 | gpt-image-2-c | duration_ms=600016 | 请求超时（600s…）`；
             · 明细行停在 `status=running` + `error=<PAID_MARK>`、updated_at 恰好是**调用起点**。
           成因：{@link ModelGatewayService#invokeImage} 在超时/网络异常时是**抛异常**而不是
           返回 `res.ok()==false`，而下面这段（提示词拼装 → invokeImage → 落库 → 置 done）
           原先没有任何 try/catch —— 异常直接窜出本方法、窜出 submitOne 的 runAsync、
           被 advance() 的 `f.get()` 吞成一行 warn。
           后果是**两重**的：
             ① 明细留在 running（且带 PAID_MARK）→ 前端一直「生成中」，用户必须等 10 分钟
                僵死清理（而僵死清理只在 advance() 里跑，见下方 ⚠️）甚至 30 分钟僵尸收口；
             ② 已扣的积分没人退（钱花出去了、图没有）。
           ⚠️ 为什么只靠「僵死清理」不够：它住在 {@link #advance} 里，而 advance 的触发闸门
           （AssetService 的 `hasPendingItems`）要求任务**还有 pending 明细** —— 本场景 5 张
           一次性全部占位成 running、一张 pending 都不剩 → advance 再也不被触发 →
           清理逻辑一次都跑不到。这里就地收口才是唯一不依赖「外面还有人推」的写法。
           ⚠️ 收口用「带 status=running 条件的 update」：只有抢到行的那个才退款，
           天然防重复退款（例如异常发生在明细已置 done 之后）。 */
        try {
            String prompt = (item.getDescHint() == null || item.getDescHint().isBlank() ? item.getName() : item.getDescHint());
            /* [v77] 项目所选视觉风格：批量生成同样追加风格定义
               [v146] 描述已含「画面风格：」则不追加（前端可能已把风格拼进完整提示词），防双拼 */
            String styleDef = visualStyleService.definitionForProject(userId, task.getProjectId());
            String styleSuffix = "";
            if (styleDef != null && !styleDef.isBlank()
                    && !prompt.contains("画面风格：") && !prompt.contains("画面风格:")) {
                styleSuffix = "，画面风格：" + styleDef;
            }
            /* [v78] 任务提示词模板：按资产类型节点渲染（asset_character/asset_location/asset_prop），
               无启用模板时回退内置拼接。
               [v174] 已下线旧 `image` 节点（用户要求删除「资产生图(旧)」）—— 不再做二级回退。 */
            String kindC = item.getKind() == null || item.getKind().isBlank() ? "道具" : item.getKind();
            String node2 = PromptTemplateService.kindToNode(kindC);
            /* [v202] 图片左上角名称文字用**根角色名**：明细可能是造型/年龄子资产（name=「主造型」），
               直接填进去会让图上写着「主造型」。明细已带 assetId → 沿 roleId 上溯取根角色名；
               取不到（如 assetId 为空）时回退明细自身 name，行为与旧版一致。 */
            String displayName2 = resolveRoleDisplayNameById(item.getAssetId());
            if (displayName2.isBlank()) {
                displayName2 = nz(item.getName());
            }
            String rendered = promptTemplateService.render(node2,
                    new PromptTemplateService.Vars(kindLabel(item.getKind()), cut(displayName2, 40),
                            enNameFallback(null, displayName2), prompt, styleSuffix));
            if (rendered != null && !rendered.isBlank()) {
                prompt = rendered;
            } else {
                if (!styleSuffix.isEmpty()) {
                    prompt = prompt + styleSuffix;
                }
            }
            ModelGatewayService.ImageResult res = gateway.invokeImage(modelRow, prompt + "，竖屏 9:16 构图", "720p", userId, "资产生成");
            if (!res.ok() || res.imageUrl() == null || res.imageUrl().isEmpty()) {
                refund(userId, task.getProjectId(), task.getModelCode(), imgCost, "资产生成-失败退款");
                String reason = (res.reason() == null ? "生成失败" : res.reason());
                if (reason.length() > 300) {
                    reason = reason.substring(0, 300);
                }
                itemMapper.update(null, new LambdaUpdateWrapper<AssetGenerationTaskItem>()
                        .set(AssetGenerationTaskItem::getStatus, "failed")
                        .set(AssetGenerationTaskItem::getError, reason)
                        .eq(AssetGenerationTaskItem::getId, item.getId()));
                failedC.incrementAndGet();
                return;
            }
            boolean simulated = res.simulated();
            String finalUrl = res.imageUrl();
            String kind = item.getKind() == null || item.getKind().isBlank() ? "道具" : item.getKind();
            String name = cut(nz(item.getName()), 40);
            String desc = cut(nz(item.getDescHint() == null || item.getDescHint().isBlank() ? item.getName() : item.getDescHint()), 500);

            /* [v137] 同名资产去重：重复自动生成时，新图追加到已有资产的历史记录（`asset_images`），
               不再重复创建同名 Asset。仅当已有资产没有任何封面时，才把新图设为主封面——
               方便用户在工作台「生成记录」里对比与选择。 */
            Asset existing = assetMapper.selectOne(new LambdaQueryWrapper<Asset>()
                    .eq(Asset::getProjectId, task.getProjectId())
                    .eq(Asset::getName, name)
                    .eq(Asset::getKind, kind)
                    .last("limit 1"));
            String assetId;
            boolean isNew;
            if (existing != null) {
                assetId = existing.getId();
                isNew = false;
            } else {
                assetId = Secure.uuid();
                isNew = true;
            }

            if (isNew) {
                Asset asset = new Asset();
                asset.setId(assetId);
                asset.setUserId(userId);
                asset.setProjectId(task.getProjectId());
                asset.setKind(kind);
                asset.setName(name);
                /* [v80] description 只存用户原始 hint，不写模板渲染后的完整提示词——
                   完整提示词（含模板固定段落）只写图片历史 prompt 字段 */
                asset.setDescription(desc);
                asset.setImageUrl(simulated ? finalUrl : "");
                asset.setStatus(simulated ? "done" : "pending");
                asset.setTags(simulated ? "[\"自动生成\",\"演示\"]" : "[\"自动生成\"]");
                asset.setVisibility("private");
                asset.setPublicStatus("private");
                asset.setRejectReason("");
                /* [v73] 资产默认草稿，待审核。
                   [v162-2] 例外：一键任务的首个资产（taskFirst 且为新建）直接置 approved。
                   [v162e-3] 口径升级：**凡本方法（自动生成）产出的资产一律 approved**。
                   用户 2026-10-13 反馈：「现在只是角色资产自动生成的时候默认已经批准，
                   场地和道具没有默认批准」——用户口径是**自动生成的资产全部默认已批准**，
                   不分资产类型、不分是不是第一个。
                   ⚠️ 边界：手动创建/上传（AssetService.createAsset / uploadImage）、
                   工作台单张重生成（AssetService.regenerate）仍落 draft ——
                   那是用户主动要「再挑一张」的场景，必须留待审核。
                   本方法只服务「批量生成 / 一键流水线 / 导入剧本 / 视频拆解」这类自动链路。 */
                asset.setReviewStatus("approved");
                asset.setCreatedAt(new Date());
                assetMapper.insert(asset);
            }

            /* [v229] 本次是否真的把这张图写成了资产封面（决定要不要向下同步到主造型）。
               只在「封面确实是这张新图」时为 true —— 已有封面的重复生成不覆盖封面，
               那种情况把新图塞给主造型会把「非封面图」当造型主图，反而更乱。 */
            boolean coverJustWritten = false;
            if (!simulated) {
                // 转存本地 Storage
                finalUrl = persistImageLocal(assetId, taskId, res.imageUrl());
                if (isNew) {
                    assetMapper.update(null, new LambdaUpdateWrapper<Asset>()
                            .set(Asset::getImageUrl, finalUrl)
                            .set(Asset::getStatus, "done")
                            .eq(Asset::getId, assetId));
                    coverJustWritten = true;
                } else {
                    /* [v137] 重复生成 → 追加到 asset_images 历史，不自动替换主封面。
                       但已有资产无封面时，把新图设为默认封面。 */
                    Asset cur = assetMapper.selectById(assetId);
                    if (cur != null && (cur.getImageUrl() == null || cur.getImageUrl().isBlank())) {
                        /* [v166] 🔴 同时把 status 置 done：原先只写 image_url、**不写 status**，
                           于是「视频拆解先落空壳行、再由本方法补图」这条链路上，
                           资产行会长期停在 `pending`（实测 b366c720 的 4 个资产：
                           图有、status=pending、review_status=approved，自相矛盾）。
                           危害有两层：
                             ① 语义错乱：任何按「status=done 才算生成完」的下游判断都会误判；
                             ② 更危险的是，一旦有下游按 status 判断「还需要出图」，
                                就会**对已有图的资产重复提交批次 → 白扣费**。
                           故此处必须与上方 isNew 分支的写法对齐（image_url + status=done 一起写）。 */
                        assetMapper.update(null, new LambdaUpdateWrapper<Asset>()
                                .set(Asset::getImageUrl, finalUrl)
                                .set(Asset::getStatus, "done")
                                .eq(Asset::getId, assetId));
                        coverJustWritten = true;
                    } else if (cur != null && !"done".equals(cur.getStatus())) {
                        /* 已有封面但状态没落到 done（历史数据/中断残留）→ 只补状态，不动封面 */
                        assetMapper.update(null, new LambdaUpdateWrapper<Asset>()
                                .set(Asset::getStatus, "done")
                                .eq(Asset::getId, assetId));
                    }
                    /* [v174-需求7] 描述兜底：schedule() 现在会**先建资产行**，若提示词提取失败/被跳过，
                       该行的 description 会一直是空 —— 出图时补上，避免资产库里出现「有图无描述」。
                       只在仍为空时写，不覆盖用户手改或已富化的内容。 */
                    if (cur != null && (cur.getDescription() == null || cur.getDescription().isBlank())) {
                        assetMapper.update(null, new LambdaUpdateWrapper<Asset>()
                                .set(Asset::getDescription, desc)
                                .eq(Asset::getId, assetId));
                    }
                }
                /* [v234] 火山人像库同步挪到「图片历史写完之后」（见下方 mirrorPortrait）：
                   老代码在这里 syncAsset，而图片历史还没插 —— 新逻辑要按「这张是否已批准」
                   决定入库与否，早了就查不到那条 approved 记录。 */
                Asset a = assetMapper.selectById(assetId);
                /* [v229] 人物资产的封面刚写到**根角色**上 → 同步补到「年龄段 → 主造型」。
                   角色树里图片统一挂在造型上，只写根角色会留下「卡片有封面、点制作造型里没图」。 */
                if (coverJustWritten && a != null && "人物".equals(a.getKind())) {
                    syncCoverDownwardToMainLook(assetId, finalUrl);
                }
            } else {
                // 演示渠道：已扣即退（净 0）
                refund(userId, task.getProjectId(), task.getModelCode(), imgCost, "资产生成-失败退款");
            }
            /* [v73] 留一条图片历史（草稿）——便于资产多图查看与逐张审核 */
            try {
                if (finalUrl != null && !finalUrl.isBlank()) {
                    AssetImage img = new AssetImage();
                    img.setId(Secure.uuid());
                    img.setAssetId(assetId);
                    img.setUserId(userId);
                    img.setImageUrl(finalUrl);
                    /* [v73] 图片历史默认草稿；[v162e-3] 自动生成的首图跟随资产走 approved
                       （用户口径：自动生成的资产默认已批准，图片作为其主图同样已批准）。
                       [v163-需求1] 修复「资产库外面显示已批准、点制作进工作台却是草稿」：
                       根因是**视频拆解链路会先落资产行再触发生图**（VideoReverseService v162d 的
                       「先建行再生图」顺序），于是这里 isNew=false → 图片一律落 draft，
                       而资产行本身在落库时已被置 approved —— 外层列表（读 assets.review_status）
                       显示已批准，工作台（读 asset_images.review_status）显示草稿，两处自相矛盾。
                       现改为**按资产当前审核状态决定新图状态**，而不是按「是否新建资产」：
                       资产若已是 approved（=自动链路预置/已批准过），其新出的图同样 approved；
                       资产若仍是 draft/rejected（用户主动在草稿状态下重生成、或已拒绝），
                       新图保留 draft 待用户挑选 —— 这正是 v162e-3 注释里想守住的边界，且不再误伤自动链路。 */
                    String assetReview;
                    if (isNew) {
                        assetReview = "approved";
                    } else {
                        Asset curRow = assetMapper.selectById(assetId);
                        assetReview = curRow == null ? "draft" : nz(curRow.getReviewStatus());
                    }
                    img.setReviewStatus("approved".equals(assetReview) ? "approved" : "draft");
                    img.setModelCode(task.getModelCode() == null ? "" : task.getModelCode());
                    img.setPrompt(prompt);
                    img.setSource("generate");
                    img.setCreatedAt(new Date());
                    imageMapper.insert(img);
                }
        } catch (Exception ex) {
            log.warn("[asset] 写图片历史失败 assetId={} err={}", assetId, ex.toString());
        }
        /* [v234] 图片历史写完后再镜像火山人像库。
           用户 2026-10-21：「自动生成资产图片的时候不是自动批准么，那应该是自动入库的」——
           自动链路出的图就是 approved（上面的 assetReview 决定），所以要自动入库。
           走 mirrorPortrait 而不是老的 syncAsset：
             ① 只把**已批准**那张送进库；② 库里已是同一张就跳过（重复生成不再每次删旧建新，省火山 QPM）。
           🔴 必须放在写完 asset_images 之后 —— 早了就查不到「这张已批准」，会误判成不该入库。 */
        if (!simulated) {
            volcAssetService.mirrorPortrait(assetId);
        }
        int spend = simulated ? 0 : imgCost;
        if (spend > 0) {
            /* [v134] consume 流水已在预扣处写入，此处不再重复写——否则成功一张会落两条 consume，
               而失败只落一条 refund，账目再次失衡。这里只累计任务统计与租户配额。 */
            creditsC.addAndGet(spend);
            bumpTenantQuota(userId, spend);
        }
        insertApiLog(userId, "image", "资产生成",
                res.provider() == null || res.provider().getName() == null ? "" : res.provider().getName(),
                task.getModelCode() + (simulated ? "（演示）" : ""), "success", res.latencyMs(), 0,
                BigDecimal.valueOf(spend), res.attempted().size(), null);
        itemMapper.update(null, new LambdaUpdateWrapper<AssetGenerationTaskItem>()
                .set(AssetGenerationTaskItem::getStatus, "done")
                .set(AssetGenerationTaskItem::getImageUrl, finalUrl)
                .set(AssetGenerationTaskItem::getAssetId, assetId)
                /* [v162e-7] 🔴 必须清掉 PAID_MARK 哨兵：扣费时写了 `\u0001paid` 做「已真扣费」标记，
                   成功路径原先**没有清除**它，前端 tooltip 会把 `\u0001` 渲染成乱码
                   （用户实测看到 "sonpaid"）。除清理外，DTO 侧也做了兜底过滤（双保险）。 */
                .set(AssetGenerationTaskItem::getError, "")
                .eq(AssetGenerationTaskItem::getId, item.getId()));
        doneC.incrementAndGet();
        /* [v162] 原先此处逐张调 updateTaskProgress(taskId, done, failed, creditsTotal, true)，
           并发下 N 个协程会互相覆盖任务级 done/failed → 进度回跳。现统一由 advance()
           在本轮 futures 全部 join 之后一次性落库（见 advance() 结尾的 fDone/fFailed/fCredits）。 */
        } catch (Exception ex) {
            /* [v187][bugfix-问题2] 见上方 try 的注释：任何异常都必须把本张收口，
               否则明细永久 running、积分不退、任务永不收敛。 */
            settleImageFailure(taskId, userId, task, item, imgCost, failedC, ex);
        }
    }

    /**
     * [v187][bugfix-问题2] 单张图异常兜底收口：置 failed + 退款 + 失败计数。
     *
     * <p>🔴 「置 failed」必须带 `status=running` 条件，并且**只有真的改动了 1 行才退款** ——
     * 这是防重复退款的唯一凭据：异常可能发生在明细已经置 done 之后（如写调用日志失败），
     * 那种情况下一行都不该改、一分钱都不该退。
     */
    private void settleImageFailure(String taskId, String userId, AssetGenerationTask task,
                                    AssetGenerationTaskItem item, int imgCost,
                                    AtomicInteger failedC, Exception ex) {
        String reason = ex == null ? "未知异常" : (ex.getMessage() == null ? ex.toString() : ex.getMessage());
        if (reason.length() > 300) {
            reason = reason.substring(0, 300);
        }
        int settled = itemMapper.update(null, new LambdaUpdateWrapper<AssetGenerationTaskItem>()
                .set(AssetGenerationTaskItem::getStatus, "failed")
                .set(AssetGenerationTaskItem::getError, reason)
                .set(AssetGenerationTaskItem::getUpdatedAt, new Date())
                .eq(AssetGenerationTaskItem::getId, item.getId())
                .eq(AssetGenerationTaskItem::getStatus, "running"));
        if (settled == 0) {
            return;   // 已被别的分支收口（如已 done）→ 不重复退款
        }
        /* ⚠️ 退款必须自己兜异常：本方法本身就在 catch 块里被调用，若退款再抛（DB 抖动等）
           异常会继续往上窜 → 明细状态虽然已经写对了（上面那句），但**异常逃逸**会让调用方
           以为「这一张彻底没处理」，日志也拿不到线索。宁可只有钱没退（有下面的 error 日志
           留痕，可人工补），也不能让状态机再次挂住。 */
        try {
            refund(userId, task.getProjectId(), task.getModelCode(), imgCost, "资产生成-失败退款");
        } catch (Exception re) {
            log.error("[v187] 🔴 出图异常收口后**退款失败**，需人工核对 task={} item={} cost={} err={}",
                    taskId, item.getName(), imgCost, re.toString());
        }
        failedC.incrementAndGet();
        log.warn("[v187] 单张出图异常已收口并退款 task={} item={} cost={} err={}",
                taskId, item.getName(), imgCost, reason);
    }


    /* ================= POST /assets 单张真实生成（B3 起替换占位守卫） ================= */

    /** [v68] 资产比例 -> 描述文案（供 prompt 用） */
    static String ratioPromptText(String ratio) {
        String r = ratio == null || ratio.isBlank() ? "9:16" : ratio.trim();
        return switch (r) {
            case "16:9" -> "横屏 16:9 构图";
            case "4:3" -> "4:3 构图";
            case "3:4" -> "竖屏 3:4 构图";
            case "1:1" -> "1:1 方形构图";
            default -> "竖屏 9:16 构图";
        };
    }

    public SingleGenResult generateOne(String userId, String projectId, String kind, String name,
                                       String descOrNull, String modelCode) {
        return generateOne(userId, projectId, kind, name, descOrNull, modelCode, "9:16", null, null);
    }

    /** [v68] 增加 aspectRatio 参数（9:16/16:9/4:3/3:4/1:1，默认 9:16）：prompt 与 size 均按比例生成 */
    public SingleGenResult generateOne(String userId, String projectId, String kind, String name,
                                       String descOrNull, String modelCode, String aspectRatio) {
        return generateOne(userId, projectId, kind, name, descOrNull, modelCode, aspectRatio, null, null);
    }

    /** [v73d] 支持参考图（人物 / 服饰 / 发型 / 鞋子等）的单资产生成；refs 为空时与原先完全一致
     *  [v74] 支持 resolution：1K/2K/4K（默认 1K），与 aspectRatio 组合决定最终尺寸 */
    public SingleGenResult generateOne(String userId, String projectId, String kind, String name,
                                       String descOrNull, String modelCode, String aspectRatio,
                                       List<String> refs, String resolution) {
        return generateOne(userId, projectId, kind, name, null, descOrNull, modelCode, aspectRatio, refs, resolution);
    }

    /** [v202] 新增 displayNameOrNull：图片左上角「名称文字」用的显示名（= **根角色名**）。
     *
     *  <p>为什么单开一个参数而不是直接改 name：`name` 在审计/计费/日志语境下必须保持
     *  「这个子资产本身的名字」（如「主造型」），只有**画到图上的名称文字**才该换成根角色名。
     *  两者混用会让流水和日志失去可追溯性。传 null/空 时回退用 name（行为与旧版一致）。 */
    public SingleGenResult generateOne(String userId, String projectId, String kind, String name,
                                       String displayNameOrNull, String descOrNull, String modelCode,
                                       String aspectRatio, List<String> refs, String resolution) {
        ModelCatalog modelRow = catalogMapper.selectOne(new LambdaQueryWrapper<ModelCatalog>()
                .eq(ModelCatalog::getModelCode, modelCode)
                .eq(ModelCatalog::getStatus, "enabled")
                .last("limit 1"));
        if (modelRow == null) {
            throw ApiException.badRequest("所选模型不可用，请选择其他模型");
        }
        String ratio = aspectRatio == null || aspectRatio.isBlank() ? "9:16" : aspectRatio.trim();
        String res = resolution == null || resolution.isBlank() ? "1K" : resolution.trim();
        /* [v202] 图上名称文字用根角色名（子资产名如「主造型」只是内部标识，不能画到图上）。 */
        String displayName = (displayNameOrNull == null || displayNameOrNull.isBlank())
                ? name : displayNameOrNull.trim();
        /* [v80j] 用户提示词原样透传：不再拼「{kind}资产「{name}」：」前缀——
         *  用户手填的 desc 就是完整提示词（含族裔/比例/名称文字等），系统不得擅自加前缀或改写。
         *  仅在 desc 为空时回退默认骨架（kind + 资产名 + 比例 + 细节）。 */
        String ratioPart = "，" + ratioPromptText(ratio)
                + ("4K".equalsIgnoreCase(res) ? "，超高清 4K 细节" : "2K".equalsIgnoreCase(res) ? "，高清 2K 细节" : "")
                + "，高清细节";
        String descN = descOrNull == null ? "" : descOrNull.trim();
        String basePrompt = descN.isEmpty()
                ? (kind == null || kind.isBlank() ? "道具" : kind) + "资产「" + displayName + "」：" + ratioPart
                : descN + ratioPart;
        /* [v78] 任务提示词模板：按资产类型节点渲染（asset_character/asset_location/asset_prop）。
           [v174] 已下线旧 `image` 节点（用户要求删除「资产生图(旧)」）—— 不再做二级回退。 */
        String node = PromptTemplateService.kindToNode(kind);
        String rendered = promptTemplateService.render(node,
                new PromptTemplateService.Vars(kind == null || kind.isBlank() ? "道具" : kindLabel(kind), displayName,
                        enNameFallback(null, displayName), basePrompt, ""));
        String prompt = (rendered != null && !rendered.isBlank()) ? rendered : basePrompt;
        return runImageGen(userId, projectId, modelCode, modelRow, prompt, ratio, res, refs, "资产生成", false);
    }

    /** [v228] 图像生成的公共尾段：校验余额 → 原子扣费 → 落 consume → 调网关（可选透明底）→
     *  失败退款 + API 日志 → 成功累计租户配额。
     *
     *  <p>从 {@link #generateOne} 抽出，让「造型反推」复用同一套计费/退款口径 —— 另写一份必然写出
     *  「退款不对称」（本项目铁律：预扣与退款必须对称、账目自洽优先于不报错）。
     *  抽出来时逐行照搬，`nodeName` 传「资产生成」时行为与原实现完全一致。
     *
     *  @param nodeName 流水/日志里的业务名；退款会自动拼成 `${nodeName}-失败退款`
     *                  （⚠️ 保持「资产生成」前缀，历史对账习惯用 `like '资产生成%'` 过滤退款流水）
     *  @param transparent 是否要透明底 PNG：只有 gpt-image 系认这两个字段，其它模型自动退化为白底
     */
    private SingleGenResult runImageGen(String userId, String projectId, String modelCode, ModelCatalog modelRow,
                                        String prompt, String ratio, String res, List<String> refs,
                                        String nodeName, boolean transparent) {
        int cost = imageCost();
        User fresh = userMapper.selectById(userId);
        if (fresh == null || fresh.getCredits() == null || fresh.getCredits() < cost) {
            throw ApiException.badRequest("积分不足（需 " + cost + "），请先充值");
        }
        /* [v187][bugfix-扣费乐观锁] 🔴 改为**原子扣费**：运算下沉到 SQL（`credits = credits - cost`）
           交给 InnoDB 行锁，并发下 N 个请求各自扣各自的。
           原写法「读余额 → set(旧值-cost) → where credits=旧值」在并发下第二个请求 0 行 →
           抛 409「积分扣费冲突，请重试」，用户看到的是莫名其妙的冲突（不是余额问题），只能手点重试。
           ⚠️ 现在 `0 行` 的含义 = **余额不足**（不再代表并发冲突）→ 据实报「积分不足」。
           ⚠️ 不要退回「读一次再按值比较」，并发下必错（本项目铁律，见 MEMORY）。 */
        int deducted = userMapper.update(null, new LambdaUpdateWrapper<User>()
                .setSql("credits = credits - " + cost)
                .eq(User::getId, userId)
                .ge(User::getCredits, cost));
        if (deducted == 0) {
            throw ApiException.badRequest("积分不足（需 " + cost + "），请先充值");
        }
        /* 扣费后的**真值必须回读**：不能再用旧快照自减算 balance_after（并发下会写错流水，
           与批量出图 `generateOneImage` 的口径一致）。 */
        User paid = userMapper.selectById(userId);
        int newBal = paid == null || paid.getCredits() == null ? 0 : paid.getCredits();
        /* [v134] 与批量生成同口径：预扣即落 consume，失败/演示由 refund 冲正，两端对称 */
        addTx(userId, "consume", cost, newBal, projectId, nodeName, modelCode + " 单张", 0, "success", null);
        // [v68] size 按比例归一（9:16 -> 720x1280 等），演示渠道同样按比例占位
        // [v74] size 按「比例 + 分辨率」归一（1K/2K/4K -> 对应档位长边），演示渠道同样按分辨率占位
        /* [v73d] 带参考图时走支持参考图的生图重载（多图 -> images 数组，单图 -> image 字段） */
        String size = ModelGatewayService.imageSizeFor(ratio, res);
        ModelGatewayService.ImageResult resG;
        if (refs == null || refs.isEmpty()) {
            resG = transparent
                    ? gateway.invokeImageTransparent(modelRow, prompt, size, null, userId, nodeName)
                    : gateway.invokeImage(modelRow, prompt, size, userId, nodeName);
        } else {
            resG = transparent
                    ? gateway.invokeImageTransparent(modelRow, prompt, size, refs, userId, nodeName)
                    : gateway.invokeImage(modelRow, prompt, size, refs, userId, nodeName);
        }
        if (!resG.ok() || resG.imageUrl() == null || resG.imageUrl().isEmpty()) {
            refund(userId, projectId, modelCode, cost, nodeName + "-失败退款");
            insertApiLog(userId, "image", nodeName,
                    resG.provider() == null || resG.provider().getName() == null ? "" : resG.provider().getName(),
                    modelCode, "failed", resG.latencyMs(), 0, BigDecimal.ZERO, resG.attempted().size(),
                    resG.reason() == null ? "生成失败" : resG.reason());
            throw new ApiException(502, nodeName + "失败：" + (resG.reason() == null ? "模型调用失败" : resG.reason())
                    + "，已退款 " + cost + " 积分", resG.code(), resG.retryAfter());
        }
        boolean simulated = resG.simulated();
        String finalUrl = resG.imageUrl();
        if (simulated) {
            refund(userId, projectId, modelCode, cost, nodeName + "-失败退款");
        }
        int spend = simulated ? 0 : cost;
        if (spend > 0) {
            /* [v134] consume 已在预扣处写入，此处只累计租户配额（避免成功落两条 consume） */
            bumpTenantQuota(userId, spend);
        }
        insertApiLog(userId, "image", nodeName,
                resG.provider() == null || resG.provider().getName() == null ? "" : resG.provider().getName(),
                modelCode + (simulated ? "（演示）" : ""), "success", resG.latencyMs(), 0,
                BigDecimal.valueOf(spend), resG.attempted().size(), null);
        return new SingleGenResult(finalUrl, simulated);
    }

    /* ================== [v228] 造型反推：看图 → 出「服饰 / 发型 / 鞋子」单品透明底图 ================== */

    /** [v228] 反推目标类目（顺序即前端参考图块顺序） */
    public static final List<String> REVERSE_LOOK_CATEGORIES = List.of("服饰", "发型", "鞋子");

    /** 通用收尾约束：三次生成共用，避免三类各写一遍还写不一致 */
    private static final String REVERSE_TAIL =
            "画面里不得出现人体任何部位（头、脸、肩、手、腿、脚、躯干），不得出现模特、衣架、道具、"
            + "水印、文字、边框、地面与投影。主体居中占画面约 70%，四边留白，柔和均匀布光，写实商业产品图风格，高清细节。";

    private static final String REVERSE_OUTFIT_DEFAULT =
            "只输出参考图里人物身上这套服装的单品图：完整分离出服装的版型、颜色、花纹、材质与所有细节"
            + "（领口、袖口、腰带、褶皱、纽扣、装饰），正面平铺展示，各部分不重叠。"
            /* [v228b] 必须显式写「不画底板」：实测原文案（只有「平铺展示」）出图**透明占比 0%** ——
               模型会把平铺底板/台面画进画面，透明抠除无从下手；补上这句后实测 54.6%。
               同理「背景必须完全透明（alpha=0）」也要写出来，否则上游可能忽略 background=transparent。 */
            + "背景必须完全透明（alpha=0），只保留服装本体，不要画平铺底板、台面、纸张或任何背景。"
            + REVERSE_TAIL;

    private static final String REVERSE_HAIR_DEFAULT =
            "只输出参考图里人物这个发型的单品图：单独提取发型的造型、发色、长度、刘海、卷直与发饰细节，"
            + "以发型展示件的形态正面居中呈现，发丝层次清晰完整。" + REVERSE_TAIL;

    private static final String REVERSE_SHOES_DEFAULT =
            "只输出参考图里人物脚上这双鞋的单品图：完整提取鞋型、鞋跟高度、鞋面材质、颜色、鞋带与装饰，"
            + "一双并排、3/4 侧前方视角展示，左右对称。" + REVERSE_TAIL;

    /** [v228] 取某类目的反推提示词：后台若配了该节点启用模板就用模板，否则用内置文案。
     *  ⚠️ 三个类目各一个独立节点码（不复用 asset_*），否则会被「整张资产图」那套文案整体替换掉。 */
    public String reverseLookPrompt(String category) {
        String node;
        String def;
        switch (category == null ? "" : category) {
            case "服饰" -> {
                node = PromptTemplateService.NODE_ASSET_REVERSE_OUTFIT;
                def = REVERSE_OUTFIT_DEFAULT;
            }
            case "发型" -> {
                node = PromptTemplateService.NODE_ASSET_REVERSE_HAIR;
                def = REVERSE_HAIR_DEFAULT;
            }
            case "鞋子" -> {
                node = PromptTemplateService.NODE_ASSET_REVERSE_SHOES;
                def = REVERSE_SHOES_DEFAULT;
            }
            default -> throw ApiException.badRequest("不支持的反推类目：" + category);
        }
        return promptTemplateService.applyOrDefault(node, def, Map.of());
    }

    /** [v228] 生成一张「反推单品图」（透明底）：校验模型 → 复用 {@link #runImageGen} 的计费/退款口径。
     *
     *  <p>比例固定 1:1：单品图用方图最省「无用留白」，做参考图时也不会因为 9:16 被压窄。
     */
    public SingleGenResult generateReverseLookImage(String userId, String projectId, String modelCode,
                                                    String prompt, List<String> refs) {
        return generateReverseLookImage(userId, projectId, modelCode, prompt, refs, "资产生成-造型反推");
    }

    /**
     * [v309] 同上，但**自定义计费节点名**。
     *
     * <p>为什么需要：这段逻辑被「预置单品素材生成」复用了 —— 传空 refs 就是「按描述凭空画一件单品」，
     * 走的是同一条「透明底 + 扣费 + 失败退款」的管道。若节点名仍写死「造型反推」，
     * 后台按节点统计成本时会把两件不相干的事算在一起。
     */
    public SingleGenResult generateReverseLookImage(String userId, String projectId, String modelCode,
                                                    String prompt, List<String> refs, String nodeName) {
        ModelCatalog modelRow = catalogMapper.selectOne(new LambdaQueryWrapper<ModelCatalog>()
                .eq(ModelCatalog::getModelCode, modelCode)
                .eq(ModelCatalog::getStatus, "enabled")
                .last("limit 1"));
        if (modelRow == null) {
            throw ApiException.badRequest("所选模型不可用，请选择其他模型");
        }
        if (!"image".equals(modelRow.getModelType())) {
            throw ApiException.badRequest("请选择图像类型模型");
        }
        return runImageGen(userId, projectId, modelCode, modelRow, prompt, "1:1", "1K", refs,
                nodeName, true);
    }

    /* ================== [v230] 造型反推：改「任务 + 三个子任务并行」==================
       用户原话（2026-10-21）：①「反推没有加到右侧的任务列表中，且要求有子任务」
                                ②「我要并行生成，服饰、发型、鞋子一起推，不要一张张来推」
       设计取舍：
         · **复用** asset_generation_tasks / _items 两表（不新建表、不加迁移）——
           于是「右侧任务列表 / 可展开子任务 / 失败重试 / 取消 / 僵尸收口 / 退款对称」全部免费继承，
           一条新链路不可能再出现「任务不在列表里」这类问题（列表接口本来就在读这两张表）；
         · 用 asset_types = 'reverse_look' 当**类型哨兵**，所有资产任务入口按它分流：
           tryResume 走 {@link #dispatchReverseItems}（绝不进资产出图分支），前端按它显示「造型反推」；
         · 3 条明细一次性全部提交到 imageExecutor → **真并行**（原串行 3~5 分钟，现在 ≈ 最慢那一类）；
         · item.kind = 类目（服饰/发型/鞋子）；item.asset_id = **目标资产**（参考图要写进哪个造型）；
           item.desc_hint = **源造型 id**（看图反推的来源）。⚠️ desc_hint 在本类任务里不作提示词用。
       🔴 为什么不复用 generateOneImage：它写的是 assets / asset_images（一张图 = 一条资产记录），
          而反推产物是**塞进 ref_images 数组的单品图**，语义完全不同 —— 硬复用会把资产库刷出
          一堆「服饰/发型/鞋子」假资产（v227 第一版就是这个方向，已废弃）。 */

    /** [v230] 任务类型哨兵：asset_generation_tasks.asset_types = 'reverse_look' 即「造型反推」任务。
     *  ⚠️ 这是**唯一**判定口径（不要按标题/模型名判断）：任务标题是展示文案，随时可能改。 */
    public static final String REVERSE_LOOK_TASK_TYPE = "reverse_look";

    /** [v230] ref_images 合并的**分片锁**（64 路）：三条子任务并行写同一行资产的 ref_images 时
     *  必须串行 —— 否则「读-改-写」互相覆盖，交付出去只剩最后一类（经典丢失更新）。
     *  用固定分片而不是 Map&lt;assetId,Lock&gt;：后者每跑一次涨一个条目、永不释放。 */
    private final Object[] refMergeLocks =
            java.util.stream.IntStream.range(0, 64).mapToObj(i -> new Object()).toArray();

    /** [v230] 反推任务提交结果：接口**毫秒级**返回，执行全在后台。 */
    public record ReverseScheduleResult(boolean ok, String warning, String taskId, int total,
                                        String createdAt, List<Dtos.BatchGenChild> children) {
    }

    /**
     * [v230] 建「造型反推」任务并立即并行开跑。
     *
     * @param targetAssetId 目标资产 id（反推结果写进它的 ref_images）
     * @param sourceLookId  源造型 id（被看图的那个造型）
     * @param cats          要反推的类目（默认三类全做）
     */
    public ReverseScheduleResult scheduleReverseLook(String userId, String projectId, String targetAssetId,
                                                     String sourceLookId, String modelCodeRaw, List<String> cats) {
        return scheduleReverseLook(userId, projectId, targetAssetId, sourceLookId, null, modelCodeRaw, cats);
    }

    /**
     * [v232] 同上，但**源可以是一张刚上传的图**（用户不想从资产库挑造型时直接拖一张图反推）。
     *
     * <p>为什么源要能是 URL：反推只关心「看图反推服饰/发型/鞋子」，本来就不需要资产行存在。
     * 明细里 `desc_hint` 存**源引用**：`http(s)://` 开头 = 上传图 URL，否则 = 造型 id（旧数据同口径）。
     * 这样不用加列、不用迁移，`reverseRefsFor` 一处分流即可。
     */
    public ReverseScheduleResult scheduleReverseLook(String userId, String projectId, String targetAssetId,
                                                     String sourceLookId, String sourceImageUrl,
                                                     String modelCodeRaw, List<String> cats) {
        /* 源引用：有上传图就用它，否则用造型 id（两者只会有一个非空） */
        String sourceRef = sourceImageUrl != null && !sourceImageUrl.isBlank()
                ? sourceImageUrl.trim() : nz(sourceLookId);
        ModelCatalog modelRow = catalogMapper.selectOne(new LambdaQueryWrapper<ModelCatalog>()
                .eq(ModelCatalog::getModelCode, modelCodeRaw)
                .eq(ModelCatalog::getStatus, "enabled")
                .last("limit 1"));
        if (modelRow == null) {
            return new ReverseScheduleResult(false, "所选模型不可用，请选择其他模型", "", 0, "", List.of());
        }
        if (!"image".equals(modelRow.getModelType())) {
            return new ReverseScheduleResult(false, "请选择图像类型模型", "", 0, "", List.of());
        }
        int cost = imageCost();
        /* 整批预检：与 generate-batch 同口径 —— 余额不足**整体拒绝**并说明所需/当前，
           不做「扣一半停住」（那会让用户既没图又不知道钱去哪了）。 */
        int need = cost * cats.size();
        User fresh = userMapper.selectById(userId);
        int balance = fresh == null || fresh.getCredits() == null ? 0 : fresh.getCredits();
        if (balance < need) {
            return new ReverseScheduleResult(false,
                    "积分不足（需 " + need + "，当前 " + balance + "），请充值后再反推", "", 0, "", List.of());
        }

        Date now = new Date();
        String taskId = Secure.uuid();
        AssetGenerationTask task = new AssetGenerationTask();
        task.setId(taskId);
        task.setUserId(userId);
        task.setProjectId(projectId);
        task.setModelCode(modelRow.getModelCode());
        task.setModelName(modelRow.getModelName() == null || modelRow.getModelName().isBlank()
                ? modelRow.getModelCode() : modelRow.getModelName());
        task.setAssetTypes(REVERSE_LOOK_TASK_TYPE);
        task.setTotal(cats.size());
        task.setDone(0);
        task.setFailed(0);
        /* 直接 running：反推没有「提示词富化」阶段（提示词是内置/后台模板），
           不需要 enriching 闸门，也不需要 nextResumeAt 窗口。 */
        task.setStatus("running");
        task.setError("");
        task.setCreditsTotal(0);
        task.setResumeAttempts(0);
        task.setNextResumeAt(now);
        task.setCreatedAt(now);
        task.setUpdatedAt(now);
        taskMapper.insert(task);

        List<Dtos.BatchGenChild> children = new ArrayList<>();
        int seq = 0;
        for (String cat : cats) {
            AssetGenerationTaskItem item = new AssetGenerationTaskItem();
            item.setId(Secure.uuid());
            item.setTaskId(taskId);
            item.setAssetId(targetAssetId);          // 目标资产（写参考图的造型）
            item.setKind(cat);                        // 类目：服饰 / 发型 / 鞋子
            item.setName(cat);
            item.setDescHint(sourceRef);              // 源引用：造型 id 或上传图 URL（见 reverseRefsFor）
            item.setStatus("pending");
            item.setImageUrl("");
            item.setError("");
            /* 与 schedule() 同口径：created_at 递增 1ms，保证子任务顺序 == 类目顺序（不会随机乱序） */
            item.setCreatedAt(new Date(now.getTime() + seq));
            item.setUpdatedAt(now);
            itemMapper.insert(item);
            children.add(new Dtos.BatchGenChild(cat, cat));
            seq++;
        }
        /* 🔴 关键：一次性把三条明细全部提交（并行），而不是 for 循环里逐条 await —— 后者就是原来的串行。 */
        dispatchReverseItems(taskId);
        return new ReverseScheduleResult(true, "", taskId, cats.size(), Secure.fmtCn(now), children);
    }

    /**
     * [v230] 把该任务下所有 pending 明细**同时**提交到生图池。
     *
     * <p>为什么可以重复调用：每条明细先做 `pending → running` 的原子占位，0 行即放弃 ——
     * 所以「请求线程提交一次 + 轮询侧 tryResume 又提交一次 + 进程重启后再来一次」都不会双跑双扣费。
     * <p>为什么不用单飞锁：本方法是幂等的（占位即锁），加锁反而会把「刷新出的新 pending 项」挡住。
     */
    public void dispatchReverseItems(String taskId) {
        AssetGenerationTask task = taskMapper.selectById(taskId);
        if (task == null || !"running".equals(task.getStatus())) {
            return;
        }
        List<AssetGenerationTaskItem> pend = itemMapper.selectList(new LambdaQueryWrapper<AssetGenerationTaskItem>()
                .eq(AssetGenerationTaskItem::getTaskId, taskId)
                .eq(AssetGenerationTaskItem::getStatus, "pending")
                .orderByAsc(AssetGenerationTaskItem::getCreatedAt));
        for (AssetGenerationTaskItem it : pend) {
            imageExecutor.submit(() -> {
                try {
                    runReverseItem(task.getId(), task.getUserId(), task, it);
                } catch (Exception e) {
                    /* 第三道兜底：runReverseItem 内部已兜住出网段与转存段，这里防 DB 抖动把明细留成 running */
                    log.warn("[v230] 反推子任务异常 task={} 类目={} err={}", taskId, it.getKind(), e.toString());
                } finally {
                    refreshReverseProgress(taskId);
                }
            });
        }
    }

    /**
     * [v230] 单条反推子任务的执行单元（一条 = 一个类目）。
     *
     * <p>流程：原子占位 → 组装参考图 → 生成（失败退避重试，每次失败由 runImageGen 自动退款）→
     * 转存 → 合并进目标资产 ref_images → 置 done。
     *
     * <p>🔴 计费对称（本项目铁律：预扣与退款必须对称）：
     * <ul>
     *   <li>{@link #generateReverseLookImage} 内部已「扣费 + 落 consume」，**上游失败时它自己退款** ——
     *       所以那条异常路径不需要我再退，重复退就是白送钱；</li>
     *   <li>但它**成功返回后**的转存（{@link #persistImageLocal}）是我这边做的，那一步失败它不会退 →
     *       必须由我显式退款，否则「钱扣了、图没落库」；</li>
     *   <li>调用**前**先写 PAID_MARK、任一分支结束后清掉：进程被 kill 时靠它让僵尸收口退款。</li>
     * </ul>
     */
    private void runReverseItem(String taskId, String userId, AssetGenerationTask task,
                                AssetGenerationTaskItem item) {
        int claimed = itemMapper.update(null, new LambdaUpdateWrapper<AssetGenerationTaskItem>()
                .set(AssetGenerationTaskItem::getStatus, "running")
                .set(AssetGenerationTaskItem::getUpdatedAt, new Date())
                .eq(AssetGenerationTaskItem::getId, item.getId())
                .eq(AssetGenerationTaskItem::getStatus, "pending"));
        if (claimed == 0) {
            return;   // 已被其它协程/实例占用 → 直接放弃，防双扣费
        }
        String cat = nz(item.getKind());
        String targetId = nz(item.getAssetId());
        String sourceId = nz(item.getDescHint());
        /* [v230b] 只用「选中的那一个造型图」，不再拼任何别的参考图（原因见 reverseRefsFor 注释） */
        List<String> refs = reverseRefsFor(sourceId);
        if (refs.isEmpty()) {
            markReverseFailed(item.getId(), "源造型还没有图片，无法反推");
            return;
        }
        int cost = imageCost();
        String modelCode = task.getModelCode() == null ? "" : task.getModelCode();
        String projectId = task.getProjectId();
        int[] backoffMs = {2_000, 5_000, 12_000};
        String lastErr = "";
        for (int attempt = 1; attempt <= backoffMs.length + 1; attempt++) {
            /* 用户中途取消 → 立刻停手（任务已 canceled，不该再花钱） */
            AssetGenerationTask now = taskMapper.selectById(taskId);
            if (now == null || !"running".equals(now.getStatus())) {
                itemMapper.update(null, new LambdaUpdateWrapper<AssetGenerationTaskItem>()
                        .set(AssetGenerationTaskItem::getStatus, "canceled")
                        .set(AssetGenerationTaskItem::getError, "用户取消")
                        .set(AssetGenerationTaskItem::getUpdatedAt, new Date())
                        .eq(AssetGenerationTaskItem::getId, item.getId())
                        .eq(AssetGenerationTaskItem::getStatus, "running"));
                return;
            }
            try {
                /* 扣费前先打标：进程在这一步之后被 kill → 明细停在 running+PAID_MARK → 僵尸收口能退款 */
                itemMapper.update(null, new LambdaUpdateWrapper<AssetGenerationTaskItem>()
                        .set(AssetGenerationTaskItem::getError, PAID_MARK)
                        .set(AssetGenerationTaskItem::getUpdatedAt, new Date())
                        .eq(AssetGenerationTaskItem::getId, item.getId())
                        .eq(AssetGenerationTaskItem::getStatus, "running"));
                String prompt = reverseLookPrompt(cat);
                SingleGenResult g = generateReverseLookImage(userId, projectId, modelCode, prompt, refs);
                String url;
                try {
                    url = persistImageLocal(targetId, "ref" + Secure.uuid(), g.imageUrl());
                } catch (Exception pe) {
                    /* 扣费已发生、上游也成功了，只是转存失败 —— 必须自己退款（generateReverseLookImage 不会管这一段） */
                    refund(userId, projectId, modelCode, cost, "资产生成-造型反推-转存失败退款");
                    throw pe;
                }
                mergeRefImage(targetId, cat, url);
                itemMapper.update(null, new LambdaUpdateWrapper<AssetGenerationTaskItem>()
                        .set(AssetGenerationTaskItem::getStatus, "done")
                        .set(AssetGenerationTaskItem::getImageUrl, url)
                        .set(AssetGenerationTaskItem::getError, "")
                        .set(AssetGenerationTaskItem::getUpdatedAt, new Date())
                        .eq(AssetGenerationTaskItem::getId, item.getId()));
                /* 累计任务级扣费（「资产生成任务」页会显示「扣费 N 积分」，不写就恒为 0 = 假账）。
                   ⚠️ 必须用**真实花费**而不是单价：演示渠道（无 key）出的是占位图，
                   runImageGen 已经把预扣全额退回了 → 实花 0，这里就不能记 200。
                   与 generateOneImage 的 `spend = simulated ? 0 : cost` 同口径。 */
                int spend = g.simulated() ? 0 : cost;
                if (spend > 0) {
                    taskMapper.update(null, new LambdaUpdateWrapper<AssetGenerationTask>()
                            .setSql("credits_total = credits_total + " + spend)
                            .eq(AssetGenerationTask::getId, taskId));
                }
                log.info("[v230] 反推完成 task={} 类目={} 第{}次 url={}", taskId, cat, attempt, url);
                return;
            } catch (Exception e) {
                lastErr = e.getMessage() == null ? e.toString() : e.getMessage();
                /* 清掉 PAID_MARK：这一次的失败已由 runImageGen（或上面的转存分支）退款，
                   留着标记会让僵尸收口**重复退款** —— 账目就不自洽了。 */
                itemMapper.update(null, new LambdaUpdateWrapper<AssetGenerationTaskItem>()
                        .set(AssetGenerationTaskItem::getError, "")
                        .set(AssetGenerationTaskItem::getUpdatedAt, new Date())
                        .eq(AssetGenerationTaskItem::getId, item.getId())
                        .eq(AssetGenerationTaskItem::getStatus, "running"));
                log.warn("[v230] 反推失败 task={} 类目={} 第{}次 err={}", taskId, cat, attempt, lastErr);
                if (attempt <= backoffMs.length) {
                    try {
                        Thread.sleep(backoffMs[attempt - 1]);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        }
        markReverseFailed(item.getId(), lastErr.isBlank() ? "反推失败" : lastErr);
    }

    /** [v230] 明细置失败（带 running 条件：已被取消/已被收口的行不覆盖） */
    private void markReverseFailed(String itemId, String reason) {
        itemMapper.update(null, new LambdaUpdateWrapper<AssetGenerationTaskItem>()
                .set(AssetGenerationTaskItem::getStatus, "failed")
                .set(AssetGenerationTaskItem::getError, cut(reason, 300))
                .set(AssetGenerationTaskItem::getUpdatedAt, new Date())
                .eq(AssetGenerationTaskItem::getId, itemId)
                .eq(AssetGenerationTaskItem::getStatus, "running"));
    }

    /**
     * [v230b] 组装参考图：**只返回选中的那一张造型图**，别的什么都不要。
     *
     * <p>🔴 纠正一个设计错误（用户 2026-10-21 报障：「我明明选中的是一个造型，那你就应该请求参数
     * 就一个图片啊，怎么会参杂了其他图片进去请求」）：
     * 原实现返回「造型封面 + 该造型自己 ref_images[同类目] 的已有图」，理由是「有就更准」——
     * 实测完全相反。造型反推的产物**会写回同一个造型的 ref_images**，于是：
     * <ul>
     *   <li>第二次反推时，**上一次生成的单品图**被当成输入再喂回去 → 「拿着上次的答案再问一遍」，
     *       画面越推越偏（真机日志实测：`images` 里第 2 张就是上一轮自己产出的 `_ref*.png`）；</li>
     *   <li>两张图会走上游的 `images` 数组（多图融合语义），而不是单张的 `image` 字段 ——
     *       上游会把它当成「融合这几张」，与「看图反推这一套造型」的意图不符。</li>
     * </ul>
     * 口径定死：**选中一个造型 = 请求里只有那一个造型的图**。没有图就不该走到这里（AssetService 已挡）。
     *
     * <p>🔴 [v230c] 另外，这一张必须是「**用户在弹窗里看到的那张**」= 已批准的图，而不是 `assets.image_url`。
     * 用户 2026-10-21 再次报障：「我造型反推里面是选择已批准的图片，为什么请求体还是别的」——
     * 选择器展示走 `personTree`（approved 优先、回落封面），而这里原先只读封面；
     * 偏偏 `regenerate` 会把**未批准**的新图直接写成封面 → 看到的是批准图，发出去的是草稿图。
     * 现统一走 {@link AssetImages#best}（approved 最新 → 回落封面），与选择器同一口径。
     */
    private List<String> reverseRefsFor(String sourceLookId) {
        List<String> refs = new ArrayList<>();
        if (sourceLookId.isBlank()) {
            return refs;
        }
        /* [v232] 源是一张上传图（用户直接拖图反推）→ 原样用它，不去查资产表。
           判定只看前缀：明细的 desc_hint 里 URL 走这条，造型 id 走下面（旧数据同口径）。 */
        if (sourceLookId.startsWith("http://") || sourceLookId.startsWith("https://")) {
            refs.add(sourceLookId);
            return refs;
        }
        Asset src = assetMapper.selectById(sourceLookId);
        if (src == null) {
            return refs;
        }
        String img = AssetImages.best(imageMapper, src);
        if (!img.isBlank()) {
            refs.add(img);
        }
        return refs;
    }

    /**
     * [v230] 把一张单品图**追加**进目标资产的 ref_images[类目]（按 URL 去重，不动其它类目、不动人物那张）。
     *
     * <p>🔴 必须加锁：三条子任务并行写同一行资产，`select → 改 → update` 不加锁就是丢失更新
     * （三类各读到同一份旧 JSON，最后写回的只剩一类）。
     * <p>⚠️ 必须用 {@link Mappers#objectNode} 而不是 parseMap：后者把数组字段读成空串，
     * 回写会把用户已有参考图全部清空（v228 踩过）。
     */
    public void mergeRefImage(String assetId, String category, String url) {
        if (assetId == null || assetId.isBlank() || category == null || category.isBlank()
                || url == null || url.isBlank()) {
            return;
        }
        Object lock = refMergeLocks[Math.floorMod(assetId.hashCode(), refMergeLocks.length)];
        synchronized (lock) {
            Asset a = assetMapper.selectById(assetId);
            if (a == null) {
                log.warn("[v230] 合并参考图失败：资产不存在 assetId={}", assetId);
                return;
            }
            ObjectNode cfg = Mappers.objectNode(a.getRefImages());
            ArrayNode arr;
            JsonNode cur = cfg.get(category);
            if (cur != null && cur.isArray()) {
                arr = (ArrayNode) cur;
            } else {
                arr = JsonNodeFactory.instance.arrayNode();
            }
            boolean has = false;
            for (JsonNode n : arr) {
                if (url.equals(n.asText())) {
                    has = true;
                    break;
                }
            }
            if (!has) {
                arr.add(url);
            }
            cfg.set(category, arr);
            assetMapper.update(null, new LambdaUpdateWrapper<Asset>()
                    .eq(Asset::getId, assetId)
                    .set(Asset::getRefImages, Mappers.stringify(cfg)));
        }
    }

    /**
     * [v230] 每完成一条明细就回写任务级进度；全部收口则翻终态。
     *
     * <p>⚠️ 终态更新一律带 `status='running'` 条件：用户可能刚点了取消（canceled），
     * 无条件回写会把它拉回 done/failed —— 那就是「取消了却显示已完成」的老 bug 家族。
     */
    private void refreshReverseProgress(String taskId) {
        try {
            int done = countItems(taskId, "done");
            int failed = countItems(taskId, "failed");
            int open = countItems(taskId, "pending") + countItems(taskId, "running");
            Date now = new Date();
            if (open > 0) {
                taskMapper.update(null, new LambdaUpdateWrapper<AssetGenerationTask>()
                        .set(AssetGenerationTask::getDone, done)
                        .set(AssetGenerationTask::getFailed, failed)
                        .set(AssetGenerationTask::getUpdatedAt, now)
                        .eq(AssetGenerationTask::getId, taskId)
                        .eq(AssetGenerationTask::getStatus, "running"));
                return;
            }
            AssetGenerationTask t2 = taskMapper.selectById(taskId);
            int spent = t2 == null || t2.getCreditsTotal() == null ? 0 : t2.getCreditsTotal();
            /* 文案要跟事实一致：一分钱没花（全失败/演示渠道）时不能写「已退款」——
               用户看到「失败 3 项（失败项已退款）」会以为自己被扣过钱。 */
            taskMapper.update(null, new LambdaUpdateWrapper<AssetGenerationTask>()
                    .set(AssetGenerationTask::getStatus, failed > 0 ? "failed" : "done")
                    .set(AssetGenerationTask::getDone, done)
                    .set(AssetGenerationTask::getFailed, failed)
                    .set(AssetGenerationTask::getError, failed > 0
                            ? "反推完成 " + done + " 项，失败 " + failed + " 项"
                              + (spent > 0 ? "（失败项已退款）" : "")
                            : "")
                    .set(AssetGenerationTask::getUpdatedAt, now)
                    .eq(AssetGenerationTask::getId, taskId)
                    .eq(AssetGenerationTask::getStatus, "running"));
            log.info("[v230] 反推任务收口 task={} done={} failed={} spent={}", taskId, done, failed, spent);
        } catch (Exception e) {
            /* 收口代码本身必须再包一层 try —— 否则这里抛了，任务会停在 running（铁律 v187） */
            log.warn("[v230] 回写反推进度失败 task={} err={}", taskId, e.toString());
        }
    }

    private int countItems(String taskId, String status) {
        Long n = itemMapper.selectCount(new LambdaQueryWrapper<AssetGenerationTaskItem>()
                .eq(AssetGenerationTaskItem::getTaskId, taskId)
                .eq(AssetGenerationTaskItem::getStatus, status));
        return n == null ? 0 : n.intValue();
    }

    /** [v230] 是否是「造型反推」任务（所有资产任务入口按此分流，别按标题判断） */
    public static boolean isReverseLookTask(AssetGenerationTask t) {
        return t != null && REVERSE_LOOK_TASK_TYPE.equals(t.getAssetTypes());
    }

    /** [v228] 默认图像模型：显式按 model_code 排序后再取第一条。
     *  ⚠️ 不能依赖 SQL 返回顺序（历史上有两条 is_default=1，见 v219d 铁律）。 */
    public String pickDefaultImageModelCode() {
        List<ModelCatalog> rows = catalogMapper.selectList(new LambdaQueryWrapper<ModelCatalog>()
                .eq(ModelCatalog::getModelType, "image")
                .eq(ModelCatalog::getStatus, "enabled")
                .orderByDesc(ModelCatalog::getIsDefault)
                .orderByAsc(ModelCatalog::getModelCode));
        return rows.isEmpty() ? "" : rows.get(0).getModelCode();
    }

    /* ================== [v227] 角色年龄段推断（自动生成资产时补建年龄段 / 主造型） ================== */

    /** [v227] 年龄段预设（与前端 AssetStudioPanel.AGE_PRESETS 同口径：名称 → 代码）。 */
    private static final String[][] AGE_PRESETS = {
            {"婴儿", "01"}, {"幼儿", "02"}, {"儿童", "04"},
            {"少年", "10"}, {"青年", "15"}, {"成年", "25"},
            {"中年", "45"}, {"老年", "65"}, {"高龄", "80"},
    };

    /** [v227] 年龄段名称 → 代码；不在预设里返回空串（调用方据此判「LLM 自由发挥」）。 */
    public static String ageCodeOf(String ageName) {
        if (ageName == null || ageName.isBlank()) {
            return "";
        }
        String t = ageName.trim();
        for (String[] p : AGE_PRESETS) {
            if (p[0].equals(t)) {
                return p[1];
            }
        }
        return "";
    }

    /**
     * [v227] 批量推断角色年龄段：**一次 LLM 调用判完整批**，不逐条往返。
     *
     * <p>为什么不扣积分：这是「资产落库」的内部辅助步骤，用户既看不见也不该为它付费；
     * 上游成本可忽略（一次约 100~300 tokens）。所以这里直接调网关，不走计费。
     *
     * <p>为什么任何异常都回退「青年」而不是抛错：年龄段建错用户还能自己改，
     * 但资产建不出来 = 功能直接不可用 → 宁可降级。
     *
     * @return 角色名（与入参 name 原样一致） → 年龄段名；值一定落在 AGE_PRESETS 内
     */
    public Map<String, String> inferAges(String userId, List<Dtos.BatchCandidate> persons) {
        Map<String, String> out = new LinkedHashMap<>();
        String fallback = "青年";
        if (persons == null || persons.isEmpty()) {
            return out;
        }
        StringBuilder list = new StringBuilder();
        for (Dtos.BatchCandidate c : persons) {
            String n = c.name() == null ? "" : c.name().trim();
            if (n.isEmpty() || out.containsKey(n)) {
                continue;
            }
            out.put(n, fallback);
            String d = c.desc() == null ? "" : c.desc().replaceAll("\\s+", " ").trim();
            if (d.length() > 240) {
                d = d.substring(0, 240);
            }
            list.append("- ").append(n).append('：').append(d.isEmpty() ? "（无描述）" : d).append('\n');
        }
        if (out.isEmpty()) {
            return out;
        }
        ModelCatalog model = pickChatModel();
        if (model == null) {
            log.warn("[v227] 无可用的启用 chat 模型，年龄段全部回退「{}」", fallback);
            return out;
        }
        String prompt = """
                你是影视剧本角色分析助手。根据每个角色的描述，判断该角色在故事中的年龄段。
                只能从这 9 个里选一个：婴儿、幼儿、儿童、少年、青年、成年、中年、老年、高龄。
                判断优先级：
                1) 描述里写了年龄数字或明确身份（如「18 岁」「高三学生」「退休教师」「五岁男孩」）→ 直接对应；
                2) 有亲属或社会身份暗示（如「主角的母亲」「公司总裁」「初中生」）→ 按常识推断；
                3) 实在判断不出 → 填「青年」。
                只输出一个 JSON 对象：键是角色名（原样照抄），值是年龄段名。
                不要解释，不要 markdown 代码块。
                示例：{"林深":"青年","老周":"中年"}

                待判断角色：
                """ + list;
        try {
            ModelGatewayService.ChatResult res = gateway.invokeChat(model, prompt, userId, "角色年龄推断", null);
            if (res == null || !res.ok() || res.content() == null || res.content().isBlank()) {
                log.warn("[v227] 年龄推断无有效返回，全部回退「{}」", fallback);
                return out;
            }
            JsonNode root = OM.readTree(stripJsonFence(res.content()));
            if (root == null || !root.isObject()) {
                return out;
            }
            var fields = root.fields();
            while (fields.hasNext()) {
                var e = fields.next();
                String nm = e.getKey() == null ? "" : e.getKey().trim();
                String age = e.getValue() == null ? "" : e.getValue().asText("").trim();
                /* 只接受预设内的名字：LLM 偶尔自由发挥（「壮年」「少年期」这类），
                   不校验就会写进 assets.age_name，造出前端选不中的脏档位。 */
                if (out.containsKey(nm) && !ageCodeOf(age).isEmpty()) {
                    out.put(nm, age);
                }
            }
            log.info("[v227] 年龄推断完成 count={} result={}", out.size(), out);
        } catch (Exception e) {
            log.warn("[v227] 年龄推断失败，全部回退「{}」err={}", fallback, e.toString());
        }
        return out;
    }

    /** [v227] 剥掉 LLM 可能带的 ```json 围栏（不剥会 readTree 直接抛）。 */
    private static String stripJsonFence(String s) {
        String t = s == null ? "" : s.trim();
        if (!t.startsWith("```")) {
            return t;
        }
        int i = t.indexOf('\n');
        int j = t.lastIndexOf("```");
        if (i < 0 || j <= i) {
            return t;
        }
        return t.substring(i + 1, j).trim();
    }

    /** [v227] 取一个可用 chat 模型：优先 is_default，其次任意启用项。
     *  ⚠️ 显式按 model_code 排序：多条 is_default=1 时不能依赖数据库返回顺序。 */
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

    /**
     * [v227] 给「自动创建的人物资产」补建 年龄段 + 主造型 两个子资产（**幂等**）。
     *
     * <p>背景：手工在工作台点「+ 年龄」时是**前端**连着建这两个子资产（见 AssetStudioPanel.confirmAddAge），
     * 但所有**自动建资产**的入口（批量自动生成 / 一键流水线 / 导入剧本 / 视频拆解 / 资产抽取）
     * 过去只建根角色 → 用户进工作台看到的是「请先创建年龄段」的引导页，
     * 等于自动生成的人物资产根本不能直接出图。
     *
     * <p>幂等：根角色名下已有任何子资产就直接跳过 —— 这样各个入口都能无脑调用，
     * 不会因为「seed 建一次、写回再建一次」造出重复年龄段。
     *
     * <p>失败不阻断：主资产已经建好，子资产缺了用户还能手工补，这里只记 warn。
     *
     * @param ageName LLM 推断出的年龄段名；不在预设内 / 为空时回退「青年」
     */
    public void ensureAgeAndMainLook(String userId, Asset root, String ageName, String desc) {
        if (root == null || !"人物".equals(root.getKind())) {
            return;
        }
        try {
            Long kids = assetMapper.selectCount(new LambdaQueryWrapper<Asset>()
                    .eq(Asset::getRoleId, root.getId()));
            if (kids != null && kids > 0) {
                return;      /* 已有年龄段/造型（含手工建的）→ 不重复造 */
            }
            String nm = ageName == null ? "" : ageName.trim();
            String code = ageCodeOf(nm);
            if (code.isEmpty()) {
                nm = "青年";
                code = ageCodeOf(nm);
            }
            Date now = new Date();

            Asset age = new Asset();
            age.setId(Secure.uuid());
            age.setUserId(userId);
            age.setProjectId(root.getProjectId());
            age.setKind("人物");
            /* 年龄段子资产沿用根角色名：它只是「同一个角色的某个年龄」，不是新角色 */
            age.setName(root.getName());
            age.setDescription("");
            age.setImageUrl("");
            age.setStatus("done");
            age.setTags("[\"自动生成\"]");
            age.setVisibility("private");
            age.setPublicStatus("private");
            age.setRejectReason("");
            age.setReviewStatus(root.getReviewStatus() == null ? "draft" : root.getReviewStatus());
            age.setRoleId(root.getId());
            age.setAgeCode(code);
            age.setAgeName(nm);
            age.setCreatedAt(now);
            assetMapper.insert(age);

            Asset look = new Asset();
            look.setId(Secure.uuid());
            look.setUserId(userId);
            look.setProjectId(root.getProjectId());
            look.setKind("人物");
            look.setName("主造型");
            /* 主造型描述不能写死「主造型」——否则出图提示词开头就是「主造型，画面风格：…」。
               沿用角色描述，用户改描述时提示词才有内容。 */
            String d = desc == null || desc.isBlank() ? nz(root.getDescription()) : desc;
            look.setDescription(d == null || d.isBlank() ? "主造型" : d);
            look.setImageUrl("");
            look.setStatus("done");
            look.setTags("[\"自动生成\"]");
            look.setVisibility("private");
            look.setPublicStatus("private");
            look.setRejectReason("");
            look.setReviewStatus(age.getReviewStatus());
            look.setRoleId(age.getId());
            look.setAgeCode(code);
            look.setAgeName(nm);
            look.setCreatedAt(now);
            assetMapper.insert(look);

            log.info("[v227] 自动补建年龄段+主造型 root={} name={} age={}({}) look={}",
                    root.getId(), root.getName(), nm, code, look.getId());
            /* [v229] 「先出图、后建树」的顺序（视频拆解常见）：建树时根角色已经有封面了 →
               立刻把图补到主造型上，否则用户点「制作」进去，造型列表里还是没有图。 */
            String rootImg = nz(root.getImageUrl());
            if (!rootImg.isBlank()) {
                syncCoverDownwardToMainLook(root.getId(), rootImg);
            }
        } catch (Exception e) {
            log.warn("[v227] 补建年龄段/主造型失败 root={} err={}", root.getId(), e.toString());
        }
    }

    /**
     * [v229] 封面「向下」同步：根角色拿到封面图后，把图补到它**唯一**那条「年龄段 → 主造型」上。
     *
     * <p>为什么要补（用户 2026-10-21 实测「抖音拆解123123」）：角色树里**图片统一挂在造型上**
     * —— 工作台造型列表读的是造型自己的 `image_url`；而自动链路（视频拆解 / 一键流水线）
     * 出图写的是任务明细的 `assetId`＝**根角色**。于是出现「资产卡片有封面、点『制作』进去
     * 造型列表里空空如也」这种自相矛盾的界面。
     *
     * <p>为什么不能只在 {@link #ensureAgeAndMainLook} 里带图：补建年龄段挂在富化线程，
     * 往往**早于**出图完成（实测该项目 11:52:41 建树、11:54:55 才出图）——
     * 建树那一刻根角色还没有封面，所以只能在「每次写入封面」时向下补一次。
     *
     * <p>只在「恰好一个年龄段」时同步：多个年龄段时无法判断这张脸属于哪个年龄，
     * 硬塞会把「青年的脸」贴到「中年主造型」上 —— 歧义不猜（同 v218 音色口径）。
     * 造型已有图则不覆盖：那是专门为这个造型出的图，不能被根角色封面冲掉。
     *
     * <p>🔴 图片历史是**迁移**不是新增（用户 2026-10-21 二次反馈「相当于两个了」）：
     * 资产卡片下方的可切换条按「每个资产取一张图」渲染，若根角色与造型各存一条同 URL 记录，
     * 缩略图就会出现两张一模一样的图。所以这里把根角色那条 `asset_images` 改挂到造型上，
     * 结果与「手工建年龄+主造型再出图」的数据形状完全一致：
     * **图只归造型，根角色/年龄段只保留 `image_url` 投影、不拥有历史行**。
     *
     * <p>失败不阻断调用方（出图/审核主流程），只记 warn。
     */
    public void syncCoverDownwardToMainLook(String assetId, String url) {
        if (assetId == null || assetId.isBlank() || url == null || url.isBlank()) {
            return;
        }
        try {
            Asset root = assetMapper.selectById(assetId);
            if (root == null || !"人物".equals(root.getKind())) {
                return;
            }
            /* 只从「根角色」向下补：造型/年龄段被批准时走 AssetService.propagateCoverUpward 向上传播，方向相反 */
            if (root.getRoleId() != null && !root.getRoleId().isBlank()) {
                return;
            }
            List<Asset> ages = assetMapper.selectList(new LambdaQueryWrapper<Asset>()
                    .eq(Asset::getRoleId, root.getId()));
            if (ages.size() != 1) {
                return;
            }
            Asset age = ages.get(0);
            List<Asset> looks = assetMapper.selectList(new LambdaQueryWrapper<Asset>()
                    .eq(Asset::getRoleId, age.getId())
                    .orderByAsc(Asset::getCreatedAt));
            Asset look = null;
            for (Asset l : looks) {
                if ("主造型".equals(nz(l.getName()))) {
                    look = l;
                    break;
                }
            }
            if (look == null && !looks.isEmpty()) {
                look = looks.get(0);
            }
            if (look == null) {
                return;
            }
            if (!nz(look.getImageUrl()).isBlank()) {
                return;      /* 造型已有自己的图 → 不动 */
            }
            assetMapper.update(null, new LambdaUpdateWrapper<Asset>()
                    .eq(Asset::getId, look.getId())
                    .set(Asset::getImageUrl, url)
                    .set(Asset::getStatus, "done")
                    .set(Asset::getReviewStatus, "approved"));
            /* 年龄段封面也补上：工作台的年龄 tab / 外层卡片缩略图读的是它的 image_url */
            if (nz(age.getImageUrl()).isBlank()) {
                assetMapper.update(null, new LambdaUpdateWrapper<Asset>()
                        .eq(Asset::getId, age.getId())
                        .set(Asset::getImageUrl, url)
                        .set(Asset::getReviewStatus, "approved"));
            }
            /* 图片历史：把**根角色那条迁到造型上**，而不是再插一条。
               见方法注释里「为什么是迁移不是新增」。
               ⚠️ 顺序：先查造型已有同 URL 行（幂等）→ 再找根角色的行迁移 → 都没有才新建。 */
            Long dup = imageMapper.selectCount(new LambdaQueryWrapper<AssetImage>()
                    .eq(AssetImage::getAssetId, look.getId())
                    .eq(AssetImage::getImageUrl, url));
            if (dup == null || dup == 0) {
                AssetImage rootRow = imageMapper.selectOne(new LambdaQueryWrapper<AssetImage>()
                        .eq(AssetImage::getAssetId, root.getId())
                        .eq(AssetImage::getImageUrl, url)
                        .orderByDesc(AssetImage::getCreatedAt)
                        .last("limit 1"));
                if (rootRow != null) {
                    imageMapper.update(null, new LambdaUpdateWrapper<AssetImage>()
                            .eq(AssetImage::getId, rootRow.getId())
                            .set(AssetImage::getAssetId, look.getId()));
                } else {
                    AssetImage img = new AssetImage();
                    img.setId(Secure.uuid());
                    img.setAssetId(look.getId());
                    img.setUserId(look.getUserId());
                    img.setImageUrl(url);
                    img.setReviewStatus("approved");
                    img.setModelCode("");
                    img.setPrompt("");
                    img.setSource("generate");
                    img.setCreatedAt(new Date());
                    imageMapper.insert(img);
                }
            }
            log.info("[v229] 封面向下同步到主造型 root={} age={} look={}", root.getId(), age.getId(), look.getId());
        } catch (Exception e) {
            /* 补图失败不能影响出图/审核主流程 */
            log.warn("[v229] 封面向下同步失败 root={} err={}", assetId, e.toString());
        }
    }

    /* ================= POST /assets/{id}/expand-description（[v68] 资产描述/AI 提示词扩写） ================= */

    /**
     * [v68] 把资产的描述（AI 提示词）交给 chat 模型扩写成更专业、详细的图像提示词。
     * 先扣积分（billing node=storyboard，1.2x 倍率，与分镜提示词扩写一致），失败自动退款；
     * 结果仅返回前端确认，不落库（由前端在 regenerate 时一并提交 description）。
     */
    public Dtos.PromptExpandResp expandDescription(LoginUser user, String assetId, Dtos.PromptExpandReq req) {
        Asset a = assetMapper.selectById(assetId);
        if (a == null) {
            throw ApiException.notFound("资产不存在");
        }
        if (!a.getUserId().equals(user.id())) {
            throw ApiException.forbidden("只能扩写本人资产");
        }

        /* 选择 chat 模型：请求指定优先（必须为 chat 类型），否则默认启用的 chat 模型 */
        String modelCode = req == null || req.model() == null ? "" : req.model().trim();
        ModelCatalog modelRow = null;
        if (!modelCode.isEmpty()) {
            /* [v73e] 请求里可能传图像模型 code（前端工作台默认带图像模型），必须过滤 model_type=chat；
               否则图像模型没有 chat 端点，invokeChat 必然失败（E2E 90s 无变化根因）。 */
            modelRow = catalogMapper.selectOne(new LambdaQueryWrapper<ModelCatalog>()
                    .eq(ModelCatalog::getModelCode, modelCode)
                    .eq(ModelCatalog::getModelType, "chat")
                    .eq(ModelCatalog::getStatus, "enabled")
                    .last("limit 1"));
            if (modelRow == null) {
                modelRow = catalogMapper.selectOne(new LambdaQueryWrapper<ModelCatalog>()
                        .eq(ModelCatalog::getModelType, "chat")
                        .eq(ModelCatalog::getStatus, "enabled")
                        .eq(ModelCatalog::getIsDefault, 1)
                        .last("limit 1"));
                if (modelRow == null) {
                    modelRow = catalogMapper.selectOne(new LambdaQueryWrapper<ModelCatalog>()
                            .eq(ModelCatalog::getModelType, "chat")
                            .eq(ModelCatalog::getStatus, "enabled")
                            .last("limit 1"));
                }
            }
        } else {
            modelRow = catalogMapper.selectOne(new LambdaQueryWrapper<ModelCatalog>()
                    .eq(ModelCatalog::getModelType, "chat")
                    .eq(ModelCatalog::getStatus, "enabled")
                    .eq(ModelCatalog::getIsDefault, 1)
                    .last("limit 1"));
            if (modelRow == null) {
                modelRow = catalogMapper.selectOne(new LambdaQueryWrapper<ModelCatalog>()
                        .eq(ModelCatalog::getModelType, "chat")
                        .eq(ModelCatalog::getStatus, "enabled")
                        .last("limit 1"));
            }
        }
        if (modelRow == null) {
            throw ApiException.badRequest("无可用文本模型，请先在模型配置中启用 chat 模型");
        }

        /* 计费：storyboard 节点（token 倍率 1.2x，与分镜脚本一致） */
        BillingConfig rule = billingConfigMapper.selectById("storyboard");
        double mul = rule == null || rule.getTokenMultiplier() == null ? 1.2 : rule.getTokenMultiplier().doubleValue();
        double t2c = rule == null || rule.getTokenToCredit() == null ? 0.001 : rule.getTokenToCredit().doubleValue();
        int estTokens = 800 + ThreadLocalRandom.current().nextInt(500);
        int cost = (int) Math.ceil(estTokens * mul * t2c);
        User fresh = userMapper.selectById(user.id());
        if (fresh == null || fresh.getCredits() == null || fresh.getCredits() < cost) {
            throw ApiException.badRequest("积分不足（需 " + cost + "），请先充值");
        }
        /* [v187][bugfix-扣费乐观锁] 原子扣费 + 回读（见上方单张生成处的说明）。 */
        int deducted = userMapper.update(null, new LambdaUpdateWrapper<User>()
                .setSql("credits = credits - " + cost)
                .eq(User::getId, user.id())
                .ge(User::getCredits, cost));
        if (deducted == 0) {
            throw ApiException.badRequest("积分不足（需 " + cost + "），请先充值");
        }
        User paid = userMapper.selectById(user.id());
        int newBalance = paid == null || paid.getCredits() == null ? 0 : paid.getCredits();

        String base = nz(a.getDescription());
        /* [v202] 图片左上角名称文字用**根角色名**（子资产名如「主造型」只是内部标识，不能画到图上）。 */
        String displayName = resolveRoleDisplayName(a);
        if (displayName.isBlank()) {
            displayName = nz(a.getName());
        }
        /* [v80] description 是旧版「提示词提取结果」模板残留（含「请在图像左上角/多视图/比例协调」等固定段落，
           或角色「族裔：…几头身：」骨架）时，不再作为「当前描述」喂给 LLM——
           否则上一轮的提取结果（可能含错误示例值，如"妈妈/Ma Ma"）会被原样带回，反复污染。 */
        if (isTemplateResidue(base)) {
            base = "";
        }
        if (base.isBlank()) {
            base = "「" + displayName + "」" + kindLabel(a.getKind());
        }
        /* [v79] 提示词提取：按资产类型取「提取输出格式模板」（purpose=expand）。
         * 模板即用户提供的标准示例（角色结构/场地九段式/道具八段式 + 名称文字说明），
         * 让 LLM 参照该格式组织输出；无启用模板则回退内置指令。 */
        String fmtNode = PromptTemplateService.kindToNode(a.getKind());
        /* [v135f] 英文名兜底指令：有英文名直接给，没有则要求 LLM 自己翻译，
           避免「第二行英文」位上被填成中文原名（用户实测反馈） */
        String enName = enNameFallback(a.getNameEn(), displayName);
        String enInstr = enName.isBlank()
                ? "\n- 资产名称文字的「第一行中文」「第二行英文」必须保留：第二行英文请把该名称翻译成标准英文（人名用拼音连写，如「林深」→「Lin Shen」；场景/道具用英文意译），**禁止把中文原名抄到第二行**"
                : "\n- 资产名称文字的「第一行中文」「第二行英文」必须保留，英文名用「" + enName + "」";
        String fmtTpl = promptTemplateService.renderExpand(fmtNode,
                new PromptTemplateService.Vars(kindLabel(a.getKind()), displayName, enName,
                        base, ""));
        String prompt;
        if (fmtTpl != null && !fmtTpl.isBlank()) {
            prompt = "你是资深 AI 图像提示词专家。请把以下资产信息扩写成一条专业、详细的图像生成提示词"
                    + "（中文），用于 AI 图像模型。要求："
                    + "\n- 严格按照下面的「输出格式模板」输出：**把模板中的每一个字段都填上该资产的实际特征值**（模板是固定骨架，字段名与顺序一个都不能少、不能改，值按资产信息生成）"
                    + enInstr
                    + "\n- 只输出扩写后的提示词本身，禁止解释、禁止 markdown 代码块、禁止引号包裹整段"
                    + "\n\n资产类型：" + kindLabel(a.getKind()) + "\n"
                    + "资产名称：" + displayName + "\n"
                    + "当前描述（可参考或完全重写）：" + base
                    + "\n\n输出格式模板（字段值请全部填写）：\n" + fmtTpl;
        } else {
            prompt = "你是资深 AI 图像提示词专家。请把以下资产信息扩写成一条专业、详细的图像生成提示词"
                    + "（中文，120 字以内），用于 AI 图像模型。要求："
                    + "\n- 强化主体特征、外观细节，补充风格、光影、色调、构图、氛围"
                    + "\n- 明确该资产所属类型（人物/场地/道具）与用途（短剧/漫剧画面元素）"
                    + "\n- 只输出扩写后的提示词本身，禁止解释、禁止 markdown 代码块、禁止引号包裹"
                    + "\n\n资产类型：" + kindLabel(a.getKind()) + "\n"
                    + "资产名称：" + displayName + "\n"
                    + "当前描述（可参考或完全重写）：" + base;
        }

        ModelGatewayService.ChatResult res = gateway.invokeChat(modelRow, prompt, user.id(), "提示词扩写", null);
        String providerName = res.provider() == null || res.provider().getName() == null
                ? (modelRow.getModelName() == null || modelRow.getModelName().isBlank() ? modelRow.getModelCode() : modelRow.getModelName())
                : res.provider().getName();
        int tokens = res.totalTokens() == null || res.totalTokens() <= 0 ? estTokens : res.totalTokens();

        if (!res.ok()) {
            /* 失败：恢复预扣积分 */
            /* [v187][bugfix-问题2-同族加固] 原子自增退还，勿用旧快照整值写回（并发下会抹掉别人的扣费）。 */
            userMapper.update(null, new LambdaUpdateWrapper<User>()
                    .setSql("credits = credits + " + cost)
                    .eq(User::getId, user.id()));
            insertApiLog(user.id(), "storyboard", "提示词扩写", providerName,
                    modelRow.getModelCode(), "failed", res.latencyMs(), 0, BigDecimal.ZERO, 0,
                    cut(res.reason() == null ? "LLM 调用失败" : res.reason(), 200));
            throw new ApiException(400, "提示词扩写失败：" + cut(res.reason() == null ? "LLM 调用失败" : res.reason(), 200));
        }
        if (res.simulated()) {
            /* 演示渠道：不真实调用，退还积分 */
            /* [v187][bugfix-问题2-同族加固] 原子自增退还（原为旧快照整值写回）。 */
            userMapper.update(null, new LambdaUpdateWrapper<User>()
                    .setSql("credits = credits + " + cost)
                    .eq(User::getId, user.id()));
            insertApiLog(user.id(), "storyboard", "提示词扩写", providerName,
                    modelRow.getModelCode(), "success", res.latencyMs(), 0, BigDecimal.ZERO, 0, "simulated");
            return new Dtos.PromptExpandResp(true, base, 0, 0, fresh.getCredits(), providerName, true,
                    "当前模型为演示渠道，未真实扩写，已使用原提示词");
        }

        String expanded = res.content() == null ? "" : res.content().trim();
        /* 去掉可能的包裹引号/markdown */
        expanded = expanded.replaceAll("^[\\s\\n]*```[a-zA-Z]*\\n?", "").replaceAll("\\n?```[\\s\\n]*$", "");
        expanded = expanded.replaceAll("^[\"“'']+|[\"”'']+$", "");
        if (expanded.isEmpty()) {
            expanded = base;
        }
        addTx(user.id(), "consume", cost, newBalance, a.getProjectId() == null ? "-" : a.getProjectId(),
                "提示词扩写", modelRow.getModelCode() + " " + nz(a.getName()), tokens, "success", new Date());
        insertApiLog(user.id(), "storyboard", "提示词扩写", providerName,
                modelRow.getModelCode(), "success", res.latencyMs(), tokens,
                BigDecimal.valueOf(cost), 0, null);
        bumpTenantQuota(user.id(), cost);
        return new Dtos.PromptExpandResp(true, expanded, cost, tokens, newBalance, providerName, false, null);
    }

    /** [v68] 资产类型中文标签（prompt 组装用）
     *  [v80] 兼容中文 kind（人物/场地/道具 直接命中，避免「人物」被误判成「道具」） */
    private static String kindLabel(String kind) {
        if (kind == null || kind.isBlank()) {
            return "道具";
        }
        return switch (kind) {
            case "character", "人物" -> "人物";
            case "location", "场地" -> "场地";
            default -> "道具";
        };
    }

    /** [v135f] 资产英文名兜底：显式值优先，空则返回空字符串（不再用中文名填英文位，避免模板第二行显示中文） */
    private static String enNameFallback(String nameEn, String name) {
        if (nameEn != null && !nameEn.isBlank()) {
            return nameEn.trim();
        }
        // [v135f] 不再回退中文 name——没有英文名就留空，由模板自行处理
        return "";
    }

    /** [v202] 🔴 图片上的「名称文字」必须用**根角色名**，不能用子资产自身名。
     *
     *  <p>背景：角色 → 年龄 → 造型 三级树里，造型子资产的名字是「主造型」「青色」这类**内部标识**，
     *  而图像提示词模板要求把 {name} 画到图片左上角。此前直接把子资产名填进去 →
     *  同一角色（狐耳少女）的每个造型图上都写着「主造型」，用户明确否掉：
     *  「它这个功能的设定是这个角色这个年龄下，有多个造型，角色名称还是同一个名称叫狐耳少女啊」。
     *
     *  <p>这里沿 {@code roleId} 链向上找到**根角色**（roleId 为空的那层），返回它的名字。
     *  根角色自身调用时原样返回自己（行为不变）。别名以 5 层为上限防环。
     *
     *  @return 根角色名（trim 后）；入参为空或链上查不到时返回空串，由调用方兜底
     */
    public String resolveRoleDisplayName(Asset a) {
        if (a == null) {
            return "";
        }
        Asset cur = a;
        int guard = 0;
        while (cur.getRoleId() != null && !cur.getRoleId().isBlank() && guard++ < 5) {
            Asset parent = assetMapper.selectById(cur.getRoleId());
            if (parent == null) {
                break;
            }
            cur = parent;
        }
        return cur.getName() == null ? "" : cur.getName().trim();
    }

    /** [v202] 按 id 起点解析根角色名（新建资产时自身尚未落库，用父级 roleId 作起点） */
    public String resolveRoleDisplayNameById(String assetId) {
        if (assetId == null || assetId.isBlank()) {
            return "";
        }
        return resolveRoleDisplayName(assetMapper.selectById(assetId));
    }

    /** [v80] 判断描述是否为「提示词提取模板」的残留结果（旧版写回 description 的污染）。
     *  命中任一固定段落标记即视为模板残留——这些是模板自带的格式骨架/示例说明，不是用户真实描述。
     *  [v80f] 提升为 public，供 AssetService.withVisualStyle 复用。 */
    public static boolean isTemplateResidue(String desc) {
        if (desc == null || desc.isBlank()) {
            return false;
        }
        String s = desc;
        if (s.contains("请在图像左上角") || s.contains("两行角色名称文字")
                || s.contains("中文字号较大") || s.contains("多视图") || s.contains("比例协调")
                || s.contains("纯白背景，无阴影无杂物") || s.contains("正面全身站姿")) {
            return true;
        }
        /* 角色骨架段落群：族裔/五官外形/表情/发型/穿着/身材/几头身 同时出现 ≥4 个字段名 = 模板输出 */
        int marks = 0;
        String[] skeleton = {"族裔", "五官外形", "表情:", "发型:", "穿着:", "身材:", "几头身"};
        for (String m : skeleton) {
            if (s.contains(m)) {
                marks++;
            }
        }
        if (marks >= 4) {
            return true;
        }
        /* 场地/道具骨架：shot/framing 九段式或 negatives 提示 */
        if (s.contains("shot:") && s.contains("negatives")) {
            return true;
        }
        return false;
    }

    /* ================= 工具 ================= */

    private void updateTaskProgress(String taskId, int done, int failed, int creditsTotal, boolean keepRunning) {
        Date now = new Date();
        taskMapper.update(null, new LambdaUpdateWrapper<AssetGenerationTask>()
                .set(AssetGenerationTask::getDone, done)
                .set(AssetGenerationTask::getFailed, failed)
                .set(AssetGenerationTask::getCreditsTotal, creditsTotal)
                .set(AssetGenerationTask::getUpdatedAt, now)
                .eq(AssetGenerationTask::getId, taskId));
    }

    /** [v228] 单张图的积分成本（供 AssetService 在响应里回给前端「这次反推花了多少」） */
    public int imageCreditCost() {
        return imageCost();
    }

    private int imageCost() {
        BillingConfig rule = billingConfigMapper.selectById("image");
        double mul = rule == null || rule.getTokenMultiplier() == null ? 2 : rule.getTokenMultiplier().doubleValue();
        double t2c = rule == null || rule.getTokenToCredit() == null ? 0.001 : rule.getTokenToCredit().doubleValue();
        return Math.max(1, (int) Math.round(mul * t2c * IMG_EST_TOKENS));
    }

    /** 失败退款：恢复积分 + refund 流水。
     *
     * <p>[v187][bugfix-问题2-同族加固] 🔴 本方法**永不抛异常**（两段各自兜，见下）。
     * 为什么必须这样：它的调用点里有**循环** —— {@link #settleOpenItems}（收口一批未终结明细）、
     * {@link #advance} 里的僵死明细清理（{@link #STUCK_ITEM_MS}）—— 退款一旦在这里抛出，
     * 循环**当场中断**，后面那些明细**一条都不会被收口**，于是又变回
     * 「明细永久 running + 钱已扣未退 + 任务永不收敛」，正是本轮用户报的那个 bug 的另一个入口。
     * 收口段的既定口径：**宁可只有钱没退（有 error 日志留痕、可人工补），也不能让状态机挂住。**
     */
    /**
     * [v309] 把「单张图的成本」退回去，供**生成成功后转存失败**的调用方使用。
     *
     * <p>为什么要暴露这个口子：{@code generateReverseLookImage} 成功返回时钱已经扣了，
     * 调用方拿到图还要自己转存（写本站存储）。转存失败发生在该方法之外，
     * 它内部的退款分支压根不会执行 —— 不退就是「钱扣了、图没到手」。
     *
     * <p>🔴 只在 {@code simulated=false} 时调用：演示渠道 {@code runImageGen} 内部已退过款，
     * 再退一遍等于白送钱。
     */
    public void refundImageCost(String userId, String projectId, String modelCode, String nodeName) {
        refund(userId, projectId, modelCode, imageCost(), nodeName);
    }

    private void refund(String userId, String projectId, String modelName, int cost, String nodeName) {
        /* [v162e] 🔴 退款同样不能「读旧值再写回」。原写法：
               int balance = cur.getCredits() + cost;  update().set(credits, balance).eq(id);
           看似无条件更新没问题，但**并发下会丢失退款**：多个 refund 同时读到同一个旧值 V，
           各自写 V+cost —— 后写的覆盖前写的 → **少退用户的钱**。
           （触发场景：同一轮的 N 张图同时失败，例如上游批量 429。）
           对照 `generateOneImage` 的扣费：那里是「按值比较」→ 丢单；这里是「读旧值写回」→ 丢退款。
           两者根因相同：**运算必须下沉到 SQL，交给 InnoDB 行锁**。
           ⚠️ `balance_after` 同样回读，不要用 `cur.getCredits() + cost` 这个已过时的快照。 */
        int balance;
        try {
            userMapper.update(null, new LambdaUpdateWrapper<User>()
                    .setSql("credits = credits + " + cost)
                    .eq(User::getId, userId));
            User after = userMapper.selectById(userId);
            balance = after == null || after.getCredits() == null ? cost : after.getCredits();
        } catch (Exception ex) {
            /* 余额都没回补 → **绝不能**继续写流水，否则会变成「有退款流水但钱没到账」的双重错误。
               这里只留痕，异常不上抛（上抛会打断调用方的收口循环）。 */
            log.error("[v187] 🔴 退款**未回补积分**，需人工核对 user={} cost={} node={} err={}",
                    userId, cost, nodeName, ex.toString());
            return;
        }
        /* [v134] 退款独立 type=refund：此前误用 recharge，导致前端「累计充值」把退款算进去虚高，
           且明细行按二元判断（recharge ? 充值 : 消耗）把退款渲染成「消耗 -xxx」符号相反 */
        try {
            addTx(userId, "refund", cost, balance, projectId == null ? "-" : projectId, nodeName,
                    modelName == null ? "" : modelName, 0, "success", null);
        } catch (Exception ex) {
            /* 钱已经回到用户账上，只是流水没落 → 账目对不齐，同样只留痕不上抛。 */
            log.error("[v187] 🔴 积分已回补但**退款流水写入失败**，需人工补流水 user={} cost={} node={} err={}",
                    userId, cost, nodeName, ex.toString());
        }
    }

    private void addTx(String userId, String type, int credits, int balance, String projectId,
                       String nodeName, String modelName, int tokens, String status, Date createdAt) {
        PointsTransaction tx = new PointsTransaction();
        tx.setId(Secure.uuid());
        tx.setUserId(userId);
        tx.setType(type);
        tx.setCredits(BigDecimal.valueOf(credits));
        tx.setProjectId(projectId == null ? "-" : projectId);
        tx.setNodeName(nodeName == null ? "-" : nodeName);
        tx.setModelName(modelName == null ? "-" : modelName);
        tx.setTokens(tokens);
        tx.setBalanceAfter(BigDecimal.valueOf(balance));
        tx.setStatus(status);
        tx.setCreatedAt(createdAt == null ? new Date() : createdAt);
        txMapper.insert(tx);
    }

    private void bumpTenantQuota(String userId, int delta) {
        User u = userMapper.selectById(userId);
        if (u == null || u.getTenantId() == null) {
            return;
        }
        Tenant t = tenantMapper.selectById(u.getTenantId());
        if (t != null && t.getUsedQuota() != null) {
            tenantMapper.update(null, new LambdaUpdateWrapper<Tenant>()
                    .set(Tenant::getUsedQuota, t.getUsedQuota() + delta)
                    .eq(Tenant::getId, t.getId()));
        }
    }

    private void insertApiLog(String userId, String nodeId, String nodeName, String providerName,
                              String modelName, String status, int duration, int tokens,
                              BigDecimal credits, int retryCount, String error) {
        ApiCallLog l = new ApiCallLog();
        l.setId(Secure.uuid());
        l.setUserId(userId);
        l.setNodeId(nodeId);
        l.setNodeName(nodeName);
        l.setProviderName(providerName == null || providerName.isBlank() ? "-" : providerName);
        l.setModelName(modelName == null || modelName.isBlank() ? "-" : modelName);
        l.setStatus(status);
        l.setDuration(duration);
        l.setTokens(tokens);
        l.setCredits(credits);
        l.setRetryCount(retryCount);
        l.setError(error);
        l.setCreatedAt(new Date());
        apiCallLogMapper.insert(l);
    }

    /** 图片转存本地 Storage：URL/dataURL/裸 base64 -> assets/{assetId}_{taskId前12}.png；失败回退原 URL */
    String persistImageLocal(String assetId, String taskId, String source) {
        try {
            if (source == null || source.isEmpty()) {
                return source;
            }
            byte[] buf = null;
            String contentType = "image/png";
            if (source.startsWith("data:image/") && source.contains(";base64,")) {
                String[] parts = source.split(",", 2);
                java.util.regex.Matcher m = DATA_URL.matcher(parts[0] + ",");
                if (m.find()) {
                    contentType = "image/" + m.group(1);
                }
                buf = Base64.getDecoder().decode(parts[1]);
            } else if (source.startsWith("http://") || source.startsWith("https://")) {
                if (source.contains("/files/")) {
                    return source; // 已是本服务地址，幂等
                }
                buf = downloadBytes(source);
                if (buf == null || buf.length == 0) {
                    throw new IllegalStateException("下载内容为空");
                }
            } else if (source.length() > 40 && B64_LIKE.matcher(source).matches()) {
                // 部分图像模型返回无前缀裸 base64（如 gpt-image-2，典型长度数百）；纯 base64 字符集判定
                String trimmed = source.replaceAll("\\s", "");
                contentType = trimmed.startsWith("iVBORw0KGgo") ? "image/png" : "image/jpeg";
                // 部分供应商 b64 非 4 对齐（缺末尾 '='）会导致 Base64 解码抛错 -> 补位容错
                int rem = trimmed.length() % 4;
                if (rem != 0) {
                    trimmed = trimmed + "=".repeat(4 - rem);
                }
                buf = Base64.getDecoder().decode(trimmed);
            } else {
                return source; // 非标准地址直接透传
            }
            if (buf.length > MAX_IMG_BYTES) {
                throw new IllegalStateException("图片超过 20MB 限制");
            }
            String path = "assets/" + assetId + "_" + taskId.replaceAll("[^a-zA-Z0-9]", "").substring(0,
                    Math.min(12, taskId.replaceAll("[^a-zA-Z0-9]", "").length())) + ".png";
            return storage.put(path, buf, contentType);
        } catch (Exception e) {
            logThirdPartyPersist(assetId, source, e.getMessage());
            return source;
        }
    }

    private byte[] downloadBytes(String url) {
        try {
            HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(600))
                    .GET().build();
            HttpResponse<byte[]> res = http.send(req, HttpResponse.BodyHandlers.ofByteArray());
            if (res.statusCode() < 200 || res.statusCode() >= 300) {
                throw new IllegalStateException("下载失败 HTTP " + res.statusCode());
            }
            return res.body();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private void logThirdPartyPersist(String assetId, String source, String error) {
        try {
            ThirdPartyCallLog l = new ThirdPartyCallLog();
            l.setId(Secure.uuid());
            l.setNodeName("图片转存");
            l.setProviderName("supabase-storage");
            l.setModelCode("");
            l.setUpstreamModel("");
            l.setEndpoint("assets/assets/" + assetId);
            l.setMethod("PUT");
            l.setRequestParams("{\"source\":\"" + (source == null ? "" : source.substring(0, Math.min(80, source.length()))) + "\"}");
            l.setStatusCode(0);
            l.setError("转存失败回退原URL: " + (error == null ? "" : error));
            l.setDurationMs(0);
            l.setCreatedAt(new Date());
            thirdPartyLogMapper.insert(l);
        } catch (Exception ignored) {
            // 日志失败不影响主流程
        }
    }

    /* ================= v135e: LLM 剧本感知提示词提取 ================= */

    /**
     * 调用 LLM 通读剧本内容，为每个角色/场景/道具生成中文图像提示词（50-100 字），
     * 取代"名称本身"的简陋兜底，使生成图片贴合剧情。
     * LLM 调用失败（无可用模型/网络错误/积分不足）时静默回退，不影响主流程。
     */
    private void enrichPrompts(LoginUser user, String projectId, List<Dtos.CandidateDto> jobs) {
        if (jobs.isEmpty()) return;
        // 读取剧本内容（上限 4000 字喂给 LLM）
        List<Episode> eps = episodeMapper.selectList(new LambdaQueryWrapper<Episode>()
                .eq(Episode::getProjectId, projectId).orderByAsc(Episode::getEpisodeNo));
        if (eps.isEmpty()) return;
        List<String> epIds = eps.stream().map(Episode::getId).collect(Collectors.toList());
        List<Scene> scenes = sceneMapper.selectList(new LambdaQueryWrapper<Scene>()
                .in(Scene::getEpisodeId, epIds).orderByAsc(Scene::getSceneNo));
        StringBuilder scriptBuf = new StringBuilder();
        for (Scene sc : scenes) {
            if (sc.getContent() != null && !sc.getContent().isBlank()) {
                scriptBuf.append(sc.getContent()).append("\n");
            }
        }
        String scriptText = scriptBuf.toString().trim();
        if (scriptText.isEmpty()) return;
        if (scriptText.length() > 4000) {
            scriptText = scriptText.substring(0, 4000);
        }

        /* [v174-需求8] 🔴 让提示词「框得住」：此前只把整幕 content 截 4000 字喂给 LLM，
           项目自身的剧本设定（题材/背景/世界观）与所选画面风格**完全没有参与**，
           也没有告诉模型「这个资产出现在哪一幕、那一幕是什么情境」——
           于是模型只能照名字猜，出来的形象/环境跟剧本对不上（用户报的「效果不符合剧本设定」）。
           现补三块上下文：
             ① 【剧本设定】项目名/题材/一句话简介/世界观背景 → 定时代、地域、身份基调；
             ② 【画面风格】项目所选视觉风格定义 → 定影像质感（与出图时追加的风格后缀同源）；
             ③ 【出场片段】把每个候选资产定位到它出现的那几幕，给出该幕标题/日夜内外/概要，
                让「张三」在剧本里是面馆老板而不是一个通用青年。 */
        Project proj = projectMapper.selectById(projectId);
        String projectContext = buildProjectContext(proj);
        String styleContext = visualStyleService.definitionForProject(user.id(), projectId);
        Map<String, String> sceneCtxByName = buildSceneContextByCandidate(eps, scenes, jobs);

        // 候选分组
        List<String> chars = new ArrayList<>(), locs = new ArrayList<>(), props = new ArrayList<>();
        for (Dtos.CandidateDto j : jobs) {
            if ("人物".equals(j.kind())) chars.add(j.name());
            else if ("场地".equals(j.kind())) locs.add(j.name());
            else props.add(j.name());
        }

        // 找可用的 chat 模型
        ModelCatalog modelRow = catalogMapper.selectOne(new LambdaQueryWrapper<ModelCatalog>()
                .eq(ModelCatalog::getModelType, "chat")
                .eq(ModelCatalog::getStatus, "enabled")
                .eq(ModelCatalog::getIsDefault, 1).last("limit 1"));
        if (modelRow == null) {
            modelRow = catalogMapper.selectOne(new LambdaQueryWrapper<ModelCatalog>()
                    .eq(ModelCatalog::getModelType, "chat")
                    .eq(ModelCatalog::getStatus, "enabled").last("limit 1"));
        }
        if (modelRow == null) return; // 无可用文本模型

        /* ================= [v172] 后台模板接入：先按 kind 取「提示词提取模板」(purpose=expand) =================
         * 🔴 用户 2026-10-14 报障：「导入剧本自动生成角色资产的为什么还是没有提示词提取这一步，
         * 我看内容，并没有给我加上后台的提示词模板的约束」。
         * 根因：本方法（自动生成链路的富化入口）此前拼的是**整段硬编码 prompt**
         * （实测 third_party_call_logs 里该调用的 request_params 就是「你是AI图像提示词专家…」那段），
         * 而项目里的「角色/场地/道具提示词提取模板」只在**手动**入口
         * {@link #expandDescription} 被 {@code renderExpand()} 读到 → 后台模板在自动链路上形同虚设。
         * 现改为：三类资产各取自己的 expand 模板，作为**输出格式骨架**塞进同一次批量调用
         * （每个资产的模板已自带 {name}/{enName} 替换与「纯环境空镜/道具单独展示」约束，
         * 比原先那段笼统的「重要约束」更精确）。
         * ⚠️ 保持「一次调用批量产出」不变 —— 逐资产单独调用会把富化耗时放大 N 倍，而富化窗口
         * （ENRICH_WINDOW_MS / 内存闸门 {@link #enriching}）是抢在出图之前的，耗时放大等于
         * 变相把「名称兜底出图」的概率拉高（v170 踩过同一个坑）。 */
        String charTpl = renderExtractTemplate("人物", "角色提示词提取模板");
        String locTpl = renderExtractTemplate("场地", "场地提示词提取模板");
        String propTpl = renderExtractTemplate("道具", "道具提示词提取模板");

        // 组装 LLM prompt
        StringBuilder prompt = new StringBuilder();
        prompt.append("你是AI图像提示词专家。根据以下剧本内容，为每个角色、场景、道具生成中文图像提示词。\n");
        /* [v174-需求8] 统一硬约束：提示词必须落在「剧本设定 + 该资产出场语境」里，不能给通用形象 */
        prompt.append("硬性要求：每条提示词中的人物年龄/身份/职业/服饰、场景的时代与地域、"
                + "道具的形制材质，都必须与下方【剧本设定】及该资产的【出场片段】一致 —— "
                + "宁可写得朴素，也不要给出与剧本世界观无关的通用形象。\n");
        if (!chars.isEmpty() && !locTpl.isBlank() && !propTpl.isBlank() && !charTpl.isBlank()) {
            /* 三类都有后台模板：模板本身就是「该类型必须逐字段填满」的格式说明，
               不再叠加「50-100字」的长度要求（与模板的字段骨架冲突：角色骨架光字段名就 9 行）。 */
            prompt.append("要求：严格按照下方每类资产的「输出格式模板」组织内容，"
                    + "**把模板里每一个字段都填上该资产在剧本中的实际特征值**（字段名与顺序一个都不能少、不能改），贴合剧情。"
                    + "只输出JSON，禁止解释。\n\n");
        } else {
            prompt.append("要求：50-100字，描述外观/环境/氛围/风格，贴合剧情。只输出JSON，禁止解释。\n");
            /* [v135f] 场地=纯环境空镜、道具=单独展示，均不得出现人物（用户实测反馈：
               生成的场地/道具资产图里混进了人物等杂物）。角色才允许出现人的形象。
               ⚠️ 该约束**只在对应类型缺后台模板时**才需要手写——有模板时模板里已带同义约束
               （场地模板含「负面元素(禁止出现)：people, human…「无人」是硬性要求」），重复叠加是冗余。 */
            if (locTpl.isBlank() || propTpl.isBlank()) {
                prompt.append("重要约束：**场景（场地）的提示词必须是纯环境空镜描述，不得包含任何人物、人形、人群、背影、剪影**；"
                        + "**道具的提示词必须是道具单独展示，不得包含任何人物、人形、手部、人群**。只有角色才描述人的形象。\n\n");
            }
        }
        /* [v174-需求9] 到此为止拼出来的都还是**指令文案**（角色设定 / 硬性要求 / 输出要求），
           这部分可由后台 node=asset_extract 模板整体覆盖（没有启用模板时保持内置文案，行为不变）。
           ⚠️ 下方的数据段（剧本设定 / 画面风格 / 剧本正文 / 待生成清单 / 出场片段 / 输出格式模板）
               **始终由代码注入，不放进模板** —— 否则需求8 的上下文注入会被模板抹掉。 */
        String instructionOverride = promptTemplateService.renderCustom(PromptTemplateService.NODE_ASSET_EXTRACT,
                Map.of("characters", String.join("、", chars),
                        "scenes", String.join("、", locs),
                        "props", String.join("、", props)));
        if (instructionOverride != null && !instructionOverride.isBlank()) {
            prompt.setLength(0);
            prompt.append(instructionOverride);
        }

        /* [v174-需求8] 先给「剧本设定」与「画面风格」，再给剧本正文与待生成清单 */
        if (!projectContext.isBlank()) {
            prompt.append("【剧本设定】\n").append(projectContext).append("\n\n");
        }
        if (styleContext != null && !styleContext.isBlank()) {
            prompt.append("【画面风格】（所有提示词的视觉质感统一按此风格描述）\n")
                    .append(styleContext).append("\n\n");
        }
        prompt.append("【剧本内容】\n").append(scriptText).append("\n\n");
        prompt.append("【待生成】\n");
        if (!chars.isEmpty()) prompt.append("角色：").append(String.join("、", chars)).append("\n");
        if (!locs.isEmpty()) prompt.append("场景：").append(String.join("、", locs)).append("\n");
        if (!props.isEmpty()) prompt.append("道具：").append(String.join("、", props)).append("\n");
        /* [v174-需求8] 每个资产的「出场片段」：把它锚到具体幕，模型才知道该资产的真实形态与所处环境 */
        if (!sceneCtxByName.isEmpty()) {
            prompt.append("\n【各资产在剧本中的出场片段】（据此把握其具体形象/环境，不要写成通用形象）\n");
            for (Map.Entry<String, String> en : sceneCtxByName.entrySet()) {
                prompt.append(en.getKey()).append("：\n").append(en.getValue()).append("\n");
            }
        }
        /* 后台模板段：按类型给出「输出格式模板」骨架（模板自带的角色名称文字说明已转成
           「不要输出名称文字」的指令——该说明属于出图阶段，提取阶段输出它会被原样写进 desc_hint）。 */
        if (!chars.isEmpty() && !charTpl.isBlank()) {
            prompt.append("\n【角色提示词输出格式模板】\n").append(charTpl).append("\n");
        }
        if (!locs.isEmpty() && !locTpl.isBlank()) {
            prompt.append("\n【场地提示词输出格式模板】\n").append(locTpl).append("\n");
        }
        if (!props.isEmpty() && !propTpl.isBlank()) {
            prompt.append("\n【道具提示词输出格式模板】\n").append(propTpl).append("\n");
        }
        /* JSON 格式说明：角色/场地/道具三组**恒定都给**（不做 isEmpty 省略）。
           原因：LLM 输出的是三组关键字 JSON，缺哪组就可能在别处多写；恒定给格式最稳，
           且下游解析对「空组」本就安全（group.get(name) 返回 null 即跳过）。 */
        prompt.append("\nJSON格式：{\"角色\":{\"角色名\":\"提示词\"},\"场景\":{\"场景名\":\"提示词\"},\"道具\":{\"道具名\":\"提示词\"}}");

        /* [v172] 模型选择也做「不依赖 SQL 返回顺序」的兜底（同 v168 教训：本环境两条 chat 模型
           都可能标 is_default=1，`limit 1` 取哪条由 MySQL 决定）→ 先显式排序，再取首条。 */
        List<ModelCatalog> chatModels = catalogMapper.selectList(new LambdaQueryWrapper<ModelCatalog>()
                .eq(ModelCatalog::getModelType, "chat")
                .eq(ModelCatalog::getStatus, "enabled"));
        if (!chatModels.isEmpty()) {
            chatModels.sort(java.util.Comparator
                    .comparingInt((ModelCatalog m) -> m.getIsDefault() != null && m.getIsDefault() == 1 ? 0 : 1)
                    .thenComparing(m -> m.getModelCode() == null ? "" : m.getModelCode()));
            modelRow = chatModels.get(0);
        }
        if (modelRow == null) return; // 无可用文本模型

        try {
            ModelGatewayService.ChatResult res = gateway.invokeChat(
                    modelRow, prompt.toString(), user.id(), "资产提示词提取", null);
            if (!res.ok() || res.simulated()) {
                log.warn("[v135e] LLM 提示词提取失败/演示，回退名称 ok={} sim={}", res.ok(), res.simulated());
                return;
            }
            String body = res.content() == null ? "" : res.content().trim();
            // 清洗可能的包裹符号
            body = body.replaceAll("^[\\s\\n]*```[a-zA-Z]*\\n?", "")
                       .replaceAll("\\n?```[\\s\\n]*$", "").trim();
            JsonNode root = new ObjectMapper().readTree(body);

            /* [v172] 名称容忍度提高：LLM 可能给名字加了书名号/引号/空格（如「李云龙」vs 李云龙），
               原先精确匹配会静默丢结果（用户看到的就是「资产用名称兜底出图」）。
               现按「键归一化」查找，仍找不到才退回精确匹配。 */
            Map<String, JsonNode> charMap = indexJsonGroup(root.get("角色"));
            Map<String, JsonNode> locMap = indexJsonGroup(root.get("场景"));
            Map<String, JsonNode> propMap = indexJsonGroup(root.get("道具"));

            for (int i = 0; i < jobs.size(); i++) {
                Dtos.CandidateDto j = jobs.get(i);
                /* [v172] 只认「人物/场地」两个精确值，其余一律当道具 —— 与 querySideKind() /
                   extractCandidates 的分组口径严格一致（原先此处只按「人物」「场地」判，
                   其余归道具，本身正确；这里显式写出以免后人改动时走偏）。 */
                Map<String, JsonNode> group = "人物".equals(j.kind()) ? charMap
                        : "场地".equals(j.kind()) ? locMap : propMap;
                JsonNode v = group.get(normalizeKey(j.name()));
                if (v != null) {
                    /* [v173-需求3] 🔴 这是「提示词提取约束没生效」的真凶。
                       实测现场（任务 113a4899，项目「测试项目123」）：
                         LLM 调用成功（200，耗时 124.7s，29201 字符），但 50 条明细的 desc_hint
                         **全部等于资产名**（is_name_only=1），没有任何一条拿到提示词。
                       根因：后台「角色/场地/道具提示词提取模板」把输出格式定义成**逐字段骨架**，
                       于是 LLM 严格照办、返回的是**嵌套对象**：
                         {"角色":{"林测":{"族裔":"东亚汉族","性别":"男","年龄":"26岁",...}}}
                       而此处原先写的是 `v.isTextual()` —— 对象节点一律为 false → 被静默丢弃
                       → 索引里全是空 → 50 条全部保持名称兜底。
                       也就是说：**模板越规范，这里越是全军覆没**（旧的整段硬编码 prompt 让 LLM 吐字符串，
                       所以 v172 之前偶尔能成功；v172 接入模板骨架后反而 100% 失效）。
                       现改为对「字符串 / 对象 / 数组」三类都做扁平化，把对象按「字段：值」逐行展开，
                       正是出图模板 {content} 想要的形态。 */
                    String flat = flattenPromptNode(v);
                    if (!flat.isBlank()) {
                        /* [v172] 提取阶段必须剔除模板自带的说明文字（图像左上角名称文字、多视图/比例/
                           【画面约束】等）—— 它们是**出图阶段**由 generate 模板加的，若被写进 desc_hint
                           会在出图时重复叠加，且 isTemplateResidue() 会把整条判为「模板残留」→
                           用户在手动扩写里拿不到真实描述。见 stripExtractResidue() 注释。 */
                        String val = stripExtractResidue(flat);
                        if (!val.isBlank()) {
                            jobs.set(i, new Dtos.CandidateDto(j.kind(), j.name(), val, false));
                        }
                    }
                }
            }
        } catch (Exception e) {
            log.warn("[v135e] LLM 提示词提取异常，回退名称 err={}", e.toString());
        }
    }

    /**
     * [v174-需求8] 把项目「剧本设定」拼成一段上下文，供提示词提取约束人物的时代/地域/身份。
     * <p>为什么必须给：此前只喂幕的 content，项目自己的 logline / background（剧本世界观）
     * 从未参与 —— 这正是「生成的资产不符合剧本设定和剧本背景」的直接成因。
     */
    private String buildProjectContext(Project proj) {
        if (proj == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        if (!nz(proj.getName()).isBlank()) {
            sb.append("项目名称：").append(proj.getName()).append("\n");
        }
        if (!nz(proj.getType()).isBlank()) {
            sb.append("题材类型：").append(proj.getType()).append("\n");
        }
        if (!nz(proj.getLogline()).isBlank()) {
            sb.append("一句话简介：").append(cut(proj.getLogline(), 300)).append("\n");
        }
        if (!nz(proj.getBackground()).isBlank()) {
            sb.append("世界观/背景：").append(cut(proj.getBackground(), 800)).append("\n");
        }
        return sb.toString().trim();
    }

    /**
     * [v174-需求8] 为每个候选资产定位它「出现在哪几幕」，拼出该幕的上下文。
     * <p>判据用**子串包含**（幕的 characters/props/title/content 任一含资产名即算命中），
     * 不做严格 JSON 解析：历史数据里 characters/props 的写法并不统一（数组/逗号串/空串都有），
     * 子串匹配更稳且不会漏 —— 宁可多带一点上下文，也不要空手让模型瞎猜。
     * <p>每个资产最多取 {@code MAX_CTX_PER_ASSET} 幕，单幕概要截断，控制 prompt 体积
     * （富化耗时直接影响「富化窗口 vs 出图抢跑」，见 {@link #enriching}）。
     */
    private Map<String, String> buildSceneContextByCandidate(List<Episode> eps, List<Scene> scenes,
                                                            List<Dtos.CandidateDto> jobs) {
        Map<String, String> out = new LinkedHashMap<>();
        if (scenes.isEmpty() || jobs.isEmpty()) {
            return out;
        }
        final int maxCtxPerAsset = 2;
        final int maxCtxChars = 2200;
        int totalChars = 0;
        Map<String, Integer> epNoById = new LinkedHashMap<>();
        for (Episode e : eps) {
            epNoById.put(e.getId(), e.getEpisodeNo());
        }
        for (Dtos.CandidateDto j : jobs) {
            String nm = nz(j.name()).trim();
            if (nm.isEmpty() || out.containsKey(nm) || totalChars >= maxCtxChars) {
                continue;
            }
            StringBuilder sb = new StringBuilder();
            int hit = 0;
            for (Scene sc : scenes) {
                if (hit >= maxCtxPerAsset) {
                    break;
                }
                String hay = nz(sc.getCharacters()) + "|" + nz(sc.getProps()) + "|"
                        + nz(sc.getTitle()) + "|" + nz(sc.getContent());
                if (!hay.contains(nm)) {
                    continue;
                }
                Integer epNo = epNoById.get(sc.getEpisodeId());
                String brief = !nz(sc.getSummary()).isBlank() ? sc.getSummary() : sc.getContent();
                sb.append("- 第").append(epNo == null ? 1 : epNo).append("集 第")
                        .append(sc.getSceneNo() == null ? 1 : sc.getSceneNo()).append("幕「")
                        .append(cut(nz(sc.getTitle()), 30)).append("」（")
                        .append("night".equals(sc.getDayNight()) ? "夜" : "日").append("/")
                        .append("outdoor".equals(sc.getIndoorOutdoor()) ? "外" : "内").append("）：")
                        .append(cut(brief, 140)).append("\n");
                hit++;
            }
            if (hit > 0) {
                String block = sb.toString().trim();
                out.put(nm, block);
                totalChars += block.length();
            }
        }
        return out;
    }

    /**
     * [v172] 取某类资产的「提示词提取模板」(purpose=expand)，并把模板里的
     * 「图像左上角名称文字说明」整段替换成「不要输出名称文字」的指令。
     * <p>为什么需要「替换」而不是原样塞给 LLM：模板里那段是**出图阶段**的排版要求
     * （{@code 请在图像左上角放置两行角色名称文字：第一行中文「{name}」…}），
     * 富化只是把剧本信息整理成一条提示词写进 {@code desc_hint}，出图时
     * {@link #generateOne} 会再按 generate 模板加一次该说明 ——
     * 若提取阶段把它也输出，desc_hint 里就会带一份，出图 prompt 变成两份重复，
     * 且 {@link #isTemplateResidue} 会把这块内容整条判为「模板残留」→ 用户在手动扩写里
     * 拿不到真实描述。所以这里**显式对冲**：模板仍然约束输出格式，但名称文字说明改成禁止项。
     * <p>逐句切分（按换行/句号）而不是按「请在图像左上角」截断，是为了兼容三类模板的措辞差异
     * （角色说「两行角色名称文字」、场地说「两行场地名称文字」）—— 只丢命中名称文字说明的那几句，
     * 保留同一段里的其它约束（如「纯白色背景」）。
     * @param kind 中文 kind（人物/场地/道具，兼容英文）
     * @param label 仅用于日志排查
     * @return 处理后的模板；无启用模板时返回空串（调用方回退硬编码行为）
     */
    private String renderExtractTemplate(String kind, String label) {
        String tpl = promptTemplateService.renderExpand(
                PromptTemplateService.kindToNode(kind),
                new PromptTemplateService.Vars(kindLabel(kind), "", "", ""));
        return stripNameTextInstr(tpl);
    }

    /** [v173-需求3] 把 LLM 富化返回的节点**扁平化**成一条可直接出图的提示词文本。
     *
     *  <p>为什么要「扁平化」而不是只取字符串：后台「提示词提取模板」是**逐字段骨架**
     *  （角色 9 个字段、场地/道具 9 个 key/value），LLM 会照办返回**嵌套对象**：
     *  <pre>{"角色":{"林测":{"族裔":"东亚汉族","性别":"男","年龄":"26岁",...}}}</pre>
     *  旧的 {@code v.isTextual()} 判定把对象整类丢弃 → 富化结果全丢 → desc_hint 保持名称兜底。
     *  <p>输出形态：对象按 {@code 字段：值} 逐行展开（与模板骨架同形，正是出图模板 {content} 想要的）；
     *  数组按「·」连接；标量直接取值。嵌套对象递归展开（深度上限防意外深结构）。
     *  <p>两种字段分隔符都见得到（角色模板用中文冒号「族裔：」，场地/道具模板用英文冒号+引号
     *  {@code "shot": ""}），统一还原成中文冒号更贴近中文提示词习惯。
     */
    private static String flattenPromptNode(JsonNode v) {
        StringBuilder sb = new StringBuilder();
        flattenInto(sb, v, 0);
        String out = sb.toString().trim();
        /* 去掉展开过程可能产生的连续空行 */
        out = out.replaceAll("\\n{3,}", "\n\n");
        return out;
    }

    private static void flattenInto(StringBuilder sb, JsonNode v, int depth) {
        if (v == null || depth > 4) {
            return;
        }
        if (v.isTextual()) {
            String t = v.asText().trim();
            if (!t.isEmpty()) {
                sb.append(t).append('\n');
            }
            return;
        }
        if (v.isObject()) {
            v.fields().forEachRemaining(e -> {
                String k = e.getKey() == null ? "" : e.getKey().trim();
                JsonNode val = e.getValue();
                if (val == null || val.isNull()) {
                    return;
                }
                if (val.isValueNode()) {
                    String t = val.asText().trim();
                    if (t.isEmpty()) {
                        return;
                    }
                    /* 字段名与值都渲染成「键：值」，空键则只出值 */
                    if (k.isEmpty()) {
                        sb.append(t).append('\n');
                    } else {
                        sb.append(normalizeFieldSeparator(k)).append('：').append(t).append('\n');
                    }
                } else {
                    /* 嵌套对象/数组：加一行字段名做小标题，再递归 */
                    if (!k.isEmpty()) {
                        sb.append(normalizeFieldSeparator(k)).append("：\n");
                    }
                    flattenInto(sb, val, depth + 1);
                }
            });
            return;
        }
        if (v.isArray()) {
            List<String> parts = new ArrayList<>();
            for (JsonNode n : v) {
                if (n.isValueNode()) {
                    String t = n.asText().trim();
                    if (!t.isEmpty()) {
                        parts.add(t);
                    }
                } else {
                    StringBuilder sub = new StringBuilder();
                    flattenInto(sub, n, depth + 1);
                    String s = sub.toString().trim();
                    if (!s.isEmpty()) {
                        parts.add(s);
                    }
                }
            }
            if (!parts.isEmpty()) {
                sb.append(String.join("；", parts)).append('\n');
            }
        }
    }

    /** [v173-需求3] 字段名归一：把 {@code "shot"} / {@code "color grade"} 这类 JSON 写法还原成
     *  干净的中文字段名形态（去引号、去首尾空白、下划线转空格）。 */
    private static String normalizeFieldSeparator(String k) {
        String s = k.trim();
        /* 去成对包裹的引号（模板里写成 "shot" 这种 JSON key） */
        while (s.length() >= 2) {
            char a = s.charAt(0), b = s.charAt(s.length() - 1);
            if ((a == '"' && b == '"') || (a == '\'' && b == '\'')
                    || (a == '“' && b == '”') || (a == '「' && b == '」')) {
                s = s.substring(1, s.length() - 1).trim();
            } else {
                break;
            }
        }
        return s.replace('_', ' ');
    }

    /** [v173-需求3] 剔除提取结果里的**模板骨架残留**，只留该资产自己的描述文本。
     *
     *  <p>为什么必须剔：LLM 返回的内容里，混着模板自带的「出图阶段」指令——
     *  <ul>
     *    <li>{@code 请在图像左上角放置两行角色名称文字：…}</li>
     *    <li>{@code 生成人物不同角度的多个视图，从左至右依次为正面全身站姿…}</li>
     *    <li>{@code 比例协调，站姿标准笔直…}；场地/道具的 {@code 【画面约束】…}</li>
     *    <li>以及空字段骨架行（{@code 名称：} 后无值）</li>
     *  </ul>
     *  这些出图时 {@link #generateOneImage} 会按**模板再加一次**，留在 desc_hint 里就是重复叠加；
     *  且 {@link #isTemplateResidue} 会把整条判为「模板残留」→ 用户在手动扩写里拿不到真实描述。
     *  与 {@link #stripNameTextInstr}（只针对名称文字那一句）的区别：本方法是**多形态**清理。
     */
    private static String stripExtractResidue(String s) {
        if (s == null || s.isBlank()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (String raw : s.split("\n")) {
            String line = raw.trim();
            if (line.isEmpty()) {
                continue;
            }
            /* ① 名称文字说明整行丢弃 */
            if (line.contains(NAME_TEXT_MARK) || line.contains("请在图像左上角")) {
                continue;
            }
            /* ② 出图阶段的固定段落（多视图/比例/约束）整行丢弃 */
            if (line.contains("多视图") || line.contains("正面全身站姿") || line.contains("比例协调")
                    || line.contains("无透视变形") || line.contains("画面约束")
                    || line.contains("负面元素") || line.contains("硬性要求")) {
                continue;
            }
            /* ③ 空骨架行（「字段：」后什么都没写）丢弃 —— 模板里的 {name} 未填时会留下这种行 */
            int colon = line.lastIndexOf('：');
            if (colon < 0) {
                colon = line.lastIndexOf(':');
            }
            if (colon >= 0 && line.substring(colon + 1).replaceAll("[\\s\"'“”「」]", "").isEmpty()) {
                continue;
            }
            sb.append(line).append('\n');
        }
        return sb.toString().trim();
    }

    /** [v172] 剔除提示词里的「图像左上角名称文字」说明句（提取阶段不该出现，见 renderExtractTemplate）。 */
    private static String stripNameTextInstr(String s) {        if (s == null || s.isBlank()) {
            return "";
        }
        if (!s.contains(NAME_TEXT_MARK)) {
            return s.trim();
        }
        StringBuilder sb = new StringBuilder();
        /* 按「行」切：模板中的名称文字说明通常自成一行/一段。
           若该行命中关键词整行丢弃，否则原样保留 —— 粒度到行才能保住同段里的其它约束。 */
        for (String line : s.split("\n")) {
            if (line.contains(NAME_TEXT_MARK)) {
                continue;
            }
            sb.append(line).append("\n");
        }
        return sb.toString().trim();
    }

    /** [v172] 名称文字说明的特征词：「两行角色名称文字」「两行场地名称文字」等都以它开头 */
    private static final String NAME_TEXT_MARK = "名称文字";

    /**
     * [v172] 把 LLM 返回的 JSON 分组建成「归一化键 -> 值节点」的索引，
     * 用于容忍「李云龙」/「"李云龙"」/「《李云龙》」/「 李云龙 」这类写法差异。
     */
    private static Map<String, JsonNode> indexJsonGroup(JsonNode group) {
        Map<String, JsonNode> out = new HashMap<>();
        if (group == null || !group.isObject()) {
            return out;
        }
        group.fields().forEachRemaining(e -> {
            JsonNode v = e.getValue();
            if (v != null && v.isTextual() && !v.asText().isBlank()) {
                out.putIfAbsent(normalizeKey(e.getKey()), v);
            }
        });
        return out;
    }

    /**
     * [v172] 判断富化产出的提示词 {@code desc} 是否确实属于候选 {@code name}（防「A 的提示词写到 B 上」）。
     * <p><b>为什么不能用「包含名称」这种严格判据</b>：LLM 会**概括/改写**名称 —— 实测同一批里
     * {@code 独立团战士} 被写成「八路军独立团年轻战士」、{@code 几名独立团战士} 被写成
     * 「几名八路军独立团战士」，二者都**不含原名的完整子串**。若按严格包含判，
     * 这些**本来正确的**结果会被判成错配丢弃 → 用户看到的仍是「名称兜底出图」，
     * 等于把 v172 要修的报障自己引回来。
     * <p>故改用「**名称的 2 字滑窗（bigram）在描述中的命中率 ≥ 50%**」：
     * <ul>
     *   <li>{@code 独立团战士} → 独立/立团/团战/战士，命中 3/4 = 75% → 通过</li>
     *   <li>{@code 几名独立团战士} → 命中 4/6 = 67% → 通过</li>
     *   <li>错配样例：{@code 李云龙} 配到赵刚的描述 → 命中 0/2 = 0% → 正确拦下</li>
     * </ul>
     * 单字名称没有 bigram → 退化为单字包含判定。
     *
     * @param desc     富化产出的提示词
     * @param name     该明细的资产名
     * @param prevHint 回写前的 desc_hint（当前不参与判定，保留入参便于后续需要时收紧）
     * @return true = 认为属于本行，允许回写
     */
    private static boolean descMentionsSelf(String desc, String name, String prevHint) {
        if (desc == null || desc.isBlank()) {
            return false;
        }
        String d = desc.replaceAll("\\s+", "");
        String n = normalizeKey(name);
        if (n.isEmpty()) {
            return true;
        }
        if (n.length() == 1) {
            return d.contains(n);
        }
        int total = n.length() - 1;
        int hit = 0;
        for (int i = 0; i < total; i++) {
            if (d.contains(n.substring(i, i + 2))) {
                hit++;
            }
        }
        /* hit/total >= 0.5 用整数比较避免浮点误差 */
        return hit * 2 >= total;
    }

    /** [v172] 键归一化：去空白 + 去成对包裹的书名号/引号（只剥一层，避免误伤正常名称） */
    private static String normalizeKey(String s) {
        if (s == null) {
            return "";
        }
        String out = s.replaceAll("\\s+", "").trim();
        while (out.length() >= 2) {
            char a = out.charAt(0), b = out.charAt(out.length() - 1);
            boolean wrapped = (a == '「' && b == '」') || (a == '《' && b == '》')
                    || (a == '"' && b == '"') || (a == '\'' && b == '\'')
                    || (a == '“' && b == '”') || (a == '‘' && b == '’');
            if (!wrapped) {
                break;
            }
            out = out.substring(1, out.length() - 1).trim();
        }
        return out;
    }

    /**
     * [v162e-6] 把后台富化出来的提示词回写到任务明细的 desc_hint。
     * <p>为什么单独一个方法：schedule() 现在**先落库再富化**（为了毫秒级返回），
     * 富化在后台线程跑完必须把结果补回 DB，否则出图仍用「名称」兜底。
     * <p>对齐方式：明细是按候选顺序写入的（createdAt 递增 1ms），
     * 这里按 createdAt 升序取出，与 jobsForEnrich 同序，逐条 set desc_hint。
     * 只更新「还是兜底值（== name）」的行，避免覆盖用户手改/上一次已富化的内容。
     */
    private void writeBackDescHints(String taskId, List<Dtos.CandidateDto> jobs) {
        if (taskId == null || jobs == null || jobs.isEmpty()) {
            return;
        }
        List<AssetGenerationTaskItem> items = itemMapper.selectList(new LambdaQueryWrapper<AssetGenerationTaskItem>()
                .eq(AssetGenerationTaskItem::getTaskId, taskId)
                .orderByAsc(AssetGenerationTaskItem::getCreatedAt));
        int n = Math.min(items.size(), jobs.size());
        for (int i = 0; i < n; i++) {
            AssetGenerationTaskItem it = items.get(i);
            Dtos.CandidateDto j = jobs.get(i);
            String desc = j.desc() == null ? "" : j.desc().trim();
            if (desc.isEmpty() || desc.equals(j.name())) {
                continue;   // 富化没产出（仍等于名称）→ 保持兜底，不值得多一次 UPDATE
            }
            /* [v172] 富化结果是「该资产自己的一条提示词」，必须确认它确实属于这一行：
               富化多产出了内容（LLM 把某条提示词写进了同组另一个键、或跨组串了名字）时，
               逐条对齐就会把 A 的提示词写到 B 上。先做「自身/本组」校验，命中不到就跳过该行
               （宁可保持名称兜底，也不能写错内容 —— 错写会直接出错误的图）。 */
            if (!descMentionsSelf(desc, j.name(), it.getDescHint())) {
                log.warn("[v172] 富化结果与明细疑似错配，跳过回写 task={} name={} desc={}", taskId, j.name(), cut(desc, 40));
                continue;
            }
            /* 只覆盖仍为兜底值的行：desc_hint 此刻要么 == name（未被改写），要么已被上次富化。
               后者不该被重复覆盖（幂等）。
               [v170] ⚠️ 原先还带 `.eq(status, "pending")`，那条限制在**闸门失效**时会造成永久性损失：
               穿透期间已进 running/done 的行会被跳过，富化结果永远补不回去（用户看到的就是
               「前 20 个资产用的是名称、后面才是真提示词」且事后无法自愈）。
               现改为**只按「仍等于名称」判**，不再限定状态 —— 已出图的行虽然图救不回来，
               但 desc_hint 至少要正确，便于用户在工作台「重新生成」时拿到好提示词。 */
            itemMapper.update(null, new LambdaUpdateWrapper<AssetGenerationTaskItem>()
                    .set(AssetGenerationTaskItem::getDescHint, desc)
                    .set(AssetGenerationTaskItem::getUpdatedAt, new Date())
                    .eq(AssetGenerationTaskItem::getId, it.getId())
                    .eq(AssetGenerationTaskItem::getDescHint, it.getDescHint()));
            /* [v174-需求7] 同步回写到**资产行**的 description —— 「② 提示词提取」的产物要让用户
               立刻在资产库里看到（点开资产就能读到描述），而不是拖到出图那一步才写。
               只在描述仍为空时才写：绝不覆盖用户在资产工作台手改过的内容。
               （schedule 预建行时 description 留空，所以这里命中；用户后改过的行不会命中。） */
            String seededAssetId = it.getAssetId() == null ? "" : it.getAssetId().trim();
            if (!seededAssetId.isEmpty()) {
                assetMapper.update(null, new LambdaUpdateWrapper<Asset>()
                        .set(Asset::getDescription, cut(desc, 500))
                        .eq(Asset::getId, seededAssetId)
                        .and(w -> w.eq(Asset::getDescription, "").or().isNull(Asset::getDescription)));
            }
        }
        /* [v227] 回写完成后再补建人物资产的「年龄段 + 主造型」——
           必须放在这里：此刻 description 才刚有内容，LLM 判年龄的信息量最大。 */
        ensurePersonTreesForTask(taskId);
    }

    /**
     * [v227] 给某次自动生成任务里的人物资产补建「年龄段 + 主造型」。
     *
     * <p>为什么不放在 {@link #schedule}：schedule 的设计约束是**毫秒级返回**
     * （先落库再异步富化）。年龄推断是一次 LLM 调用（数秒），塞进去会直接废掉这个约束。
     * 富化线程本来就慢（实测 28.8s），挂在这里不额外拖慢任何用户可感步骤。
     *
     * <p>幂等：已有子树的根角色直接跳过，连 LLM 都不调（省一次调用）。
     */
    private void ensurePersonTreesForTask(String taskId) {
        try {
            AssetGenerationTask task = taskMapper.selectById(taskId);
            if (task == null || task.getUserId() == null) {
                return;
            }
            List<AssetGenerationTaskItem> items = itemMapper.selectList(new LambdaQueryWrapper<AssetGenerationTaskItem>()
                    .eq(AssetGenerationTaskItem::getTaskId, taskId));
            /* 只处理「根角色」：明细的 assetId 理论上都是 schedule 预建的根行，
               但仍按 roleId 兜一层，避免将来明细挂到造型上时把造型当根、再往下造出第四层。 */
            Map<String, Asset> roots = new LinkedHashMap<>();
            for (AssetGenerationTaskItem it : items) {
                String aid = it.getAssetId() == null ? "" : it.getAssetId().trim();
                if (aid.isEmpty() || roots.containsKey(aid)) {
                    continue;
                }
                Asset a = assetMapper.selectById(aid);
                if (a == null || !"人物".equals(a.getKind())) {
                    continue;
                }
                if (a.getRoleId() != null && !a.getRoleId().isBlank()) {
                    continue;
                }
                roots.put(aid, a);
            }
            if (roots.isEmpty()) {
                return;
            }
            List<Asset> need = new ArrayList<>();
            for (Asset a : roots.values()) {
                Long kids = assetMapper.selectCount(new LambdaQueryWrapper<Asset>()
                        .eq(Asset::getRoleId, a.getId()));
                if (kids == null || kids == 0) {
                    need.add(a);
                }
            }
            if (need.isEmpty()) {
                return;
            }
            List<Dtos.BatchCandidate> cands = new ArrayList<>();
            for (Asset a : need) {
                cands.add(new Dtos.BatchCandidate("人物", nz(a.getName()), nz(a.getDescription())));
            }
            Map<String, String> ages = inferAges(task.getUserId(), cands);
            for (Asset a : need) {
                ensureAgeAndMainLook(task.getUserId(), a, ages.get(nz(a.getName())), nz(a.getDescription()));
            }
            log.info("[v227] 任务补建人物年龄段完成 task={} need={}", taskId, need.size());
        } catch (Exception e) {
            /* 补建失败不能影响出图主流程 */
            log.warn("[v227] 任务补建人物年龄段失败 task={} err={}", taskId, e.toString());
        }
    }

    /** 从剧本 scenes 提取候选（保持出现顺序）
     *  [v162] 取消硬编码上限（原人物≤6/场地≤4/道具≤4），与 AssetService.extractCandidates 同源改动 */
    private List<Dtos.CandidateDto> extractCandidates(String projectId, List<String> types) {
        List<Dtos.CandidateDto> out = new ArrayList<>();
        List<Episode> eps = episodeMapper.selectList(new LambdaQueryWrapper<Episode>()
                .eq(Episode::getProjectId, projectId)
                .orderByAsc(Episode::getEpisodeNo));
        if (eps.isEmpty()) {
            return out;
        }
        List<String> epIds = new ArrayList<>();
        for (Episode e : eps) {
            epIds.add(e.getId());
        }
        List<Scene> scenes = sceneMapper.selectList(new LambdaQueryWrapper<Scene>()
                .in(Scene::getEpisodeId, epIds)
                .orderByAsc(Scene::getSceneNo));
        if (scenes.isEmpty()) {
            return out;
        }
        Map<String, String> charSeen = new LinkedHashMap<>();
        Map<String, String> locSeen = new LinkedHashMap<>();
        Map<String, String> propSeen = new LinkedHashMap<>();
        /* [v185] 人物候选的提示词 = 剧本「角色描绘」（第 6 步产物 / 角色信息页手工维护），
           没有描述才回落到角色名本身。
           为什么必须改：原先一律用名字（v135），模型只能靠名字猜形象 ——
           而 AssetService 的候选提取早就用描述当提示词（v118），两条路径口径不一致，
           表现为「同一批角色，从资产页生成比从剧本自动生成更像」。 */
        Map<String, String> charDescs = characterDescriptions(projectId);
        for (Scene sc : scenes) {
            for (String c : com.yingju.dto.Mappers.parseStringArray(sc.getCharacters())) {
                String name = c.trim();
                if (!name.isEmpty() && !charSeen.containsKey(name)) {
                    String desc = charDescs.get(name);
                    charSeen.put(name, desc == null || desc.isBlank() ? name : desc);
                }
            }
            /* [v193-需求1] 场地候选改用独立的 `place`（真地名），不再拿**叙事标题**当地名。
               改前：`title` 既当地名又当提示词 —— 实测幕标题是「领奖日她不问钱只问账」
               「四年转账换分手」这类叙事句，出图必然跑偏。
               改后：`place` 非空用 place；为空（老项目）才回落 title，与 AssetService
               的候选口径（②）保持一致。同名地点跨幕只取一次 → 保证「同名=同一资产」。 */
            String loc = sc.getPlace() == null ? "" : sc.getPlace().trim();
            if (loc.isEmpty()) {
                loc = sc.getTitle() == null ? "" : sc.getTitle().trim();
            }
            if (!loc.isEmpty() && !locSeen.containsKey(loc)) {
                locSeen.put(loc, loc);
            }
            for (String p : com.yingju.dto.Mappers.parseStringArray(sc.getProps())) {
                String name = p.trim();
                if (!name.isEmpty() && !propSeen.containsKey(name)) {
                    propSeen.put(name, name);  /* [v135] 用道具名本身作为提示词（来自剧本，贴合内容） */
                }
            }
        }
        Map<String, Map<String, String>> maps = new LinkedHashMap<>();
        if (types.contains("character")) {
            maps.put("人物", charSeen);
        }
        if (types.contains("location")) {
            maps.put("场地", locSeen);
        }
        if (types.contains("prop")) {
            maps.put("道具", propSeen);
        }
        /* [v162] 去掉 limits 截断：全部候选都产出 */
        for (Map.Entry<String, Map<String, String>> e : maps.entrySet()) {
            for (Map.Entry<String, String> entry : e.getValue().entrySet()) {
                out.add(new Dtos.CandidateDto(e.getKey(), entry.getKey(), entry.getValue(), false));
            }
        }
        return out;
    }

    /**
     * [v185] 读剧本快照里的角色描绘 {@code scripts.content.characterDescriptions}
     * （{角色名 → 描述}，v69 老字段）。
     *
     * <p>写入方有两处：剧本生成第 6 步「角色描绘」自动写入、剧本页「角色信息」tab 手工维护。
     *
     * <p>任何异常都吞掉并返回空 Map：剧本还没生成 / content 不是合法 JSON 时，
     * 调用方会自然回落到「用角色名当提示词」的老行为，**绝不因此阻断资产任务**。
     */
    private Map<String, String> characterDescriptions(String projectId) {
        Map<String, String> out = new LinkedHashMap<>();
        if (projectId == null || projectId.isBlank()) {
            return out;
        }
        try {
            com.yingju.entity.Script s = scriptMapper.selectById(projectId);
            if (s == null || s.getContent() == null || s.getContent().isBlank()) {
                return out;
            }
            JsonNode root = OM.readTree(s.getContent());
            JsonNode cd = root == null ? null : root.get("characterDescriptions");
            if (cd != null && cd.isObject()) {
                java.util.Iterator<Map.Entry<String, JsonNode>> it = cd.fields();
                while (it.hasNext()) {
                    Map.Entry<String, JsonNode> e = it.next();
                    String k = e.getKey() == null ? "" : e.getKey().trim();
                    String v = e.getValue() == null ? "" : e.getValue().asText("");
                    if (!k.isEmpty() && v != null && !v.isBlank()) {
                        out.put(k, v.trim());
                    }
                }
            }
        } catch (Exception ignore) {
            /* 见方法注释：读不到就当没有描述，回落到名称提示词 */
        }
        return out;
    }

    private static int nvl(Integer v) {
        return v == null ? 0 : v;
    }

    private static String nz(String v) {
        return v == null ? "" : v;
    }

    private static String cut(String s, int max) {
        if (s == null) {
            return "";
        }
        int[] cps = s.codePoints().limit(max).toArray();
        return new String(cps, 0, cps.length);
    }
}
