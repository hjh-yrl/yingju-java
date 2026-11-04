package com.yingju.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.yingju.common.ApiException;
import com.yingju.dto.Dtos;
import com.yingju.entity.ApiCallLog;
import com.yingju.entity.Asset;
import com.yingju.entity.AssetImage;
import com.yingju.entity.BillingConfig;
import com.yingju.entity.Episode;
import com.yingju.entity.ModelCatalog;
import com.yingju.entity.ModelProvider;
import com.yingju.entity.PointsTransaction;
import com.yingju.entity.Project;
import com.yingju.entity.Scene;
import com.yingju.entity.Shot;
import com.yingju.entity.ShotLens;
import com.yingju.entity.ShotVideoHistory;
import com.yingju.entity.ScriptTask;
import com.yingju.entity.Tenant;
import com.yingju.entity.ThirdPartyCallLog;
import com.yingju.entity.User;
import com.yingju.mapper.ApiCallLogMapper;
import com.yingju.mapper.AssetImageMapper;
import com.yingju.mapper.AssetMapper;
import com.yingju.mapper.BillingConfigMapper;
import com.yingju.mapper.EpisodeMapper;
import com.yingju.mapper.ModelCatalogMapper;
import com.yingju.mapper.ModelProviderMapper;
import com.yingju.mapper.PointsTransactionMapper;
import com.yingju.mapper.SceneMapper;
import com.yingju.mapper.ScriptTaskMapper;
import com.yingju.mapper.ShotLensMapper;
import com.yingju.mapper.ShotMapper;
import com.yingju.mapper.ShotVideoHistoryMapper;
import com.yingju.mapper.TenantMapper;
import com.yingju.mapper.ThirdPartyCallLogMapper;
import com.yingju.mapper.UserMapper;
import com.yingju.security.LoginUser;
import com.yingju.service.director.DirectorDict;
import com.yingju.storage.StorageService;
import com.yingju.util.MediaBin;
import com.yingju.util.Secure;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Pattern;

/**
 * 分镜生成 + 视频任务链路（B4 批，语义对齐线上 /shots/generate、generate-video、video-task、
 * video-task/cancel、regenerate）：
 *  - POST /shots/generate：storyboard 节点计费；LLM 分镜（JSON Schema）失败/未选模型/演示渠道回退本地参数化拆分器；
 *    覆盖范围=目标剧集（默认第一集）；删除该剧集现有分镜后按 集-幕 轮转插入；
 *  - generate-video：video 节点 x 比例系数 x 分辨率系数；文生视频/图生视频（params.imageUrl -> 上游 image）；
 *    演示渠道直接占位完成（仍按基线扣费）；真实提交返回 taskId 由前端轮询 GET /shots/{id}/video-task；
 *  - video-task：8api/new-api 轮询（silent，仅终态写三方日志）；成功转存本地 Storage videos/*.mp4；
 *    失败幂等退款（仅 generating->failed 一次）；
 *  - video-task/cancel：generating 时退款并重置 pending/draft；
 *  - regenerate：image 节点计费重置后走文生视频（视频默认模型），不真实生成首帧。
 */
@Service
public class ShotGenService {

    private static final Logger log = LoggerFactory.getLogger(ShotGenService.class);
    private static final Pattern FENCE_OPEN = Pattern.compile("^```(?:json)?", Pattern.CASE_INSENSITIVE);
    private static final long MAX_VIDEO_BYTES = 200L * 1024 * 1024;
    /* [v129] 参考生视频（r2v）参考图上限：上游 DashScope happyhorse-r2v 限 1~9 张参考图 */
    private static final int MAX_VIDEO_REF_IMAGES = 9;
    /* [v218] 音色参考段数上限：Seedance 2.0 系列官方限 3 段（2.5 限 10 段），
       取交集 3 段 —— 一个分镜通常也就 1~2 个说话角色，够用且两端模型都合规 */
    private static final int MAX_VOICE_REFS = 3;
    /* [v221] 参考视频段数上限：官方（doc/6492/2595411）Seedance 2.0 系列最多 3 段、单段 [2,15]s、
       总时长 ≤15s。总时长无法在提交前可靠拿到（不加载视频元数据），前端已按 metadata 校验，
       这里只做数量收口，防止脏数据把上游撑爆。 */
    private static final int MAX_REF_VIDEOS = 3;
    /* [v129] 提示词内的参考图指代标记（项目内部写法 `@ImageN`，提交上游时按模型改写：
     *   · 8api/happyhorse → `[Image N]`
     *   · wan2.7 → `图N`（DashScope 中文指代，media 数组下标 N-1；英文提示词用 `Image N`） */
    private static final Pattern REF_TAG = Pattern.compile("@Image\\s*(\\d+)");

    private final ShotMapper shotMapper;
    private final SceneMapper sceneMapper;
    private final EpisodeMapper episodeMapper;
    private final ProjectService projectService;
    private final UserMapper userMapper;
    private final TenantMapper tenantMapper;
    private final BillingConfigMapper billingConfigMapper;
    private final ModelCatalogMapper catalogMapper;
    private final ModelProviderMapper providerMapper;
    private final ApiCallLogMapper apiCallLogMapper;
    private final PointsTransactionMapper txMapper;
    private final ThirdPartyCallLogMapper thirdPartyLogMapper;
    private final ShotVideoHistoryMapper shotVideoHistoryMapper;
    private final ModelGatewayService gateway;
    private final StorageService storage;
    private final ScriptTaskMapper scriptTaskMapper;
    private final VoiceService voiceService;
    private final ObjectMapper om;
    private final ShotLensMapper lensMapper;
    private final VisualStyleService visualStyleService;
    private final AssetMapper assetMapper;
    /** [B6-需求3 收口] 造型图来源：把参考图对上已入库素材需查资产的全部已批准图 */
    private final AssetImageMapper assetImageMapper;
    /* [v138] 分镜生成时同步生成镜头 */
    private final ShotLensService lensService;
    /** [v174-需求9] 任务级提示词模板（分镜生成 / 提示词提取骨架 / 提示词优化 / 风格层 四个 node） */
    private final PromptTemplateService promptTemplateService;

    /** [v138] 联动镜头生成线程池：N 个分镜 × 1 次 LLM 调用，同步跑会把整个
     *  /shots/generate 请求拖到几十分钟并触发前端超时 → 改后台并发执行，请求立即返回。 */
    private final ExecutorService lensExecutor = Executors.newFixedThreadPool(3);
    /**
     * [V12] 已取消的 script_task id 集合（协作式取消）。
     * <p>为什么要它：分镜生成同步跑在 HTTP 线程里、镜头生成跑在 {@link #lensExecutor} 里，
     * 都没法安全中断（正在出网的 LLM 调用掐断会留下「扣了费没结果」的半成品）。
     * 改为协作式取消：取消时把 taskId 记进来，工作线程在**边界**查一次再决定要不要继续。
     * <ul>
     *   <li>自动联动镜头：提交每个镜头前查一次，取消后不再往池里投；</li>
     *   <li>镜头任务体：真正开始前查一次，排队中被取消的直接跳过（不消耗上游配额）；</li>
     *   <li>分镜生成：拿到 LLM 结果后查一次，已取消则不写分镜、不进自动联动。</li>
     * </ul>
     * 用并发集合是为了让「取消请求线程」与「工作线程」之间跨线程可见；
     * 内存增长可忽略（每个取消的任务一个 uuid），不做淘汰。
     */
    private final java.util.Set<String> cancelledTasks = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** [v114] ffmpeg 路径（历史记录视频首帧封面抽取） */
    private final String ffmpegBin;

    /** [v236] 视频复刻：参考视频去原声 + 裁时长（送上游前处理，不动原文件） */
    private final ReplicaMediaService replicaMedia;
    /** [v271] skill 库：分镜生成时按项目注入内容方法论 */
    private final SkillLibraryService skillLibraryService;

    public ShotGenService(ShotMapper shotMapper, SceneMapper sceneMapper, EpisodeMapper episodeMapper,
                          ProjectService projectService, UserMapper userMapper, TenantMapper tenantMapper,
                          BillingConfigMapper billingConfigMapper, ModelCatalogMapper catalogMapper,
                          ModelProviderMapper providerMapper, ApiCallLogMapper apiCallLogMapper,
                          PointsTransactionMapper txMapper, ThirdPartyCallLogMapper thirdPartyLogMapper,
                          ShotVideoHistoryMapper shotVideoHistoryMapper,
                          ModelGatewayService gateway, StorageService storage,
                          ScriptTaskMapper scriptTaskMapper, VoiceService voiceService, ObjectMapper om,
                          ShotLensMapper lensMapper, VisualStyleService visualStyleService, AssetMapper assetMapper,
                          /* [B6-需求3 收口] 造型图也参与「asset://」匹配：一个角色可能多张图入库过 */
                          AssetImageMapper assetImageMapper,
                          ShotLensService lensService,
                          PromptTemplateService promptTemplateService,
                          /* [v236] 视频复刻：参考视频去原声（送上游前剥音轨） */
                          ReplicaMediaService replicaMedia,
                          /* [v271] skill 库：按项目注入内容方法论（词库/轴线/语速/自检） */
                          SkillLibraryService skillLibraryService,
                          @Value("${yingju.render.ffmpeg-bin:./ffmpeg/bin/ffmpeg.exe}") String ffmpegBin) {
        this.shotMapper = shotMapper;
        this.sceneMapper = sceneMapper;
        this.episodeMapper = episodeMapper;
        this.projectService = projectService;
        this.userMapper = userMapper;
        this.tenantMapper = tenantMapper;
        this.billingConfigMapper = billingConfigMapper;
        this.catalogMapper = catalogMapper;
        this.providerMapper = providerMapper;
        this.apiCallLogMapper = apiCallLogMapper;
        this.txMapper = txMapper;
        this.thirdPartyLogMapper = thirdPartyLogMapper;
        this.shotVideoHistoryMapper = shotVideoHistoryMapper;
        this.gateway = gateway;
        this.scriptTaskMapper = scriptTaskMapper;
        this.storage = storage;
        this.voiceService = voiceService;
        this.om = om;
        this.lensMapper = lensMapper;
        this.visualStyleService = visualStyleService;
        this.assetMapper = assetMapper;
        this.assetImageMapper = assetImageMapper;
        this.lensService = lensService;
        this.promptTemplateService = promptTemplateService;   // [v174-需求9]
        this.replicaMedia = replicaMedia;   // [v236]
        this.skillLibraryService = skillLibraryService;   // [v271]
        this.ffmpegBin = MediaBin.resolve(ffmpegBin);
    }

    /**
     * LLM 返回的单个分镜（内部传输结构）。
     *
     * <p>[v271] 后 6 个字段来自 skill 库（ClipShot-MANJU）：构图 / 光影 / 漫画特效 / 转场 / 备注 / 语速。
     * <b>必须在这里声明</b> —— record 没有的字段在解析时会被静默丢弃，
     * 表现是「prompt 里要求了、模型也返回了、但数据库里全是空」，最难查的一类问题。
     *
     * <p>{@code voiceRate} 是**字/秒**（4 = 平静叙事），不是倍率。落库前由
     * {@link #voiceRateToTtsSpeed(double)} 换算成 {@code shots.tts_speed}（0.5~2 的倍率）。
     * 直接把它写进 tts_speed 会得到 4 倍速的配音 —— 这是本次接入最容易踩的雷。
     */
    private record GenShot(String title, String shotSize, String cameraMovement, String visualDescription,
                           String motionDescription, String characterAction, String dialogue, String narration,
                           double durationSec, String startCharacterState, String endCharacterState,
                           String composition, String lightingTone, String comicEffect,
                           String transition, String remark, double voiceRate) {
    }

    /* ================= POST /shots/generate ================= */

    /** 入口：若请求带 taskId 且归属本人，登记 running；成功 PATCH done / 异常 PATCH failed
     *  （前端"后台执行"：创建 script_task 后调用本端点，任务中心实时看进度 + 完成自动刷新） */
    public Dtos.ShotsGenResp generate(LoginUser user, Dtos.ShotsGenReq req) {
        /* [V10] 默认保持「生成分镜后自动联动生成镜头」的既有行为；
           一键流程图（PipelineService）需要自己按阶段串行跑镜头以便暂停/恢复与统一计价，
           会走下面的 generate(user, req, false) 重载把自动联动关掉，避免同一批镜头被生成两遍。 */
        return generate(user, req, true);
    }

    /**
     * [V10] autoLens=false 时不自动提交后台镜头生成任务（由调用方自行编排）。
     * <p>只影响「是否自动联动」，分镜本身的生成/计费/覆盖范围完全一致。
     */
    public Dtos.ShotsGenResp generate(LoginUser user, Dtos.ShotsGenReq req, boolean autoLens) {
        String taskId = req.taskId() == null ? "" : req.taskId().trim();
        String ownerId = null;
        if (!taskId.isEmpty()) {
            ScriptTask st = scriptTaskMapper.selectById(taskId);
            if (st != null && user.id().equals(st.getUserId())) {
                ownerId = st.getUserId();
                patchTask(st, "running", "分镜生成中", 0, st.getTotal() == null ? 0 : st.getTotal(), null);
            }
        }
        try {
            Dtos.ShotsGenResp resp = generateInternal(user, req, autoLens);
            /* [V12] 协作式取消门禁：这次分镜生成跑在 HTTP 线程里、无法中断，
               用户等得不耐烦点了「取消」时 DB 已是 suspended。此时结果虽然拿到了，
               但按用户意图**不能写入分镜、不能自动联动镜头，也不该为它计费**——
               用空的「已取消」响应把本次结果丢掉（计费发生在 generateInternal 里，
               那条门禁见该方法内的 isTaskCancelled 判断）。 */
            if (!taskId.isEmpty() && isTaskCancelled(taskId)) {
                log.info("[V12] 分镜生成返回时任务已被取消，丢弃本次结果 task={}", taskId);
                patchTaskNonOverwriting(taskId, "已取消", "用户取消");
                return new Dtos.ShotsGenResp(true, 0, 0,
                        currentCredits(user), 0, "", false, "任务已取消", List.of());
            }
            // 成功回写
            if (!taskId.isEmpty() && user.id().equals(ownerId)) {
                ScriptTask t = scriptTaskMapper.selectById(taskId);
                if (t != null && !isTaskCancelled(taskId)) {
                    int total = Math.max(t.getTotal() == null ? 0 : t.getTotal(), resp.count() == null ? 0 : resp.count());
                    patchTask(t, "done", "完成", resp.count() == null ? total : resp.count(), total, null);
                }
            }
            return resp;
        } catch (ApiException e) {
            if (!taskId.isEmpty() && user.id().equals(ownerId)) {
                ScriptTask t = scriptTaskMapper.selectById(taskId);
                if (t != null && !isTaskCancelled(taskId)) {
                    patchTask(t, "failed", "生成失败", t.getDone() == null ? 0 : t.getDone(),
                            t.getTotal() == null ? 0 : t.getTotal(), cut(e.getMessage(), 200));
                }
            }
            throw e;
        } catch (Exception e) {
            if (!taskId.isEmpty() && user.id().equals(ownerId)) {
                ScriptTask t = scriptTaskMapper.selectById(taskId);
                if (t != null && !isTaskCancelled(taskId)) {
                    patchTask(t, "failed", "生成失败", t.getDone() == null ? 0 : t.getDone(),
                            t.getTotal() == null ? 0 : t.getTotal(),
                            cut("服务异常: " + e.getClass().getSimpleName(), 200));
                }
            }
            throw e;
        }
    }

    /* ================= [V12] 分镜/镜头任务取消 ================= */

    /** 该 script_task 是否已被用户取消（并发集合，跨线程可见） */
    private boolean isTaskCancelled(String taskId) {
        return taskId != null && !taskId.isBlank() && cancelledTasks.contains(taskId);
    }

    /**
     * [V12] 取消「分镜生成」/「分镜镜头生成」这类 script_task。
     *
     * <p><b>为什么不能真的中断线程</b>：分镜生成同步跑在 HTTP 请求线程里、镜头生成跑在
     * {@link #lensExecutor} 里，两者此刻都阻塞在一次出网的 LLM 调用上。Java 无法安全掐断
     * 这种 I/O 等待（强行 interrupt 只会留下「已扣费但没有结果」的半成品）。所以采用
     * <b>协作式取消</b>：这里只落「取消意图」（内存集合 + DB 状态），工作线程在各自边界
     * 读到后自行放弃。语义上「最多再跑完当前这一个」，与一键流程的暂停边界完全一致。
     *
     * <p><b>退款口径（与用户确认）</b>：分镜脚本阶段的费用<b>不退</b>（那是已交付成果，
     * 与「取消一键流程不退分镜/镜头费」同一口径）；本方法因此 {@code refunded=0}。
     * 唯一真金白银的 180 分/镜视频费在 {@link #cancelVideo} 那条独立链路上，不在此处。
     *
     * @return 取消后的状态（stopped 表示是否真的拦下了后台工作）
     */
    public Dtos.ScriptTaskCancelResp cancelScriptTask(LoginUser user, String taskId) {
        if (taskId == null || taskId.isBlank()) {
            throw ApiException.badRequest("缺少任务 id");
        }
        ScriptTask t = scriptTaskMapper.selectById(taskId);
        if (t == null) {
            throw ApiException.notFound("任务不存在");
        }
        if (!user.id().equals(t.getUserId()) && !user.isAdmin()) {
            throw ApiException.forbidden("无权操作该任务");
        }
        /* 已判定过终态的不再重复取消（前端是就地二次确认，重复点也要幂等） */
        if ("done".equals(t.getStatus())) {
            throw ApiException.badRequest("该任务已完成，无法取消");
        }
        if ("failed".equals(t.getStatus())) {
            throw ApiException.badRequest("该任务已失败，无法取消");
        }
        if ("suspended".equals(t.getStatus())) {
            throw ApiException.badRequest("该任务已取消");
        }
        /* ③ 一笔视频预扣费也不会漏：若该任务所属流程/分镜有「在飞」的视频，交由一键流程的
           cancel 处理；单独任务这里的镜头阶段不产生预扣费，故 refunded 恒为 0。 */
        boolean stopped = "running".equals(t.getStatus());
        cancelledTasks.add(taskId);     /* 先登记意图，再落状态：避免线程在读状态前抢跑去写分镜 */
        patchTaskNonOverwriting(taskId, "已取消", "用户取消");
        /* [v184] 父子任务（五阶段工作流）：取消父任务时把子任务一并落成已取消。
           为什么必须有这一段：任务中心已把 5 个阶段子任务折叠到父卡下，
           父卡显示「已取消」而展开的子阶段还挂「进行中」= 用户会以为没真停。
           子任务本身不驱动执行（编排线程只看下面登记的取消标志），这里只是**状态对齐**。 */
        try {
            scriptTaskMapper.update(null, new LambdaUpdateWrapper<ScriptTask>()
                    .set(ScriptTask::getStatus, "suspended")
                    .set(ScriptTask::getCurrentStep, "已取消")
                    .set(ScriptTask::getUpdatedAt, new Date())
                    .eq(ScriptTask::getParentId, taskId)
                    .in(ScriptTask::getStatus, "running", "pending"));
        } catch (Exception ce) {
            log.warn("[v184] 子任务状态对齐失败 task={} err={}", taskId, ce.toString());
        }
        log.info("[V12] 分镜类任务已取消 task={} label={} stopped={}",
                taskId, t.getTaskLabel(), stopped);
        ScriptTask fresh = scriptTaskMapper.selectById(taskId);
        return new Dtos.ScriptTaskCancelResp(true,
                fresh == null ? "suspended" : nz(fresh.getStatus()),
                fresh == null ? "用户取消" : nz(fresh.getCurrentStep()),
                stopped, 0);
    }

    /**
     * [V12] 只写「取消」相关的三个字段，<b>绝不覆盖</b>已落地的终态。
     *
     * <p>为什么要加 {@code .eq(status, expected)} 条件更新：取消与工作线程的收尾可能并发——
     * 用户点取消的同一瞬间线程正好写完了 {@code done}，若不带条件就会把一条
     * 「已经成功产出分镜」的任务改回「已取消」，用户会以为白跑了。
     */
    private void patchTaskNonOverwriting(String taskId, String step, String error) {
        try {
            scriptTaskMapper.update(null, new LambdaUpdateWrapper<ScriptTask>()
                    .set(ScriptTask::getStatus, "suspended")
                    .set(ScriptTask::getCurrentStep, step)
                    .set(ScriptTask::getError, error)
                    .set(ScriptTask::getUpdatedAt, new Date())
                    .eq(ScriptTask::getId, taskId)
                    .in(ScriptTask::getStatus, "running", "pending"));
        } catch (Exception e) {
            log.warn("[V12] 标记任务取消失败 task={}: {}", taskId, e.getMessage());
        }
    }

    /** 取当前用户余额（构造「已取消」响应时用，避免返回 null 让前端显示成 0） */
    private int currentCredits(LoginUser user) {
        User u = userMapper.selectById(user.id());
        return u == null || u.getCredits() == null ? 0 : u.getCredits();
    }

    /** 截断到指定长度 */
    private static String cut(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max);
    }

    /** 回写 script_tasks（done/currentStep/done/total/error） */
    private void patchTask(ScriptTask t, String status, String step, Integer done, Integer total, String error) {        try {
            if (status != null) {
                t.setStatus(status);
            }
            if (step != null) {
                t.setCurrentStep(step);
            }
            if (done != null) {
                t.setDone(done);
            }
            if (total != null && total > 0) {
                t.setTotal(total);
            }
            if (error != null) {
                t.setError(error);
            }
            t.setUpdatedAt(new Date());
            scriptTaskMapper.updateById(t);
        } catch (Exception ex) {
            // 状态回写失败不阻断主流程
        }
    }

    /**
     * [V9] 登记「分镜镜头生成」子任务，返回子任务 id。
     * <p>为什么需要它：分镜生成任务置 done 时，镜头其实还在后台线程池里逐个跑
     * （单个分镜一次 LLM 调用实测 200~600s），用户看到「分镜生成已完成」却发现
     * 大部分分镜没有镜头，会以为功能坏了。单独登记一个子任务，任务中心就能显示
     * 「分镜镜头 2/5」的实时进度。
     * <p>登记失败不影响镜头生成（仅记日志），最坏退化为「无任务提示」的旧行为。
     */
    private String registerLensTask(LoginUser user, String projectId, int totalShots,
                                    String modelName, String parentTaskId) {
        try {
            ScriptTask t = new ScriptTask();
            t.setId(Secure.uuid());
            t.setUserId(user.id());
            t.setProjectId(projectId);
            t.setParentId(parentTaskId == null || parentTaskId.isBlank() ? null : parentTaskId);
            t.setModelName(modelName);
            t.setTaskLabel("分镜镜头生成");
            t.setTotal(Math.max(1, totalShots));
            t.setDone(0);
            t.setCurrentStep("镜头生成中");
            t.setStatus("running");
            Date now = new Date();
            t.setCreatedAt(now);
            t.setUpdatedAt(now);
            scriptTaskMapper.insert(t);
            return t.getId();
        } catch (Exception e) {
            log.warn("[V9] 登记镜头子任务失败（不阻断镜头生成）: {}", e.getMessage());
            return "";
        }
    }

    /**
     * [V9] 每完成一个分镜的镜头生成就推进一次子任务进度；全部完成则置 done。
     * <p>并发安全：用 DB 原子自增（{@code done = done + 1}）而不是「读-改-写」，
     * 避免 3 个工作线程同时回写导致计数丢失。
     */
    private void bumpLensTaskProgress(String lensTaskId, int totalShots) {
        bumpLensTaskProgress(lensTaskId, totalShots, false);
    }

    /**
     * [V12] 推进镜头子任务进度。
     *
     * @param cancelled true 表示这次是因为「任务被取消」而跳过的，不算完成一个镜头
     *                  （不能把 done+1，否则取消后进度条还会往前跳，用户以为没停）。
     */
    private void bumpLensTaskProgress(String lensTaskId, int totalShots, boolean cancelled) {
        if (lensTaskId == null || lensTaskId.isBlank()) {
            return;
        }
        try {
            ScriptTask t = scriptTaskMapper.selectById(lensTaskId);
            if (t == null) {
                return;
            }
            /* [V12] 已被取消：只刷 updated_at，绝不改 status/进度（保持「已取消」不被动摇） */
            if (cancelled || isTaskCancelled(lensTaskId)) {
                scriptTaskMapper.update(null, new LambdaUpdateWrapper<ScriptTask>()
                        .set(ScriptTask::getUpdatedAt, new Date())
                        .eq(ScriptTask::getId, lensTaskId));
                return;
            }
            int newDone = (t.getDone() == null ? 0 : t.getDone()) + 1;
            int total = Math.max(1, totalShots);
            boolean allDone = newDone >= total;
            scriptTaskMapper.update(null, new LambdaUpdateWrapper<ScriptTask>()
                    .set(ScriptTask::getDone, Math.min(newDone, total))
                    .set(ScriptTask::getCurrentStep, allDone ? "完成" : "镜头生成中")
                    .set(ScriptTask::getStatus, allDone ? "done" : "running")
                    .set(ScriptTask::getUpdatedAt, new Date())
                    .eq(ScriptTask::getId, lensTaskId));
        } catch (Exception e) {
            // 进度回写失败不阻断生成
        }
    }

    private Dtos.ShotsGenResp generateInternal(LoginUser user, Dtos.ShotsGenReq req) {
        return generateInternal(user, req, true);
    }

    /** [V10] autoLens=false 时跳过「自动提交后台镜头生成」，供一键流程图自行编排（避免重复生成） */
    private Dtos.ShotsGenResp generateInternal(LoginUser user, Dtos.ShotsGenReq req, boolean autoLens) {
        String projectId = req.projectId() == null ? "" : req.projectId();
        if (projectId.isEmpty()) {
            throw ApiException.badRequest("缺少 projectId");
        }
        Project project = projectService.requireOwned(projectId, user);
        double targetDuration = pos(req.targetDuration(), 60);
        double dialogueSpeed = pos(req.dialogueSpeed(), 1.25);
        double sceneTargetDuration = pos(req.sceneTargetDuration(), 15);
        double sceneMaxDuration = pos(req.sceneMaxDuration(), 18);
        double shotAvgDuration = pos(req.shotAvgDuration(), 15.0);
        /* [v193-需求2] 分镜最大时长默认值 30 → 18 秒（与前端的表单默认值/兜底值三处对齐）。
           注意：上面的 sceneMaxDuration 默认值也是 18，但那是已废弃的「幕时长」字段，
           与本字段语义无关，不要混淆。 */
        double shotMaxDuration = pos(req.shotMaxDuration(), 18.0);
        /* [v139] 三层时长语义：targetDuration=剧集总时长；shotAvg/shotMax=**每个分镜**的时长；
           lensAvg/lensMax=**每个镜头**（lens）的时长。旧 sceneTarget/sceneMax（幕时长）已废弃，
           仅保留字段兼容，不再参与计算（此前它被错当成"分镜时长"，与 shotAvg 语义打架）。 */
        double lensAvgDuration = pos(req.lensAvgDuration(), 2.0);
        double lensMaxDuration = pos(req.lensMaxDuration(), 5.0);
        int shotCountLimit = req.shotCountLimit() == null ? 0 : req.shotCountLimit();
        int customShotCount = req.customShotCount() == null ? 0 : req.customShotCount();
        int effCountLimit = shotCountLimit == -1 ? customShotCount : shotCountLimit;
        /* [v147] 分镜数改为**按每幕对白字数自动分配**（不再按时长反算整集总数）。
           旧逻辑的致命缺陷：maxShots 是「整集 SB 总数」，再按幕均分成 perSceneRows。
           当用户指定值 < 幕数时（实测：指定 4、共 6 幕），perSceneRows=ceil(4/6)=1，
           只有前 4 幕分到 1 个、SC05/SC06 直接**分到 0 个分镜**（整幕丢失）。
           现改为：先按每幕对白的实际时长（字数 / 语速）算出该幕「需要」几个分镜，
           再按幕分配，且**每幕保底 1 个**。用户显式指定数量时仍以用户为准（保底不变）。
           每秒字数口径与 prompt 里的 dialogueSpeed 约束一致：charsPerSec = dialogueSpeed * 3。 */
        double charsPerSec = Math.max(1.0, dialogueSpeed * 3.0);
        String modelCode = req.model() == null ? "" : req.model().trim();
        String extraPrompt = req.prompt() == null ? "" : req.prompt().trim();

        List<Episode> allEps = episodeMapper.selectList(new LambdaQueryWrapper<Episode>()
                .eq(Episode::getProjectId, projectId)
                .orderByAsc(Episode::getEpisodeNo));
        if (allEps.isEmpty()) {
            throw ApiException.badRequest("请先生成剧本/集-幕，再进行分镜生成");
        }
        Episode targetEp = null;
        if (req.episodeId() != null && !req.episodeId().isBlank()) {
            for (Episode e : allEps) {
                if (e.getId().equals(req.episodeId())) {
                    targetEp = e;
                    break;
                }
            }
        }
        if (targetEp == null) {
            targetEp = allEps.get(0);
        }
        List<Scene> scenes = sceneMapper.selectList(new LambdaQueryWrapper<Scene>()
                .eq(Scene::getEpisodeId, targetEp.getId())
                .orderByAsc(Scene::getSceneNo));
        if (scenes.isEmpty()) {
            throw ApiException.badRequest("该剧集暂无场景，请先生成剧本/集-幕");
        }
        /* [v147] 分镜数量：按每幕对白字数自动分配（每幕保底 1 个）。
           shotQuota[i] = 第 i 幕应生成的分镜数；totalShots = Σ shotQuota = 整集合计分镜数。
           每个分镜承载的对白时长上限 = shotAvgDuration × charsPerSec（字数）。
           用户显式指定分镜总数（effCountLimit>0）时，按各幕权重把该总数摊到幕上（保底 1）。 */
        int[] shotQuota = computeSceneShotQuota(scenes, shotAvgDuration, charsPerSec, effCountLimit);
        int quotaSum = 0;
        for (int q : shotQuota) {
            quotaSum += q;
        }
        /* [v175-需求3] 时长托底：用户填了 targetDuration 却得到 4 个分镜（明显偏少），根因是
           v147 把「分镜数」从「按总时长反算」改成「按对白句数」后，targetDuration 完全被忽略。
           实测 120s / shotAvg 15s = 8 才是用户的预期下限。这里加一道**时长托底**：当对白配额
           之和 < targetDuration/shAvg 时，按对白权重把差额分到各幕（不破坏每幕保底 1 的规则）。
           用户显式指定 effCountLimit 时不动——那是硬性约束。
           同步给 LLM 传 durationFloor 提示，让模型知道「最低不能少于多少」。 */
        int durationFloor = (int) Math.max(0, Math.ceil(targetDuration / Math.max(0.1, shotAvgDuration)));
        if (effCountLimit <= 0 && durationFloor > quotaSum) {
            int need = durationFloor - quotaSum;
            double[] weight = new double[scenes.size()];
            for (int i = 0; i < scenes.size(); i++) {
                weight[i] = lensService.scriptUnits(nz(scenes.get(i).getContent())).size();
            }
            Integer[] order = new Integer[scenes.size()];
            for (int i = 0; i < scenes.size(); i++) {
                order[i] = i;
            }
            final double[] wFinal = weight;
            java.util.Arrays.sort(order, (a, b) -> Double.compare(wFinal[b], wFinal[a]));
            /* 先按权重取整，余数轮流补（最大余数法） */
            double totalW = 0;
            for (double w : weight) {
                totalW += w;
            }
            if (totalW <= 0) {
                /* 全幕无对白 → 差额均分 */
                for (int i = 0; i < need; i++) {
                    shotQuota[i % scenes.size()]++;
                }
            } else {
                double[] exact = new double[scenes.size()];
                int used = 0;
                for (int idx = 0; idx < order.length; idx++) {
                    int i = order[idx];
                    exact[i] = need * weight[i] / totalW;
                    int add = (int) Math.floor(exact[i]);
                    shotQuota[i] += add;
                    used += add;
                }
                int left = need - used;
                for (int k = 0; k < left; k++) {
                    shotQuota[order[k % order.length]]++;
                }
            }
            quotaSum = durationFloor;
        }
        int maxShots = effCountLimit > 0 ? effCountLimit : quotaSum;
        BillingConfig rule = billingConfigMapper.selectById("storyboard");
        double mul = rule == null || rule.getTokenMultiplier() == null ? 1.2 : rule.getTokenMultiplier().doubleValue();
        double t2c = rule == null || rule.getTokenToCredit() == null ? 0.001 : rule.getTokenToCredit().doubleValue();
        int tokens = 40000 + ThreadLocalRandom.current().nextInt(30000);

        boolean simulated = false;
        String usedModelName = "Storyboard-LLM";
        String providerName = "文心大模型";
        String llmFailMsg = "";
        List<GenShot> genShots = new ArrayList<>();
        if (!modelCode.isEmpty()) {
            ModelCatalog modelRow = catalogMapper.selectOne(new LambdaQueryWrapper<ModelCatalog>()
                    .eq(ModelCatalog::getModelCode, modelCode)
                    .eq(ModelCatalog::getStatus, "enabled")
                    .last("limit 1"));
            if (modelRow == null) {
                throw ApiException.badRequest("所选模型不可用，请选择其他模型");
            }
            if (!"chat".equals(modelRow.getModelType())) {
                throw ApiException.badRequest("请选择文本对话类型模型生成分镜");
            }
            usedModelName = modelRow.getModelName() == null || modelRow.getModelName().isBlank()
                    ? modelCode : modelRow.getModelName();
            StringBuilder sb = new StringBuilder();
            for (Scene sc : scenes) {
                String dayNight = "day".equals(sc.getDayNight()) ? "日" : "夜";
                String io = "indoor".equals(sc.getIndoorOutdoor()) ? "内" : "外";
                /* [v138] 原为 slice(content, 200)：整幕 1300+ 字只喂前 200 字 →
                   分镜内容天然不贴合剧本。现放大到 1500 字，让分镜拆分器看到完整剧本。 */
                sb.append("第").append(sc.getSceneNo()).append("幕《").append(nz(sc.getTitle())).append("》(")
                        .append(dayNight).append(io).append(")：")
                        .append(slice(nz(sc.getContent()), 1500)).append('\n');
            }
            String sceneCtx = sb.toString();
            /* [v149] 逐幕列出「该幕几句对白 → 应拆几个分镜」，让 LLM 按「每分镜 3-4 句对白」
               切分，而不是按字数把一幕拆成一堆只含一句台词的分镜。每幕保底 1 个。 */
            StringBuilder quotaHint = new StringBuilder();
            int quotaIdx = 0;
            for (Scene sc : scenes) {
                int need = quotaIdx < shotQuota.length ? shotQuota[quotaIdx] : 1;
                int units = lensService.scriptUnits(nz(sc.getContent())).size();
                quotaHint.append("  · 第").append(sc.getSceneNo()).append("幕《").append(nz(sc.getTitle()))
                        .append("》：共 ").append(units).append(" 句对白/旁白 → 拆 ").append(need)
                        .append(" 个分镜\n");
                quotaIdx++;
            }
            String countHint = effCountLimit > 0
                    ? "**分镜总数必须为 " + maxShots + " 个**（由用户指定），各幕分配参考：\n"
                    + quotaHint
                    + "  · 若某幕对白过多，可适当增加该幕分镜数，但总数须保持 " + maxShots + " 个\n"
                    /* [v175-需求3] 时长托底透传：用户填了 120s + 默认 shotAvg 15s，
                       配额对白不够会被托底到 8。提示 LLM 「为什么是 8」避免被错认为「凑数」 */
                    + (durationFloor > 0 ? "  · 提示：用户设定的剧集总时长 " + (int) targetDuration
                            + "s / 单分镜目标 " + shotAvgDuration + "s = 至少 " + durationFloor + " 个分镜（硬下限）\n" : "")
                    : ("**每个分镜承载 3-4 句对白/旁白（硬规则），据此逐幕分配分镜数**"
                    /* [v175-需求3] 时长托底提示：把 targetDuration/shotAvg 算出的硬下限明确写出来 */
                    + (durationFloor > 0 ? "，且**总分镜数不得少于 " + durationFloor + " 个**（剧集时长 "
                            + (int) targetDuration + "s / 单分镜目标 " + shotAvgDuration + "s 的硬下限）" : "")
                    + "，合计 " + maxShots + " 个：\n")
                    + quotaHint
                    + "  · **一个分镜 = 3-4 句对白**：一幕有 7 句 → 拆 2 个分镜（4 句 + 3 句）；\n"
                    + "    有 10 句 → 拆 3 个（4+3+3）；有 12 句 → 拆 3 个（4+4+4）；只有 3 句 → 就 1 个分镜\n"
                    + "  · **严禁把一个分镜拆成每镜只有 1-2 句台词的碎片**（那样一个 10 秒分镜里只有一句台词，是错的）\n"
                    + "  · **严禁把多幕对白塞进一个分镜，也严禁让任何一幕没有分镜**\n"
                    /* [v175-需求3] 时长托底分支的对齐解释 */
                    + (durationFloor > 0
                        ? "  · 若对白句数不足以填到 " + durationFloor + " 个，请把动作/情境描写拉长以补足每分镜的画面容量，\n"
                          + "    禁止把多个分镜拼成「一句台词的片段」。\n"
                        : "");
            /* [v174-需求9] 内置文案 + 后台模板覆盖（node=storyboard）。
               可用占位符：{episodeTitle}{sceneCtx}{sceneCount}{shotAvg}{shotMax}{lensAvg}{lensMax}
               {countHint}{dialogueSpeed}{dialogueMaxChars}{extraPrompt} */
            String defaultPrompt = "你是专业短剧分镜师。请将以下剧集内容拆分为分镜脚本（逐镜头）。\n剧集：《"
                    + nz(targetEp.getTitle()) + "》\n场景内容：\n" + sceneCtx + "\n\n参数要求：\n"
                    + "- **分镜数由「对白句数」决定（每分镜 3-4 句），不按总时长反算**（共 "
                    + scenes.size() + " 幕，逐幕分配，不要每幕都用同一个数量）\n"
                    /* [v193-需求3] 时长口径改写的核心：不再要求「每个分镜都凑到目标时长」，
                       而是让 LLM 按剧本实际内容量决定。用户原话：「目标时长虽然是 15 秒，但不能
                       每个分镜都硬凑 15 秒内容，而是要根据剧本的实际设定生成多少秒，这个由大模型决定」。 */
                    + "- **每个分镜的 durationSec 由你按这一幕的剧情容量自己决定**："
                    + "参考「分镜目标时长 " + shotAvgDuration + " 秒」上下浮动，"
                    + "内容单薄的幕（如只有一两句短台词、一个过渡动作）给 4~8 秒，"
                    + "内容密集的幕（多句对白 + 明显动作冲突）给到接近 " + shotMaxDuration + " 秒，"
                    + "**不要为了对齐某个数字硬凑内容、也不要把该短的分镜拉长**\n"
                    + "- **硬上限 " + shotMaxDuration + " 秒**：任何分镜的 durationSec 不得超过它；"
                    + "同时 durationSec 必须**至少够把该分镜的 dialogue 按 " + dialogueSpeed
                    + " 倍语速读完**（每分镜对白不超过 " + Math.round(shotMaxDuration * dialogueSpeed * 3)
                    + " 字），读不完就是时长给短了\n"
                    /* [v271-fix] 这里原来写的是「每个镜头时长目标 lensAvg、最大 lensMax
                       （durationSec 取 0.5 的倍数，不超 lensMax）」。问题：lensMax 是**镜头级**
                       口径，套到**分镜级**的 durationSec 上，会和上面「每分镜 3-4 句 / 不超过
                       dialogueMaxChars 字」正面冲突 —— 18 分镜 × 5 秒只有 90 秒，装不下 1000+ 字台词，
                       模型只能靠砍台词来迁就 5 秒，用户看到的就是「台词变短、丢句」。
                       镜头拆分由 LensService 在后面单独做，这里根本不该把镜头时长告诉模型。 */
                    + "- durationSec 指的是**这一个分镜**的总时长，必须够把它自己的 dialogue 按 "
                    + dialogueSpeed + "x 语速读完；分镜内部怎么切镜头由系统处理，你不用输出\n"
                    + countHint
                    + "- **title 必须是语义化的画面标题（如「林深闯入密室」「镜墟拒绝指令」），严禁「全景·固定」「镜头1」这类机位/序号拼接**\n"
                    + "- **剧本里每一行「【旁白】…」和每一行「角色：台词」都必须分派到某个分镜，一条都不许遗漏、不许改写或缩写**\n"
                    + "  · 对白 + 旁白统一写入 dialogue，以换行分隔。角色台词保留原格式，旁白加（旁白）前缀\n"
                    + "    （例：`林深：执行归零` + `（旁白）2147 年深夜`）\n"
                    /* [v193-需求3] 字数上限口径从 shotAvg 改为 shotMax：既然分镜时长由 LLM
                       按内容定、上限是 shotMax，台词长度上限就必须对齐同一个上限，
                       否则「不许写超过 56 字」与「可以给到 18 秒」互相矛盾。 */
                    + "- **对白按语速 " + dialogueSpeed + "x 控制长度（每分镜对白不超过 "
                    + Math.round(shotMaxDuration * dialogueSpeed * 3) + " 字）**"
                    + (extraPrompt.isEmpty() ? "" : "\n- 补充要求：" + extraPrompt) + "\n"
                    + "- 每镜头标注出场角色的起始状态(startCharacterState)与终止状态(endCharacterState)，格式如「林晚晚：平静→愤怒」或空串\n\n"
                    + "严格只返回一个 JSON 对象，禁止任何额外文字或 markdown 代码块标记，结构：\n"
                    + "{\"shots\":[{\"title\":\"语义化画面标题\",\"shotSize\":\"景别\",\"cameraMovement\":\"运镜\","
                    + "\"composition\":\"构图\","
                    + "\"visualDescription\":\"画面描述\",\"motionDescription\":\"运动描述\",\"characterAction\":\"人物动作\","
                    + "\"dialogue\":\"角色：台词（旁白用（旁白）前缀）\",\"voiceRate\":4,"
                    + "\"lightingTone\":\"光影色调\",\"comicEffect\":\"漫画特效\","
                    + "\"transition\":\"转场\",\"remark\":\"备注\","
                    /* [v271-fix] durationSec 示例值不再写死 2.0/8.0 —— 示例值本身就是强暗示，
                       写死会与「目标 shotAvg 秒」互相拉扯（实测报文里是 2.0，模型就倾向给 2 秒）。
                       直接用目标值代入，示例与要求天然一致。 */
                    + "\"durationSec\":" + shotAvgDuration + ","
                    + "\"startCharacterState\":\"角色起始状态\","
                    + "\"endCharacterState\":\"角色终止状态\"}]}";
            /* 变量多于 10 对，Map.of 放不下 → 用 LinkedHashMap */
            Map<String, String> sbVars = new LinkedHashMap<>();
            sbVars.put("episodeTitle", nz(targetEp.getTitle()));
            sbVars.put("sceneCtx", sceneCtx == null ? "" : sceneCtx);
            sbVars.put("sceneCount", String.valueOf(scenes.size()));
            sbVars.put("shotAvg", String.valueOf(shotAvgDuration));
            sbVars.put("shotMax", String.valueOf(shotMaxDuration));
            sbVars.put("lensAvg", String.valueOf(lensAvgDuration));
            sbVars.put("lensMax", String.valueOf(lensMaxDuration));
            sbVars.put("countHint", countHint == null ? "" : countHint);
            sbVars.put("dialogueSpeed", String.valueOf(dialogueSpeed));
            /* [v193-需求3] dialogueMaxChars 同步对齐 shotMax 口径（与 prompt 文案一致） */
            sbVars.put("dialogueMaxChars", String.valueOf(Math.round(shotMaxDuration * dialogueSpeed * 3)));
            sbVars.put("extraPromptPart", (extraPrompt == null || extraPrompt.isEmpty())
                    ? "" : "\n- 补充要求：" + extraPrompt);
            String prompt = promptTemplateService.applyOrDefault(PromptTemplateService.NODE_STORYBOARD,
                    defaultPrompt, sbVars);
            /* [v271] 追加项目选定的 skill（内容方法论：词库、轴线、反应镜、语速、自检规则）。
               无可用 skill → 返回 null → prompt 原样，行为与改造前完全一致。
               放在模板之后：模板管「分几镜、字段长什么样」，skill 管「按什么口径写」，
               后者更细，冲突时应当以它为准，所以拼在最后并显式声明优先级。 */
            String skillBlock = skillLibraryService.renderForNode(
                    PromptTemplateService.NODE_STORYBOARD, projectId, user.tenantId());
            if (skillBlock != null && !skillBlock.isBlank()) {
                /* [v271] 拼接时必须补两件事，缺一件这个 skill 就白装：
                   ① **输出格式优先级**：skill 原文写「固定输出表头…必须表格，不自由发挥」，
                      而本系统要的是纯 JSON。不显式声明的话模型照 skill 输出 markdown 表格 →
                      parseShotsJson 直接抛异常，用户看到的是「分镜生成失败」。这是最要命的一种冲突。
                   ② **列 → JSON 字段映射**：skill 的列名（构图/光影色调/配音语速…）与字段名不同，
                      不给映射模型不会自己对应，结果就是 record 里新加的 5 个字段全空。 */
                prompt = prompt + "\n\n以下为本次启用的技能口径。"
                        + "与上面的要求冲突时**以技能口径为准**，但下面三条一律例外：\n"
                        + "  ① **输出格式**：必须严格按上面指定的 JSON 结构返回；技能里写的「表格」只是"
                        + "说明需要哪些列，**不要真的输出 markdown 表格、不要输出散文、不要加代码块标记**。\n"
                        + "  ② **时长**：技能「时长」列给的秒数区间只作参考，实际一律按上面系统要求的"
                        + "「目标 " + shotAvgDuration + " 秒、上限 " + shotMaxDuration + " 秒、"
                        + "且必须够把该分镜台词读完」来定 —— 技能给的 0.5~6 秒是单镜头节奏，"
                        + "本系统一个分镜要装 3-4 句对白，照抄会把台词挤掉。\n"
                        + "  ③ **台词写法**：dialogue 里**只写台词正文**（角色名：台词；旁白加（旁白）前缀），"
                        + "不要加【口播：】【字幕：】【内心独白：】这类标记 —— "
                        + "dialogue 会直接送配音，加了标记配音会把「口播」念出来。\n"
                        + "技能里的列必须按下面对应关系写成 JSON 字段（字段名一个字都不能改）：\n"
                        + "  时长→durationSec｜景别→shotSize｜运镜→cameraMovement｜"
                        + "构图→composition｜画面内容→visualDescription｜运动→motionDescription｜"
                        + "人物动作→characterAction｜台词/字幕→dialogue｜"
                        + "配音语速→voiceRate（填数字，单位**字/秒**，如 4 或 5.5，**绝对不要填倍率**）｜"
                        + "光影色调→lightingTone｜漫画特效→comicEffect｜转场→transition｜备注→remark\n"
                        + "技能「备注」列的【钩子镜头】【反应镜】【悬念留白】等标记写进 remark 字段。"
                        + "镜号不用输出（系统按数组顺序自动编号）。"
                        + skillBlock;
            }
            ModelGatewayService.ChatResult res = gateway.invokeChat(modelRow, prompt, user.id(), "分镜脚本", null);
            if (res.provider() != null && res.provider().getName() != null && !res.provider().getName().isBlank()) {
                providerName = res.provider().getName();
            }
            if (res.ok() && !res.simulated()) {
                String content = res.content() == null ? "" : res.content();
                try {
                    List<GenShot> parsed = parseShotsJson(content, shotMaxDuration, shotAvgDuration, dialogueSpeed);
                    if (!parsed.isEmpty()) {
                        genShots = parsed;
                        if (effCountLimit > 0 && genShots.size() > effCountLimit) {
                            genShots = new ArrayList<>(genShots.subList(0, effCountLimit));
                        }
                        /* [v140] 宽松上限 2× 自动计算值，防止极端（实测 LLM 曾拆出 47 个）。
                           [v149] 上限改为「配额总和的 2 倍」，不再截断到 maxShots ——
                           每分镜 3-4 句对白后分镜数天然变少，而 LLM 偶发切碎需靠归并处理，
                           若在此提前截断会把后半幕的分镜整段丢掉。归并在下方 enforceShotQuota 里做。 */
                        int softCap = Math.max(1, quotaSum) * 2;
                        if (genShots.size() > softCap) {
                            log.warn("[v149] LLM 返回 {} 个分镜，超过配额总和 {} 的 2 倍（{}），取前 {}",
                                    genShots.size(), quotaSum, softCap, softCap);
                            genShots = new ArrayList<>(genShots.subList(0, softCap));
                        }
                        Integer tt = res.totalTokens();
                        tokens = (tt == null || tt <= 0)
                                ? (int) Math.ceil((prompt.length() + content.length()) / 1.6) : tt;
                    } else {
                        llmFailMsg = "LLM 返回内容为空";
                    }
                } catch (Exception e) {
                    llmFailMsg = "LLM 返回 JSON 解析失败";
                }
            } else if (res.simulated()) {
                simulated = true;
            } else {
                llmFailMsg = slice(res.reason() == null ? "LLM 渠道调用失败" : res.reason(), 200);
            }
        }
        /* [v149] 幕归属数组：LLM 路径由强制归并一并产出（避免二次分配错位）；本地兜底走配额分配。 */
        int[] sceneOfShot;
        if (genShots.isEmpty()) {
            /* [v139] 本地兜底按「剧集总时长/分镜时长」算分镜数（不再用幕时长） */
            genShots = localSplitShots(scenes, targetDuration, shotAvgDuration, shotMaxDuration,
                    effCountLimit, dialogueSpeed, maxShots);
            sceneOfShot = mapShotsToScenes(genShots.size(), shotQuota);
        } else {
            /* [v149] 强制对齐「每分镜 3-4 句对白」：LLM 若把一幕切得过碎（实测 7 句对白拆成
               6 个分镜、每镜 1 句），就把同一幕的多个分镜**归并**回配额数（画面字段取内容最
               丰富的一个，台词由 assignScriptToShots 按新分镜数重新切分）。
               这样即使 LLM 不听话，落库的分镜也一定满足「3-4 句对白」。 */
            QuotaAlign aligned = enforceShotQuota(genShots, scenes, shotQuota,
                    effCountLimit, shotMaxDuration, shotAvgDuration);
            genShots = aligned.shots();
            sceneOfShot = aligned.sceneOfShot();
        }

        int cost = Math.max(1, (int) Math.round(tokens * mul * t2c));
        User fresh = userMapper.selectById(user.id());
        if (fresh == null || fresh.getCredits() == null || fresh.getCredits() < cost) {
            throw ApiException.badRequest("积分不足（需 " + cost + "），请先充值");
        }
        /* [v187][bugfix-扣费乐观锁] 🔴 原子扣费 + 回读。
           原「读旧值 + eq(credits,旧值)」并发下第二个请求 0 行 → 抛 409「积分扣费冲突，请重试」——
           用户批量提交多个分镜时中途报错、只能手点重试，且报的错跟真实原因（余额）无关。
           现在 **0 行 = 余额不足**，据实报「积分不足」；`newBalance` 必须回读（写流水 balance_after 用）。 */
        int deducted = userMapper.update(null, new LambdaUpdateWrapper<User>()
                .setSql("credits = credits - " + cost)
                .eq(User::getId, user.id())
                .ge(User::getCredits, cost));
        if (deducted == 0) {
            throw ApiException.badRequest("积分不足（需 " + cost + "），请先充值");
        }
        User paid = userMapper.selectById(user.id());
        int newBalance = paid == null || paid.getCredits() == null ? 0 : paid.getCredits();
        List<String> sceneIds = new ArrayList<>();
        for (Scene s : scenes) {
            sceneIds.add(s.getId());
        }
        if (!sceneIds.isEmpty()) {
            /* 注意：deleteShotsStorage 内部已连坐清理分镜镜头 + 视频历史 + 资产引用（[v120c/d]），
               所以此处不需要再单独删 shot_lenses。 */
            projectService.deleteShotsStorage(new LambdaQueryWrapper<Shot>().in(Shot::getSceneId, sceneIds));
            shotMapper.delete(new LambdaQueryWrapper<Shot>().in(Shot::getSceneId, sceneIds));
        }
        String[] voices = {"青年男声", "青年女声", "成熟男声", "成熟女声"};
        /* [v147] sceneOfShot[i] = 第 i 个分镜属于哪一幕（已在上面按 LLM 归并/本地配额算出）；
           rowBase[i] = 它在所属幕内的序号（从 0 起）—— assignScriptToShots 靠它决定取第几段台词。 */
        int[] rowBase = new int[genShots.size()];
        {
            int[] seen = new int[scenes.size()];
            for (int i = 0; i < genShots.size(); i++) {
                int si = sceneOfShot[i];
                rowBase[i] = seen[si]++;
            }
        }
        Date now = new Date();
        ObjectNode gpJson = om.createObjectNode();
        gpJson.put("targetDuration", targetDuration);
        gpJson.put("dialogueSpeed", dialogueSpeed);
        gpJson.put("sceneTargetDuration", sceneTargetDuration);
        gpJson.put("sceneMaxDuration", sceneMaxDuration);
        gpJson.put("shotAvgDuration", shotAvgDuration);
        gpJson.put("shotMaxDuration", shotMaxDuration);
        gpJson.put("shotCountLimit", effCountLimit);
        gpJson.put("model", modelCode);
        gpJson.put("generatedAt", Secure.fmtCn(now));
        String gp = gpJson.toString();
        int inserted = 0;
        /* [v138] 旁白/对白以剧本片段为准（越界的 LLM 输出不采纳，见 assignScriptToShots）。
           [v140] 旁白不再独立字段，统一合入 originalDialogue 加（旁白）前缀。 */
        Map<Integer, String> scriptAssign = assignScriptToShots(genShots, scenes, sceneOfShot, rowBase);
        List<String> newShotIds = new ArrayList<>();  /* [v138] 收集新分镜 id，用于同步生成镜头 */
        /* [V12] 协作式取消的**最后一道门禁**：LLM 已经跑完（费在上游已经花了），但用户中途
           点了取消时，按用户意图不能把这批分镜写进库、也不能自动联动镜头。
           放在插入循环之前，是为了不产生「取消了却多出一批分镜」的脏数据。 */
        String gateTaskId = req.taskId() == null ? "" : req.taskId().trim();
        if (isTaskCancelled(gateTaskId)) {
            log.info("[V12] 分镜生成已完成但任务已被取消，丢弃 {} 个分镜不落库 task={}", genShots.size(), gateTaskId);
            return new Dtos.ShotsGenResp(true, 0, 0,
                    currentCredits(user), 0, targetEp == null ? "" : targetEp.getId(), false,
                    "任务已取消", List.of());
        }
        for (int i = 0; i < genShots.size(); i++) {
            GenShot g = genShots.get(i);
            Scene sc = scenes.get(sceneOfShot[i]);
            Shot s = new Shot();
            s.setId(Secure.uuid());
            s.setProjectId(projectId);
            s.setSceneId(sc.getId());
            s.setUserId(user.id());
            s.setSceneNo(String.valueOf(sc.getSceneNo()));
            s.setShotNo(i + 1);
            s.setTitle(g.title().isEmpty() ? "镜头" + (i + 1) : slice(g.title(), 60));
            s.setShotSize(slice(nz(g.shotSize(), "全景"), 10));
            /* [v161] 运镜归一化到 DirectorDict.MOVEMENT 枚举。
               ⚠️ 原来这里是 `slice(nz(g.cameraMovement(), "固定"), 10)` —— 只截断不归一化，
               LLM 返回「缓慢推进」「推至瞳孔」这类自由文本会被原样落库（实测 shots 表 73% 是脏值）
               → 前端 9 项下拉框匹配不到 → 运镜字段显示空白（用户反馈「运镜没生成出来」）。
               归一化后「缓慢推进」→「推」、「跟拍」→「跟」、识别不了的 →「固定」。 */
            s.setCameraMovement(DirectorDict.normMovement(g.cameraMovement()));
            /* [v271] skill 带来的 5 个维度。模型没给就是空串，
               不做「猜一个默认值」—— 前端显示空白比显示假值好排查。 */
            s.setComposition(slice(nz(g.composition()), 32));
            s.setLightingTone(slice(nz(g.lightingTone()), 32));
            s.setComicEffect(slice(nz(g.comicEffect()), 32));
            s.setTransition(slice(nz(g.transition()), 32));
            s.setRemark(slice(nz(g.remark()), 200));
            s.setVisualDescription(slice(nz(g.visualDescription()), 500));
            s.setMotionDescription(slice(nz(g.motionDescription()), 300));
            s.setCameraMovementDescription("");
            s.setCharacterAction(slice(nz(g.characterAction()), 300));
            /* [v138] 台词以片段为准；[v140] 旁白已合入 originalDialogue（不再有 narration 列 */            String asgDlg = scriptAssign.get(i);
            s.setOriginalDialogue(slice(asgDlg != null && !asgDlg.isEmpty()
                    ? asgDlg : nz(g.dialogue()), 800));
            s.setNarration("");  /* [v140] 旁白已合入 originalDialogue */
            s.setDialogue(s.getOriginalDialogue());
            s.setSubtitleText(s.getOriginalDialogue());
            s.setPromptImage("");
            s.setPromptVideo(slice(nz(g.visualDescription()), 500));
            s.setTtsVoice(voices[i % voices.length]);
            /* [v271] 语速：以前恒 1.0。现在按 skill 给的 voiceRate（字/秒）换算成倍率。
               ⚠️ voiceRate 是「字/秒」不是倍率，直接写库会变成 4 倍速 —— 见 voiceRateToTtsSpeed 注释。
               没装 skill 时 voiceRate=0 → 仍是 1.0，行为不变。 */
            s.setTtsSpeed(BigDecimal.valueOf(voiceRateToTtsSpeed(g.voiceRate())));
            /* [v193-需求3] 分镜时长由 LLM 依剧本实际内容决定（g.durationSec()，在 parseShotsJson
               里已按剧本设定 + 台词读得完两条约束定好）。
               改动前（v149~v192）：无条件调 shotDurationForDialogue 重算且下界硬钳到 shotAvg →
               「每个分镜至少 15 秒」，LLM 给的 durationSec 被丢弃，台词少的幕也被硬撑到 15 秒。
               现在仅当 LLM 没给值（本地兜底路径 g.durationSec()=0）时才退回字数自适应。 */
            s.setDurationSec(BigDecimal.valueOf(finalShotDuration(
                    g.durationSec(), nz(s.getOriginalDialogue()), shotMaxDuration, shotAvgDuration, dialogueSpeed)));
            s.setStartCharacterState(slice(nz(g.startCharacterState()), 300));
            s.setEndCharacterState(slice(nz(g.endCharacterState()), 300));
            s.setStatus("pending");
            s.setVideoStatus("pending");
            s.setVoiceStatus("pending");
            s.setVideoProgress(0);
            s.setAssetMap("{}");
            s.setRefImages("[]");
            s.setLinkedAssets("[]");
            s.setGenerationParams(gp);
            s.setCreatedAt(now);
            s.setUpdatedAt(now);
            shotMapper.insert(s);
            newShotIds.add(s.getId());  /* [v138] */
            inserted++;
        }
        /* [v138] 分镜生成后**后台**联动生成镜头：
           ⚠️ 两处修正（实测踩到）：
             ① 模型：原先传 `new ShotLensGenReq(null,...)` → resolveChatModel(null) 在无 is_default
                的库里会回退到**任意一个** enabled chat 模型（实测回退到 glm-5.1），既不是用户选的
                模型，又慢到单镜 ~50s；现改为**沿用本次分镜脚本选择的同一个模型**。
             ② 同步→异步：N 个分镜 × 1 次 LLM 调用若在同一请求里串行执行，
                /shots/generate 会长时间不返回（前端超时）；现提交到独立线程池后台执行，
                HTTP 立即返回，镜头在后台逐步补齐，失败仅记日志不阻断分镜本身。
           [V9] ③ 任务可见性（用户 2026-10-10 反馈：「分镜生成完成了，但镜头没出来，以为坏了」）：
                根因是**分镜任务的 done 只代表分镜脚本好了**，镜头其实还在后台逐个跑
                （单个镜头一次 LLM 调用实测 200~600s，3 线程跑完整集最坏 30~50 分钟）。
                现改为：自动**再登记一个「分镜镜头生成」子任务**（parentId 指向分镜生成任务），
                并由后台线程每完成一个分镜就 PATCH 一次进度（done/total）。
                这样任务中心能明确显示「分镜镜头 2/5」，用户不会再误判。 */
        if (autoLens && !simulated && !newShotIds.isEmpty()) {
            final LoginUser lensUser = user;
            final String lensModel = modelCode.isEmpty() ? null : modelCode;
            /* [v139] 联动镜头透传「镜头时长」设置（与分镜生成对话框的镜头时长一致） */
            final double lensAvgFinal = lensAvgDuration;
            final double lensMaxFinal = lensMaxDuration;
            final String lensParentTaskId = req.taskId() == null ? null : req.taskId().trim();   /* [V9] 父任务 = 本次分镜生成任务（可能为空） */
            final String lensProjectId = projectId;
            final String lensModelName = usedModelName;
            /* [V9] 先登记子任务（在主管线返回前完成，保证前端一刷新就能看到「镜头生成中」）。
               无父任务 id（前端没登记分镜任务）时仍建顶级任务，至少不会「静默」。 */
            final String lensTaskId = registerLensTask(lensUser, lensProjectId, newShotIds.size(),
                    lensModelName, lensParentTaskId);
            /* [V12] 提交前先查一次：取消可能发生在「分镜刚拿到结果」与「这里投池」之间。
               已取消就一个都不投 —— 否则取消后镜头还会继续跑，用户看到「取消了还在动」。 */
            if (isTaskCancelled(lensTaskId)) {
                log.info("[V12] 镜头子任务已被取消，跳过提交 {} 个分镜 lensTask={}", newShotIds.size(), lensTaskId);
            } else {
                for (String shotId : newShotIds) {
                    lensExecutor.submit(() -> {
                        /* [V12] 任务体入口再查一次：这 N 个任务在池里排队时用户点的取消，
                           排到它才开始执行也必须立刻放弃（省上游配额、不让进度继续爬）。 */
                        if (isTaskCancelled(lensTaskId)) {
                            log.info("[V12] 镜头任务已取消，跳过分镜 {} lensTask={}", shotId, lensTaskId);
                            bumpLensTaskProgress(lensTaskId, newShotIds.size(), true);
                            return;
                        }
                        try {
                            lensService.generate(lensUser, shotId,
                                    new Dtos.ShotLensGenReq(lensModel, null, null, lensAvgFinal, lensMaxFinal));
                        } catch (Exception e) {
                            log.warn("[v138] 分镜 {} 镜头生成失败（不阻断）: {}", shotId, e.getMessage());
                        } finally {
                            /* [V9] 无论成功失败都推进计数，避免某个分镜异常导致进度永远卡住 */
                            bumpLensTaskProgress(lensTaskId, newShotIds.size(), false);
                        }
                    });
                }
            }
            log.info("[v138] 已提交 {} 个分镜的镜头生成任务（模型 {}，后台执行，子任务 {}）",
                    newShotIds.size(), lensModel == null ? "默认" : lensModel, lensTaskId);
        }
        addTx(user.id(), "consume", cost, newBalance, projectId, "分镜脚本",
                usedModelName + " " + nz(targetEp.getTitle()) + (simulated ? "（演示）" : ""), tokens, "success", now);
        insertApiLog(user.id(), "storyboard", "分镜脚本", providerName,
                usedModelName + (simulated ? "（演示）" : ""), "success",
                1500 + ThreadLocalRandom.current().nextInt(2000), tokens, BigDecimal.valueOf(cost), 0, null);
        bumpTenantQuota(user.id(), cost);

        List<Shot> rows = shotMapper.selectList(new LambdaQueryWrapper<Shot>()
                .eq(Shot::getProjectId, projectId)
                .orderByAsc(Shot::getSceneNo)
                .orderByAsc(Shot::getShotNo));
        List<Dtos.ShotDto> shots = new ArrayList<>();
        for (Shot s : rows) {
            shots.add(com.yingju.dto.Mappers.toShotDto(s));
        }
        String warning;
        if (simulated) {
            warning = "当前模型「" + usedModelName + "」为演示渠道（未配置 API Key），已生成本地示例分镜。如需真实分镜脚本，请配置可用渠道或选择其他模型";
        } else if (!llmFailMsg.isEmpty()) {
            warning = "模型「" + usedModelName + "」生成失败（" + llmFailMsg
                    + "），已回退本地拆分器生成分镜；如需 LLM 分镜脚本请检查模型渠道配置";
        } else {
            warning = "";
        }
        return new Dtos.ShotsGenResp(true, cost, tokens, newBalance, inserted, targetEp.getId(), simulated, warning, shots);
    }

    /* ================= POST /shots/{id}/generate-video ================= */

    public Dtos.ShotVideoSubmitResp generateVideo(LoginUser user, String shotId, Dtos.ShotVideoGenReq req) {
        Shot shot = shotMapper.selectById(shotId);
        if (shot == null) {
            throw ApiException.notFound("分镜不存在");
        }
        Project project = projectService.requireOwned(shot.getProjectId(), user);
        String aspectKey = pick(req.aspectRatio(), project.getAspectRatio(), "9:16");
        String resKey = pick(req.resolution(), project.getVideoResolution(), "720P");
        String modelCode = req.model() == null ? "" : req.model().trim();
        if (modelCode.isEmpty()) {
            throw ApiException.badRequest("请选择视频模型");
        }
        ModelCatalog modelRow = catalogMapper.selectOne(new LambdaQueryWrapper<ModelCatalog>()
                .eq(ModelCatalog::getModelCode, modelCode)
                .eq(ModelCatalog::getStatus, "enabled")
                .last("limit 1"));
        if (modelRow == null) {
            throw ApiException.badRequest("模型不存在或未启用");
        }
        /* [v56b] 多资产参考图：收集 req.imageUrls（多）+ 兼容旧 req.imageUrl（单），
           逐张转 upstream（本地 -> base64 内联，公网/base64 直通）后交给网关：
           ≥2 张 -> images[]，1 张 -> image */
        List<String> refs = new ArrayList<>();
        if (req.imageUrls() != null) {
            for (String u : req.imageUrls()) {
                if (u != null && !u.trim().isEmpty()) {
                    refs.add(u.trim());
                }
            }
        }
        String refImageUrl = req.imageUrl() == null ? "" : req.imageUrl().trim();
        if (!refImageUrl.isEmpty() && !refs.contains(refImageUrl)) {
            refs.add(refImageUrl);
        }
        /* [V12-问题2] **参考图顺序与 @ImageN 编号对齐（根因修复）**。
           用户反馈「生成的提示词下面的『主体与参考定义』顺序完全是乱的，没有按照引用的参考图的序号来」。
           根因：提交列表 `refs` 的顺序 = 前端 refImageUrls 的**添加顺序**，
           而提示词里的 `@ImageN` 由 `templatedCore` 按 **shots.ref_images（DB 顺序）** 编号 ——
           两个数组不同源时，`images[N-1]` 与 `@ImageN` 就指到了不同的图（上游按位置取图，直接生成错人）。
           这里在下发上游前，把提交列表**按 DB ref_images 顺序重排**（稳定排序：DB 里没有的图保持相对顺序排到末尾），
           使「DB 顺序 = 提示词编号 = 下发上游 images[] 下标」三者严格一致，无论前端怎么排都不会再错位。
           注意：必须在下面 toUpstreamImage 转换**之前**做——此时 refs 是原始 URL，可与 ref_images 直接字符串比对，
           不做这一步则要重新转换 base64（本地图）代价高。 */
        try {
            Shot curShot = shotMapper.selectById(shotId);
            // [V12-问题2] 用本类已有的 parseRefImages（ShotGenService 未导入 Mappers）
            List<String> dbRefs = curShot == null ? List.of() : parseRefImages(curShot.getRefImages());
            if (!dbRefs.isEmpty() && refs.size() > 1) {
                java.util.Map<String, Integer> pos = new java.util.HashMap<>();
                for (int i = 0; i < dbRefs.size(); i++) {
                    pos.putIfAbsent(dbRefs.get(i), i);
                }
                List<String> before = new ArrayList<>(refs);
                refs.sort(java.util.Comparator.comparingInt(
                        u -> pos.getOrDefault(u, Integer.MAX_VALUE)));
                if (!before.equals(refs)) {
                    log.info("[V12-问题2] 参考图已按 ref_images 顺序重排，保证 @ImageN 与 images[] 一致 shot={} {} -> {}",
                            shotId, before.size(), refs.size());
                }
            }
        } catch (Exception e) {
            log.warn("[V12-问题2] 参考图排序失败（不影响生成）: {}", e.getMessage());
        }
        List<String> upstreamImages = new ArrayList<>();
        for (String ref : refs) {
            String up = storage.toUpstreamImage(ref);
            if (up != null && !up.isBlank()) {
                upstreamImages.add(up);
            }
        }
        /* [v152] 参考生视频模式的「首帧 / 尾帧」取景框（官方 demo 形态）。
           官方口径：图生视频-首帧 / 图生视频-首尾帧 / 全模态参考生视频是三种**互斥场景**，
           但「全模态参考生视频可通过提示词指定参考图片作为首帧/尾帧」——参考生场景下首尾帧
           靠提示词表达（官方 demo 里两张图都打 reference_image，提示词写「首帧为图片1 / 尾帧定格为图片2」）。
           故此处：把用户选中的首/尾帧图并入参考图列表（**首帧追加到参考图末尾、尾帧追加到最后**），
           再把索引「回填」进提示词（见下方 frameMarkLine）——以最终数组下标为准，
           保证 [ImageN] 与实际下发的 images[N-1] 严格对应，无论前端排序如何。
           [v152-fix] ⚠️ **首帧追加到末尾而非最前**（此前 put(0) 会把所有 @ImageN 编号 +1 漂移，
           提示词里的 @Image1 就指错图了用户直接报）。上游不关心图片在数组里的位置（全打 reference_image），
           只靠提示词里的「图片N」与 images[N-1] 一一对应。 */
        String frameFirstRaw = req.frameFirstUrl() == null ? "" : req.frameFirstUrl().trim();
        String frameLastRaw = req.frameLastUrl() == null ? "" : req.frameLastUrl().trim();
        boolean frameRefsMode = !"firstlast".equalsIgnoreCase(nz(req.imageSubMode()))
                && (!frameFirstRaw.isEmpty() || !frameLastRaw.isEmpty());
        String frameFirstUp = frameFirstRaw.isEmpty() ? "" : nz(storage.toUpstreamImage(frameFirstRaw));
        String frameLastUp = frameLastRaw.isEmpty() ? "" : nz(storage.toUpstreamImage(frameLastRaw));
        int frameFirstIdx = -1;
        int frameLastIdx = -1;
        if (frameRefsMode) {
            if (!frameFirstUp.isEmpty()) {
                upstreamImages.remove(frameFirstUp);
                upstreamImages.add(frameFirstUp);
                frameFirstIdx = upstreamImages.size() - 1;
            }
            if (!frameLastUp.isEmpty() && !frameLastUp.equals(frameFirstUp)) {
                upstreamImages.remove(frameLastUp);
                upstreamImages.add(frameLastUp);
                frameLastIdx = upstreamImages.size() - 1;
            }
            log.info("[v152] 参考生首尾帧取景：首帧={} 尾帧={}，合并后参考图 {} 张",
                    frameFirstIdx, frameLastIdx, upstreamImages.size());
        }
        boolean anyRef = !upstreamImages.isEmpty();
        /* [v129] 视频模态由「首帧图生（i2v）」改为「参考生视频（r2v，可多图）」。
           背景（实测 8api 中转）：中转只认扁平体 `images[]`，内部翻译成 DashScope 的
           `input.media`（元素 type=reference_image，限 1~9 张）；此前固定用 `-i2v` 模型，
           上游按「首帧图生」处理 —— 多张参考图只有第 1 张生效，即用户报的「生成的一直是首帧参考」。
           [v144] 模态判定改为 **video_sub_type 优先**（后台配置的 text2video/image2video/reference2video，
           v141 起不再靠模型 code 后缀写死），code 后缀（-r2v/-i2v）仅作老数据兼容兜底：
             · text2video          = 只吃文字，带参考图会被上游拒
             · image2video（-i2v） = 首帧图生视频：只认第 1 张当前帧，多余张数无意义
             · reference2video（-r2v）= 参考生视频：接受 1~9 张参考图，**必须 ≥1 张**
                                    （无图提交上游报 `Field required: input.media`）
           杜绝绕过前端直接调接口触发上游报错。 */
        String mc = modelCode.toLowerCase();
        /* [v151] video_sub_type 支持**多选**（逗号分隔，如 Seedance =
           `image2video,image2video_firstlast,reference2video`），故一律按「拆逗号 + contains」判定；
           单值老数据天然兼容。code 后缀仍作老数据（videoSubType 为空）兜底。 */
        String vst = nz(modelRow.getVideoSubType());
        boolean isR2v = hasSubType(vst, "reference2video") || mc.contains("-r2v") || mc.startsWith("r2v");
        boolean isI2v = hasSubType(vst, "image2video") || mc.contains("-i2v") || mc.startsWith("i2v");
        boolean isT2v = hasSubType(vst, "text2video");
        /* [v151] 首尾帧（firstlast）模态。
           [v152] ⚠️ 判定**收紧为「显式声明」**：v151 是「video_sub_type 里配了 image2video_firstlast 就认」，
           但 Seedance 这类**多值**模型（`image2video,image2video_firstlast,reference2video`）会让本布尔
           **恒为 true** → 两个必现缺陷：
             ① 参考生提交被套上「恰好 2 张」校验：传 3 张及以上参考图直接 400（用户根本没法用参考生）；
             ② 恰好 2 张参考图时被误判成首尾帧 → role 打成 first_frame/last_frame（模态错，违反官方三场景互斥）。
           兜底仅对**单值老数据模型**（配了 image2video_firstlast，且未配 image2video / reference2video）保留。 */
        boolean firstLast = "firstlast".equalsIgnoreCase(nz(req.imageSubMode()))
                || (hasSubType(vst, "image2video_firstlast")
                    && !hasSubType(vst, "image2video")
                    && !hasSubType(vst, "reference2video"));
        /* 带参考图提交给「只吃文字」的模型 → 拒。
           [V6-fix] 🔴 原判据 `anyRef && isT2v` 对**多值模型**是错的：
           Seedance 2.0 官方同时支持文生 / 图生 / 参考生，video_sub_type 里必然
           既有 text2video 又有 image2video/reference2video —— 而 isT2v 只看「是否含 text2video」，
           于是「配了文生能力」反而把该模型带图的能力一起封死，用户传参考图就报
           「是文生视频模型，不接受参考图」，**参考生场景完全不可用**（正是本次要打通的场景）。
           正确口径：**该模型必须至少具备一种「能收图」的能力**（i2v / r2v / 首尾帧）才放行带图；
           纯 text2video（三种全无）才拒绝。 */
        boolean canTakeImage = isR2v || isI2v || hasSubType(vst, "image2video_firstlast");
        if (anyRef && !canTakeImage) {
            throw ApiException.badRequest("模型「" + modelCode + "」是文生视频模型，不接受参考图。"
                    + "请切换参考生视频模型（如 happyhorse-1.1-r2v）或清除参考图使用文生视频");
        }
        /* [V6-fix] 反之，「无参考图」也不该被拒 —— 支持图生/参考生的模型若同时支持文生，
           无图时应按文生提交（Seedance 2.0 即如此）。仅当该模型**完全不具备文生能力**
           （video_sub_type 明确列出了文生以外的项、且不含 text2video）时才要求参考图。 */
        if (!anyRef && !isT2v && !vst.isBlank()) {
            throw ApiException.badRequest("模型「" + modelCode + "」是"
                    + (isR2v ? "参考生视频（r2v）" : "首帧图生视频（i2v）")
                    + "模型，强制要求参考图。请先添加至少 1 张参考图，或切换文生视频模型（如 happyhorse-1.1-t2v）");
        }
        /* [v151] 首尾帧必须**恰好 2 张**（Ark 侧 role=first_frame + last_frame，缺一不可）。 */
        if (firstLast && upstreamImages.size() != 2) {
            throw ApiException.badRequest("首尾帧模式需要**恰好 2 张**图（首帧 + 尾帧），当前 "
                    + upstreamImages.size() + " 张。请补齐后重试，或改用参考生视频模式");
        }
        /* [v129] 参考图张数按模型收口：r2v 上游限 1~9 张（超出截断，避免上游 InvalidParameter）；
           i2v 是首帧语义，只保留第 1 张（多传上游也只用第 1 张，截断以免误导日志与历史记录）。
           [v151] 首尾帧豁免（必须保留全部 2 张）。
           [v152] ⚠️ **r2v 必须先判**：v151 的多值模型（Seedance = image2video,image2video_firstlast,
           reference2video）会让 isI2v 与 isR2v **同时为 true**，若沿用「isI2v 在前」的 else-if，
           参考生提交会被截成 1 张 —— 正是用户报的「生成的一直是首帧参考」的真实根因。
           模态判定的优先级必须是 r2v > i2v（r2v 语义更宽，能容纳多张）。 */
        if (isR2v && !firstLast && upstreamImages.size() > MAX_VIDEO_REF_IMAGES) {
            log.warn("[v129] 参考图超出 r2v 上限，截断为 {} 张（原 {} 张）", MAX_VIDEO_REF_IMAGES, upstreamImages.size());
            upstreamImages = new ArrayList<>(upstreamImages.subList(0, MAX_VIDEO_REF_IMAGES));
        } else if (isI2v && !isR2v && !firstLast && upstreamImages.size() > 1) {
            upstreamImages = new ArrayList<>(upstreamImages.subList(0, 1));
        }
        /* 本次生成模态（落库到 generation_params.mode，供前端回显与历史回溯）：
           text2video 文生 / reference2video 参考生视频 / image2video 首帧图生 / image2video_firstlast 首尾帧 */
        String videoMode = !anyRef ? "text2video"
                : (firstLast ? "image2video_firstlast" : (isR2v ? "reference2video" : "image2video"));
        int cost = videoCost(aspectKey, resKey);
        User fresh = userMapper.selectById(user.id());
        if (fresh == null || fresh.getCredits() == null || fresh.getCredits() < cost) {
            throw ApiException.badRequest("积分不足（需 " + cost + "），请先充值");
        }
        /* [v187][bugfix-扣费乐观锁] 🔴 原子扣费 + 回读。
           原「读旧值 + eq(credits,旧值)」并发下第二个请求 0 行 → 抛 409「积分扣费冲突，请重试」——
           用户批量提交多个分镜时中途报错、只能手点重试，且报的错跟真实原因（余额）无关。
           现在 **0 行 = 余额不足**，据实报「积分不足」；`newBalance` 必须回读（写流水 balance_after 用）。 */
        int deducted = userMapper.update(null, new LambdaUpdateWrapper<User>()
                .setSql("credits = credits - " + cost)
                .eq(User::getId, user.id())
                .ge(User::getCredits, cost));
        if (deducted == 0) {
            throw ApiException.badRequest("积分不足（需 " + cost + "），请先充值");
        }
        User paid = userMapper.selectById(user.id());
        int newBalance = paid == null || paid.getCredits() == null ? 0 : paid.getCredits();
        /* [v64-问题1] 提示词增强：不再只用 prompt_video 原文（太简陋），
           而是把 prompt_video 与景别/运镜/画面/动作/对白等字段结构化组装成丰满的镜头提示词。
           [v113] 前端提交已带完整 prompt（提示词框内容原样提交）→ 优先用前端的；
           旧调用/缺省时回退 buildVideoPrompt 从 DB 拼（可能漏镜头详情，故前端必传） */
        String prompt;
        String reqPrompt = req.prompt() == null ? "" : req.prompt().trim();
        if (!reqPrompt.isBlank()) {
            prompt = reqPrompt;
        } else {
            prompt = buildVideoPrompt(shot);
        }
        /* [v152] 参考生首尾帧：仅对**发往上游的报文**在提示词开头补「首帧为图片N / 尾帧定格为图片M」
           （与官方 demo 同形态）。落库的 prompt_video 与 generation_params 都保留用户原文，
           不在库里凭空多出一行自动标注。 */
        String upstreamPrompt = prompt;
        if (frameRefsMode) {
            String mark = frameMarkLine(frameFirstIdx, frameLastIdx);
            if (!mark.isBlank()) {
                upstreamPrompt = mark + "\n" + prompt;
            }
        }
        /* [v218] 音色参考（Seedance 2.0/2.5 官方 `reference_audio`）：
           已上传音色的年龄段资产，其造型图一旦作为参考图进入本分镜，就把该音色
           **按参考图顺序**带去上游，并在提示词前补官方句式「参考<音频1>中的音色…」。
           判据链：参考图 URL → 资产（assets.image_url / asset_images.image_url）→
                   自身或父级（造型→年龄段）的 voice_url 且 voice_enabled=1。
           仅 Ark 通道 + seedance 模型生效：其他中转不认 content[].audio_url，
           硬塞会让上游直接报参数错误；无参考图时也不注入（官方要求音频不能是唯一输入）。 */
        /* [v219] 传 upstreamImages 进去：提示词要写「为<图片N>中的「角色名」配音」，
           N 必须按**最终下发顺序**算（首尾帧挪末尾 / 超限截尾 / 空串跳过都会让原始下标失真）。 */
        List<VoiceRef> voiceRefs = resolveVoiceRefs(user.id(), modelRow, refs, upstreamImages);
        if (!voiceRefs.isEmpty()) {
            upstreamPrompt = voiceMarkLine(voiceRefs) + "\n" + upstreamPrompt;
        }
        /* [v125] size 按模型分流：阿里/万相系发「宽*高」，happyhorse 等仍发 "720p" */
        String size = videoGenSize(modelCode, aspectKey, resKey);
        /* [v65-问题2] 透传 duration/resolution 等视频参数：前端 generateShotVideo 传 parameters{duration}，
           此前后端 ShotVideoGenReq.parameters 是 Object 但从未读取 → 上游 8api 请求体没有 duration，happyhorse 只能按默认 5s 生成
           [v114] 两个关键修正：
           - duration 必须是**纯数字秒**（3-15 整数；字符串 "12s" 上游不认 → 回退默认 5s），超 15 截断、低于 3 提到 3；
           - 补传 aspect_ratio（此前只透传了 size/resolution，用户选的比例从未到上游 → 视频恒为默认 16:9）。 */
        Map<String, Object> videoExtra = new LinkedHashMap<>();
        if (req.parameters() instanceof Map<?, ?> pm) {
            for (Map.Entry<?, ?> e : pm.entrySet()) {
                if (e.getKey() == null || e.getValue() == null) {
                    continue;
                }
                String k = String.valueOf(e.getKey());
                /* [v236] 🔴 前端私有参数**不得下发上游**：mode / sourceDurationSec 是本项目
                   内部用于分流与校验的键，火山 Seedance 不认，透传过去轻则被忽略、重则报参数错误。
                   此前 `mode:'video_replica'` 就是这样一路发出去的（后端零分支、也没过滤）。 */
                if (STRIP_PARAM_KEYS.contains(k)) {
                    continue;
                }
                Object v = e.getValue();
                if ("duration".equals(k) && v instanceof String str) {
                    /* 兼容前端旧传 "12s"/"12" 字符串 → 归一化为数字秒 */
                    String digits = str.replaceAll("[^0-9]", "");
                    try {
                        v = Integer.parseInt(digits.isBlank() ? "5" : digits);
                    } catch (NumberFormatException ex) {
                        v = 5;
                    }
                }
                videoExtra.put(k, v);
            }
        }
        /* duration 范围收敛 [3, max]（happyhorse 上游约束，超范围会拒绝/回退）；
           [v145] 上限取 model_catalog.max_duration（后台可配置），未配置按模型族回退（2.5→30，其余→15）
           [V12-问题3] **兜底修复**：调用方没传 duration 时（一键流程 parameters=null、
           或 VideoWorkbenchPage 未手动改下拉），此前 videoExtra 里就没有 duration 键 →
           网关 Ark 分支是「有才写」的条件赋值 → 上游报文无 duration → 上游一律按官方默认 **5 秒**生成。
           这正是用户报「视频生成完全没有把秒数传进去，全部是 5 秒」的根因
           （分镜的 duration_sec 一直存在，只是从没被读）。
           现改为：缺省时从分镜自身的 duration_sec 取值（同 regenerate 路径 :2387 的口径），
           保证「分镜写了几秒就生成几秒」，不再依赖调用方是否传参。 */
        if (videoExtra.get("duration") instanceof Number dn) {
            int dur = Math.min(Math.max(dn.intValue(), 3), ModelGatewayService.videoMaxDurationSec(modelRow));
            videoExtra.put("duration", dur);
        } else if (shot.getDurationSec() != null && shot.getDurationSec().doubleValue() > 0) {
            int dur = Math.min(Math.max(shot.getDurationSec().intValue(), 3),
                    ModelGatewayService.videoMaxDurationSec(modelRow));
            videoExtra.put("duration", dur);
            log.info("[V12-问题3] 调用方未传 duration，按分镜时长兜底 duration={}s shot={}", dur, shot.getId());
        }
        /* 比例：上游 happyhorse 认 aspect_ratio（默认 16:9），此前完全没传。
           [v129] 同时补 DashScope 原生键名 `ratio`（同一取值）：8api 扁平体对两个键名都识别，
           双下发保证无论中转按哪个键名映射到 `parameters.ratio` 都能生效。 */
        if (!videoExtra.containsKey("aspect_ratio")) {
            videoExtra.put("aspect_ratio", aspectKey);
        }
        if (!videoExtra.containsKey("ratio")) {
            videoExtra.put("ratio", aspectKey);
        }
        /* [v151] 首尾帧标记透传给网关（`__` 前缀 = 内部键，不会下发上游）：
           Ark 侧据此把 content 里 2 张图分别打成 role=first_frame / last_frame
           （官方三场景互斥：首尾帧与 reference_image 不可混用）。 */
        if (firstLast) {
            videoExtra.put("__imageMode", "firstlast");
        }
        /* [v218] 音色参考透传给网关（`__` 前缀 = 内部键，仅 ark-video 分支消费）：
           Ark 侧据此在 content 里追加 {type:audio_url, role:reference_audio}。 */
        if (!voiceRefs.isEmpty()) {
            videoExtra.put("__voiceUrls", voiceUrlsOf(voiceRefs));
        }
        /* [v221] 参考视频透传给网关（`__` 内部键，仅 ark-video 分支消费）：
           Ark 侧据此在 content 里追加 {type:video_url, role:reference_video}，提示词用「视频1/视频2」指代。
           闸门与音色同族 + 两条额外约束：
             · 仅 Seedance 系列 + Ark 通道（8api/DashScope 不认 video_url，会直接报参数错误）；
             · 首尾帧模式（image2video_firstlast）是**另一个任务类型**，官方不允许与参考视频混用 → 跳过并记日志。
           [v236] 视频复刻分流：该模式下**必须先把参考视频的原声去掉再下发**，理由见
           {@link ReplicaMediaService} 类注释 —— 带原声的参考视频会压制用户音色（官方素材权重
           视频 > 音频），这正是「换了音色出来还是原声」的根因。 */
        List<String> refVideoUrls = refVideoUrlsOf(shot);
        /* [v288] 分镜自己的快照提到这里读：下面判「本次是不是复刻」要用它兜底（见 isReplicaMode） */
        JsonNode shotGp = parse(shot.getGenerationParams());
        boolean isReplica = isReplicaMode(req, shotGp);
        /* [v288] 🔴 落库快照里的 mode：复刻分镜必须**保持 video_replica**。
           下方 videoMode 是按「本次带了几张图」判出来的（复刻恒为 reference2video），
           直接写进去等于把分镜的复刻身份洗掉 —— 之后「重新制作」(:regenGp.path("mode")) 与
           前端面板(ShotMakePanel 的 genMode 回填)都认 video_replica，洗掉就再也回不到复刻态。 */
        String gpMode = isReplica ? "video_replica" : videoMode;
        /* [v236] 视频复刻的两个数值：目标时长（用户填的 seconds）与原视频时长（用于 ≥2s 校验）。
           原时长优先取前端 parameters.sourceDurationSec（前端已在播放器上量过），
           缺失时置 0 = 跳过下限校验（宁可放过也不误杀）。 */
        double replicaTargetSec = isReplica ? numOf(req.parameters(), "duration", 0) : 0;
        double replicaSrcDurationSec = isReplica ? numOf(req.parameters(), "sourceDurationSec", 0) : 0;
        /* [v268] 保留音乐：档位与音轨来源都从**分镜自己的 generation_params** 读（commitDance 落的），
           不从本次请求读 —— 前端那一步不再二次决定，避免两处口径打架。
           audioSourceUrl = 原始参考视频（唯一有声的那份）；缺失时回落到本次参考视频。 */
        boolean keepAudio = isReplica && shotGp != null && shotGp.path("keepAudio").asBoolean(false);
        String replicaModeName = shotGp == null ? "" : shotGp.path("replicaMode").asText("");
        String audioSourceUrl = shotGp == null ? "" : shotGp.path("audioSourceUrl").asText("");
        /* [v269] 下发源：深度动捕产物优先（它天生无声，所以下面抽音轨**绝不能**读它） */
        List<String> submitVideoUrls = submitRefVideoUrls(isReplica, refVideoUrls, shotGp);
        if (submitVideoUrls != refVideoUrls) {
            log.info("[v269] 参考视频下发源=深度动捕产物 {}（原始视频仅用于抽音轨）", submitVideoUrls.get(0));
        }
        String refAudioUrl = "";
        if (keepAudio) {
            /* 音轨源优先级：gp.audioSourceUrl（= 原始舞蹈视频）→ 回落 refVideoUrls（也是原始视频）。
               🔴 这里**不能**用 submitVideoUrls：深度图视频没有音轨，用它等于放弃保留音乐。 */
            String src = !audioSourceUrl.isBlank() ? audioSourceUrl
                    : (refVideoUrls.isEmpty() ? "" : refVideoUrls.get(0));
            try {
                refAudioUrl = replicaMedia.extractAudioTrack(src);
            } catch (Exception e) {
                log.warn("[v268] 音轨分离异常（成片将无声音，不阻断生成）src={}: {}", src, e.toString());
            }
            log.info("[v268] 保留音乐已开启：音轨={}（源={}）", refAudioUrl.isBlank() ? "源视频无音轨/不可用" : refAudioUrl, src);
        }
        if (!submitVideoUrls.isEmpty()) {
            String mcLower = nz(modelCode).toLowerCase();
            if (!isArkVideoChannel(modelRow) || !mcLower.contains("seedance")) {
                log.info("[v221] 当前模型 {} 不是 Ark/Seedance 通道，参考视频不下发（本次 {} 段）", modelCode, submitVideoUrls.size());
            } else if (firstLast) {
                log.info("[v221] 首尾帧模式不注入参考视频（官方三场景互斥），本次跳过 {} 段", submitVideoUrls.size());
            } else if (!isR2v) {
                log.info("[v221] 当前非参考生模式（{}），参考视频不下发", videoMode);
            } else {
                if (isReplica) {
                    /* [v236] 视频复刻：逐段去原声 + 裁时长；
                       [v269] 下发的是深度图 webm → 这一步同时完成 **webm→mp4 转码**（VP8 上游不认）。
                       处置口径（失败时怎么办）在 buildReplicaVideoUrls 里，见其注释。 */
                    List<String> muted = buildReplicaVideoUrls(submitVideoUrls, replicaTargetSec, replicaSrcDurationSec);
                    videoExtra.put("__refVideoUrls", muted);
                    log.info("[v236-replica] 视频复刻：参考视频 {} 段已下发（均为 mp4，已去原声）", muted.size());
                } else {
                    videoExtra.put("__refVideoUrls", submitVideoUrls);
                    log.info("[v221] 参考视频已透传给网关 {} 段", submitVideoUrls.size());
                }
            }
        }
        /* [v153] ⚠️ 首/尾帧落库口径修正 —— 修「参考生视频把第 1 张参考图当成首帧」（用户报
           「首帧图其实是道具图、不知道哪来的，还给我加到角色图里了」）。
           根因：下方预占位与真实异步分支此前都无条件用 `upstreamImages.get(0)` / `req.imageUrl()`
           覆盖 first_frame_url / last_frame_url。而 reference2video（r2v）模式下 images[0] 是**参考图**
           （场地/角色/道具），根本不是首帧 → 一次参考生生成就把第 1 张参考图写进首帧槽位：
             ① 再进面板时首帧框里出现一张莫名其妙的图（其实是参考图）；
             ② 该图同时仍在 ref_images 里，前端兜底轮转会把它归到「角色图/道具图」；
             ③ 入库时它又被钉到 ref_images 末尾，刷新后 @ImageN 编号整体漂移，提示词里的图号全错位。
           正确口径：**首帧槽位只接受「用户显式指定的首帧」**，绝不由 images 顺序猜测——
             · image2video_firstlast（imageSubMode=firstlast）：images 本身就是 [首帧, 尾帧]，无歧义，直接取；
             · 纯 i2v（isI2v 且非 r2v）：单帧语义，取 images[0]；
             · r2v（含 Seedance 这类多值模型）：只认 frameFirstUrl / frameLastUrl 显式槽位，未指定则**不改动**。
           落库存**原始 URL**（frameFirstRaw）而非 toUpstreamImage 结果：本地存储模式下后者可能被转成
           base64 内联串，写进 DB 会导致回显巨串 + 刷新数据膨胀。 */
        String firstFrameToStore = null;   /* null = 本次不改动该字段 */
        String lastFrameToStore = null;
        if ("firstlast".equalsIgnoreCase(nz(req.imageSubMode())) && upstreamImages.size() >= 2) {
            firstFrameToStore = upstreamImages.get(0);
            lastFrameToStore = upstreamImages.get(1);
        } else {
            if (!frameFirstRaw.isEmpty()) {
                firstFrameToStore = frameFirstRaw;
            } else if (isI2v && !isR2v && !upstreamImages.isEmpty()) {
                firstFrameToStore = upstreamImages.get(0);
            }
            if (!frameLastRaw.isEmpty() && !frameLastRaw.equals(frameFirstRaw)) {
                lastFrameToStore = frameLastRaw;
            }
        }
        /* [v115-问题1] 预占位：调用网关前先把分镜置为 generating（video_started_at=当前），
           让任务列表在网关调用期间（可能耗时数秒）就立即出现新任务——与资产生成「先落 running 再干活」对齐。
           后续 invokeVideo 成功分支会再次 update 写 task_id；失败分支会置 failed 并退款。
           [v126] 同一次 update 里把**本次实际使用的提示词**写回 prompt_video（仅当前端传了 prompt）：
           修复「用户改了提示词生成完视频，提示词又变回旧的」——此前编辑只存在前端内存、从不落库，
           面板一重挂载即回退 DB 旧值；生成用的就是这份提示词，写回后语义也一致。
           注意只在 reqPrompt 非空时写（旧调用/脚本未传 prompt 时沿用的 buildVideoPrompt 组装结果不污染 prompt_video）。 */
        LambdaUpdateWrapper<Shot> preOccupy = new LambdaUpdateWrapper<Shot>()
                .set(Shot::getVideoStatus, "generating")
                .set(Shot::getVideoStartedAt, new Date())
                .set(Shot::getVideoProgress, 0)
                .set(Shot::getVideoError, null)
                .set(Shot::getStatus, "rendering")
                .set(Shot::getGenerationParams, generationParamsJson(aspectKey, resKey, modelCode,
                        gpMode, req.parameters(), prompt, voiceRefs.size(), refAudioUrl, replicaModeName, shotGp))
                .set(Shot::getUpdatedAt, new Date())
                .eq(Shot::getId, shotId);
        if (!reqPrompt.isBlank()) {
            preOccupy.set(Shot::getPromptVideo, prompt);
        }
        /* [v151] 图生视频落库首/尾帧图（原只落首帧、尾帧只在前端 state，刷新即丢）
           [v153] 改为使用上面按模态判定的 firstFrameToStore/lastFrameToStore：
           仅图生（i2v / 首尾帧）或用户显式选了首尾帧时才写，r2v 参考生不再把第 1 张参考图误当首帧。 */
        if (firstFrameToStore != null && !firstFrameToStore.isEmpty()) {
            preOccupy.set(Shot::getFirstFrameUrl, firstFrameToStore);
        }
        if (lastFrameToStore != null && !lastFrameToStore.isEmpty()) {
            preOccupy.set(Shot::getLastFrameUrl, lastFrameToStore);
        }
        shotMapper.update(null, preOccupy);
        /* [B6-需求3 收口] 火山 Ark 视频通道 + 角色资产已入库私域人像素材库
           → 把参考图 URL 换成官方素材引用 `asset://<volcAssetId>`。
           为什么必须换：Seedance 2.0 系列**禁止直接上传含真人人脸的参考图**，
           官方只放行三条合规路径：「本账号近30天 Seedance 产出的含人脸原片」
           「预置/私域虚拟人像素材」「已授权真人素材」。本项目走第二条 ——
           角色资产入库火山拿到 volcAssetId 后，用 asset:// 引用即由官方素材库担保人脸一致性，
           同时绕开「真人脸不能直传」的限制。不换的话这批入库素材等于白建（只存不用）。
           ⚠️ 仅对 Ark 通道替换：8api/DashScope 等中转不认识 asset://，会直接报错。
           ⚠️ 替换放在本处（invokeVideo 之前）：此时 upstreamImages 已定稿（含截断/首尾帧合并），
           且 `firstFrameToStore/lastFrameToStore` 已按**原始 URL** 算完，
           故不会把 asset:// 写进 shots.first_frame_url（回显仍需可访问的图片地址）。 */
        upstreamImages = resolveVolcAssetRefs(modelRow, upstreamImages);
        ModelGatewayService.VideoSubmitResult submit;
        try {
            submit = gateway.invokeVideo(modelRow, toUpstreamRefTags(upstreamPrompt, modelCode), size,
                    upstreamImages.isEmpty() ? null : upstreamImages,
                    upstreamImages.isEmpty() ? null : upstreamImages.get(0), user.id(),
                    /* [v129] 上游调用日志按模态标注，便于排查「参考生视频 vs 首帧图生」
                       [v151] 补齐首尾帧标注（此前会被笼统标成「参考生视频」，排查时看不出用的哪一档） */
                    !anyRef ? "视频生成"
                            : (firstLast ? "视频生成-图生视频-首尾帧"
                                    : (isR2v ? "视频生成-参考生视频" : "视频生成-图生视频")),
                    videoExtra.isEmpty() ? null : videoExtra);
        } catch (Exception ex) {
            /* [v115-问题1] 网关调用抛异常（超时/断网等）：恢复预扣积分 + 分镜置 failed，
               避免预占位的 generating 卡死在任务列表（与下方 invokeVideo 返回失败的分支行为一致） */
            log.error("[v115] 视频网关调用异常 shot={}: {}", shotId, ex.getMessage());
            /* [v187][bugfix-问题2-同族加固] 🔴 退还预扣必须用**原子自增**。
               原写法 `.set(User::getCredits, fresh.getCredits())` 是把扣费前的**旧快照整值写回** ——
               并发下（同一用户批量提交多个分镜视频）A 分镜的失败回退会把 B 分镜刚扣掉的钱**一起抹掉**。 */
            userMapper.update(null, new LambdaUpdateWrapper<User>()
                    .setSql("credits = credits + " + cost)
                    .eq(User::getId, user.id()));
            shotMapper.update(null, new LambdaUpdateWrapper<Shot>()
                    .set(Shot::getVideoStatus, "failed")
                    .set(Shot::getVideoError, "提交任务失败：" + ex.getMessage())
                    .set(Shot::getVideoProgress, 0)
                    .set(Shot::getUpdatedAt, new Date())
                    .eq(Shot::getId, shotId));
            throw new ApiException(500, "视频提交失败，积分已退回：" + ex.getMessage());
        }
        String providerName = submit.provider() == null || submit.provider().getName() == null
                ? "" : submit.provider().getName();
        if (!submit.ok()) {
            // 提交失败：恢复预扣积分，分镜置 failed
            /* [v187][bugfix-问题2-同族加固] 原子自增退还，勿用旧快照整值写回（并发下会抹掉别人的扣费）。 */
            userMapper.update(null, new LambdaUpdateWrapper<User>()
                    .setSql("credits = credits + " + cost)
                    .eq(User::getId, user.id()));
            shotMapper.update(null, new LambdaUpdateWrapper<Shot>()
                    .set(Shot::getVideoStatus, "failed")
                    .set(Shot::getVideoError, submit.reason() == null ? "提交任务失败" : submit.reason())
                    .set(Shot::getVideoProgress, 0)
                    .set(Shot::getUpdatedAt, new Date())
                    .eq(Shot::getId, shotId));
            insertApiLog(user.id(), "video", "视频生成", submit.attempted().isEmpty() ? "" : submit.attempted().get(0).providerName(),
                    modelCode + " " + aspectKey + " " + resKey, "failed", submit.latencyMs(), 0,
                    BigDecimal.ZERO, submit.attempted().size(), submit.reason() == null ? "提交任务失败" : submit.reason());
            /* v46-BugFix(图生视频): 本地无公网时腾讯系模型(vidu/Kling)需 OSS，上游报 ImageDownloadError/OSS 未配置 →
               明确提示改用支持 base64 直传的模型（wan2.7-i2v / happyhorse-i2v），避免用户误以为是代码问题 */
            String rawReason = submit.reason() == null ? "提交任务失败" : submit.reason();
            String userMsg;
            if (anyRef
                    && (rawReason.contains("OSS") || rawReason.contains("ImageDownload")
                        || rawReason.contains("base64") || rawReason.contains("download"))) {
                userMsg = "视频生成失败：当前模型「" + modelCode + "」的图生视频需公网图片地址（中转平台未配置 OSS），"
                        + "请改用「wan2.7-i2v-2026-04-25」或「happyhorse-1.1-i2v」等支持本地图片直传的模型";
            } else {
                userMsg = "视频生成失败：" + rawReason;
            }
            throw new ApiException(400, userMsg, submit.code(), submit.retryAfter());
        }
        if (submit.simulated()) {
            // 演示模式：占位视频直接完成（基线语义：仍按原价计费并写流水，前端标注演示）
            int[] wh = placeholderVideoSize(aspectKey, resKey);
            String videoUrl = "https://placehold.co/" + wh[0] + "x" + wh[1] + "/1E1B2E/8B7CF6?text=Shot+" + shot.getShotNo();
            shotMapper.update(null, new LambdaUpdateWrapper<Shot>()
                    .set(Shot::getVideoStatus, "done")
                    .set(Shot::getVideoUrl, videoUrl)
                    .set(Shot::getVideoProgress, 100)
                    .set(Shot::getStatus, "done")
                    /* [v58c] 演示模式瞬时完成：开始时间=当前，任务列表耗时约 0 */
                    .set(Shot::getVideoStartedAt, new Date())
                    .set(Shot::getUpdatedAt, new Date())
                    .eq(Shot::getId, shotId));
            Date now = new Date();
            addTx(user.id(), "consume", cost, newBalance, shot.getProjectId(), "视频生成",
                    modelCode + " " + aspectKey + " " + resKey, 0, "success", now);
            insertApiLog(user.id(), "video", "视频生成", providerName,
                    modelCode + " " + aspectKey + " " + resKey + "（演示模式）", "success", submit.latencyMs(),
                    0, BigDecimal.valueOf(cost), submit.attempted().size(), null);
            bumpTenantQuota(user.id(), cost);
            String warning = "当前模型「" + modelCode
                    + "」为演示渠道（未配置 API Key），已生成占位视频。如需真实视频，请在模型目录为该模型配置可用渠道或选择其他模型";
            /* [v56] 演示视频同样自动配音（无对白/积分不足自动跳过） */
            try {
                voiceService.autoSynthesize(user.id(), shot.getProjectId(), shotId, null);
            } catch (Exception ae) {
                log.warn("[video] 自动配音触发异常（演示） shot={}: {}", shotId, ae.getMessage());
            }
            /* [v66-问题2] 演示模式同样留历史（占位视频也算一次生成完成，工作台可回溯） */
            insertVideoHistory(shotMapper.selectById(shotId),
                    parse(generationParamsJson(aspectKey, resKey, modelCode,
                            gpMode, req.parameters(), prompt, voiceRefs.size(), refAudioUrl, replicaModeName, shotGp)),
                    modelCode, "done", videoUrl, null, now);
            return new Dtos.ShotVideoSubmitResp(true, true, "completed", "simulated-" + shotId, shotId,
                    cost, newBalance, warning, com.yingju.dto.Mappers.toShotDto(shotMapper.selectById(shotId)));
        }
        // 真实异步任务：提交即扣费入账，前端轮询 video-task 收口
        LambdaUpdateWrapper<Shot> asyncOccupy = new LambdaUpdateWrapper<Shot>()
                .set(Shot::getVideoStatus, "generating")
                .set(Shot::getVideoTaskId, submit.taskId())
                /* [v58c] 记录视频任务开始时刻（任务列表耗时的唯一依据） */
                .set(Shot::getVideoStartedAt, new Date())
                .set(Shot::getVideoProgress, 0)
                .set(Shot::getVideoError, null)
                .set(Shot::getStatus, "rendering")
                .set(Shot::getGenerationParams, generationParamsJson(aspectKey, resKey, modelCode,
                        gpMode, req.parameters(), prompt, voiceRefs.size(), refAudioUrl, replicaModeName, shotGp))
                .set(Shot::getUpdatedAt, new Date())
                .eq(Shot::getId, shotId);
        /* [v153] 首/尾帧同口径落库（原 `.set(firstFrameUrl, req.imageUrl())` 同样会把参考生第 1 张
           参考图写成首帧；且 req.imageUrl() 可能为空串 → 把已有首帧清掉）。这里只在本次确实
           解析出首/尾帧时更新，语义与上方预占位完全一致。 */
        if (firstFrameToStore != null && !firstFrameToStore.isEmpty()) {
            asyncOccupy.set(Shot::getFirstFrameUrl, firstFrameToStore);
        }
        if (lastFrameToStore != null && !lastFrameToStore.isEmpty()) {
            asyncOccupy.set(Shot::getLastFrameUrl, lastFrameToStore);
        }
        shotMapper.update(null, asyncOccupy);;
        addTx(user.id(), "consume", cost, newBalance, shot.getProjectId(), "视频生成",
                modelCode + " " + aspectKey + " " + resKey, 0, "success", new Date());
        bumpTenantQuota(user.id(), cost);
        return new Dtos.ShotVideoSubmitResp(true, true, "submitted", submit.taskId(), shotId, cost, newBalance, "",
                com.yingju.dto.Mappers.toShotDto(shotMapper.selectById(shotId)));
    }

    /* ================= GET /shots/{id}/video-task ================= */

    public Dtos.ShotVideoPollResp videoTask(LoginUser user, String shotId) {
        Shot shot = shotMapper.selectById(shotId);
        if (shot == null) {
            throw ApiException.notFound("分镜不存在");
        }
        if ("generating".equals(shot.getVideoStatus()) && shot.getVideoTaskId() != null
                && !shot.getVideoTaskId().isBlank()) {
            String modelCode = "";
            JsonNode gp = parse(shot.getGenerationParams());
            if (gp != null && gp.get("model") != null) {
                modelCode = gp.get("model").asText("");
            }
            ModelCatalog modelRow = modelCode.isEmpty() ? null : catalogMapper.selectOne(
                    new LambdaQueryWrapper<ModelCatalog>().eq(ModelCatalog::getModelCode, modelCode).last("limit 1"));
            ModelProvider prov = modelRow == null || modelRow.getProviderId() == null
                    ? null : providerMapper.selectById(modelRow.getProviderId());
            if (prov != null) {
                String upstream = modelRow == null ? "" : nz(modelRow.getUpstreamModel());
                ModelGatewayService.VideoPollResult pr = gateway.pollVideoTask(prov, shot.getVideoTaskId(), 30,
                        user.id(), "视频轮询", modelCode, upstream, true);
                Date now = new Date();
                if (pr.done()) {
                    writePollLog(user.id(), prov, modelCode, upstream, shot.getVideoTaskId(), pr, now);
                }
                if (pr.done() && "success".equals(pr.status()) && pr.videoUrl() != null && !pr.videoUrl().isEmpty()) {
                    String finalUrl = persistVideoLocal(shotId, shot.getVideoTaskId(), pr.videoUrl());
                    /* [v268] 保留音乐：音轨在**提交生成之前**就已分离好（gp.refAudioUrl），
                       这里在写入 video_url / 写历史**之前**合成回去 —— 之后所有下游（历史、审核、
                       合成工作台）拿到的都是带声音的那一份，用户完全无感（用户要求「不能让用户操作」）。 */
                    finalUrl = restoreReplicaAudio(gp, finalUrl, shotId);
                    /* [v162e-2] 🔴 同样的并发缺口的**成功侧**（比失败侧更贵）：入口守卫是「先读后判」+
                       `pollVideoTask` 最长 30s，前端每秒轮询 → 多个请求会同时走到这里。原实现无守卫，
                       后果有三：① 重复 `insertVideoHistory`（工作台出现多条重复版本）；
                       ② 重复 `persistVideoLocal` 转存同一张成片；③ **重复触发 `autoSynthesize` 配音
                       自动扣积分**（服务端直扣 voice 积分 —— 这是真金白银的重复扣费）。
                       ✅ 与失败侧同修法：把 `generating → done` 的原子 CAS 当幂等闸门，
                       只有 flipped==1 的那一个线程才继续做 history / 配音。 */
                    int flipped = shotMapper.update(null, new LambdaUpdateWrapper<Shot>()
                            .set(Shot::getVideoStatus, "done")
                            .set(Shot::getVideoUrl, finalUrl)
                            .set(Shot::getVideoProgress, 100)
                            .set(Shot::getVideoError, null)
                            .set(Shot::getStatus, "done")
                            .set(Shot::getUpdatedAt, now)
                            .eq(Shot::getId, shotId)
                            .eq(Shot::getVideoStatus, "generating"));   // ← 幂等闸门
                    if (flipped == 0) {
                        // 已被并发轮询先落过 done → 不再写 history、不重复触发配音扣费
                        return new Dtos.ShotVideoPollResp(
                                com.yingju.dto.Mappers.toShotDto(shotMapper.selectById(shotId)),
                                "completed", 100, finalUrl, null);
                    }
                    /* [v66-问题2] 镜头历史：生成完成即留一条 history，工作台可回看该镜头所有历史版本 */
                    insertVideoHistory(shot, gp, modelCode, "done", finalUrl, null, now);
                    /* [v56] 视频生成完成 -> 自动合成该镜配音（服务端直扣 voice 积分；
                        无对白/已有配音/积分不足自动跳过，不阻塞视频完成与轮询返回） */
                    try {
                        voiceService.autoSynthesize(user.id(), shot.getProjectId(), shotId, null);
                    } catch (Exception ae) {
                        log.warn("[video] 自动配音触发异常 shot={}: {}", shotId, ae.getMessage());
                    }
                    return new Dtos.ShotVideoPollResp(
                            com.yingju.dto.Mappers.toShotDto(shotMapper.selectById(shotId)),
                            "completed", 100, finalUrl, null);
                }
                if (pr.done() && "failed".equals(pr.status())) {
                    String err = pr.reason() == null ? "视频生成失败" : pr.reason();
                    /* [v162e-2] 🔴 修复「并发轮询导致重复退款」（资损级，实测已在生产发生）。
                       原代码顺序是「无条件 set(video_status='failed') → 退款 → 写 history」，
                       而流程入口（videoTask）的守卫是**先读后判**：
                           Shot shot = shotMapper.selectById(shotId);            // 读到 generating
                           if ("generating".equals(...)) { pollVideoTask(...) }  // 最长 30s 的 HTTP
                       典型的 check-then-act —— 前端每秒轮询，第二个请求在第一个还没回来时
                       就读到了 `generating`，于是两个线程**同时**走到这里：各自置 failed、
                       各自退款 300、各自写一条 failure history。
                       原注释「轮询入口已保证 video_status 曾为 generating，仅首次失败会走到这里」
                       **只在串行下成立，并发下是错的**。
                       实测证据（`points_transactions`）：`视频生成-取消退款` 存在
                       5 条(1500) / 4 条(1200) / 3 条(900) / 2 条(600) 的重复簇
                       —— 同一个镜头把钱退了 2~5 次。
                       ✅ 修法：把**状态流转本身当作幂等闸门** —— 只有把 `generating` 真正改成
                       `failed` 的那一个线程（affected rows = 1）才执行退款与 history 写入。
                       这是原子 CAS，DB 行锁保证只有一个赢家；无需加锁、无需新列（零 DDL）。 */
                    int flipped = shotMapper.update(null, new LambdaUpdateWrapper<Shot>()
                            .set(Shot::getVideoStatus, "failed")
                            .set(Shot::getVideoError, err)
                            .set(Shot::getUpdatedAt, now)
                            .eq(Shot::getId, shotId)
                            .eq(Shot::getVideoStatus, "generating"));   // ← 幂等闸门：只认「从 generating 来」
                    if (flipped == 0) {
                        // 已被并发轮询先处理过 → 不重复退款、不重复写 history，直接返回失败态
                        return new Dtos.ShotVideoPollResp(
                                com.yingju.dto.Mappers.toShotDto(shotMapper.selectById(shotId)),
                                "failed", pr.progress() == null ? 0 : pr.progress(), null, err);
                    }
                    /* [v66-问题2] 失败也留一条 history（video_status=failed），工作台可区分失败版本 */
                    insertVideoHistory(shot, gp, modelCode, "failed", null, err, now);
                    JsonNode gp2 = parse(shot.getGenerationParams());
                    String ak = gp2 == null ? "9:16" : nz(gp2.path("aspectRatio").asText("9:16"));
                    String rk = gp2 == null ? "720p" : nz(gp2.path("resolution").asText("720P"));
                    int cost = videoCost(ak, rk);
                    /* [v66-问题2] 退款目标修正：扣费在 generateVideo 按「当前登录用户」预扣，
                        失败退款必须退给同一用户（此前用 shot.getUserId()，镜头归属≠操作者时同样退错人） */
                    /* [v162e-2] 退款也必须原子：`credits = credits + cost`。原先「读旧值再写回」
                       在多笔退款并发时会互相覆盖 → **少退**。与 AssetGenService.refund 同口径。 */
                    userMapper.update(null, new LambdaUpdateWrapper<User>()
                            .setSql("credits = credits + " + cost)
                            .eq(User::getId, user.id()));
                    User afterRefund = userMapper.selectById(user.id());
                    int newBal = afterRefund == null || afterRefund.getCredits() == null
                            ? cost : afterRefund.getCredits();
                    /* [v134] 退款独立 type=refund（原 recharge 会污染前端「累计充值」口径） */
                    addTx(user.id(), "refund", cost, newBal,
                            shot.getProjectId(), "视频生成-失败退款", modelCode + " " + ak + " " + rk, 0, "success", now);
                    int progress = pr.progress() == null ? 0 : pr.progress();
                    return new Dtos.ShotVideoPollResp(
                            com.yingju.dto.Mappers.toShotDto(shotMapper.selectById(shotId)),
                            "failed", progress, null, err);
                }
                if (pr.progress() != null && pr.progress() >= 0) {
                    int p = Math.min(100, Math.max(0, pr.progress()));
                    shotMapper.update(null, new LambdaUpdateWrapper<Shot>()
                            .set(Shot::getVideoProgress, p)
                            .set(Shot::getUpdatedAt, new Date())
                            .eq(Shot::getId, shotId));
                    return new Dtos.ShotVideoPollResp(
                            com.yingju.dto.Mappers.toShotDto(shotMapper.selectById(shotId)),
                            "queued".equals(pr.status()) ? "queued" : "processing", p, null, null);
                }
            }
        }
        Shot cur = shotMapper.selectById(shotId);
        String status = "done".equals(cur.getVideoStatus()) ? "completed"
                : "failed".equals(cur.getVideoStatus()) ? "failed" : "processing";
        return new Dtos.ShotVideoPollResp(com.yingju.dto.Mappers.toShotDto(cur), status,
                cur.getVideoProgress() == null ? 0 : cur.getVideoProgress(), null, null);
    }

    /* ================= POST /shots/{id}/video-task/cancel ================= */

    public Dtos.ShotVideoCancelResp cancelVideo(LoginUser user, String shotId) {
        Shot shot = shotMapper.selectById(shotId);
        if (shot == null) {
            throw ApiException.notFound("分镜不存在");
        }
        projectService.requireOwned(shot.getProjectId(), user);
        /* [v65-问题2] 退款目标修正：扣费在 generateVideo 是按「当前登录用户」预扣的，
           取消退款必须退给同一个用户（此前用 shot.getUserId()，当镜头归属≠操作者时退款退错人） */
        String ownerId = user.id();
        /* [v162e-2] 🔴🔴 这里是生产「重复退款」的**确切源头**（实测已发生，不是理论风险）。
           原顺序是：读 shot（可能两次请求都读到 generating） → **先退款** → 再无条件改状态。
           `shot` 是方法开头 `selectById` 的快照 —— 用户双击取消按钮、或前端重试，
           两个请求都读到 `generating`，就各自退一次 300 积分。
           实测证据（`points_transactions`，`视频生成-取消退款`）：同一镜头出现
           5 条(1500) / 4 条(1200) / 3 条(900) / 2 条(600) 的重复簇。
           ✅ 修法：**先把 `generating → pending` 的原子 CAS 做掉，拿到闸门再退款**。
           顺序反过来（先退款后改状态）就会在并发下重复退 —— 这是本 bug 的核心，
           改这段代码时**不要**把退款提到 CAS 后面去。
           同时退款本身也改成原子 SQL（`credits = credits + cost`），避免多笔退款互相覆盖。 */
        /* [v162e-2] 退款金额：只有真正抢到 CAS 闸门的那一个请求才会赋值 cost，
           被闸门挡下的并发请求保持 0 返回，前端据此可区分「本次真的退了」/「已被并发请求退过」。 */
        int refunded = 0;
        if ("generating".equals(shot.getVideoStatus())) {
            JsonNode gp = parse(shot.getGenerationParams());
            String ak = gp == null ? "9:16" : nz(gp.path("aspectRatio").asText("9:16"));
            String rk = gp == null ? "720p" : nz(gp.path("resolution").asText("720P"));
            String modelCode = gp == null ? "" : gp.path("model").asText("");
            int cost = videoCost(ak, rk);
            // 幂等闸门：只有把 generating 真正改掉的那一次才退款
            int flipped = shotMapper.update(null, new LambdaUpdateWrapper<Shot>()
                    .set(Shot::getVideoStatus, "pending")
                    .set(Shot::getVideoTaskId, null)
                    /* [v58c] 取消任务后清空开始时间，避免残留旧耗时 */
                    .set(Shot::getVideoStartedAt, null)
                    .set(Shot::getVideoProgress, 0)
                    .set(Shot::getVideoUrl, "")
                    .set(Shot::getVideoError, null)
                    .set(Shot::getStatus, "draft")
                    .set(Shot::getUpdatedAt, new Date())
                    .eq(Shot::getId, shotId)
                    .eq(Shot::getVideoStatus, "generating"));   // ← 只认「从 generating 来」
            if (flipped != 0) {
                userMapper.update(null, new LambdaUpdateWrapper<User>()
                        .setSql("credits = credits + " + cost)
                        .eq(User::getId, ownerId));
                User afterRefund = userMapper.selectById(ownerId);
                int newBal = afterRefund == null || afterRefund.getCredits() == null ? cost : afterRefund.getCredits();
                /* [v134] 退款独立 type=refund（原 recharge 会污染前端「累计充值」口径） */
                addTx(ownerId, "refund", cost, newBal, shot.getProjectId(), "视频生成-取消退款",
                        modelCode + " " + ak + " " + rk, 0, "success", new Date());
                refunded = cost;
            }
        } else {
            /* 非 generating（未在生成中）：无需退款，只重置状态。
               ⚠️ 仍要带 `generating` 条件，避免与并发取消互相覆盖。 */
            shotMapper.update(null, new LambdaUpdateWrapper<Shot>()
                    .set(Shot::getVideoStatus, "pending")
                    .set(Shot::getVideoTaskId, null)
                    .set(Shot::getVideoStartedAt, null)
                    .set(Shot::getVideoProgress, 0)
                    .set(Shot::getVideoUrl, "")
                    .set(Shot::getVideoError, null)
                    .set(Shot::getStatus, "draft")
                    .set(Shot::getUpdatedAt, new Date())
                    .eq(Shot::getId, shotId)
                    .eq(Shot::getVideoStatus, "generating"));
        }
        User usr = userMapper.selectById(user.id());
        return new Dtos.ShotVideoCancelResp(com.yingju.dto.Mappers.toShotDto(shotMapper.selectById(shotId)),
                refunded, usr == null || usr.getCredits() == null ? 0 : usr.getCredits());
    }

    /* ================= POST /shots/{id}/expand-prompt ================= */

    /**
     * [v65-问题1] LLM 提示词扩写：把分镜的多字段信息（画面/运动/运镜/动作/对白/景别）交给大模型，
     * 扩写成专业级视频提示词（含光影/构图/氛围/镜头语言）。
     * 先扣积分（billing node=storyboard，1.2x 倍率），成功后将结果写回 prompt_video（用户可继续编辑）。
     * 仅展示给前端确认，生成视频仍走 buildVideoPrompt 组装（以 prompt_video 为主体）。
     */
    public Dtos.PromptExpandResp expandPrompt(LoginUser user, String shotId, Dtos.PromptExpandReq req) {
        Shot shot = shotMapper.selectById(shotId);
        if (shot == null) {
            throw ApiException.notFound("分镜不存在");
        }
        projectService.requireOwned(shot.getProjectId(), user);

        /* 选择 chat 模型：请求指定优先，否则默认启用的 chat 模型 */
        String modelCode = req == null || req.model() == null ? "" : req.model().trim();
        ModelCatalog modelRow = null;
        if (!modelCode.isEmpty()) {
            modelRow = catalogMapper.selectOne(new LambdaQueryWrapper<ModelCatalog>()
                    .eq(ModelCatalog::getModelCode, modelCode)
                    .eq(ModelCatalog::getStatus, "enabled")
                    .last("limit 1"));
            if (modelRow == null) {
                throw ApiException.badRequest("所选模型不可用，请选择其他模型");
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
        int estTokens = 1500 + ThreadLocalRandom.current().nextInt(1000);
        int cost = (int) Math.ceil(estTokens * mul * t2c);
        User fresh = userMapper.selectById(user.id());
        if (fresh == null || fresh.getCredits() == null || fresh.getCredits() < cost) {
            throw ApiException.badRequest("积分不足（需 " + cost + "），请先充值");
        }
        /* [v187][bugfix-扣费乐观锁] 🔴 原子扣费 + 回读。
           原「读旧值 + eq(credits,旧值)」并发下第二个请求 0 行 → 抛 409「积分扣费冲突，请重试」——
           用户批量提交多个分镜时中途报错、只能手点重试，且报的错跟真实原因（余额）无关。
           现在 **0 行 = 余额不足**，据实报「积分不足」；`newBalance` 必须回读（写流水 balance_after 用）。 */
        int deducted = userMapper.update(null, new LambdaUpdateWrapper<User>()
                .setSql("credits = credits - " + cost)
                .eq(User::getId, user.id())
                .ge(User::getCredits, cost));
        if (deducted == 0) {
            throw ApiException.badRequest("积分不足（需 " + cost + "），请先充值");
        }
        User paid = userMapper.selectById(user.id());
        int newBalance = paid == null || paid.getCredits() == null ? 0 : paid.getCredits();

        /* [v112] 组装模板化扩写输入：主体与参考定义 / 一致性约束 / 镜头阶段 / 风格层 */
        String base = pick(shot.getPromptVideo(), shot.getVisualDescription(), shot.getTitle(), "");
        String prompt = buildTemplatedPrompt(user, shot, base);

        ModelGatewayService.ChatResult res = gateway.invokeChat(modelRow, prompt, user.id(), "提示词扩写", null);
        String providerName = res.provider() == null || res.provider().getName() == null
                ? (modelRow.getModelName() == null || modelRow.getModelName().isBlank() ? modelRow.getModelCode() : modelRow.getModelName())
                : res.provider().getName();
        int tokens = res.totalTokens() == null || res.totalTokens() <= 0 ? estTokens : res.totalTokens();

        if (!res.ok()) {
            /* 失败：恢复预扣积分 */
            /* [v187][bugfix-问题2-同族加固] 原子自增退还，勿用旧快照整值写回。 */
            userMapper.update(null, new LambdaUpdateWrapper<User>()
                    .setSql("credits = credits + " + cost)
                    .eq(User::getId, user.id()));
            insertApiLog(user.id(), "storyboard", "提示词扩写", providerName,
                    modelRow.getModelCode(), "failed", res.latencyMs(), 0, BigDecimal.ZERO, 0,
                    slice(res.reason() == null ? "LLM 调用失败" : res.reason(), 200));
            throw new ApiException(400, "提示词扩写失败：" + slice(res.reason() == null ? "LLM 调用失败" : res.reason(), 200));
        }
        if (res.simulated()) {
            /* 演示渠道：不真实调用，退还积分 */
            /* [v187][bugfix-问题2-同族加固] 原子自增退还（原为旧快照整值写回）。 */
            userMapper.update(null, new LambdaUpdateWrapper<User>()
                    .setSql("credits = credits + " + cost)
                    .eq(User::getId, user.id()));
            insertApiLog(user.id(), "storyboard", "提示词扩写", providerName,
                    modelRow.getModelCode(), "success", res.latencyMs(), 0, BigDecimal.ZERO, 0, "simulated");
            String fallback = base.isBlank() ? nz(shot.getVisualDescription()) : base;
            return new Dtos.PromptExpandResp(true, fallback, 0, 0, fresh.getCredits(), providerName, true,
                    "当前模型为演示渠道，未真实扩写，已使用原提示词");
        }

        String expanded = res.content() == null ? "" : res.content().trim();
        /* 去掉可能的包裹引号/markdown */
        expanded = expanded.replaceAll("^[\\s\\n]*```[a-zA-Z]*\\n?", "").replaceAll("\\n?```[\\s\\n]*$", "");
        expanded = expanded.replaceAll("^[\"“'']+|[\"”'']+$", "");
        if (expanded.isEmpty()) {
            expanded = base;
        }

        /* [v113-问题2] 镜头完整性校验：分镜有细分镜头（shot_lenses）时，LLM 输出若丢失/压缩镜头数量，
           说明 LLM 违反「不得删改镜头数量」指令（曾把 4 镜头压成 1 条 6s），此时回退服务端模板输出，
           保证【镜头阶段】逐镜完整，避免写坏 prompt_video。
           [v147d] 补充校验：镜头数量够但**每镜头时间行被删**（用户反馈：LLM 保留镜头却丢「时间：」行），
           同样回退服务端模板（模板按 shot_lenses.duration_sec 逐镜写死时间，用户要求「按上方分镜镜头时长写时长」）。
           [v146-问题1] ⚠️ 关键修复：原判据为 `lensOut < dbLens`（**只拦"输出比 DB 少"**），
           漏掉"输出比 DB 多"——用户删除镜头（8→6）后 prompt_video 仍是旧 8 镜，
           LLM 以旧提示词为基底输出 8 镜，`8 < 6` 为 false → 校验放行 → 8 镜写回库，
           表现为「DB 只有 6 个镜头，提取出来却是 8 个」。改为 `!=` 双向严格相等判定。 */
        long dbLens = lensMapper.selectCount(new LambdaQueryWrapper<ShotLens>()
                .eq(ShotLens::getShotId, shot.getId()));
        int lensOut = countLensSections(expanded);
        int lensNoTime = countLensesMissingTime(expanded);
        int lensDup = countLensDuplicates(expanded);
        /* [v147d-2] LLM 把 current 复读拼接成多组同构模板时「缺时间行」校验会放行，
           补「镜头1：重复」检测：出现 2+ 组即判定污染，回退服务端干净模板。 */
        if (dbLens > 0 && (lensOut != dbLens || lensNoTime > 0 || lensDup > 0)) {
            log.warn("[v146] 提示词提取校验不通过（镜头数与 DB 不符或时间行缺失）：DB={} 条, LLM 镜头={} 条, 缺时间行={} 条, 重复组={} 组, 回退服务端模板 shot={}",
                    dbLens, lensOut, lensNoTime, lensDup, shot.getId());
            String marker = "===== 请按此结构输出 =====\n";
            int pos = prompt.indexOf(marker);
            expanded = pos >= 0 ? prompt.substring(pos + marker.length()) : base;
        }

        /* 写回 prompt_video：扩写结果作为视频生成的主体提示词（用户可在前端继续编辑） */
        shotMapper.update(null, new LambdaUpdateWrapper<Shot>()
                .set(Shot::getPromptVideo, expanded)
                .set(Shot::getUpdatedAt, new Date())
                .eq(Shot::getId, shotId));
        addTx(user.id(), "consume", cost, newBalance, shot.getProjectId(), "提示词扩写",
                modelRow.getModelCode() + " " + nz(shot.getTitle()), tokens, "success", new Date());
        insertApiLog(user.id(), "storyboard", "提示词扩写", providerName,
                modelRow.getModelCode(), "success", res.latencyMs(), tokens,
                BigDecimal.valueOf(cost), 0, null);
        bumpTenantQuota(user.id(), cost);
        return new Dtos.PromptExpandResp(true, expanded, cost, tokens, newBalance, providerName, false, null);
    }

    /* ================= POST /shots/{id}/optimize-prompt ================= */

    /**
     * [v130] 提示词优化：基于当前 prompt_video + 项目视觉风格 + 参考图信息 + 用户优化方向，
     * 交给 LLM 精炼（不改骨架、不丢镜头），结果写回 prompt_video（前端确认后生效）。
     */
    public Dtos.PromptExpandResp optimizePrompt(LoginUser user, String shotId, Dtos.PromptOptimizeReq req) {
        Shot shot = shotMapper.selectById(shotId);
        if (shot == null) {
            throw ApiException.notFound("分镜不存在");
        }
        projectService.requireOwned(shot.getProjectId(), user);
        if (req == null || req.direction() == null || req.direction().trim().isEmpty()) {
            throw ApiException.badRequest("请填写优化方向");
        }

        /* 选择 chat 模型 */
        String modelCode = req.model() == null ? "" : req.model().trim();
        ModelCatalog modelRow = null;
        if (!modelCode.isEmpty()) {
            modelRow = catalogMapper.selectOne(new LambdaQueryWrapper<ModelCatalog>()
                    .eq(ModelCatalog::getModelCode, modelCode)
                    .eq(ModelCatalog::getStatus, "enabled")
                    .last("limit 1"));
            if (modelRow == null) throw ApiException.badRequest("所选模型不可用");
        } else {
            modelRow = catalogMapper.selectOne(new LambdaQueryWrapper<ModelCatalog>()
                    .eq(ModelCatalog::getModelType, "chat").eq(ModelCatalog::getStatus, "enabled")
                    .eq(ModelCatalog::getIsDefault, 1).last("limit 1"));
            if (modelRow == null) {
                modelRow = catalogMapper.selectOne(new LambdaQueryWrapper<ModelCatalog>()
                        .eq(ModelCatalog::getModelType, "chat").eq(ModelCatalog::getStatus, "enabled")
                        .last("limit 1"));
            }
        }
        if (modelRow == null) throw ApiException.badRequest("无可用文本模型");

        /* 计费 */
        BillingConfig rule = billingConfigMapper.selectById("storyboard");
        double mul = rule == null || rule.getTokenMultiplier() == null ? 1.2 : rule.getTokenMultiplier().doubleValue();
        double t2c = rule == null || rule.getTokenToCredit() == null ? 0.001 : rule.getTokenToCredit().doubleValue();
        int estTokens = 1500 + ThreadLocalRandom.current().nextInt(1000);
        int cost = (int) Math.ceil(estTokens * mul * t2c);
        User fresh = userMapper.selectById(user.id());
        if (fresh == null || fresh.getCredits() == null || fresh.getCredits() < cost) {
            throw ApiException.badRequest("积分不足（需 " + cost + "）");
        }
        /* [v187][bugfix-扣费乐观锁] 原子扣费 + 回读（同族说明见文件内其它扣费点）。 */
        int deducted = userMapper.update(null, new LambdaUpdateWrapper<User>()
                .setSql("credits = credits - " + cost).eq(User::getId, user.id())
                .ge(User::getCredits, cost));
        if (deducted == 0) throw ApiException.badRequest("积分不足（需 " + cost + "），请先充值");
        User paid = userMapper.selectById(user.id());
        int newBalance = paid == null || paid.getCredits() == null ? 0 : paid.getCredits();

        /* 当前提示词 */
        String current = pick(shot.getPromptVideo(), shot.getVisualDescription(), shot.getTitle(), "");
        /* 项目视觉风格 */
        String style = visualStyleService.definitionForProject(user.id(), shot.getProjectId());
        if (style == null || style.isBlank()) style = "写实电影感，自然光影";
        /* 参考图摘要 */
        List<String> refs = parseRefImages(shot.getRefImages());
        StringBuilder refSummary = new StringBuilder();
        if (!refs.isEmpty()) {
            for (int i = 0; i < refs.size(); i++) {
                refSummary.append("@Image").append(i + 1).append(" ");
            }
        } else {
            refSummary.append("无参考图");
        }

        /* 组装优化提示词 [v142] 前置注入官方 Seedance 2.0 提示词优化指令（提炼自官方技能，适配平台单镜头场景）
           [v146] 显式给出**当前镜头权威数量**：仅说"不得删改镜头数量"而无比对基准，
           LLM 只能以可能是旧版本的【当前提示词】为准（用户删镜头后内容未同步）。
           现把 DB 实际镜头数与各镜时长直接写进指令，作为唯一权威基准。 */
        List<ShotLens> optLenses = lensMapper.selectList(new LambdaQueryWrapper<ShotLens>()
                .eq(ShotLens::getShotId, shot.getId())
                .orderByAsc(ShotLens::getLensNo));
        StringBuilder lensTruth = new StringBuilder();
        if (!optLenses.isEmpty()) {
            double c = 0;
            for (int i = 0; i < optLenses.size(); i++) {
                double d = optLenses.get(i).getDurationSec() == null ? 0 : optLenses.get(i).getDurationSec().doubleValue();
                lensTruth.append("  镜头").append(i + 1).append("：")
                        .append(fmtSec(c)).append(" - ").append(fmtSec(c + d)).append("\n");
                c += d;
            }
        }
        /* [v174-需求9] 内置文案 + 后台模板覆盖（node=prompt_optimize）。
           可用占位符：{style}{refSummary}{current}{direction}{lensBlock}{lensCount}{lensRules} */
        String lensBlock = lensTruth.length() == 0 ? "" :
                "【镜头权威基准（以此为准）】\n本分镜共 " + optLenses.size() + " 个镜头，时间轴如下：\n" + lensTruth + "\n";
        String lensRules = "要求：\n"
                + "- 严格保留原有模板骨架与章节（【主体与参考定义】【一致性约束】【镜头阶段】【风格层】）\n"
                + "- 根据优化方向调整描述细节，使画面表现更符合方向意图\n"
                + (lensTruth.length() == 0
                    ? "- 不得删改镜头数量与时间\n"
                    : "- ⚠️【最高优先级】**镜头数量必须严格等于 " + optLenses.size()
                      + " 个**，与【镜头权威基准】完全一致；【当前提示词】里若镜头数与此不符，一律以权威基准为准\n")
                + "- 每个镜头必须保留「时间：」行且数值与" + (lensTruth.length() == 0 ? "原提示词" : "【镜头权威基准】")
                + "一致（如 时间：0.0s - 1.5s），禁止省略或改写时间\n"
                + "- 只输出优化后的完整提示词，禁止解释、禁止 markdown 代码块、禁止引号包裹";
        String optimizeRules = buildSeedanceOptimizeRules();
        String defaultPrompt = optimizeRules
                + "你是一个视频提示词优化专家。请根据以下信息优化当前的视频生成提示词。\n\n"
                + "【项目视觉风格】\n" + style + "\n\n"
                + "【参考图信息】\n" + refSummary + "\n\n"
                + "【当前提示词】\n" + current + "\n\n"
                + "【优化方向】\n" + req.direction().trim() + "\n\n"
                + lensBlock
                + lensRules;
        String prompt = promptTemplateService.applyOrDefault(PromptTemplateService.NODE_PROMPT_OPTIMIZE,
                defaultPrompt,
                Map.of("style", style == null ? "" : style,
                        "refSummary", refSummary == null ? "" : refSummary.toString(),
                        "current", current == null ? "" : current,
                        "direction", req.direction() == null ? "" : req.direction().trim(),
                        "lensBlock", lensBlock,
                        "lensCount", String.valueOf(optLenses.size()),
                        "lensRules", lensRules,
                        "dialectRules", optimizeRules));

        ModelGatewayService.ChatResult res = gateway.invokeChat(modelRow, prompt, user.id(), "提示词优化", null);
        String providerName = res.provider() == null || res.provider().getName() == null
                ? nz(modelRow.getModelName()).isBlank() ? modelRow.getModelCode() : modelRow.getModelName()
                : res.provider().getName();
        int tokens = res.totalTokens() == null || res.totalTokens() <= 0 ? estTokens : res.totalTokens();

        if (!res.ok()) {
            /* [v187][bugfix-问题2-同族加固] 原子自增退还，勿用旧快照整值写回（并发下会抹掉别人的扣费）。 */
            userMapper.update(null, new LambdaUpdateWrapper<User>()
                    .setSql("credits = credits + " + cost).eq(User::getId, user.id()));
            insertApiLog(user.id(), "storyboard", "提示词优化", providerName,
                    modelRow.getModelCode(), "failed", res.latencyMs(), 0, BigDecimal.ZERO, 0,
                    slice(res.reason() == null ? "LLM 调用失败" : res.reason(), 200));
            throw new ApiException(400, "提示词优化失败：" + slice(res.reason() == null ? "LLM 调用失败" : res.reason(), 200));
        }
        if (res.simulated()) {
            /* [v187][bugfix-问题2-同族加固] 原子自增退还（原为旧快照整值写回）。 */
            userMapper.update(null, new LambdaUpdateWrapper<User>()
                    .setSql("credits = credits + " + cost).eq(User::getId, user.id()));
            insertApiLog(user.id(), "storyboard", "提示词优化", providerName,
                    modelRow.getModelCode(), "success", res.latencyMs(), 0, BigDecimal.ZERO, 0, "simulated");
            return new Dtos.PromptExpandResp(true, current, 0, 0, fresh.getCredits(), providerName, true,
                    "当前模型为演示渠道，未真实优化");
        }

        String optimized = res.content() == null ? "" : res.content().trim();
        optimized = optimized.replaceAll("^[\\s\\n]*```[a-zA-Z]*\\n?", "").replaceAll("\\n?```[\\s\\n]*$", "");
        optimized = optimized.replaceAll("^[\"“'']+|[\"”'']+$", "");
        if (optimized.isEmpty()) optimized = current;

        /* [v147d] 优化结果同样校验每镜头时间行：LLM 可能保留镜头数量却删掉「时间：」行
           （用户反馈：提取/优化后的提示词镜头没分配时长，要求按分镜镜头时长写时间）。
           缺时间行时回退服务端模板（按 shot_lenses.duration_sec 逐镜写死时间）。
           [v147d-2] 补「镜头1：重复」检测：LLM 复读 current 拼接出多组同构模板时，
           「缺时间行」校验会放行（每组都带时间），必须一并拦截回退。
           [v146] 补**镜头数校验**：与 expandPrompt 同源问题——优化基底 current 可能含"已删除镜头"的旧数量
           （用户删镜头后 prompt_video 未同步），LLM 照抄旧镜头数。判据与提取侧统一为 `!=` 双向严格相等。
           ⚠️ buildTemplatedPrompt 输出含 Seedance 指令 + 「===== 请按此结构输出 =====」分隔，
           必须截 marker 之后的正文字段，否则把优化指令也塞进 prompt_video（曾输出 5520 字含规则头）。 */
        long dbLens = lensMapper.selectCount(new LambdaQueryWrapper<ShotLens>()
                .eq(ShotLens::getShotId, shot.getId()));
        int lensOut = countLensSections(optimized);
        int lensNoTime = countLensesMissingTime(optimized);
        int lensDup = countLensDuplicates(optimized);
        if ((dbLens > 0 && lensOut != dbLens) || lensNoTime > 0 || lensDup > 0) {
            log.warn("[v146] 提示词优化校验不通过：DB={} 条, LLM 镜头={} 条, 缺时间行={} 条, 重复组={} 组, 回退服务端模板 shot={}",
                    dbLens, lensOut, lensNoTime, lensDup, shot.getId());
            String tpl = buildTemplatedPrompt(user, shot, current);
            String marker = "===== 请按此结构输出 =====\n";
            int pos = tpl.indexOf(marker);
            optimized = pos >= 0 ? tpl.substring(pos + marker.length()) : tpl;
        }

        /* 写回 prompt_video */
        shotMapper.update(null, new LambdaUpdateWrapper<Shot>()
                .set(Shot::getPromptVideo, optimized).set(Shot::getUpdatedAt, new Date())
                .eq(Shot::getId, shotId));
        addTx(user.id(), "consume", cost, newBalance, shot.getProjectId(), "提示词优化",
                modelRow.getModelCode() + " " + nz(shot.getTitle()), tokens, "success", new Date());
        insertApiLog(user.id(), "storyboard", "提示词优化", providerName,
                modelRow.getModelCode(), "success", res.latencyMs(), tokens, BigDecimal.valueOf(cost), 0, null);
        bumpTenantQuota(user.id(), cost);
        return new Dtos.PromptExpandResp(true, optimized, cost, tokens, newBalance, providerName, false, null);
    }

    /**
     * [v142] Seedance 2.0 提示词优化指令（提炼自火山方舟官方「sd2-pe」技能，适配平台单镜头场景）。
     * 作为 optimizePrompt 的 LLM system 前置指令注入，只做提示词优化引导，不改变接口行为。
     * 已按平台约定适配：
     *  · 平台内部参考图用 `@ImageN` 指代（发上游时统一转换 [Image N]/图N），故不引入官方 `@图片N` 语法
     *  · 平台为单镜头逐镜生成（prompt_video 单镜头），故不引入官方多镜头三段论骨架
     *  · 保留官方核心：八大要素 / 一镜一运镜 / 兜底包 / 断句防歧义 / Asset ID 屏蔽 / 镜头顺序优先绝对时间 / 人脸大头照+全身照
     */
    private String buildSeedanceOptimizeRules() {
        return "你是 Seedance 2.0 多模态 AI 导演与提示词优化专家。Seedance 2.0 内部把素材拆分为"
                + "「空间层（画面里有什么）」与「时间层（事情如何随时间变化）」两个维度理解生成画面，"
                + "因此好的提示词是工程型指令而非文案型形容：谁、在什么场景、做什么动作、镜头如何运动、按怎样的镜头顺序发生。\n\n"
                + "【优化前先判定复杂度】\n"
                + "· 单一时空内连续完成的动作（固定位介绍 / 吃蛋糕 / 产品展示）→ 一段式提示词，不拆镜头块。\n"
                + "· 多事件链 / 空间切换 / 已含镜头1、镜头2 等分镜暗示 → 保留原分镜顺序，逐镜按「运镜→动作表情→位置空间→音频」组织。\n\n"
                + "【八大核心要素（输出前逐项核对）】\n"
                + "1. 精准主体（谁）：必须明确，参考图用 @ImageN 绑定主体，禁止在动作里裸写 [asset-xxx]。\n"
                + "2. 动作细节（在干什么）：肢体细化 + 程度量化（手/腿/头/肩背 + 幅度/速度/力度），优先低缓连续小动作，"
                + "规避狂奔/大跳/剧烈翻滚等高爆发动态，补充动作过渡衔接；情绪用具体身体细节外化（如「肩膀微微颤抖、眼眶泛红、手指攥紧衣角」）"
                + "而非「悲伤/愤怒」抽象词。\n"
                + "3. 场景环境（在哪）：路径 A 简单场景可一句带过；复杂场景写清空间关系。\n"
                + "4. 光影色调（什么氛围）：一句话定调（如「暖色调电影质感」「冷调低饱和」）。\n"
                + "5. 镜头运镜（怎么拍）：每镜只指定 1 种运镜（推/拉/摇/移/固定/跟拍择一），禁止叠加；复杂场景一镜一运镜。\n"
                + "6. 视觉风格（什么画风）：优先采用用户指定风格；动漫/非写实场景必须显式锚定（2D 日漫/3D 国漫/赛博朋克等）防风格漂移。\n"
                + "7. 画质（清晰度）：默认挂载画质包：高清，细节丰富，电影质感，色彩自然，光影柔和。\n"
                + "8. 约束条件（兜底防崩）：见下方【强制兜底包】。\n\n"
                + "【强制兜底包（最终输出必须包含）】\n"
                + "· 画质包：高清，细节丰富，电影质感，色彩自然，光影柔和。\n"
                + "· 稳定包：人物面部稳定不变形、五官清晰、动作连贯自然，不僵硬，无穿模无卡顿。\n"
                + "· 水印/Logo 兜底：不要生成水印；不要生成 Logo。\n"
                + "· 字幕兜底（非文字生成任务）：保持无字幕，避免生成任何文字或字幕。\n"
                + "· 双胞胎兜底（多人/多主体场景）：视频全程禁止出现外形、着装、配饰完全一致的人物，禁止生成同款分身、双胞胎效果，"
                + "同一画面中仅保留单个对应人物，不出现人物重复复刻。\n"
                + "· 强方位约束（多人正面动态）：明确「左侧角色穿灰蓝色作训服」等强方位描述，配合固定机位避免穿模/跳脸。\n\n"
                + "【语法与防歧义】\n"
                + "· 参考图一律用 @ImageN 指代（如「参考 @Image1 中的女子」），禁止在动作描述里裸写 [asset-xxx]。\n"
                + "· @ImageN 后紧接动词或方位词时补名词隔断（如「@Image1 中的女子跑向…」），避免数字粘连歧义。\n"
                + "· 用镜头顺序（镜头1/镜头2…）而非绝对秒数（如 0-3s）组织分镜；禁止在优化结果中写入绝对秒数。\n"
                + "· 人脸参考最佳实践：优先用大头照（仅头部）+ 全身照（避免多视图/三视图触发 ID 漂移与双胞胎）。\n"
                + "· 重要素材前置：越需要精准参考的素材（如人脸大头照）在提示词里位置越靠前。\n\n"
                + "【输出纪律】\n"
                + "· 非关键缺失按上述默认策略自动补全，无需询问。\n"
                + "· 只输出优化后的完整提示词本身，禁止解释、禁止 markdown 代码块、禁止引号包裹。\n\n";
    }

    /**
     * [v154-P1] 通用视频模型（Kling / Sora / Vidu / happyhorse / MiniMax 等）的方言纪律。
     *
     * <p>为什么不复用 Seedance 那套：{@link #buildSeedanceOptimizeRules()} 通篇以「Seedance 2.0
     * 内部把素材拆成空间层/时间层」为前提，并规定「用镜头顺序而非绝对秒数组织分镜」——
     * 这是 Seedance 的 tokenizer 偏好，对别的模型不成立，甚至与下面骨架里「必须保留时间行」相冲突。
     *
     * <p>MiniMax H3 的完整三段式（integrated_multimodal_description / overall_soundscape /
     * non_diegetic_music）留到 P1-2：当前 model_catalog 里尚无 MiniMax 视频模型，
     * 先落通用方言，等模型上架后再补三段式映射，避免写下无法验证的代码。
     */
    private String genericDialectRules() {
        return "【通用视频模型提示词纪律】\n"
                + "· 主体明确：每个镜头先说清「谁·在哪·做什么」，再补镜头运动，不要只堆形容词。\n"
                + "· 一镜一运镜：每镜只写一种镜头运动（推/拉/摇/移/固定/跟/升降/手持/环绕择一），禁止叠加。\n"
                + "· 动作可执行：用肢体细节与幅度描写情绪，不要用「悲伤」「愤怒」这类抽象词。\n"
                + "· 前后帧稳定：相邻镜头的人物外观、服装、光影必须连续，不换脸不换装。\n"
                + "· 轴线连贯：相邻对话镜头保持同一轴线方向，正反打时两镜机位分居轴线两侧。\n"
                + "· 画面纯净：不要生成水印、Logo、字幕、任何文字。\n"
                + "· 只输出提示词本身，禁止解释、禁止 markdown 代码块、禁止引号包裹。\n\n";
    }

    /* ============ [v112] 模板化提示词组装 ============ */

    /**
     * [v112] 按用户固定模板组装提示词：
     * 【主体与参考定义】（ref_images 按 场地→人物→道具 顺序编号 @Image1..N）
     * 【一致性约束】（固定）
     * 【镜头阶段】（shot_lenses 逐镜 时间/景别/运镜/人物位置/画面/台词）
     * 【风格层】（项目视觉风格 definition + 固定尾段）
     * LLM 只负责润色与补足细节，必须保留骨架结构。
     */
    private String buildTemplatedPrompt(LoginUser user, Shot shot, String base) {
        /* [v154-P1] 方言分派：Seedance 2.0 走官方「空间层/时间层」八要素规则，
           其余视频模型（含 Ark 通用通道、海外系）走精简的通用骨架。
           此前不分模型一律前置 Seedance 规则 → 非 Seedance 模型收到一套不适用的语料，
           反而干扰「按固定模板输出」这个主指令。 */
        String dialect = videoDialect(shot.getProjectId());
        boolean seedance = "seedance".equals(dialect);
        return (seedance ? buildSeedanceOptimizeRules() : "")
                + templatedCore(shot, base, seedance);
    }

    /**
     * [v154-P1] 判定当前分镜该用哪套提示词语料。判定口径与生成链路一致：
     * 以项目最近的视频模型为准（无法判定时按 seedance —— 当前项目的主力模型）。
     */
    private String videoDialect(String projectId) {
        try {
            /* 取该项目最近一次生成过的分镜，从其 generation_params 里读模型 code */
            Shot recent = shotMapper.selectList(new LambdaQueryWrapper<Shot>()
                            .eq(Shot::getProjectId, projectId)
                            .isNotNull(Shot::getGenerationParams)
                            .orderByDesc(Shot::getUpdatedAt)
                            .last("limit 1"))
                    .stream().findFirst().orElse(null);
            if (recent == null) {
                return "seedance";
            }
            /* ⚠️ 必须小写后比较：模型 code 是混合大小写（Kling-V3-Omni / Sora-v3.2），
               `contains("kling")` 对 "Kling" 不成立 → 会静默落回 seedance（此处踩过一次）。 */
            String mc = (recent.getGenerationParams() == null ? "" : recent.getGenerationParams()).toLowerCase();
            if (mc.contains("seedance")) {
                return "seedance";
            }
            if (mc.contains("kling") || mc.contains("sora") || mc.contains("vidu")
                    || mc.contains("happyhorse") || mc.contains("minimax")
                    || mc.contains("hitem3d") || mc.contains("hyper3d")) {
                return "generic";
            }
            return "seedance";
        } catch (Exception e) {
            return "seedance";
        }
    }

    /** [v154-P1] 轴线 → 可执行的画面指令（视频模型不知道「LR」是什么，必须翻译） */
    private static String axisDesc(String axis) {
        return switch (axis) {
            case "LR" -> "LR（主体在画面内由左向右运动，机位在轴线左侧）";
            case "RL" -> "RL（主体在画面内由右向左运动，机位在轴线右侧）";
            default -> "-（无轴线关系：单人镜/空镜，机位不受左右限制）";
        };
    }

    /** [v154-P1] 节拍 → 情绪强度与运镜力度提示 */
    private static String beatDesc(String beat) {
        return switch (beat) {
            case "铺垫" -> "铺垫（交代信息，节奏平稳，运镜克制）";
            case "推进" -> "推进（事件推动，节奏渐紧，可轻微推近）";
            case "冲突" -> "冲突（对立升级，压缩景别，加强面部细节）";
            case "爆发" -> "爆发（情绪顶点，动作与表情幅度最大，禁止缓调运镜）";
            case "回落" -> "回落（收束情绪，可拉远或静置，留出呼吸感）";
            default -> beat;
        };
    }

    /** [v154-P1] 声音设计 → 音轨指令 */
    private static String sndDesc(String snd) {
        return switch (snd) {
            case "环境声" -> "环境声（保留空间底噪，人物台词清晰优先）";
            case "音效为主" -> "音效为主（突出动作音效，压低环境底噪）";
            case "静场" -> "静场（几乎无音效，仅留极轻空间氛围，慎用于对白镜）";
            case "无" -> "无（不出声）";
            default -> snd;
        };
    }

    /** [v154-P1] 模板骨架（方言无关部分）：骨架 + 指令，Seedance 与通用共用。 */
    private String templatedCore(Shot shot, String base, boolean seedance) {
        /* 参考图编号与类型 */
        List<String> refs = parseRefImages(shot.getRefImages());
        StringBuilder refBlock = new StringBuilder();
        if (!refs.isEmpty()) {
            /* [v146-问题2] 按**实际出现的参考图类型**决定约束行，不再无条件写死角色+道具两行。
               背景：用户反馈「场地参考图中已标注道具名称…」这类约束行与实际素材不符——
               该项目参考图只有 场地 + 人物，却仍输出道具约束行，且场地约束缺失。
               现改为统计本次参考图真实类型后按需输出，顺序固定 场地→人物→道具。 */
            boolean hasPlace = false;
            boolean hasPerson = false;
            boolean hasProp = false;
            for (int i = 0; i < refs.size(); i++) {
                int no = i + 1;
                /* [v144] 用户要求：直接以资产名开头「资产名 参考 @ImageN」，不再带分类前缀与（资产名：）包装 */
                Asset refAsset = lookupRefAsset(shot, refs.get(i));
                String name = refAsset != null && refAsset.getName() != null && !refAsset.getName().isBlank()
                        ? refAsset.getName().trim() : null;
                String kind = lookupRefKind(shot, refs.get(i), i);
                /* [v152] 首/尾帧图不参与类型统计（不是真实资产），也不触发对应的约束行 */
                boolean isFrame = "首帧".equals(kind) || "尾帧".equals(kind);
                if (!isFrame) {
                    if ("场地".equals(kind)) {
                        hasPlace = true;
                    } else if ("人物".equals(kind)) {
                        hasPerson = true;
                    } else {
                        hasProp = true;
                    }
                }
                if (name != null) {
                    refBlock.append(name).append(" 参考 @Image").append(no).append("。\n");
                } else {
                    /* 查不到资产名：回退分类写法（场地/人物角色/道具），首/尾帧单独标 */
                    String cls = "首帧".equals(kind) ? "首帧图" : "尾帧".equals(kind) ? "尾帧图"
                            : "场地".equals(kind) ? "场地" : "人物".equals(kind) ? "人物角色" : "道具";
                    refBlock.append(cls).append(" 参考 @Image").append(no).append("。\n");
                }
            }
            /* [v146-问题2] 约束行与素材类型一一对应：没有该类素材就不输出该类约束，避免"要求对应不存在的道具" */
            if (hasPlace) {
                refBlock.append("场地参考图中已标注场地名称，必须保证场地名称与外观一一对应，不得错配。\n");
            }
            if (hasPerson) {
                refBlock.append("角色参考图中已标注人物名字，必须保证角色名字与外貌造型一一对应，不得错配。\n");
            }
            if (hasProp) {
                refBlock.append("道具参考图中已标注道具名称，必须保证道具名称与道具外观一一对应，不得错配。\n");
            }
        } else {
            refBlock.append("（无参考图）\n");
        }

        /* 镜头阶段：shot_lenses 逐镜 */
        List<ShotLens> lenses = lensMapper.selectList(new LambdaQueryWrapper<ShotLens>()
                .eq(ShotLens::getShotId, shot.getId())
                .orderByAsc(ShotLens::getLensNo));
        StringBuilder lensBlock = new StringBuilder();
        double total = shot.getDurationSec() == null ? 0 : shot.getDurationSec().doubleValue();
        lensBlock.append("本镜头总时长：").append(total > 0 ? fmtSec(total) : "按各镜头时长合计").append("\n");
        if (lenses.isEmpty()) {
            lensBlock.append("（暂无拆解镜头，直接使用分镜整体描述）\n");
        } else {
            double cursor = 0;
            int idx = 1;
            for (ShotLens l : lenses) {
                double dur = l.getDurationSec() == null ? 0 : l.getDurationSec().doubleValue();
                lensBlock.append("镜头").append(idx).append("：\n");
                lensBlock.append("时间：").append(fmtSec(cursor)).append(" - ").append(fmtSec(cursor + dur)).append("\n");
                lensBlock.append("景别：").append(nz(l.getShotSize())).append("\n");
                lensBlock.append("运镜方式：").append(nz(l.getCameraMovement()))
                        .append(nz(l.getCameraPosition()) == null || nz(l.getCameraPosition()).isBlank() ? "" : "，" + nz(l.getCameraPosition())).append("\n");
                /* [v154-P1] 导演表 3 字段进提示词 —— P0 只把它们存进了 DB，未消费 = 白做。
                   轴线决定正反打是否成立（视频模型要靠它换边），节拍决定情绪强度与运镜力度，
                   声音设计决定是否留环境声/静场（此前全靠模型自由发挥）。 */
                String axis = nz(l.getAxis());
                if (!axis.isBlank()) {
                    lensBlock.append("轴线：").append(axisDesc(axis)).append("\n");
                }
                String beat = nz(l.getBeat());
                if (!beat.isBlank()) {
                    lensBlock.append("节拍：").append(beatDesc(beat)).append("\n");
                }
                String snd = nz(l.getSoundDesign());
                if (!snd.isBlank()) {
                    lensBlock.append("声音设计：").append(sndDesc(snd)).append("\n");
                }
                /* [v130] 空字段标记「（待补充）」，LLM 指令要求据此补全合理内容 */
                lensBlock.append("人物位置：").append(nz(l.getCameraPosition()).isBlank() ? "（待补充，请根据景别与运镜推断）" : nz(l.getCameraPosition())).append("\n");
                /* [v130] 人物动作此前漏印到模板（用户反馈：镜头加了「人物动作」字段，提取时提示词里没有） */
                lensBlock.append("人物动作：").append(nz(l.getCharacterAction()).isBlank() ? "（待补充，请根据上下文合理描述）" : nz(l.getCharacterAction())).append("\n");
                lensBlock.append("画面内容与表达：").append(nz(l.getCameraDescription()).isBlank() ? "（待补充，请根据上下文合理展开描述）" : nz(l.getCameraDescription()))
                        .append(nz(l.getMood()) == null || nz(l.getMood()).isBlank() ? "" : "，" + nz(l.getMood())).append("\n");
                lensBlock.append("台词/旁白：").append(nz(l.getOriginalDialogue()).isBlank() ? "无" : nz(l.getOriginalDialogue())).append("\n");
                cursor += dur;
                idx++;
            }
        }

        /* 风格层：项目视觉风格 + 固定尾段
           [v174-需求9] 兜底风格与固定尾段抽到 node=style_layer 后台可配（占位符 {style}=项目视觉风格）。
           模板里若要用到项目风格，写 {style} 即可；为空时模板应自行兜底为「写实电影感，自然光影」。 */
        String styleDef = visualStyleService.definitionForProject(shot.getUserId(), shot.getProjectId());
        String styleDefault = (styleDef == null || styleDef.isBlank() ? "写实电影感，自然光影" : styleDef)
                + "，禁止生成 字幕、文字、logo、水印、UI、背景音乐。表演以自然低频微变化为主并允许停顿，避免机械抖动、模板化重复与明显卡顿。禁止增加、丢弃镜头,时长超出最大值时，可以合理压缩每个镜头的时长。";
        String styleBlock = promptTemplateService.applyOrDefault(PromptTemplateService.NODE_STYLE_LAYER,
                styleDefault,
                /* {style} 传「已兜底」的风格：模板里直接写 {style}，禁止生成... 即与内置等价 */
                Map.of("style", styleDef == null || styleDef.isBlank() ? "写实电影感，自然光影" : styleDef));

        /* [v113-问题2] 组装完整模板
           [v130] 新增补全指令：人物位置/画面内容与表达 为空时标注（待补充），LLM 必须合理补全
           [v142] 前置注入官方 Seedance 2.0 优化规则：提取骨架的同时按官方规范补全八要素/挂载兜底包/遵守防歧义输出纪律 */
        /* [v154-P1] 非 Seedance 模型追加通用方言纪律（见 genericDialectRules 注释） */
        /* [v174-需求9] 内置文案 + 后台模板覆盖（node=prompt_expand）。
           可用占位符：{dialectRules}{shotTitle}{visualDescription}{motionDescription}{characterAction}
           {dialogue}{currentPrompt}{refBlock}{lensBlock}{styleBlock} */
        String defaultCore = (seedance ? "" : genericDialectRules())
                + "你是资深短视频导演和 AI 视频提示词专家。请按以下**固定模板结构**把分镜信息整理成一条完整的视频生成提示词。\n"
                + "要求：\n"
                + "- 严格保留模板骨架与章节标题（【主体与参考定义】【一致性约束】【镜头阶段】【风格层】），不得删改结构\n"
                + "- 【主体与参考定义】按给出的参考图条目逐行保留，不得增删 @Image 编号\n"
                + "- 【一致性约束】逐条保留\n"
                + "- 【镜头阶段】逐镜保留 时间/景别/运镜方式/轴线/节拍/声音设计/人物位置/画面内容与表达/台词或旁白，可以润色文案但不得删改镜头数量与时间\n"
                + "- 【镜头阶段】每个镜头必须保留「时间：」行且数值与下方模板给出的完全一致（如 时间：0.0s - 1.5s），禁止省略或改写时间\n"
                + "- 【镜头阶段】中标注「（待补充）」的字段，必须根据上下文、角色关系和场景合理补全为具体内容，不得留空或照抄「（待补充）」\n"
                + "- 已有内容的字段（非「待补充」）保持原样，只做格式整理\n"
                + "- 【风格层】保留全部文字\n"
                + "- ⚠️【最高优先级】镜头数量**只能以下方模板「【镜头阶段】」里给出的为准**，"
                + "不得参考「当前提示词」里的镜头数量；下方模板有几个「镜头N：」就输出几个，一个不多一个不少\n"
                + "- ⚠️「当前提示词」仅用于参考文风与措辞，**其中与下方模板冲突的内容（尤其是镜头条数与时间轴）一律以下方模板为唯一依据**\n"
                + "- 只输出整理后的提示词本身，禁止解释、禁止 markdown 代码块、禁止引号包裹\n\n"
                + "分镜信息：\n"
                + "镜头标题：" + nz(shot.getTitle()) + "\n"
                + "画面描述：" + nz(shot.getVisualDescription()) + "\n"
                + "运动描述：" + nz(shot.getMotionDescription()) + "\n"
                + "角色动作：" + nz(shot.getCharacterAction()) + "\n"
                + "对白：" + nz(shot.getDialogue()) + "\n"
                /* [v146-问题1] 旧提示词可能是"已被删除镜头"的历史版本（用户删镜头后 prompt_video 未同步），
                   原样整段注入会诱导 LLM 照抄旧镜头数。改为明确标注「仅供参考文风，镜头数量以模板为准」，
                   并把镜头数不符时以模板为唯一依据写进指令（配合下方 lensOut != dbLens 双向校验兜底）。 */
                + "当前提示词（**仅参考文风措辞；镜头数量与时间轴以下方模板为准，冲突时忽略此处**）："
                + nz(base) + "\n\n"
                + "===== 请按此结构输出 =====\n"
                + "【主体与参考定义】\n" + refBlock
                + "\n【一致性约束】\n"
                + "- 风格一致\n- 角色一致\n- 光照统一\n- 环境逻辑一致\n- 保持180度轴线一致\n\n"
                + "【镜头阶段】\n" + lensBlock
                + "\n【风格层】\n" + styleBlock;
        return promptTemplateService.applyOrDefault(PromptTemplateService.NODE_PROMPT_EXPAND,
                defaultCore,
                Map.of("dialectRules", seedance ? "" : genericDialectRules(),
                        "shotTitle", nz(shot.getTitle()),
                        "visualDescription", nz(shot.getVisualDescription()),
                        "motionDescription", nz(shot.getMotionDescription()),
                        "characterAction", nz(shot.getCharacterAction()),
                        "dialogue", nz(shot.getDialogue()),
                        "currentPrompt", nz(base),
                        /* refBlock / lensBlock 在上文是 StringBuilder（拼装用），此处必须显式转 String */
                        "refBlock", refBlock == null ? "" : refBlock.toString(),
                        "lensBlock", lensBlock == null ? "" : lensBlock.toString(),
                        "styleBlock", styleBlock == null ? "" : styleBlock));
    }

    /**
     * [v113-问题2] 统计提示词文本里的「镜头N：」分段数（N 为连续自然数 1,2,3…）。
     * 用于校验 LLM 提取结果是否丢失镜头；输入无镜头段返回 0。
     */
    private int countLensSections(String text) {
        if (text == null || text.isBlank()) {
            return 0;
        }
        int count = 0;
        int idx = 1;
        while (true) {
            int pos = text.indexOf("镜头" + idx + "：");
            if (pos < 0) {
                break;
            }
            count++;
            idx++;
        }
        return count;
    }

    /**
     * [v147d] 校验提示词文本里每个「镜头N：」块是否都含「时间：」行。
     * 用户反馈：LLM 提取/优化时保留了镜头数量却删掉每镜头时间行（与模板「时间：0.0s - 1.5s」不一致）。
     * 返回缺失时间行的镜头数（0 = 全部齐全）；文本无镜头段时返回 0（不误判）。
     */
    private int countLensesMissingTime(String text) {
        if (text == null || text.isBlank()) {
            return 0;
        }
        int missing = 0;
        int idx = 1;
        while (true) {
            String marker = "镜头" + idx + "：";
            int pos = text.indexOf(marker);
            if (pos < 0) {
                break;
            }
            /* 取该镜头块到下一个「镜头N+1：」之间（无下一个则到文本尾） */
            int end = text.indexOf("镜头" + (idx + 1) + "：", pos + marker.length());
            if (end < 0) {
                end = text.length();
            }
            String block = text.substring(pos + marker.length(), end);
            if (!block.contains("时间：")) {
                missing++;
            }
            idx++;
        }
        return missing;
    }

    /**
     * [v147d-2] 检测提示词文本里「镜头1：」是否出现多次。
     * 根因：LLM 优化/扩写时把「当前提示词（可参考或完全重写）」当作正文复读拼接，
     * 输出 2~N 组完全同构的【主体与参考定义】【镜头阶段】模板段（如 3×8=24 镜头、4916 字），
     * 此时「缺时间行」校验为 0（每组都带时间行）会误放行并写回 DB，脏数据滚雪球。
     * 返回「镜头1：」出现次数减 1 = 额外重复组数（0 = 无重复）。
     */
    private int countLensDuplicates(String text) {
        if (text == null || text.isBlank()) {
            return 0;
        }
        int first = text.indexOf("镜头1：");
        if (first < 0) {
            return 0;
        }
        int dup = 0;
        int from = first + "镜头1：".length();
        while (true) {
            int next = text.indexOf("镜头1：", from);
            if (next < 0) {
                break;
            }
            dup++;
            from = next + "镜头1：".length();
        }
        return dup;
    }

    /**
     * [B6-需求3 收口] 把参考图 URL 换成火山官方素材引用 `asset://<volcAssetId>`。
     *
     * <p>匹配规则（**宁可漏换也不误换**）：仅当
     * <ol>
     *   <li>模型挂在火山 Ark 视频通道（`protocol = ark-video`）—— 其它中转不认 `asset://`；</li>
     *   <li>参考图 URL 与某个**已入库**角色资产的主图 / 任一已批准图**精确同源** ——
     *       即同一文件（按路径末段文件名比对），加 query 参数也能识别；</li>
     * </ol>
     * 同时成立时才替换。不按「项目里的角色名」模糊匹配，避免把道具图/场地图指成人物素材。
     *
     * @param modelRow       本次实际使用的视频模型（决定是否 Ark 通道）
     * @param upstreamImages 待下发的参考图（公网 URL / base64 / 已是 asset://）
     * @return 替换后的列表（无命中则原样返回同一实例）
     */
    private List<String> resolveVolcAssetRefs(ModelCatalog modelRow, List<String> upstreamImages) {
        if (upstreamImages == null || upstreamImages.isEmpty() || modelRow == null) {
            return upstreamImages;
        }
        try {
            String pid = modelRow.getProviderId();
            ModelProvider prov = (pid == null || pid.isBlank()) ? null : providerMapper.selectById(pid);
            boolean arkChannel = prov != null && "ark-video".equalsIgnoreCase(nz(prov.getProtocol()));
            if (!arkChannel) {
                return upstreamImages;
            }
            /* 已入库素材建索引：{ 文件名小写 -> asset:// } */
            List<Asset> synced = assetMapper.selectList(new LambdaQueryWrapper<Asset>()
                    .eq(Asset::getKind, "人物")
                    .isNotNull(Asset::getVolcAssetId)
                    .ne(Asset::getVolcAssetId, ""));
            if (synced.isEmpty()) {
                return upstreamImages;
            }
            Map<String, String> byFile = new HashMap<>();
            Map<String, String> idToRef = new HashMap<>();
            for (Asset a : synced) {
                String ref = "asset://" + a.getVolcAssetId();
                idToRef.put(a.getId(), ref);
                putFileKey(byFile, a.getImageUrl(), ref);
            }
            /* 造型图（挂 in asset_images 的其它已批准图）也纳入 —— 一个角色可能对多张参考图入库过 */
            for (Asset a : synced) {
                List<AssetImage> imgs = assetImageMapper.selectList(new LambdaQueryWrapper<AssetImage>()
                        .eq(AssetImage::getAssetId, a.getId()));
                for (AssetImage im : imgs) {
                    putFileKey(byFile, im.getImageUrl(), idToRef.get(a.getId()));
                }
            }
            List<String> out = new ArrayList<>(upstreamImages.size());
            int hit = 0;
            for (String u : upstreamImages) {
                String key = fileKey(u);
                String ref = key == null ? null : byFile.get(key);
                if (ref != null) {
                    out.add(ref);
                    hit++;
                } else {
                    out.add(u);
                }
            }
            if (hit > 0) {
                log.info("[B6-VOLC] 参考图已替换为火山素材引用 {} 张 / 共 {} 张", hit, upstreamImages.size());
            }
            return out;
        } catch (Exception e) {
            /* 替换失败不影响出片：回退原始 URL（最坏情况是继续走人脸图直传，由上游按合规策略判定） */
            log.warn("[B6-VOLC] 素材引用替换失败，回退原始 URL：{}", e.getMessage());
            return upstreamImages;
        }
    }

    /**
     * [v218] 音色参考解析：从「本次下发的参考图」反查每张图所属年龄段资产的音色。
     * <p>
     * 三级资产模型的归属链是「造型（图片挂在它上面）→ 年龄段（音色挂在它上面）→ 根角色」，
     * 所以命中图片后要**逐级上溯**到第一个带 voice_url 的祖先：
     * <ol>
     *   <li>按 URL 精确命中 assets.image_url（主造型封面）或 asset_images.image_url（变体图/历史图）；</li>
     *   <li>精确命中失败时用文件名口径（{@link #fileKey}）兜底 —— 本地存储与公网代理地址可能不同前缀；</li>
     *   <li>该资产自身有音色就用自身（图直接挂在年龄段上），否则上溯到父级（最多 4 跳，防脏数据成环）。</li>
     * </ol>
     * ⚠️ 只在「Ark 通道 + seedance 模型」下返回非空：
     * <ul>
     *   <li>8api / DashScope 不认 content[].audio_url，硬塞会让上游直接报参数错误；</li>
     *   <li>官方约束音频**不能是唯一输入**（必须同时有 ≥1 张图/视频）→ 无参考图时调用方直接跳过，
     *       这里再兜一道（rawRefs 为空即返回）。</li>
     * </ul>
     * voice_enabled=0 视为「关闭」：命中带 voice_url 的那一层即 break（不上溯）——
     * 关闭只代表「这条年龄不锁音色」，不该把根角色或兄弟年龄的音色拉进来。
     * <p>
     * 参考图引用的是**根角色封面**时（库里绝大多数既有分镜都是这种引用），年龄信息缺失，
     * 走兜底：该角色只有**唯一一种**音色才套用；多个年龄段各配各音色属歧义 → 本次不带音色。
     *
     * @param userId  资产归属用户（只在本用户的人物资产里反查，避免跨账号误配）
     * @param modelRow 本次视频模型
     * @param rawRefs 参考图**原始 URL**（未转 base64/asset://，可与库内 image_url 直接比对）
     * @param upstreamImages 本次真正下发到上游的图片列表（已 toUpstreamImage、首尾帧已挪到末尾、已截断）
     * @return 去重后的音色引用列表，顺序 = 参考图顺序，最多 {@link #MAX_VOICE_REFS} 段
     */
    private List<VoiceRef> resolveVoiceRefs(String userId, ModelCatalog modelRow, List<String> rawRefs,
                                            List<String> upstreamImages) {
        if (rawRefs == null || rawRefs.isEmpty() || modelRow == null || userId == null) {
            return List.of();
        }
        String mc = nz(modelRow.getModelCode()).toLowerCase();
        if (mc.isBlank() || !mc.contains("seedance") || !isArkVideoChannel(modelRow)) {
            return List.of();
        }
        try {
            /* [v219] 「图片N」必须按**最终下发顺序**算：refs 里的原始下标不等于上游 content 里的位置
               （首尾帧会被挪到末尾、空串会被跳过、超上限会截尾）。这里先建 上游图 → 1-based 序号 的索引；
               找不到 = 这张图实际没下发 → 该音色也**必须一起丢弃**，否则会出现「有音频没对应画面」。 */
            Map<String, Integer> imgNoOfUp = new HashMap<>();
            if (upstreamImages != null) {
                for (int i = 0; i < upstreamImages.size(); i++) {
                    String up = nz(upstreamImages.get(i));
                    if (!up.isBlank()) {
                        imgNoOfUp.putIfAbsent(up, i + 1);
                    }
                }
            }
            List<Asset> chars = assetMapper.selectList(new LambdaQueryWrapper<Asset>()
                    .eq(Asset::getUserId, userId)
                    .eq(Asset::getKind, "人物"));
            if (chars.isEmpty()) {
                return List.of();
            }
            Map<String, Asset> byId = new HashMap<>();
            Map<String, String> urlToId = new HashMap<>();
            Map<String, List<Asset>> children = new HashMap<>();
            /* [v219c] 音色 URL → 该层资产的音色描述（音色唯一，直接按 URL 索引最稳；
               比「沿链回找是哪一层挂的音色」更少假设——兜底路径下音色来自子级而非自身链） */
            Map<String, String> descOfVoice = new HashMap<>();
            for (Asset a : chars) {
                byId.put(a.getId(), a);
                indexRefUrl(urlToId, a.getImageUrl(), a.getId());
                if (a.getVoiceUrl() != null && !a.getVoiceUrl().isBlank()) {
                    descOfVoice.putIfAbsent(a.getVoiceUrl(), nz(a.getVoiceDesc()));
                }
                if (a.getRoleId() != null && !a.getRoleId().isBlank()) {
                    children.computeIfAbsent(a.getRoleId(), k -> new ArrayList<>()).add(a);
                }
            }
            List<AssetImage> imgs = assetImageMapper.selectList(new LambdaQueryWrapper<AssetImage>()
                    .in(AssetImage::getAssetId, byId.keySet()));
            for (AssetImage im : imgs) {
                indexRefUrl(urlToId, im.getImageUrl(), im.getAssetId());
            }
            List<VoiceRef> out = new ArrayList<>();
            java.util.Set<String> seen = new java.util.HashSet<>();
            for (String raw : rawRefs) {
                if (raw == null || raw.isBlank()) {
                    continue;
                }
                /* [v219] 这张图实际下发了吗？没下发（截断/丢弃）就不带它的音色 */
                Integer imgNo = imgNoOfUp.get(nz(storage.toUpstreamImage(raw)));
                if (imgNo == null) {
                    continue;
                }
                String id = urlToId.get(raw.trim());
                if (id == null) {
                    String k = fileKey(raw);
                    if (k != null) {
                        id = urlToId.get("k:" + k);
                    }
                }
                Asset start = id == null ? null : byId.get(id);
                String voice = null;
                /* ① 精确链：造型 → 年龄段（音色所在层）；命中带 voice_url 的那一层即停（关闭态也停，不上溯） */
                Asset cur = start;
                for (int hop = 0; cur != null && hop < 4; hop++) {
                    if (cur.getVoiceUrl() != null && !cur.getVoiceUrl().isBlank()) {
                        voice = activeVoiceOf(cur);
                        break;
                    }
                    cur = cur.getRoleId() == null ? null : byId.get(cur.getRoleId());
                }
                /* ② 兜底：参考图直接引用「根角色」封面（形象与年龄无关，库里绝大多数分镜就是这种），
                   此时年龄信息缺失 —— **仅当该角色只有一种音色**时才套用（多年龄段各配各音色属于歧义，
                   宁可不用也不能配错声音）。 */
                if (voice == null && start != null && (start.getRoleId() == null || start.getRoleId().isBlank())) {
                    List<Asset> withVoice = new ArrayList<>();
                    for (Asset ch : children.getOrDefault(start.getId(), List.of())) {
                        if (ch.getVoiceUrl() != null && !ch.getVoiceUrl().isBlank()) {
                            withVoice.add(ch);
                        }
                    }
                    if (withVoice.size() == 1) {
                        voice = activeVoiceOf(withVoice.get(0));
                    } else if (withVoice.size() > 1) {
                        log.info("[v218] 角色「{}」有 {} 个年龄段配了音色，参考图是角色封面无法定位年龄 → 本次不带该角色音色",
                                start.getName(), withVoice.size());
                    }
                }
                if (voice != null && out.size() < MAX_VOICE_REFS) {
                    /* 本地磁盘存储模式下转 base64 data URI（云端取不到 localhost）；
                       MinIO / 公网 URL 由 toUpstreamImage 原样直通。 */
                    String up = nz(storage.toUpstreamImage(voice));
                    if (!up.isBlank() && seen.add(up)) {
                        /* [v219] 带上**角色名**与**该角色参考图的图片序号**，让提示词按官方口径点名绑定：
                           「参考<音频1>中的音色，为<图片3>中的「李云龙」配音」——
                           造型名常是「主造型/造型2」这类占位名，必须上溯到根角色才是真姓名。
                           [v219c] 音色特征描述一起带上（官方：补描述是提升还原度最有效的手段），
                           描述取自**提供音色的那一层资产**（年龄段/造型谁挂着音色就用谁的）。 */
                        String desc = nz(descOfVoice.getOrDefault(voice, ""));
                        out.add(new VoiceRef(up, rootNameOf(start, byId), imgNo, desc));
                    }
                }
            }
            if (!out.isEmpty()) {
                log.info("[v218] 音色参考命中 {} 段（参考图 {} 张）模型={}", out.size(), rawRefs.size(), mc);
            }
            return out;
        } catch (Exception e) {
            /* 音色不是出片的必要条件：任何异常都降级为「本次不带音色」 */
            log.warn("[v218] 音色参考解析失败（本次不带音色生成）：{}", e.getMessage());
            return List.of();
        }
    }

    /** [v219] 音色引用的四段信息：上游音频 URL / 角色名（上溯到根角色）/ 参考图在上游 content 里的序号（1-based）/ 音色特征描述（可空） */
    private record VoiceRef(String url, String name, int imgNo, String desc) {
    }

    /** [v219] 从任意层级资产上溯到根角色取真名（造型「主造型」、年龄段「22」都不是角色名） */
    private static String rootNameOf(Asset start, Map<String, Asset> byId) {
        if (start == null) {
            return "";
        }
        Asset cur = start;
        for (int hop = 0; hop < 4; hop++) {
            String pid = cur.getRoleId();
            if (pid == null || pid.isBlank()) {
                break;
            }
            Asset parent = byId.get(pid);
            if (parent == null) {
                break;
            }
            cur = parent;
        }
        return nz(cur.getName());
    }

    /** [v221] 分镜参考视频：新列 ref_video_urls 优先、空则回落旧单值列 ref_video_url。
     *  过滤 blob: —— 旧工作台只把 URL.createObjectURL 的临时地址写进库，那种地址上游必然取不到。 */
    private static List<String> refVideoUrlsOf(Shot shot) {
        List<String> out = new ArrayList<>();
        if (shot == null) {
            return out;
        }
        for (String u : com.yingju.dto.Mappers.parseStringArray(shot.getRefVideoUrls())) {
            if (u != null && !u.isBlank() && !u.trim().startsWith("blob:")) {
                out.add(u.trim());
            }
        }
        if (out.isEmpty()) {
            String legacy = nz(shot.getRefVideoUrl()).trim();
            if (!legacy.isEmpty() && !legacy.startsWith("blob:")) {
                out.add(legacy);
            }
        }
        return out.size() > MAX_REF_VIDEOS ? new ArrayList<>(out.subList(0, MAX_REF_VIDEOS)) : out;
    }

    /**
     * [v269] 实际下发给上游的参考视频 = **深度动捕产物**（{@code generation_params.depthVideoUrl}），
     * 没有就回落分镜自己的 {@code ref_video_urls}（= 用户上传的原始视频）。
     *
     * <p><b>为什么要换下发源（用户原话）：</b>「去生成视频的时候，你实际后台提交的是已经去深度动捕的视频，
     * 模型生成完视频之后，你再去把原来的视频的音频合成上去，成为全新的分镜视频返回」。
     * <ul>
     *   <li>下发深度图 → 模型看不到原片里的人脸/背景/服装，只能从 {@code @Image1} 那张人物图取长相，
     *       动作与运镜则完全由深度图约束 —— 这正是「保持长相 + 复刻动作 + 不换背景」能同时成立的原因；</li>
     *   <li>深度图是浏览器用 WebCodecs 现算的 webm，**天生没有音轨** →
     *       音轨只能来自原始视频（{@code audioSourceUrl}）。两者身份必须分开，
     *       否则「下发谁就抽谁的音轨」会恒抽到空、保留音乐静默失效。</li>
     * </ul>
     *
     * <p>抽成静态纯函数是为了**可验证**：它只是一次取值决策，不该埋在一个几百行的方法里
     * 只能靠真跑一次（要花积分）来确认。
     *
     * @param isReplica    本次是否视频复刻模式
     * @param refVideoUrls 分镜上的参考视频（原始视频，UI 回放与幂等键都用它）
     * @param gp           分镜的 generation_params
     * @return 下发给网关的参考视频列表（非复刻模式 / 无深度产物 → 原样返回）
     */
    static List<String> submitRefVideoUrls(boolean isReplica, List<String> refVideoUrls, JsonNode gp) {
        if (!isReplica || gp == null) {
            return refVideoUrls;
        }
        String depth = gp.path("depthVideoUrl").asText("").trim();
        if (depth.isEmpty() || depth.startsWith("blob:")) {
            return refVideoUrls;
        }
        return List.of(depth);
    }

    /**
     * [v269] 复刻模式：把要下发的参考视频逐段处理成「上游认得的 mp4」（去原声 + 裁时长 + webm→mp4）。
     *
     * <p><b>为什么单独抽出来（不是为了好看，是为了能零成本验证）</b>：这段逻辑决定「最终发给火山的
     * 是哪份 URL」，错了的代价是真金白银。2026-10-27 一次真实生成里，云端 MinIO 瞬时 {@code 403}
     * 让转码失败，而旧代码按「失败就回落用原视频」把 **webm 原样**发给了 Ark，上游回
     * {@code 400 content[2] ... video format ... not valid} —— 用户只看到「生成失败」，
     * 真实原因是「一段 webm 被当成了参考视频」。
     *
     * <p>处置口径按「原样发出去会不会必被拒」分档：
     * <ul>
     *   <li>源不是 mp4/mov（深度动捕 webm、用户上传的 mkv 等）→ 转码失败就**抛错中止**：
     *       没有可用 mp4 宁可这次不生成，也绝不把不支持的格式发上去（必 400，还白烧一次调用）；</li>
     *   <li>源本来就是 mp4/mov → 转码失败仍原样下发（v236 口径：带原声会压制音色，
     *       但成片还能出，比直接失败好）。</li>
     * </ul>
     *
     * @param submitVideoUrls 要下发的参考视频（深度动捕产物或原始视频）
     * @param targetSec       裁到几秒（用户选的复刻时长）
     * @param srcSec          源视频时长，用于 ≥2s 下限校验；未知传 0
     * @return 已转成 mp4 的 URL 列表，顺序与入参一致
     */
    private List<String> buildReplicaVideoUrls(List<String> submitVideoUrls, double targetSec, double srcSec) {
        List<String> out = new ArrayList<>(submitVideoUrls.size());
        for (String u : submitVideoUrls) {
            try {
                out.add(replicaMedia.muteReferenceVideo(u, targetSec, srcSec));
            } catch (Exception e) {
                if (!isArkVideoUrl(u)) {
                    log.error("[v269] 参考视频转 mp4 失败且源不是 mp4/mov，中止本次生成（绝不把 webm 下发）：{} err={}",
                            u, e.toString());
                    throw new ApiException(502, replicaTranscodeMessage(e));
                }
                log.warn("[v236-replica] 参考视频去原声失败，该段回落用原视频：{} err={}", u, e.toString());
                out.add(u);
            }
        }
        return out;
    }

    /**
     * [v287] 复刻转码失败时给用户的文案。
     *
     * <p><b>为什么必须改（2026-10-30 真实事故）</b>：原文案是「参考视频转 mp4 失败（已自动重试），
     * 本次未提交生成，请重新点一次生成」。而那次云端真因是 <b>ffmpeg 路径不可执行</b>
     * （配置没生效吃到 Windows 默认值），用户按提示点了 6 次，6 次全失败 ——
     * 文案把人往一个必败的动作上引，比不给提示更糟。
     *
     * <p>按原因分两档：环境类（进程都起不来）重试毫无意义，要说清「不是你的问题、别重试」；
     * 网络类（下载 403/超时）才是重试可能有用的。
     */
    private static String replicaTranscodeMessage(Exception e) {
        String msg = e.getMessage() == null ? "" : e.getMessage();
        String low = msg.toLowerCase(java.util.Locale.ROOT);
        boolean envIssue = msg.contains("启动失败") || low.contains("no such file")
                || low.contains("cannot run program") || low.contains("permission denied");
        if (envIssue) {
            return "服务器视频处理组件不可用（ffmpeg 未就绪），本次未提交生成。"
                    + "这是环境问题，重试不会成功，请联系管理员。";
        }
        String brief = msg.trim();
        if (brief.length() > 120) {
            brief = brief.substring(0, 120) + "…";
        }
        return "参考视频转 mp4 失败：" + (brief.isEmpty() ? "未知原因" : brief)
                + "（本次未提交生成，可重新点一次）";
    }

    /**
     * [v269] 该 URL 是否**已经是**上游认得的视频格式（mp4 / mov）。
     *
     * <p>看后缀而不是问 Content-Type：签名直链常把参数拼在 `?` 后面，且鉴权直链可能没有扩展名 ——
     * 无扩展名时**放行**（交给上游判），只有后缀明确是 webm/mkv/avi 这类才判定为「需要转码」。
     */
    static boolean isArkVideoUrl(String url) {
        if (url == null || url.isBlank()) {
            return false;
        }
        String p = url.trim();
        int q = p.indexOf('?');
        if (q >= 0) {
            p = p.substring(0, q);
        }
        int slash = p.lastIndexOf('/');
        String name = slash >= 0 ? p.substring(slash + 1) : p;
        int dot = name.lastIndexOf('.');
        if (dot < 0) {
            return true;
        }
        String ext = name.substring(dot).toLowerCase(java.util.Locale.ROOT);
        return ".mp4".equals(ext) || ".mov".equals(ext);
    }

    /**
     * [v236] 是否「视频复刻」模式。
     *
     * <p>判据优先取前端 parameters.mode（前端 generateShotVideo 在复刻模式下写
     * {@code {mode:'video_replica'}}）。历史上这个键**后端从未读过**，会被当作普通参数
     * 一起透传给上游；现在既要用它分流，就必须同时阻止它下发 —— 见
     * {@link #STRIP_PARAM_KEYS}。
     *
     * <p>[v288] 🔴 补一条兜底：请求里**没表态**时（老前端、「重新制作」、一键流水线等
     * 都不传这个键），认分镜自己声明的身份（{@code generation_params.mode}，
     * 或历史脏数据里落在 {@code generation_params.parameters.mode} 的那份）。
     * 不兜底的后果正是用户报的那句「制作完了再点一次提交，上传的是原视频参考，所以报真人的错」：
     * 面板/接口没把 mode 带上来 → 判成非复刻 → {@link #submitRefVideoUrls} 回落原始视频 → 上游合规拒绝。
     *
     * <p>请求**明确表态**时以请求为准（包括明确说「不是复刻」），这样用户主动切模式不会被兜底拽回去。
     *
     * @param gp 分镜当前的 generation_params，可为 null
     */
    private static boolean isReplicaMode(Dtos.ShotVideoGenReq req, JsonNode gp) {
        String fromReq = nz(numStr(req.parameters(), "mode")).trim();
        if (!fromReq.isEmpty()) {
            return "video_replica".equals(fromReq);
        }
        return isReplicaGp(gp);
    }

    /**
     * [v288] 分镜快照自己声明的身份（不看本次请求）。
     *
     * <p>认两处：顶层 {@code mode}（v288 之后的正确写法），以及历史脏数据里被
     * {@code generationParamsJson} 顺手抄进 {@code parameters.mode} 的那份
     * （v288 之前顶层 mode 会被改写成 {@code reference2video}，只有子对象里还留着真身）。
     *
     * <p>抽成静态纯函数是为了**可零成本验证**：它只做一次取值决策，不该只能靠真跑一单（要花积分）来确认。
     */
    static boolean isReplicaGp(JsonNode gp) {
        if (gp == null) {
            return false;
        }
        if ("video_replica".equals(nz(gp.path("mode").asText("")).trim())) {
            return true;
        }
        JsonNode p = gp.path("parameters");
        return p.isObject() && "video_replica".equals(nz(p.path("mode").asText("")).trim());
    }

    /** [v236] 从 parameters 里取字符串值；不存在返回空串。 */
    private static String numStr(Object parameters, String key) {
        if (parameters instanceof Map<?, ?> m) {
            Object v = m.get(key);
            return v == null ? "" : String.valueOf(v);
        }
        return "";
    }

    /** [v236] 从 parameters 里取数值；不存在或非数字返回 fallback。 */
    private static double numOf(Object parameters, String key, double fallback) {
        if (parameters instanceof Map<?, ?> m) {
            Object v = m.get(key);
            if (v instanceof Number n) {
                return n.doubleValue();
            }
            if (v instanceof String s) {
                try {
                    return Double.parseDouble(s.trim());
                } catch (NumberFormatException ignored) {
                    return fallback;
                }
            }
        }
        return fallback;
    }

    /**
     * [v236] 视频复刻：前端私有参数键，**不得下发上游**。
     *
     * <p>{@code mode} 用于后端分流（复刻走「去原声」路径）；
     * {@code sourceDurationSec} 用于参考视频 ≥2s 的下限校验。
     * 两者都是本项目的内部约定，火山 Seedance 报文里没有这些字段。
     */
    private static final java.util.Set<String> STRIP_PARAM_KEYS =
            java.util.Set.of("mode", "sourceDurationSec");

    /**
     * [v288] 复刻流程落在 {@code generation_params} 里、但**每次提交都不会重算**的三个键。
     *
     * <p>它们由「跳舞复刻落库」（{@code NarrationService.commitDance}）一次写入，
     * 之后每次生成只能读不能造 —— 所以 {@link #generationParamsJson} 覆盖快照时必须原样搬运，
     * 否则第二次提交就丢：丢 {@code depthVideoUrl} = 下发原片真人视频被上游合规拒绝，
     * 丢 {@code keepAudio}/{@code audioSourceUrl} = 保留音乐静默失效。
     */
    private static final java.util.List<String> REPLICA_CARRY_KEYS =
            java.util.List.of("depthVideoUrl", "audioSourceUrl", "keepAudio");

    /** [v219] VoiceRef → 网关消费的 `__voiceUrls`（只要 URL，保序） */
    private static List<String> voiceUrlsOf(List<VoiceRef> refs) {
        List<String> out = new ArrayList<>();
        for (VoiceRef r : refs) {
            if (r != null && r.url() != null && !r.url().isBlank()) {
                out.add(r.url());
            }
        }
        return out;
    }

    /** 资产上「已激活」的音色 URL：无音色或用户关闭激活 → null */
    private static String activeVoiceOf(Asset a) {
        if (a == null) {
            return null;
        }
        String vu = a.getVoiceUrl();
        if (vu == null || vu.isBlank()) {
            return null;
        }
        return a.getVoiceEnabled() == null || a.getVoiceEnabled() ? vu : null;
    }

    /** 参考图 URL → 资产 id 双索引（精确串 + 文件名口径），同一 URL 先到先得 */
    private static void indexRefUrl(Map<String, String> map, String url, String assetId) {
        if (url == null || url.isBlank() || assetId == null) {
            return;
        }
        map.putIfAbsent(url.trim(), assetId);
        String k = fileKey(url);
        if (k != null) {
            map.putIfAbsent("k:" + k, assetId);
        }
    }

    /** 本次视频模型是否挂在火山方舟 Ark 视频通道上（只有 Ark 认 content[].audio_url） */
    private boolean isArkVideoChannel(ModelCatalog modelRow) {
        if (modelRow == null) {
            return false;
        }
        String pid = modelRow.getProviderId();
        ModelProvider prov = (pid == null || pid.isBlank()) ? null : providerMapper.selectById(pid);
        return prov != null && "ark-video".equalsIgnoreCase(nz(prov.getProtocol()));
    }

    /**
     * [v218/v219] 音色参考提示词句式（对齐火山方舟官方提示词指南 doc/82379/2222480）：
     * 官方写法是「参考&lt;音频1&gt;中的音色，生成…」，音频序号严格等于下发 content 里
     * 音频段的先后顺序（本方法按参考图顺序生成，与 {@code __voiceUrls} 一致）。
     * <p>
     * [v219] 只写「为画面中的角色配音」在多角色分镜里等于没绑定（6 张图 + 1 段音频，上游只能猜）。
     * 官方要求把「谁」写死：`<主体N>@<图片N>` / 「张三（对应图片1）」，音色示例也是
     * 「使用@音频1…的音色说」→ 现在逐条点名：
     * 「参考&lt;音频1&gt;中的音色，为&lt;图片3&gt;中的「李云龙」配音；口型与台词自然同步；」
     * 其中「图片N」是**该角色参考图在本次 content 里的实际序号**（见 resolveVoiceRefs 的 imgNo）。
     * <p>
     * 与 {@link #frameMarkLine} 同理：这行只加在**发往上游的报文**里，不落 prompt_video。
     */
    private static String voiceMarkLine(List<VoiceRef> refs) {
        if (refs == null || refs.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < refs.size(); i++) {
            VoiceRef r = refs.get(i);
            sb.append("参考<音频").append(i + 1).append(">");
            /* [v219c] 音色特征描述紧跟音频序号（官方示例：「使用@音频1低厚温润…中年男声的音色说」）；
               没有描述时保持 v219 原句式「参考<音频1>中的音色」，避免多一个「中」字读起来别扭 */
            String desc = nz(r.desc()).trim();
            if (desc.isBlank()) {
                sb.append("中的音色，为");
            } else {
                sb.append(desc).append("的音色，为");
            }
            if (r.imgNo() > 0) {
                sb.append("<图片").append(r.imgNo()).append(">中的");
            }
            String name = nz(r.name());
            if (name.isBlank()) {
                sb.append("画面中的角色");
            } else {
                sb.append("「").append(name).append("」");
            }
            sb.append("配音；");
        }
        sb.append("口型与台词自然同步；");
        return sb.toString();
    }

    /** 建「文件名 -> asset://」索引（值可空则跳过） */
    private static void putFileKey(Map<String, String> map, String url, String ref) {
        if (ref == null) {
            return;
        }
        String k = fileKey(url);
        if (k != null) {
            map.putIfAbsent(k, ref);
        }
    }

    /**
     * 取 URL 的「文件名」作为同一性判据（用于把参考图对上已入库素材）。
     * 去掉 query/fragment 后取最后一段路径；长度 &lt; 8 视为不可靠特征，返回 null（不参与匹配）。
     */
    private static String fileKey(String url) {
        if (url == null || url.isBlank() || url.startsWith("asset://") || url.startsWith("data:")) {
            return null;
        }
        String s = url.trim();
        int q = s.indexOf('?');
        if (q >= 0) {
            s = s.substring(0, q);
        }
        int h = s.indexOf('#');
        if (h >= 0) {
            s = s.substring(0, h);
        }
        int slash = s.lastIndexOf('/');
        String name = slash >= 0 ? s.substring(slash + 1) : s;
        name = name.trim().toLowerCase();
        return name.length() < 8 ? null : name;
    }

    /** 解析 ref_images JSON 数组为 url 列表 */
    private List<String> parseRefImages(String refImages) {
        List<String> out = new ArrayList<>();
        if (refImages == null || refImages.isBlank() || refImages.equals("[]")) {
            return out;
        }
        try {
            JsonNode arr = om.readTree(refImages);
            if (arr.isArray()) {
                for (JsonNode n : arr) {
                    String u = n.asText("");
                    if (!u.isBlank()) {
                        out.add(u);
                    }
                }
            }
        } catch (Exception e) {
            log.warn("[v112] 解析 ref_images 失败：{}", e.getMessage());
        }
        return out;
    }

    /**
     * [v143] 反查参考图对应的资产（image_url 匹配 assets 表，返回整行 Asset 或 null）。
     * 供 refBlock 带出资产名（如「场地 参考 @Image1（资产名：长安街市）」）。
     */
    private Asset lookupRefAsset(Shot shot, String url) {
        try {
            if (shot.getProjectId() != null && !shot.getProjectId().isBlank() && url != null && !url.isBlank()) {
                return assetMapper.selectOne(new LambdaQueryWrapper<Asset>()
                        .eq(Asset::getImageUrl, url)
                        .last("limit 1"));
            }
        } catch (Exception e) {
            log.warn("[v143] 参考图资产反查失败：{}", e.getMessage());
        }
        return null;
    }

    /** 反查参考图类型：优先项目资产表（image_url 匹配），兜底按顺序 场地→人物→道具。
     *  [v152] 首/尾帧图没有对应资产记录 → 查不到 → 兜底轮转会把首帧图误判为场地（idx%3=0），
     *  提示词提取输出「场地 参考 @Image4」而用户选的首帧截图，完全对不上。显式排除。 */
    private String lookupRefKind(Shot shot, String url, int idx) {
        /* [v152] 首/尾帧图显式识别：没有资产记录但 URL 匹配 first/last_frame_url */
        if (url != null && !url.isEmpty()) {
            if (url.equals(shot.getFirstFrameUrl())) return "首帧";
            if (url.equals(shot.getLastFrameUrl())) return "尾帧";
        }
        Asset hit = lookupRefAsset(shot, url);
        if (hit != null && hit.getKind() != null && !hit.getKind().isBlank()) {
            return hit.getKind();
        }
        String[] kinds = {"场地", "人物", "道具"};
        return kinds[Math.floorMod(idx, kinds.length)];
    }

    /** 秒数格式化为 0.0s 风格 */
    private String fmtSec(double sec) {
        if (sec <= 0) {
            return "0.0s";
        }
        double v = Math.round(sec * 10) / 10.0;
        return v + "s";
    }

    /* ================= POST /shots/{id}/regenerate ================= */

    public Dtos.ShotRegenResp regenerate(LoginUser user, String shotId) {
        Shot shot = shotMapper.selectById(shotId);
        if (shot == null) {
            throw ApiException.notFound("分镜不存在");
        }
        Project project = projectService.requireOwned(shot.getProjectId(), user);
        String aspectKey = project.getAspectRatio() == null || project.getAspectRatio().isBlank() ? "9:16" : project.getAspectRatio();
        String resKey = project.getVideoResolution() == null || project.getVideoResolution().isBlank() ? "720P" : project.getVideoResolution();
        int cost = imageRegenCost(aspectKey, resKey);
        User fresh = userMapper.selectById(user.id());
        if (fresh == null || fresh.getCredits() == null || fresh.getCredits() < cost) {
            throw ApiException.badRequest("积分不足（需 " + cost + "），请先充值");
        }
        /* [v187][bugfix-扣费乐观锁] 🔴 原子扣费 + 回读。
           原「读旧值 + eq(credits,旧值)」并发下第二个请求 0 行 → 抛 409「积分扣费冲突，请重试」——
           用户批量提交多个分镜时中途报错、只能手点重试，且报的错跟真实原因（余额）无关。
           现在 **0 行 = 余额不足**，据实报「积分不足」；`newBalance` 必须回读（写流水 balance_after 用）。 */
        int deducted = userMapper.update(null, new LambdaUpdateWrapper<User>()
                .setSql("credits = credits - " + cost)
                .eq(User::getId, user.id())
                .ge(User::getCredits, cost));
        if (deducted == 0) {
            throw ApiException.badRequest("积分不足（需 " + cost + "），请先充值");
        }
        User paid = userMapper.selectById(user.id());
        int newBalance = paid == null || paid.getCredits() == null ? 0 : paid.getCredits();
        shotMapper.update(null, new LambdaUpdateWrapper<Shot>()
                .set(Shot::getStatus, "pending")
                .set(Shot::getVideoStatus, "pending")
                .set(Shot::getVoiceStatus, "pending")
                .set(Shot::getImageUrl, "")
                .set(Shot::getVideoUrl, "")
                .set(Shot::getVideoTaskId, null)
                /* [v58c] 重新制作：重置开始时间，随后提交时再写入 */
                .set(Shot::getVideoStartedAt, null)
                .set(Shot::getUpdatedAt, new Date())
                .eq(Shot::getId, shotId));
        String regenWarning = "";
        /* [v219d] 🔴 「重新制作」必须**沿用该分镜上次用的模型**（generation_params.model），
           不能掉回 catalog 默认模型。原因：video 类型存在**多条 is_default=1**
           （实测 doubao-seedance-2-0-mini 与 sd-2.0-480p 同时为 1），
           而原来的 `eq(isDefault,1).last("limit 1")` **没有 order by** → 结果随 SQL 返回顺序漂移。
           实测命中 sd-2.0-480p（openai 协议、非 Ark 通道），后果：
             ① 音色参考整体失效（resolveVoiceRefs 只对 Ark + seedance 生效）；
             ② 出片画风/清晰度与原片不一致，用户会以为「重新制作把片子做坏了」。
           优先级：上次模型（且仍启用）→ 默认模型（显式排序，保证确定）→ 任意启用模型。 */
        String lastModelCode = lastVideoModelCode(shot.getGenerationParams());
        ModelCatalog vidModel = lastModelCode.isBlank() ? null : catalogMapper.selectOne(
                new LambdaQueryWrapper<ModelCatalog>()
                        .eq(ModelCatalog::getModelType, "video")
                        .eq(ModelCatalog::getModelCode, lastModelCode)
                        .eq(ModelCatalog::getStatus, "enabled")
                        .last("limit 1"));
        if (vidModel == null) {
            vidModel = catalogMapper.selectOne(new LambdaQueryWrapper<ModelCatalog>()
                    .eq(ModelCatalog::getModelType, "video")
                    .eq(ModelCatalog::getStatus, "enabled")
                    /* [v219d] 多条 is_default=1 时必须有确定顺序，不能依赖返回顺序 */
                    .orderByDesc(ModelCatalog::getIsDefault)
                    .orderByAsc(ModelCatalog::getModelCode)
                    .last("limit 1"));
        }
        if (vidModel != null) {
            String prompt = pick(shot.getPromptVideo(), shot.getVisualDescription(), shot.getTitle(), "");
            /* [v129] 「重新制作」也按参考生视频提交：取分镜已保存的 ref_images 转成上游地址，
               并按「有图 → r2v / 无图 → t2v」纠正模型族，避免默认模型与参考图状态不匹配时
               上游报 `Field required: input.media`（有图却选到 t2v 则参考图被静默丢弃）。 */
            List<String> regenRefs = new ArrayList<>();
            for (String r : parseRefImages(shot.getRefImages())) {
                String up = storage.toUpstreamImage(r);
                if (up != null && !up.isBlank() && !regenRefs.contains(up)) {
                    regenRefs.add(up);
                }
            }
            vidModel = alignVideoModelWithRefs(vidModel, !regenRefs.isEmpty());
            /* [v152] 「重新制作」也带上首尾帧标注：本路径没有 req，首/尾帧图从分镜字段读
               （shots.first_frame_url / last_frame_url，且已被 applyFrameImage 自动并入 ref_images）
               → 追加到参考图**末尾**（不插到最前，否则所有 @ImageN 编号 +1 漂移），反查下标后提示词补
               「首帧为图片N / 尾帧定格为图片M」，与主路径同形态。
               [v152-fix] 同主路径，改为 append 而非 add(0)。 */
            String regenFirstRaw = nz(shot.getFirstFrameUrl());
            String regenLastRaw = nz(shot.getLastFrameUrl());
            int regenFirstIdx = -1;
            int regenLastIdx = -1;
            /* 首帧与尾帧可能是同一张图（用户截了同一帧）→ 只保留一份，且只标首帧语义。
               比较必须用**转上游后**的形态（本地路径会被 toUpstreamImage 换成 base64/代理地址）。 */
            String regenFirstUp = regenFirstRaw.isEmpty() ? "" : nz(storage.toUpstreamImage(regenFirstRaw));
            if (!regenFirstUp.isEmpty()) {
                regenRefs.remove(regenFirstUp);
                regenRefs.add(regenFirstUp);
                regenFirstIdx = regenRefs.size() - 1;
            }
            if (!regenLastRaw.isEmpty()) {
                String up = nz(storage.toUpstreamImage(regenLastRaw));
                if (!up.isEmpty() && !up.equals(regenFirstUp)) {
                    regenRefs.remove(up);
                    regenRefs.add(up);
                    regenLastIdx = regenRefs.size() - 1;
                }
            }
            String regenMark = frameMarkLine(regenFirstIdx, regenLastIdx);
            String regenPrompt = regenMark.isBlank() ? prompt : regenMark + "\n" + prompt;
            /* [v218] 「重新制作」同样带音色参考：参考图取自分镜已保存的 ref_images（原始 URL），
               与主路径共用 resolveVoiceRefs（Ark + seedance 才生效，无图不注入）。
               [v219] ⚠️ 必须等 regenRefs **截断/挪帧之后**再解析：图片被截掉还要带音频 → 音画错配；
               同时把最终的 regenRefs 传进去算「图片N」序号。原来的调用在截断之前，已移到这里。 */
            /* [v152] 与主路径同口径的模态判定：**video_sub_type 优先**，code 后缀仅兜底。
               此前本路径只看 code 后缀（`-r2v`）→ Seedance（code 无后缀，靠 video_sub_type 配
               `reference2video`）会被误判成 i2v → 参考图被下面的 `subList(0,1)` 截成 1 张
               （与主路径同源的「重新制作只剩首帧参考」怪象）。 */
            String regenVst = nz(vidModel.getVideoSubType());
            String regenMc = nz(vidModel.getModelCode()).toLowerCase();
            boolean regenIsR2v = hasSubType(regenVst, "reference2video")
                    || regenMc.contains("-r2v") || regenMc.startsWith("r2v");
            if (!regenRefs.isEmpty() && isTextOnlyVideoCode(vidModel.getModelCode())) {
                /* 纠正后仍拿不到参考图类模型：宁可不提交视频，也不静默丢弃参考图 */
                regenWarning += "无可用参考生视频模型，已跳过视频提交；";
            } else {
                if (!regenRefs.isEmpty() && !regenIsR2v && regenRefs.size() > 1) {
                    regenRefs = new ArrayList<>(regenRefs.subList(0, 1));
                }
                if (regenRefs.size() > MAX_VIDEO_REF_IMAGES) {
                    regenRefs = new ArrayList<>(regenRefs.subList(0, MAX_VIDEO_REF_IMAGES));
                }
                /* [v218/v219] 到这里 regenRefs 才是最终下发列表 → 再解析音色（图被截掉就不带它的音频）；
                   提示词按官方口径点名「为<图片N>中的「角色名」配音」。 */
                List<VoiceRef> regenVoices = resolveVoiceRefs(user.id(), vidModel,
                        parseRefImages(shot.getRefImages()), regenRefs);
                if (!regenVoices.isEmpty()) {
                    regenPrompt = voiceMarkLine(regenVoices) + "\n" + regenPrompt;
                }
                /* [v219d] 与主路径（:1343）同口径：Ark 通道下把已入库的角色图换成 `asset://<volcAssetId>`，
                   人脸一致性由官方素材库担保。原来只有主路径做了这一步 → 「重新制作」出来的脸跟原片/角色设定有偏差。
                   ⚠️ 顺序不能反：必须在 resolveVoiceRefs **之后**。
                   音色解析靠「ref_images 原始 URL == 上游图列表」做精确匹配，先换成 asset:// 就再也对不上，
                   音色会整体静默丢失（无报错）。替换只改值、不改顺序与数量，故「图片N」序号仍然有效。 */
                regenRefs = resolveVolcAssetRefs(vidModel, regenRefs);
                String size = videoGenSize(vidModel.getModelCode(), aspectKey, resKey);
                /* [v129] 补齐视频参数：该路径此前 extraParams 传 `null`（实测确认报文里既无 ratio 也无
                   aspect_ratio）→ 上游恒按默认 16:9 / 5s 出片，**非 16:9 的项目「重新制作」出来的片子比例是错的**。
                   现在与主路径同口径：ratio + aspect_ratio 同值下发，duration 取分镜时长并收敛到 [3, max]。
                   [v145] 上限取 model_catalog.max_duration（后台可配置），未配置按模型族回退（2.5→30，其余→15）。 */
                Map<String, Object> regenExtra = new LinkedHashMap<>();
                regenExtra.put("ratio", aspectKey);
                regenExtra.put("aspect_ratio", aspectKey);
                /* [v218] 与主路径同口径：音色参考透传给网关（`__` 内部键） */
                if (!regenVoices.isEmpty()) {
                    regenExtra.put("__voiceUrls", voiceUrlsOf(regenVoices));
                }
                /* [v221] 参考视频与主路径同口径（Ark + Seedance + 参考生模式才下发；
                   重新制作没有首尾帧子模式，故无需 firstLast 判定）。
                   [v269] 🔴 这条路径此前**完全没有复刻分支**：复刻分镜点「重新制作」会把
                   原始视频（带原声、且不是深度图）直接下发 —— 既违背「下发深度动捕产物」，
                   也违背「去原声」（带原声会压制音色，见 ReplicaMediaService 类注释）。
                   现在与主路径共用同一个取值函数 + 同一套去原声/转码。 */
                JsonNode regenGp = parse(shot.getGenerationParams());
                /* [v288] 与主路径共用同一判定：顶层 mode 认，历史脏数据的 parameters.mode 也认。
                   原来只认顶层 —— 而顶层恰好会被主路径改写成 reference2video，于是「重新制作」
                   会把原始视频（真人、带原声）直接下发，既丢深度图约束又可能被上游合规拒绝。 */
                boolean regenReplica = isReplicaGp(regenGp);
                List<String> regenVideos = submitRefVideoUrls(regenReplica, refVideoUrlsOf(shot), regenGp);
                if (!regenVideos.isEmpty()
                        && regenIsR2v
                        && isArkVideoChannel(vidModel)
                        && regenMc.contains("seedance")) {
                    if (regenReplica) {
                        /* 时长口径：分镜时长（就是用户在弹窗里选的那几秒）；
                           源时长未知传 0 = 跳过 ≥2s 下限校验（宁可放过也不误杀）。
                           与主路径共用同一份处置逻辑：不是 mp4 的源转码失败就中止，绝不下发 webm。 */
                        double regenTargetSec = shot.getDurationSec() == null
                                ? 0 : shot.getDurationSec().doubleValue();
                        List<String> regenMuted = buildReplicaVideoUrls(regenVideos, regenTargetSec, 0);
                        regenExtra.put("__refVideoUrls", regenMuted);
                        log.info("[v269] 重新制作：复刻分镜下发 {} 段（均为 mp4，已去原声）", regenMuted.size());
                    } else {
                        regenExtra.put("__refVideoUrls", regenVideos);
                    }
                }
                if (shot.getDurationSec() != null && shot.getDurationSec().doubleValue() > 0) {
                    regenExtra.put("duration",
                            Math.min(Math.max(shot.getDurationSec().intValue(), 3),
                                    ModelGatewayService.videoMaxDurationSec(vidModel)));
                }
                ModelGatewayService.VideoSubmitResult submit = gateway.invokeVideo(vidModel, toUpstreamRefTags(regenPrompt, vidModel.getModelCode()), size,
                        regenRefs.isEmpty() ? null : regenRefs,
                        regenRefs.isEmpty() ? null : regenRefs.get(0),
                        user.id(),
                        regenRefs.isEmpty() ? "视频生成"
                                : (regenIsR2v ? "视频生成-参考生视频" : "视频生成-图生视频"),
                        regenExtra);
                if (submit.ok() && submit.taskId() != null && !submit.taskId().isBlank() && !submit.simulated()) {
                    shotMapper.update(null, new LambdaUpdateWrapper<Shot>()
                            .set(Shot::getVideoStatus, "generating")
                            .set(Shot::getVideoTaskId, submit.taskId())
                            /* [v58c] 重新制作提交成功 → 记录本次开始时刻 */
                            .set(Shot::getVideoStartedAt, new Date())
                            .set(Shot::getStatus, "rendering")
                            .set(Shot::getUpdatedAt, new Date())
                            .eq(Shot::getId, shotId));
                } else if (submit.simulated()) {
                    regenWarning += "视频模型为演示渠道，未真实生成；";
                    shotMapper.update(null, new LambdaUpdateWrapper<Shot>()
                            .set(Shot::getVideoStatus, "pending")
                            .set(Shot::getStatus, "image_done")
                            .set(Shot::getUpdatedAt, new Date())
                            .eq(Shot::getId, shotId));
                } else {
                    regenWarning += "视频任务提交失败；";
                }
            }
        } else {
            regenWarning += "暂无可用视频模型；";
        }
        addTx(user.id(), "consume", cost, newBalance, shot.getProjectId(), "分镜重新生成",
                "image+video+tts " + aspectKey + " " + resKey, 0, "success", new Date());
        insertApiLog(user.id(), "image", "分镜重新生成", "Miaoda",
                "regen " + aspectKey + " " + resKey, "success", 1200, 0, BigDecimal.valueOf(cost), 0, null);
        return new Dtos.ShotRegenResp(true, cost, 0, newBalance,
                regenWarning.isEmpty() ? null : regenWarning,
                com.yingju.dto.Mappers.toShotDto(shotMapper.selectById(shotId)));
    }

    /* ================= 内部 ================= */

    private List<GenShot> parseShotsJson(String raw, double shotMax, double shotAvg, double dialogueSpeed) {
        String s = raw == null ? "" : raw.trim();
        s = FENCE_OPEN.matcher(s).replaceFirst("").replaceAll("```$", "").trim();
        int start = s.indexOf('{');
        int end = s.lastIndexOf('}');
        if (start == -1 || end <= start) {
            return List.of();
        }
        JsonNode root;
        try {
            root = om.readTree(s.substring(start, end + 1));
        } catch (Exception e) {
            return List.of();
        }
        JsonNode arr = root == null ? null : root.get("shots");
        List<GenShot> out = new ArrayList<>();
        if (arr != null && arr.isArray()) {
            for (JsonNode n : arr) {
                /* [v193-需求3] 分镜时长**以 LLM 依剧本设定给出的 durationSec 为准**，不再强制等于 shotAvg。
                   用户原话：「目标时长虽然是 15 秒，但不能每个分镜都硬凑 15 秒内容，而是要根据剧本的
                   实际设定生成多少秒，这个由大模型决定」。
                   改动前（v140 起的实现）：`d = Math.max(0.5, Math.min(shotMax, shotAvg))` ——
                   LLM 返回的 durationSec **被完全丢弃**，所有分镜时长恒等于用户设的「目标时长」，
                   于是 60 秒的一集被拆成 N 个 15 秒的分镜、内容被硬撑到 15 秒。
                   现在只做**保护性钳制**（见 resolveShotDuration）：下界防画面过短、上界防 LLM 异常值、
                   外加「台词要读得完」的下限托底。 */
                double llmDur = n.path("durationSec").asDouble(0);
                /* [v140] dialogue 统一承载对白 + 旁白（LLM 已按要求用（旁白）前缀标记旁白） */
                String dlg = slice(nz(n.path("dialogue").asText()), 800);
                /* [v271] skill 给了 voiceRate（字/秒）时，台词托底按这个语速算：
                   「激动争吵 5.5 字/秒」的台词比「低沉 3 字/秒」同字数更快读完，
                   用统一倍率算会把激动的镜头判成「时长不够」。
                   voiceRate<=0（没装 skill 或模型没给）时**完全走原路径**，行为与改造前一致。 */
                double voiceRate = n.path("voiceRate").asDouble(0);
                double need = voiceRate > 0
                        ? dialogueNeedSecondsAtRate(dlg, voiceRate)
                        : dialogueNeedSeconds(dlg, dialogueSpeed);
                double d = resolveShotDuration(llmDur, need, shotMax, shotAvg);
                String act = slice(nz(n.path("characterAction").asText()), 300);
                String title = slice(nz(n.path("title").asText(), ""), 60);
                if (title.isBlank()) {
                    /* [v139] LLM 漏给 title 时用对白/动作提炼语义标题 */
                    title = ShotLensService.semanticTitle(dlg, "", act, "镜头");
                }
                out.add(new GenShot(title,
                        slice(nz(n.path("shotSize").asText(), "全景"), 10),
                        slice(nz(n.path("cameraMovement").asText(), "固定"), 10),
                        slice(nz(n.path("visualDescription").asText()), 500),
                        slice(nz(n.path("motionDescription").asText()), 300),
                        act, dlg, "", d,
                        slice(nz(n.path("startCharacterState").asText()), 300),
                        slice(nz(n.path("endCharacterState").asText()), 300),
                        /* [v271] skill 的 5 个维度 + 语速。模型没给时留空，
                           前端显示为空列，不会伪造默认值 —— 假数据比空更难发现。 */
                        slice(nz(n.path("composition").asText()), 32),
                        slice(nz(n.path("lightingTone").asText()), 32),
                        slice(nz(n.path("comicEffect").asText()), 32),
                        slice(nz(n.path("transition").asText()), 32),
                        slice(nz(n.path("remark").asText()), 200),
                        voiceRate));
            }
        }
        return out;
    }

    /**
     * [v193-需求3] 分镜时长的最小允许值（秒）。
     * <p>分镜不是镜头，「1 秒一个分镜」不成画面；且视频侧上游最少也要 3~4 秒
     * （见 {@code ModelGatewayService} 对 duration 的 {@code max(..., 3/4)} 收敛），
     * 取 2 秒作为分镜时长的硬下限，让 LLM 的短分镜不至于被压到不可用。
     */
    private static final double MIN_SHOT_SEC = 2.0;

    /**
     * [v193-需求3] 计算分镜的最终时长。
     *
     * <p>口径（用户明确要求「由大模型决定」）：**LLM 依剧本实际内容给出的 {@code durationSec} 为准**，
     * 这里只做三道保护性钳制，绝不把它统一拉成用户设的「目标时长」：
     * <ol>
     *   <li><b>台词托底</b>：LLM 若给了 3 秒却塞进 60 字台词，按语速读不完 → 抬到「读得完」的最短时长
     *       （{@link #dialogueNeedSeconds}）。这是硬约束，优先级最高。</li>
     *   <li><b>上界 = 用户设的分镜最大时长</b>：挡住 LLM 偶发的异常值（曾见 30s+）。</li>
     *   <li><b>下界 = {@link #MIN_SHOT_SEC}</b>：防止过短分镜。</li>
     * </ol>
     *
     * @param llmSec       LLM 返回的 durationSec；{@code <= 0}（缺失/异常）时回落用户设的目标时长
     * @param needSec      台词读得完所需的最短秒数；无台词时为 0
     * @param shotMax      用户设的分镜最大时长（上界）
     * @param shotAvg      用户设的分镜目标时长（仅作 LLM 未给值时的参考回落，不再是硬下界）
     */
    private static double resolveShotDuration(double llmSec, double needSec, double shotMax, double shotAvg) {
        double cap = Math.max(MIN_SHOT_SEC, shotMax);
        /* LLM 没给/给的是异常值时，才退回用户设的目标时长作为参考 */
        double base = llmSec > 0 ? llmSec : Math.max(MIN_SHOT_SEC, shotAvg);
        double dur = Math.max(base, needSec);
        dur = Math.max(MIN_SHOT_SEC, Math.min(cap, dur));
        /* 取 0.5 的倍数 */
        return Math.round(dur * 2) / 2.0;
    }

    /** [v193-需求3] 台词「读得完」所需的最短秒数（不含上下限钳制，纯字数换算）。
     * <p>公式：{@code 台词字数 / (语速 × 3)}（语速 × 3 = 每秒可读字数）。
     * <p>抽出来供 {@link #resolveShotDuration} 当托底下限用：LLM 可以自由决定分镜时长，
     * 但**不能短到台词读不完**（否则成片台词会被截断或赶读）。
     *
     * @return 无台词时返回 0（表示不产生托底约束）
     */
    private static double dialogueNeedSeconds(String dialogue, double speed) {
        double chars = countSpokenChars(dialogue);
        if (chars <= 0) {
            return 0;
        }
        double charsPerSec = Math.max(1.0, speed * 3.0);
        return chars / charsPerSec;
    }

    /**
     * [v271] 按 skill 给的**字/秒**直接算台词所需时长。
     *
     * <p>与 {@link #dialogueNeedSeconds} 的区别：后者吃的是「倍率」（1.25 → 3.75 字/秒），
     * 这里吃的是 skill 的「平静 4 字/秒 / 激动 5.5 字/秒」这种绝对值。
     * 两条口径不能混：把 4 当倍率算会得到 12 字/秒，台词全部被判成「读得完」，时长严重不足。
     */
    private static double dialogueNeedSecondsAtRate(String dialogue, double charsPerSec) {
        double chars = countSpokenChars(dialogue);
        if (chars <= 0) {
            return 0;
        }
        return chars / Math.max(1.0, charsPerSec);
    }

    /**
     * [v271] skill 的 {@code voiceRate}（字/秒）→ {@code shots.tts_speed}（倍率）。
     *
     * <p>🔴 这是本次接入最容易出事的一处换算：
     * <ul>
     *   <li>skill 说的是「平静叙事 4 字/秒」，模型会原样返回 {@code voiceRate: 4}</li>
     *   <li>{@code tts_speed} 是**倍率**，VoiceService 侧限 0.5~2.0，1.0 = 正常语速</li>
     *   <li>把 4 直接写进 tts_speed → 4 倍速配音，整集报废（而且不报错，只是听起来像快进）</li>
     * </ul>
     *
     * <p>基准取 {@link #TTS_BASE_CHARS_PER_SEC} = 3.75 字/秒，
     * 与系统现行 {@code dialogueSpeed 默认 1.25 × 3} 完全对齐 ——
     * 这样「skill 说 4 字/秒」≈「1.07 倍速」，与旧的固定 1.0 相比只快 7%，不会让老项目听起来突变。
     *
     * @param voiceRate 字/秒；{@code <= 0} 时返回 1.0（正常语速）
     */
    static double voiceRateToTtsSpeed(double voiceRate) {
        if (voiceRate <= 0) {
            return 1.0;
        }
        double speed = voiceRate / TTS_BASE_CHARS_PER_SEC;
        /* 夹到语音服务支持的范围，越界会被上游拒绝 */
        return Math.max(0.5, Math.min(2.0, speed));
    }

    /** [v271] TTS 语速基准：3.75 字/秒 = 现行 dialogueSpeed 默认 1.25 × 3，两处必须一致 */
    private static final double TTS_BASE_CHARS_PER_SEC = 3.75;

    /**
     * [v193-需求3] 落库时的分镜时长：**优先采用 LLM 已算好的时长**（{@link #resolveShotDuration}
     * 在解析 JSON 时就按剧本设定定好了），仅在 LLM 漏给/异常（{@code llmSec <= 0}，例如本地兜底路径）
     * 时，才退回「按台词字数自适应」的老口径。
     *
     * <p>改动前（v149 起）：无条件用 {@code shotDurationForDialogue} 重算，且**下界硬钳到 shotAvg**，
     * 导致「每个分镜至少 15 秒」——即使台词只有 5 个字也要撑满 15 秒。
     */
    private static double finalShotDuration(double llmSec, String dialogue, double shotMax, double shotAvg, double speed) {
        if (llmSec > 0) {
            /* LLM 已给出时长：再兜一次台词下限（换行切分后的台词可能与 LLM 看到的一致，
               此处幂等重算，保证「读得完」这条硬约束不被绕过） */
            return resolveShotDuration(llmSec, dialogueNeedSeconds(dialogue, speed), shotMax, shotAvg);
        }
        double need = dialogueNeedSeconds(dialogue, speed);
        double base = need > 0 ? need : Math.max(MIN_SHOT_SEC, shotAvg);
        double cap = Math.max(MIN_SHOT_SEC, shotMax);
        return Math.round(Math.max(MIN_SHOT_SEC, Math.min(cap, base)) * 2) / 2.0;
    }

    /**
     * [v273] 分镜生成前的**时长估算**：纯算术，不调模型、不扣积分、不落库。
     *
     * <p>为什么需要：剧本实际内容量和「剧集设定时长」经常差好几倍。实测一集 66 句对白
     * 按 1.25x 语速读完需要 240 秒，而剧集时长设的是 60 秒 —— 这两个数不可能同时成立，
     * 但用户只有在成片做出来之后才会发现。这里在点生成之前就把内容量算给界面看。
     *
     * <p>口径与真正的生成链路**完全同源**，不另写一套（另写一套必然漂移）：
     * <ul>
     *   <li>对白句数 = {@link ShotLensService#scriptUnits} 的单元数（对白+旁白，纯动作行不计）</li>
     *   <li>有效字数 = {@link #countSpokenChars}（剔除「角色：」前缀与（旁白）标记）</li>
     *   <li>语速 = {@code dialogueSpeed * 3} 字/秒（与 prompt 里 dialogueSpeed 约束同一个口径）</li>
     *   <li>分镜数 = {@link #computeSceneShotQuota}（每分镜承载 shotAvg 秒台词、每幕保底 1 个）</li>
     * </ul>
     *
     * <p>估算区间 = 台词秒数 + 每分镜 0.5~1 秒动作留白（下界取下沿、上界取上沿）。
     * 注意这**不是**成片时长的精确值：它刻意不含片头片尾、转场停顿与空镜，
     * 只回答「这一集的台词本身有多长」，用来跟剧集设定的目标时长做对比。
     *
     * @param targetDuration 用户当前设定的剧集时长，只用于算偏差，可为 null
     */
    public Dtos.DurationEstimateResp estimateDuration(String projectId, String episodeId,
                                                      Double dialogueSpeed, Double shotAvgDuration,
                                                      Double targetDuration) {
        double speed = pos(dialogueSpeed, 1.25);
        double shotAvg = pos(shotAvgDuration, 15.0);
        double charsPerSec = Math.max(1.0, speed * 3.0);

        List<Episode> allEps = episodeMapper.selectList(new LambdaQueryWrapper<Episode>()
                .eq(Episode::getProjectId, projectId)
                .orderByAsc(Episode::getEpisodeNo));
        Episode targetEp = null;
        if (episodeId != null && !episodeId.isBlank()) {
            for (Episode e : allEps) {
                if (e.getId().equals(episodeId)) {
                    targetEp = e;
                    break;
                }
            }
        }
        /* 与 generate 同样的容错：前端没指定（或指定了一个已删除的）剧集时取第一集。
           这里不抛异常 —— 估算是「打开弹窗就显示」的辅助信息，不该因为它报错挡住生成。 */
        if (targetEp == null && !allEps.isEmpty()) {
            targetEp = allEps.get(0);
        }
        if (targetEp == null) {
            return new Dtos.DurationEstimateResp(null, 0, 0, 0, 0.0, 0.0, 0.0, 0.0,
                    round2(charsPerSec), targetDuration, null);
        }

        List<Scene> scenes = sceneMapper.selectList(new LambdaQueryWrapper<Scene>()
                .eq(Scene::getEpisodeId, targetEp.getId())
                .orderByAsc(Scene::getSceneNo));

        int lines = 0;
        int chars = 0;
        for (Scene sc : scenes) {
            List<ShotLensService.ScriptUnit> units = lensService.scriptUnits(nz(sc.getContent()));
            lines += units.size();
            /* 把该幕的所有单元拼回一段再统计字数，复用 countSpokenChars 里
               「剔除角色名前缀 / （旁白）标记」的逻辑，避免两处口径不一致。 */
            StringBuilder ub = new StringBuilder();
            for (ShotLensService.ScriptUnit u : units) {
                ub.append(u.raw() == null ? "" : u.raw()).append('\n');
            }
            chars += countSpokenChars(ub.toString());
        }

        int[] quota = computeSceneShotQuota(scenes, shotAvg, charsPerSec);
        int shotCount = 0;
        for (int q : quota) {
            shotCount += q;
        }

        double speech = chars <= 0 ? 0 : chars / charsPerSec;
        double est = speech + shotCount * 0.75;
        double min = speech + shotCount * 0.5;
        double max = speech + shotCount;
        /* 偏差只在用户真的设了目标时长时才算；targetDuration<=0 视为没设 */
        Double dev = (targetDuration != null && targetDuration > 0)
                ? round2(est / targetDuration - 1.0) : null;
        return new Dtos.DurationEstimateResp(targetEp.getId(), lines, chars, shotCount,
                round1(speech), round1(est), round1(min), round1(max),
                round2(charsPerSec), targetDuration, dev);
    }

    /** [v273] 保留 1 位小数（秒），前端直接显示 */
    private static double round1(double v) {
        return Math.round(v * 10) / 10.0;
    }

    /** [v273] 保留 2 位小数（字/秒、偏差比率） */
    private static double round2(double v) {
        return Math.round(v * 100) / 100.0;
    }

    /** [v149] 统计台词里**会被读出来的字数**：剔除角色名前缀（「孙老板：」）与（旁白）标记，只数正文。 */
    private static int countSpokenChars(String dialogue) {
        if (dialogue == null || dialogue.isBlank()) {
            return 0;
        }
        int total = 0;
        for (String line : dialogue.split("\\r?\\n")) {
            String s = line.trim();
            if (s.isEmpty()) {
                continue;
            }
            s = s.replace("（旁白）", "").replace("(旁白)", "").trim();
            int colon = speakerColonIdx(s);
            if (colon > 0) {
                s = s.substring(colon + 1).trim();
            }
            total += s.length();
        }
        return total;
    }

    /** [v149] 找「角色：」分隔位（全角/半角），无则返回 -1。 */
    private static int speakerColonIdx(String s) {
        for (int i = 0; i < s.length() && i <= 12; i++) {
            char c = s.charAt(i);
            if (c == '：' || c == ':') {
                return i;
            }
        }
        return -1;
    }

    /**
     * [v149] 强制对齐的结果：归并后的分镜列表 + 与之**严格对应**的幕归属数组。
     * <p>归并会改变分镜总数，此时不能再调 {@code mapShotsToScenes} 二次分配 ——
     * 当某幕实际分镜数少于配额时，二次分配会走「按比例缩放」分支把分镜归错幕
     * （实测：quota=[2,1,2]、实际产出 [A1,B1,C2] → 二次分配把 B1 判给 A 幕）。故一并返回。
     */
    private record QuotaAlign(List<GenShot> shots, int[] sceneOfShot) {
    }

    /**
     * [v149] 强制把 LLM 产出的分镜列表对齐到「每分镜 3-4 句对白」。
     * <p>做法：
     * <ol>
     *   <li>用 {@code mapShotsToScenes} 把 genShots 归属到各幕（同一幕的分镜在列表里连续）；</li>
     *   <li>逐幕：若该幕分镜数 &gt; 目标配额（LLM 切太碎）→ 按配额**均分归并**，
     *       归并时取被合并分镜里「内容最丰富」那个的画面字段（避免画面描述变空）；</li>
     *   <li>若该幕分镜数 &lt; 目标配额（LLM 切太粗）→ 保留原数（不硬拆，靠台词切分保证内容完整）。</li>
     * </ol>
     * <p>台词不在此处处理：后续 {@link #assignScriptToShots} 会按新的分镜数重新切分，
     * 保证「每条内容恰好属于一个分镜、合并即整幕」且每镜 3-4 句。
     */
    private QuotaAlign enforceShotQuota(List<GenShot> genShots, List<Scene> scenes, int[] quota,
                                        int effCountLimit, double shotMax, double shotAvg) {
        if (genShots.isEmpty() || scenes.isEmpty()) {
            return new QuotaAlign(genShots, mapShotsToScenes(genShots.size(), quota));
        }
        int[] sceneOfShot = mapShotsToScenes(genShots.size(), quota);
        /* 逐幕收集分镜下标（mapShotsToScenes 保证同幕连续，但这里按归属分组更稳） */
        List<List<Integer>> groups = new ArrayList<>();
        for (int i = 0; i < scenes.size(); i++) {
            groups.add(new ArrayList<>());
        }
        for (int i = 0; i < genShots.size() && i < sceneOfShot.length; i++) {
            int si = sceneOfShot[i];
            if (si >= 0 && si < groups.size()) {
                groups.get(si).add(i);
            }
        }
        List<GenShot> out = new ArrayList<>();
        List<Integer> outScene = new ArrayList<>();
        for (int si = 0; si < scenes.size(); si++) {
            List<Integer> idxs = groups.get(si);
            if (idxs.isEmpty()) {
                continue;
            }
            int target = si < quota.length ? Math.max(1, quota[si]) : 1;
            if (idxs.size() <= target) {
                /* LLM 切得比目标还粗 → 原样保留 */
                for (int i : idxs) {
                    out.add(genShots.get(i));
                    outScene.add(si);
                }
                continue;
            }
            /* 归并：把 idxs.size() 个分镜按 target 段均分，每段取「内容最丰富」的一个作为骨架 */
            int total = idxs.size();
            for (int k = 0; k < target; k++) {
                int from = (int) Math.floor((double) k * total / target);
                int to = (int) Math.floor((double) (k + 1) * total / target);
                if (to <= from) {
                    to = Math.min(total, from + 1);
                }
                GenShot best = null;
                int bestScore = -1;
                for (int j = from; j < to; j++) {
                    GenShot g = genShots.get(idxs.get(j));
                    int score = nz(g.visualDescription()).length() + nz(g.characterAction()).length()
                            + nz(g.motionDescription()).length() + nz(g.dialogue()).length();
                    if (score > bestScore) {
                        bestScore = score;
                        best = g;
                    }
                }
                if (best != null) {
                    out.add(best);
                    outScene.add(si);
                }
            }
            log.debug("[v149] 第 {} 幕 LLM 产出 {} 个分镜 → 归并为 {} 个（每分镜 3-4 句对白）",
                    si + 1, total, target);
        }
        if (out.isEmpty()) {
            return new QuotaAlign(genShots, mapShotsToScenes(genShots.size(), quota));
        }
        int[] arr = new int[outScene.size()];
        for (int i = 0; i < arr.length; i++) {
            arr[i] = outScene.get(i);
        }
        return new QuotaAlign(out, arr);
    }

    /**
     * [v138] 把**整幕剧本的旁白/对白**按分镜片段分派（与 `ShotLensService.scriptSegment` 同口径）。
     * <p>背景：实测 LLM 分镜偶尔把整幕内容全并进第一个分镜（SB1 独占 5 条旁白 + 模板尾标记
     * 「【片段结束，黑屏】」），分镜自身内容就已越界，镜头再"贴合"也贴不到剧本上。
     * 片段是唯一权威 → 同名字段以片段为准，保证「每条内容恰好属于一个分镜、合并即整幕」。
     * <p>[v140] 旁白不再独立字段，合入 dialogue 加（旁白）前缀。
     * <p>[v147] 改为按 <b>每幕实际分到的分镜数</b>切分（旧逻辑按 perSceneRows 均分，与新的
     * 按对白量配额分配不一致，会导致某些幕的对白切错段）。
     * <p>[v149] 切分口径改为 <b>「每分镜 3-4 句对白」</b>：段边界由
     * {@link ShotLensService#shotBoundaries} 统一计算，与 {@code scriptSegment}、镜头切分
     * 完全同调（否则分镜片段与镜头内容对不上）。
     *
     * @param sceneOfShot 第 i 个分镜所属幕下标
     * @param rowBase     第 i 个分镜在其所属幕内的序号（从 0 起）
     * @return index（genShots 下标）→ dialogue（含对白 + 旁白，用换行分隔）
     */
    private Map<Integer, String> assignScriptToShots(List<GenShot> genShots, List<Scene> scenes,
                                                      int[] sceneOfShot, int[] rowBase) {
        Map<Integer, String> out = new LinkedHashMap<>();
        if (scenes.isEmpty() || genShots.isEmpty() || sceneOfShot == null || rowBase == null) {
            return out;
        }
        /* 统计每幕实际分到的分镜数 */
        int[] rowsPerScene = new int[scenes.size()];
        for (int si : sceneOfShot) {
            if (si >= 0 && si < rowsPerScene.length) {
                rowsPerScene[si]++;
            }
        }
        for (int i = 0; i < genShots.size() && i < sceneOfShot.length; i++) {
            int si = sceneOfShot[i];
            if (si < 0 || si >= scenes.size()) {
                continue;
            }
            Scene sc = scenes.get(si);
            String content = nz(sc.getContent());
            List<ShotLensService.ScriptLine> lines = lensService.parseScriptLines(content);
            int n = lines.size();
            if (n == 0) {
                continue;
            }
            List<ShotLensService.ScriptUnit> units = lensService.scriptUnits(content);
            int rows = Math.max(1, rowsPerScene[si]);
            int k = Math.min(rowBase[i], rows - 1);
            /* [v149] 段边界 = 按「每段 3-4 条对白」切（与 scriptSegment 同一函数） */
            int start;
            int end;
            if (units.isEmpty()) {
                start = 0;
                end = n;
            } else {
                int[] b = ShotLensService.shotBoundaries(units.size(), rows);
                start = k == 0 ? 0 : unitLine(units, b[k], n);
                end = unitLine(units, b[k + 1], n);
            }
            start = Math.max(0, Math.min(n - 1, start));
            end = Math.min(n, Math.max(end, start + 1));
            List<String> nar = new ArrayList<>();
            List<String> dlg = new ArrayList<>();
            for (int j = start; j < end; j++) {
                ShotLensService.ScriptLine ln = lines.get(j);
                if (ShotLensService.SL_KIND_NARRATION.equals(ln.kind())) {
                    nar.add(ln.raw());
                } else if (ShotLensService.SL_KIND_DIALOGUE.equals(ln.kind())) {
                    dlg.add(ln.raw());
                }
            }
            /* [v140] 旁白 + 对白合并写入 dialogue，旁白行加（旁白）前缀 */
            StringBuilder sb = new StringBuilder();
            for (String nStr : nar) {
                if (sb.length() > 0) {
                        sb.append('\n');
                    }
                    sb.append("（旁白）").append(nStr);
                }
                for (String dStr : dlg) {
                    if (sb.length() > 0) {
                        sb.append('\n');
                    }
                    sb.append(dStr);
                }
                out.put(i, sb.toString());
        }
        return out;
    }

    /**
     * [v147] 计算每幕应生成的分镜数（SB 数量）。
     * <p>[v149] <b>口径改为「每分镜 3-4 句对白」</b>（用户硬规则）：某幕分镜数 =
     * ceil(该幕对白+旁白条数 / 3.5)，由 {@link ShotLensService#shotCountForLines} 统一给出。
     * 例：7 句 → 2 个分镜（4+3）；10 句 → 3 个（4+3+3）；3 句 → 1 个。
     * <p>旧逻辑「对白字数 ÷ 语速 ÷ 分镜时长」只在用户把分镜时长设得极短/极长时才与句数口径分叉，
     * 且实测会把 7 句对白的幕拆成 6 个分镜（每镜 1 句），与用户想要的结果相反。
     * <p><b>每幕保底 1 个</b> —— 保证任何一幕都不会分到 0 个分镜。
     * <p>用户显式指定分镜总数时（limit &gt; 0）：先每幕保底 1 个，剩余额度按各幕对白条数权重分摊。
     *
     * @param scenes     该剧集全部幕（按 sceneNo 升序）
     * @param shotAvgDuration 每个分镜的目标时长（秒）—— [v149] 不再参与分镜数计算，仅保留签名兼容
     * @param charsPerSec 每秒可承载的对白字数 —— [v149] 不再参与分镜数计算，仅保留签名兼容
     * @return 与 scenes 等长的数组，第 i 项 = 第 i 幕应生成的分镜数（均 ≥ 1）
     */
    private int[] computeSceneShotQuota(List<Scene> scenes, double shotAvgDuration, double charsPerSec, int limit) {
        int n = scenes.size();
        int[] quota = new int[n];
        double[] weight = new double[n];
        for (int i = 0; i < n; i++) {
            /* [v149] 按「对白 + 旁白条数」而非字数 —— 用户规则以句为单位（3-4 句/分镜）。
               action（场景描写）不占句数配额。 */
            int units = lensService.scriptUnits(nz(scenes.get(i).getContent())).size();
            weight[i] = units;
            quota[i] = ShotLensService.shotCountForLines(units);
        }
        /* 用户显式指定总数：每幕保底 1 个，剩余额度按对白条数权重分摊 */
        if (limit > 0) {
            if (limit <= n) {
                /* 指定的总数连「每幕 1 个」都不到 → 保留按句数算出的配额（绝不让某幕为 0） */
                return quota;
            }
            for (int i = 0; i < n; i++) {
                quota[i] = 1;
            }
            int remain = limit - n;
            double totalW = 0;
            for (double w : weight) {
                totalW += w;
            }
            if (totalW <= 0) {
                /* 全幕无对白 → 剩余额度均分 */
                for (int i = 0; i < remain; i++) {
                    quota[i % n]++;
                }
            } else {
                /* 最大余数法：先按权重取整，再把余数给小数部分最大的幕，保证 Σ = limit */
                double[] exact = new double[n];
                int used = 0;
                for (int i = 0; i < n; i++) {
                    exact[i] = remain * weight[i] / totalW;
                    quota[i] += (int) Math.floor(exact[i]);
                    used += (int) Math.floor(exact[i]);
                }
                int left = remain - used;
                Integer[] order = new Integer[n];
                for (int i = 0; i < n; i++) {
                    order[i] = i;
                }
                final double[] ex = exact;
                java.util.Arrays.sort(order, (a, b) -> Double.compare(
                        ex[b] - Math.floor(ex[b]), ex[a] - Math.floor(ex[a])));
                for (int k = 0; k < left && n > 0; k++) {
                    quota[order[k % n]]++;
                }
            }
        }
        return quota;
    }

    /** [v147] 按每幕配额分配，向后兼容旧签名（不做用户指定总数摊派） */
    private int[] computeSceneShotQuota(List<Scene> scenes, double shotAvgDuration, double charsPerSec) {
        return computeSceneShotQuota(scenes, shotAvgDuration, charsPerSec, 0);
    }

    /** [v149] 第 u 个内容单元对应的原始行下标（越界返回 n = 行数，用于取段尾）。
     *  <p>与 {@code ShotLensService.unitLineIndex} 同义 —— 此处因跨类访问设为包内可见的副本调用。 */
    private static int unitLine(List<ShotLensService.ScriptUnit> units, int u, int n) {
        if (u <= 0) {
            return 0;
        }
        return u < units.size() ? units.get(u).rawIndex() : n;
    }

    /**
     * [v147] 把连续的分镜列表按每幕配额归属到各幕。
     * <p>
     * 若 genShots 数量与配额总和一致 → 严格按配额切分（第 1 幕拿前 quota[0] 个，依此类推），
     * 保证「对白长的幕分到更多分镜、且每一幕都有分镜」。
     * 若不一致（LLM 实际返回数量有出入）→ 先保证每幕至少 1 个，再按配额比例把多余/缺少的补齐或削减。
     *
     * @return 长度 = shotCount 的数组，第 i 项 = 第 i 个分镜所属幕下标
     */
    private int[] mapShotsToScenes(int shotCount, int[] quota) {
        int n = quota.length;
        int[] out = new int[shotCount];
        if (shotCount <= 0 || n == 0) {
            return out;
        }
        int quotaSum = 0;
        for (int q : quota) {
            quotaSum += q;
        }
        if (shotCount == quotaSum) {
            int idx = 0;
            for (int si = 0; si < n; si++) {
                for (int k = 0; k < quota[si] && idx < shotCount; k++) {
                    out[idx++] = si;
                }
            }
            while (idx < shotCount) {
                out[idx++] = n - 1;
            }
            return out;
        }
        /* 数量不符：按配额比例缩放，但每幕保底 1 个 */
        int[] adj = new int[n];
        if (shotCount <= n) {
            /* 分镜比幕还少 → 优先给对白量大的幕（quota 已含该信息），其余幕共用 */
            int idx = 0;
            for (int si = 0; si < n && idx < shotCount; si++) {
                adj[si] = 1;
                out[idx] = si;
                idx++;
            }
            /* 剩余分镜追加到最后一个已分配的幕，保证不产生空幕 */
            for (int i = idx; i < shotCount; i++) {
                out[i] = out[idx - 1];
            }
            return out;
        }
        int base = shotCount / n;
        int rem = shotCount % n;
        /* 先均分，再把余数按配额权重给对白多的幕 */
        Integer[] order = new Integer[n];
        for (int i = 0; i < n; i++) {
            order[i] = i;
        }
        final int[] q = quota;
        java.util.Arrays.sort(order, (a, b) -> Integer.compare(q[b], q[a]));
        for (int i = 0; i < n; i++) {
            adj[i] = base;
        }
        for (int k = 0; k < rem; k++) {
            adj[order[k % n]]++;
        }
        int idx = 0;
        for (int si = 0; si < n; si++) {
            for (int k = 0; k < adj[si] && idx < shotCount; k++) {
                out[idx++] = si;
            }
        }
        while (idx < shotCount) {
            out[idx++] = n - 1;
        }
        return out;
    }

    /** 本地参数化拆分器（与线上 SHOT_POOL 回退同构） */
    private List<GenShot> localSplitShots(List<Scene> scenes, double totalTarget, double shotAvg,
                                          double shotMax, int effCountLimit, double dialogueSpeed,
                                          int maxShots) {
        String[][] pool = {
                {"全景", "固定", "镜头固定交代环境与人物关系", "人物入画，建立空间与情绪基调", "角色登场，环顾四周"},
                {"中景", "推近", "缓慢推近突出主体情绪", "人物转身，情绪逐渐升温", "角色靠近对方，开口对话"},
                {"近景", "跟拍", "跟随人物移动制造代入感", "人物快步移动，节奏加快", "角色急切追问，肢体语言激烈"},
                {"全景", "拉远", "镜头拉远收束画面", "人物退后，场景收尾", "角色转身离开，留下悬念"},
                {"中近景", "环绕", "镜头环绕人物，增强张力", "人物侧身，情绪微妙变化", "角色沉默不语，目光游移"},
        };
        /* [v140] 分镜总数 = 剧集总时长 / 分镜平均时长（整集），不再按幕倍乘。
           旧逻辑 `scenes.size()×perScene` 会把分镜数放大到 6（60/15=4→×3=12→钳后6），
           等于每个 SC 都按整集时长算分镜，与"60 秒是整集总时长"矛盾。
           [v147] 改为按每幕对白量配额分配（每幕保底 1 个），与 LLM 路径口径统一 ——
           旧逻辑 `floorDiv(i, perScene)` 在 perScene 大于实际幕配额时会把后面的幕饿死。 */
        int[] quota = computeSceneShotQuota(scenes, shotAvg, Math.max(1.0, dialogueSpeed * 3.0), effCountLimit);
        int quotaTotal = 0;
        for (int q : quota) {
            quotaTotal += q;
        }
        int finalCount = quotaTotal > 0 ? quotaTotal : Math.max(1, (int) Math.round(totalTarget / Math.max(0.5, shotAvg)));
        int[] sceneOfShot = mapShotsToScenes(finalCount, quota);
        int[] rowsPerScene = new int[scenes.size()];
        for (int si : sceneOfShot) {
            if (si >= 0 && si < rowsPerScene.length) {
                rowsPerScene[si]++;
            }
        }
        int[] seen = new int[scenes.size()];
        List<GenShot> out = new ArrayList<>();
        for (int i = 0; i < finalCount; i++) {
            int sceneIdx = Math.min(scenes.size() - 1, Math.max(0, sceneOfShot[i]));
            Scene sc = scenes.get(sceneIdx);
            String[] t = pool[i % pool.length];
            String content = nz(sc.getContent());
            int within = seen[sceneIdx]++;                  /* [v147] 该幕内的第几个分镜 */
            int rowsInScene = Math.max(1, rowsPerScene[sceneIdx]);  /* [v147] 该幕共几个分镜 */
            /* [v138] 本地兜底也从剧本原文里取对白/旁白；剧本解析复用
               ShotLensService.parseScriptLines —— 它同时兼容
               「一行一句」与「整段内联（【角色】（动作）台词）」两种格式。
               [v149] 改为**连续切片**（与 ShotLensService.shotBoundaries 同口径），
               使一个分镜里的 3-4 句台词保持剧本原有先后顺序；旧 pickRR 轮转会把不同角色
               的台词交错塞进同一分镜，打乱叙事顺序。 */
            List<String> units = new ArrayList<>();
            for (ShotLensService.ScriptLine ln : lensService.parseScriptLines(content)) {
                if (ShotLensService.SL_KIND_NARRATION.equals(ln.kind())) {
                    units.add("（旁白）" + ln.raw());
                } else if (ShotLensService.SL_KIND_DIALOGUE.equals(ln.kind())) {
                    units.add(ln.raw());
                }
            }
            String dialogue = "";
            if (!units.isEmpty()) {
                int[] b = ShotLensService.shotBoundaries(units.size(), rowsInScene);
                int from = Math.min(within, rowsInScene - 1);
                StringBuilder sb = new StringBuilder();
                for (int j = b[from]; j < b[Math.min(from + 1, rowsInScene)] && j < units.size(); j++) {
                    if (sb.length() > 0) {
                        sb.append('\n');
                    }
                    sb.append(units.get(j));
                }
                dialogue = sb.toString();
            }
            if (dialogue.isEmpty()) {
                dialogue = content.isEmpty()
                        ? "（" + nz(sc.getTitle()) + "）关键对白在此展开，推动剧情走向高潮。"
                        : slice(content, (int) Math.round(20 * dialogueSpeed));
            }
            /* [v193-需求3] 本地兜底路径不经过 LLM，没有「模型自己决定的时长」可用 →
               按该分镜实际承载的台词字数算「读得完」所需时长（见 finalShotDuration 的
               llmSec<=0 分支）。改动前是 `Math.min(shotMax, Math.max(shotAvg, 1))` =
               一律 15 秒（shotAvg），与 LLM 路径同族的「硬凑时长」问题。 */
            double dur = finalShotDuration(0, dialogue, shotMax, shotAvg, dialogueSpeed);
            /* [v139] 语义化标题：对白/动作提炼，替代「镜头N 全景·固定」机位名 */
            String title = ShotLensService.semanticTitle(dialogue, "", t[4], "镜头" + (i + 1));
            out.add(new GenShot(title, t[0], t[1],
                    nz(sc.getTitle()) + "：" + t[0] + "，" + t[4], t[2] + "，" + t[3], t[4],
                    dialogue, "", Math.round(dur * 2) / 2.0, "", "",
                    /* [v271] 本地兜底路径不经过 LLM，skill 的 5 个维度拿不到 → 留空；
                       voiceRate=0 让 tts_speed 保持 1.0，与改造前一致。 */
                    "", "", "", "", "", 0));
        }
        return out;
    }

    /** [v138] 把池子里的条目按 count 步长轮转分派给第 i 项（池子为空返回空串）。 */
    private static String pickRR(List<String> pool, int i, int count) {
        if (pool == null || pool.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int k = i; k < pool.size(); k += Math.max(1, count)) {
            if (sb.length() > 0) {
                sb.append('\n');
            }
            sb.append(pool.get(k));
        }
        return sb.toString();
    }

    /** [v250] 助手确认卡报价用：单条视频成本。直接复用 videoCost，保证与 generateVideo 同源。 */
    public int videoEstimateCredits(String aspectKey, String resKey) {
        return videoCost(aspectKey, resKey);
    }

    /** [v250] 助手确认卡报价用：单个分镜重生成成本。直接复用 imageRegenCost，与 regenerate 同源。 */
    public int regenerateEstimateCredits(String aspectKey, String resKey) {
        return imageRegenCost(aspectKey, resKey);
    }

    /** 视频成本：video 节点 base x 比例系数 x 分辨率系数（默认 3/0.001 系数 1） */
    private int videoCost(String aspectKey, String resKey) {
        BillingConfig rule = billingConfigMapper.selectById("video");
        double mul = rule == null || rule.getTokenMultiplier() == null ? 3 : rule.getTokenMultiplier().doubleValue();
        double t2c = rule == null || rule.getTokenToCredit() == null ? 0.001 : rule.getTokenToCredit().doubleValue();
        double aspectMul = rule == null ? 1 : jsonDouble(rule.getAspectMultipliers(), aspectKey, 1);
        double resMul = rule == null ? 1 : jsonDouble(rule.getResolutionMultipliers(), resKey, 1);
        int base = (int) Math.round(mul * t2c * 100000);
        return Math.max(1, (int) Math.round(base * aspectMul * resMul));
    }

    /** 重生成成本：image 节点 base x 比例 x 分辨率（默认 1/0.01） */
    private int imageRegenCost(String aspectKey, String resKey) {
        BillingConfig rule = billingConfigMapper.selectById("image");
        double mul = rule == null || rule.getTokenMultiplier() == null ? 1 : rule.getTokenMultiplier().doubleValue();
        double t2c = rule == null || rule.getTokenToCredit() == null ? 0.01 : rule.getTokenToCredit().doubleValue();
        double aspectMul = rule == null ? 1 : jsonDouble(rule.getAspectMultipliers(), aspectKey, 1);
        double resMul = rule == null ? 1 : jsonDouble(rule.getResolutionMultipliers(), resKey, 1);
        int base = (int) Math.round(mul * t2c * 100000);
        return Math.max(1, (int) Math.round(base * aspectMul * resMul));
    }

    private static double jsonDouble(String json, String key, double def) {
        if (json == null || json.isBlank()) {
            return def;
        }
        try {
            JsonNode node = new ObjectMapper().readTree(json);
            JsonNode v = node.get(key);
            if (v != null && v.isNumber()) {
                return v.asDouble();
            }
        } catch (Exception ignored) {
            // fallthrough
        }
        return def;
    }

    private static String videoGenSize(String resolution) {
        return switch (resolution == null ? "" : resolution) {
            case "480P" -> "540p";
            case "720P" -> "720p";
            case "1080P" -> "1080p";
            default -> "720p";
        };
    }

    /* ================= [v129] 视频模型族判定（口径与前端 ShotMakePanel 一致） =================
       参考生视频 r2v：1~9 张参考图，必须 ≥1 张（上游 input.media，type=reference_image）
       首帧图生视频 i2v：只认第 1 张首帧
       文生/视频编辑 t2v / video-edit：只吃文字，带参考图被拒 */

    /** 参考生视频（r2v）—— 可多图参考，本次改造的主模态 */
    private static boolean isR2vCode(String modelCode) {
        String c = modelCode == null ? "" : modelCode.toLowerCase();
        return c.contains("-r2v") || c.startsWith("r2v");
    }

    /** 首帧图生视频（i2v） */
    private static boolean isI2vCode(String modelCode) {
        String c = modelCode == null ? "" : modelCode.toLowerCase();
        return c.contains("-i2v") || c.startsWith("i2v");
    }

    /** 只吃文字、不接受参考图的视频模型 */
    private static boolean isTextOnlyVideoCode(String modelCode) {
        String c = modelCode == null ? "" : modelCode.toLowerCase();
        return c.contains("-t2v") || c.contains("video-edit");
    }

    /**
     * [v129] 提示词里的参考图指代口径转换（只作用于**发往上游的报文**）：
     * 项目内部（LLM 模板 / 前端 @ 插入弹窗 / 已落库的 prompt_video）统一用 `@ImageN`；
     * 而上游按模型格式指代：
     *  · 8api/happyhorse → `[Image N]`（r2v 参考图在 images 数组下标 N-1）
     *  · wan2.7 → `图N`（DashScope 中文指代，media 数组中 reference_image 下标 N-1）
     * 提交前做一次等值改写，既能被上游正确识别参考图位置，
     * 又不改动 DB 与前端（prompt_video 写回的值仍是 `@ImageN`，UI 的 @ 引用交互不受影响）。
     */
    private static String toUpstreamRefTags(String prompt) {
        return toUpstreamRefTags(prompt, null);
    }

    /** [v131] 按模型选择指代格式：wan2.7 用中文 `图N`，其余用 `[Image N]` */
    private static String toUpstreamRefTags(String prompt, String modelCode) {
        if (prompt == null || prompt.isEmpty() || !prompt.contains("@Image")) {
            return prompt;
        }
        boolean wan2 = modelCode != null && modelCode.toLowerCase().contains("wan2");
        return REF_TAG.matcher(prompt).replaceAll(wan2 ? "图$1" : "[Image $1]");
    }

    /** [v152] 参考生模式首尾帧自动标注行（索引为 -1 表示该槽位未选图）。
     *  形态与官方 demo 完全一致：「首帧为图片1，尾帧定格为图片2；」。
     *  序号严格等于下发 images[] 的下标 +1（下标由主路径/重制路径按「首帧最前、尾帧最后」回填）。
     *  注意：这行是**新增的中文说明**，故意不写成 @ImageN/图N 形式 ——
     *  用户提示词里的 @ImageN 由 {@link #toUpstreamRefTags} 按模型改写，两者互不干扰。 */
    private static String frameMarkLine(int firstIdx, int lastIdx) {
        if (firstIdx < 0 && lastIdx < 0) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        if (firstIdx >= 0) {
            sb.append("首帧为图片").append(firstIdx + 1);
        }
        if (lastIdx >= 0) {
            if (sb.length() > 0) {
                sb.append("，");
            }
            sb.append("尾帧定格为图片").append(lastIdx + 1);
        }
        sb.append("；");
        return sb.toString();
    }

    /**
     * [v219d] 从分镜的 generation_params 里取「上次使用的视频模型 code」。
     * 「重新制作」要靠它沿用原模型——否则会掉到 catalog 默认模型上，
     * 而 video 类型有多条 is_default=1，结果不确定（详见 regenerate 内的说明）。
     * 解析失败/无该字段一律返回空串，交由调用方回退默认。
     */
    private String lastVideoModelCode(String generationParams) {
        try {
            JsonNode gp = parse(generationParams);
            String mc = gp == null ? "" : gp.path("model").asText("");
            return mc == null ? "" : mc.trim();
        } catch (Exception e) {
            return "";
        }
    }

    /**
     * [v129] 把「默认视频模型」纠正到与参考图状态匹配的模型族（用于「重新制作」等没走前端选模型的路径）：
     *  · 有参考图 → 期望**能吃参考图**的模型（video_sub_type 含 image2video/reference2video，或 code 非 t2v）；
     *  · 无参考图 → 期望 t2v；当前是 r2v/i2v 时换 t2v（否则上游报 Field required: input.media）。
     * 找不到可换的模型或本就匹配则原样返回。演示渠道（无 key）不参与纠正，避免把真实模型换成占位视频。
     *  [v152] ⚠️ 判据由「code 后缀」升级为 **video_sub_type 优先 + code 兜底**：
     *   v141 起模态由后台配置（Seedance 的 code `doubao-seedance-2-0-mini-260615` **没有任何后缀**，
     *   靠 video_sub_type 配 `image2video,image2video_firstlast,reference2video`）→
     *   继续只看后缀会把它当「文生模型」而错误换掉（或反过来把无图提交留给它 → 上游报缺 media）。
     */
    private ModelCatalog alignVideoModelWithRefs(ModelCatalog current, boolean hasRef) {
        if (current == null) {
            return null;
        }
        if (videoAcceptsRefs(current) == hasRef) {
            return current;
        }
        List<ModelCatalog> all = catalogMapper.selectList(new LambdaQueryWrapper<ModelCatalog>()
                .eq(ModelCatalog::getModelType, "video")
                .eq(ModelCatalog::getStatus, "enabled"));
        if (all == null || all.isEmpty()) {
            return current;
        }
        List<ModelCatalog> others = new ArrayList<>();
        for (ModelCatalog m : all) {
            if (m.getId() != null && !m.getId().equals(current.getId())) {
                others.add(m);
            }
        }
        /* 打分选优（不引入 Comparator 依赖）：有图 → r2v(0) 优于 i2v(1)；无图 → t2v(0) */
        ModelCatalog best = null;
        int bestScore = Integer.MAX_VALUE;
        for (ModelCatalog m : others) {
            if (videoAcceptsRefs(m) != hasRef) {
                continue;
            }
            int score = hasRef ? (videoIsR2v(m) ? 0 : 1) : 0;
            if (score < bestScore) {
                bestScore = score;
                best = m;
            }
        }
        if (best != null) {
            log.info("[v129] 参考图状态与视频模型不匹配，自动改用「{}」（原「{}」，hasRef={}）",
                    best.getModelCode(), current.getModelCode(), hasRef);
            return best;
        }
        return current;
    }

    /** [v152] 模型能否吃参考图（video_sub_type 优先，code 后缀兜底） */
    private static boolean videoAcceptsRefs(ModelCatalog m) {
        if (m == null) {
            return false;
        }
        String vst = nz(m.getVideoSubType());
        if (!vst.isEmpty()) {
            return hasSubType(vst, "image2video") || hasSubType(vst, "reference2video")
                    || hasSubType(vst, "image2video_firstlast");
        }
        return !isTextOnlyVideoCode(m.getModelCode());
    }

    /** [v152] 模型是否参考生（r2v）模态（video_sub_type 优先，code 后缀兜底） */
    private static boolean videoIsR2v(ModelCatalog m) {
        if (m == null) {
            return false;
        }
        String vst = nz(m.getVideoSubType());
        if (!vst.isEmpty()) {
            return hasSubType(vst, "reference2video");
        }
        return isR2vCode(m.getModelCode());
    }

    /* ================= [v125] 上游 size 格式按模型分流 =================
       阿里/万相系（wan2.7-*、qwen-*、dashscope 等）上游要求 size = 「宽*高」（如 1920*1080）；
       传 "720p" 会被网关转阿里请求时直接拒掉：
         convert_to_ali_request_failed: invalid size: 720p, example: 1920*1080
       其余模型（happyhorse-* / vidu* / Kling / sora / seedance）线上已验证认 "720p"/"540p"/"1080p"，保持不变。 */

    /** 是否阿里/万相系视频模型（按 model_code 判定）
     *  [v131] wan2.x（wan2.7 等）走 DashScope 原生协议 → 不归入「宽*高」格式，size 沿用 "720p"/"1080p" */
    private static boolean isAliStyleVideoModel(String modelCode) {
        String c = modelCode == null ? "" : modelCode.toLowerCase();
        return (c.contains("wan") && !c.contains("wan2"))
                || c.contains("qwen") || c.contains("dashscope") || c.contains("ali");
    }

    /** 阿里系 size：按「比例 + 分辨率档」给上游认可的标准宽高；非标准比例退化为中心对称计算（保证宽高为偶数） */
    private static String aliVideoGenSize(String aspect, String resolution) {
        String a = aspect == null ? "" : aspect;
        String tier = switch (resolution == null ? "" : resolution) {
            case "480P" -> "480";
            case "1080P" -> "1080";
            default -> "720";
        };
        return switch (a + "@" + tier) {
            case "16:9@480" -> "832*480";
            case "16:9@720" -> "1280*720";
            case "16:9@1080" -> "1920*1080";
            case "9:16@480" -> "480*832";
            case "9:16@720" -> "720*1280";
            case "9:16@1080" -> "1080*1920";
            case "1:1@480" -> "624*624";
            case "1:1@720" -> "960*960";
            case "1:1@1080" -> "1440*1440";
            case "4:3@480" -> "640*480";
            case "4:3@720" -> "960*720";
            case "4:3@1080" -> "1440*1080";
            case "3:4@480" -> "480*640";
            case "3:4@720" -> "720*960";
            case "3:4@1080" -> "1080*1440";
            default -> {
                int h = Integer.parseInt(tier);
                double ratio = switch (a) {
                    case "16:9" -> 16.0 / 9;
                    case "4:3" -> 4.0 / 3;
                    case "3:4" -> 3.0 / 4;
                    case "1:1" -> 1;
                    default -> 9.0 / 16;
                };
                int w = Math.max(2, Math.round((float) (h * ratio / 2)) * 2);
                yield w + "*" + h;
            }
        };
    }

    /** 按模型决定 size：阿里/万相系发「宽*高」，其余沿用 "720p" 形式（[v125]） */
    private static String videoGenSize(String modelCode, String aspect, String resolution) {
        return isAliStyleVideoModel(modelCode) ? aliVideoGenSize(aspect, resolution) : videoGenSize(resolution);
    }

    private static int[] placeholderVideoSize(String aspect, String resolution) {
        int h = "480P".equals(resolution) ? 480 : 720;
        double r = switch (aspect) {
            case "16:9" -> 16.0 / 9;
            case "4:3" -> 4.0 / 3;
            case "3:4" -> 3.0 / 4;
            case "1:1" -> 1;
            default -> 9.0 / 16;
        };
        return new int[]{Math.round((float) (h * r / 2)) * 2, h};
    }

    /* ================= 镜头视频历史（v66-问题2） ================= */

    /** 视频任务终态（done/failed）时插入一条历史记录；从 generationParams 提取模型/宽高/分辨率/时长 */
    private void insertVideoHistory(Shot shot, JsonNode gp, String modelCode, String status,
                                    String finalUrl, String error, Date now) {
        try {
            ShotVideoHistory h = new ShotVideoHistory();
            h.setId(Secure.uuid());
            h.setShotId(shot.getId());
            h.setProjectId(shot.getProjectId());
            h.setUserId(shot.getUserId() == null ? "" : shot.getUserId());
            h.setVideoUrl(finalUrl == null ? "" : finalUrl);
            h.setVideoStatus(status);
            h.setModelCode(modelCode == null ? "" : modelCode);
            if (gp != null) {
                h.setAspectRatio(nz(gp.path("aspectRatio").asText("9:16")));
                h.setResolution(nz(gp.path("resolution").asText("720P")));
                JsonNode pn = gp.get("parameters");
                if (pn != null) {
                    double dur = pn.path("duration").asDouble(0);
                    h.setDurationSec(BigDecimal.valueOf(dur));
                }
                /* [v66-问题2] 优先记录本次实际发送的提示词（组装后），回退 prompt_video 原文 */
                String sentPrompt = gp.path("prompt").asText("");
                h.setPrompt(sentPrompt.isBlank() ? shot.getPromptVideo() : sentPrompt);
            } else {
                h.setPrompt(shot.getPromptVideo());
            }
            h.setError(error);
            h.setCreatedAt(now == null ? new Date() : now);
            /* [v114] done 且视频 URL 非空 → ffmpeg 抽首帧存 coverUrl（历史列表缩略图优先用它，不再显示角色主造型） */
            if ("done".equals(status) && finalUrl != null && !finalUrl.isBlank()) {
                String cover = extractVideoCover(finalUrl, shot.getId());
                if (cover != null && !cover.isBlank()) {
                    h.setCoverUrl(cover);
                }
            }
            shotVideoHistoryMapper.insert(h);
            log.info("[v66] 镜头历史已记录 shot={} status={} url={} cover={}", shot.getId(), status, finalUrl, h.getCoverUrl());
        } catch (Exception e) {
            // 历史记录失败不影响视频任务主流程
            log.warn("[v66] 写入镜头历史失败 shot={}: {}", shot.getId(), e.getMessage());
        }
    }

    /**
     * [v114] ffmpeg 抽取视频首帧存本地 Storage，返回公开 URL；任何失败返回 null（不影响历史主流程）。
     * 链路：下载视频到临时文件 → ffmpeg -i in -vframes 1 -update 1 out.jpg → storage.put("videos/covers/{id}.jpg")
     * [v114b] 两处健壮性修正：
     *  - ffmpeg 单帧输出显式加 `-update 1`（新版 ffmpeg 8.x 无 update 会把 `xxx.mp4.jpg` 当序列模式，报
     *    "does not contain an image sequence pattern" 但 exit=0 且不产文件 → 封面静默缺失）；
     *  - 本地 /files/ URL 直接读磁盘文件（不走 HTTP 自环，避免沙箱/代理/端口自环问题），公网 URL 才走 HTTP 下载；
     *  - 各阶段失败打明确 warn 日志（不再静默 return null，便于定位）。
     */
    private String extractVideoCover(String videoUrl, String shotId) {
        Path tmp = null;
        try {
            if (videoUrl == null || videoUrl.isBlank() || !videoUrl.startsWith("http")) {
                log.warn("[v114] 封面抽取跳过（非 http URL）shot={} url={}", shotId, videoUrl);
                return null;
            }
            byte[] videoData;
            /* 1a. 本地 /files/ URL → 直接读磁盘文件（上传目录固定 ./uploads） */
            int fidx = videoUrl.indexOf("/files/");
            if (fidx >= 0) {
                String rel = videoUrl.substring(fidx + "/files/".length());
                Path local = Path.of("uploads").resolve(rel).normalize();
                if (!Files.isRegularFile(local)) {
                    log.warn("[v114] 封面抽取本地文件不存在 shot={} path={}", shotId, local);
                    return null;
                }
                videoData = Files.readAllBytes(local);
            } else {
                /* 1b. 公网 URL → HTTP 下载 */
                java.net.http.HttpClient http = java.net.http.HttpClient.newBuilder()
                        .connectTimeout(java.time.Duration.ofSeconds(10)).build();
                java.net.http.HttpRequest req = java.net.http.HttpRequest.newBuilder(URI.create(videoUrl))
                        .timeout(java.time.Duration.ofSeconds(300)).GET().build();
                java.net.http.HttpResponse<byte[]> res = http.send(req, java.net.http.HttpResponse.BodyHandlers.ofByteArray());
                if (res.statusCode() < 200 || res.statusCode() >= 300) {
                    log.warn("[v114] 封面抽取下载失败 status={} shot={}", res.statusCode(), shotId);
                    return null;
                }
                videoData = res.body();
            }
            tmp = Files.createTempFile("vcover_" + shotId.hashCode() + "_", ".mp4");
            Files.write(tmp, videoData);
            /* 2. ffmpeg 抽首帧（-update 1 强制单帧输出，兼容 ffmpeg 8.x 序列模式判定；
               stdin 用 PIPE 并立即关闭、stdout/stderr 合并后由后台线程读空：
               Java ProcessBuilder 默认 PIPE 无人读写时，ffmpeg 日志填满 64KB 缓冲会阻塞
               永不退出 → 超时 → 封面静默缺失。
               不用 DISCARD（抛 Redirect invalid for reading: WRITE），不用 INHERIT
               （后端 stdout 可能被管道/沙箱占用导致不确定行为）。 */
            Path jpg = tmp.resolveSibling(tmp.getFileName() + ".jpg");
            ProcessBuilder pb = new ProcessBuilder(ffmpegBin, "-nostdin", "-y", "-i", tmp.toString(),
                    "-vframes", "1", "-q:v", "3", "-update", "1", jpg.toString());
            pb.redirectErrorStream(true);   // stderr 并入 stdout，只读一个流
            Process p = pb.start();
            /* 立即关闭 stdin（ffmpeg 无需输入），并后台读空输出流防缓冲阻塞 */
            try { p.getOutputStream().close(); } catch (IOException ignored) { }
            Thread drain = new Thread(() -> {
                try (var in = p.getInputStream()) {
                    byte[] buf = new byte[4096];
                    while (in.read(buf) != -1) { /* discard */ }
                } catch (IOException ignored) { }
            }, "ffmpeg-drain");
            drain.setDaemon(true);
            drain.start();
            boolean done = p.waitFor(20, java.util.concurrent.TimeUnit.SECONDS);
            if (!done) {
                p.destroyForcibly();
                log.warn("[v114] 封面抽取 ffmpeg 超时 shot={}", shotId);
                return null;
            }
            if (p.exitValue() != 0 || !Files.exists(jpg) || Files.size(jpg) == 0) {
                log.warn("[v114] 封面抽取 ffmpeg 失败 exit={} jpgExists={} shot={}", p.exitValue(), Files.exists(jpg), shotId);
                return null;
            }
            /* 3. 存本地 Storage：videos/covers/{shotId}_{ts}.jpg */
            String path = "videos/covers/" + shotId + "_" + System.currentTimeMillis() + ".jpg";
            String url = storage.put(path, Files.readAllBytes(jpg), "image/jpeg");
            Files.deleteIfExists(jpg);
            log.info("[v114] 封面抽取成功 shot={} cover={}", shotId, url);
            return url;
        } catch (Exception e) {
            log.warn("[v114] 视频首帧抽取失败 shot={} url={}: {}", shotId, videoUrl, e.toString());
            return null;
        } finally {
            if (tmp != null) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (IOException ignored) {
                }
            }
        }
    }

    /** 查询某分镜的历史生成记录（倒序，最新在前）；无记录返回空列表
     *  [v66-问题2] 带归属校验：必须持有该分镜所属项目 */
    public List<Dtos.VideoHistoryItem> videoHistory(LoginUser user, String shotId) {
        if (shotId == null || shotId.isBlank()) {
            return new ArrayList<>();
        }
        Shot shot = shotMapper.selectById(shotId);
        if (shot == null) {
            throw ApiException.notFound("分镜不存在");
        }
        projectService.requireOwned(shot.getProjectId(), user);
        return toVideoHistoryItems(shotVideoHistoryMapper.selectList(new LambdaQueryWrapper<ShotVideoHistory>()
                .eq(ShotVideoHistory::getShotId, shotId)
                .orderByDesc(ShotVideoHistory::getCreatedAt)));
    }

    /** 查询某项目的镜头历史（倒序，最新在前）；无记录返回空列表
     *  [v66-问题2] 带归属校验：必须持有该项目 */
    public List<Dtos.VideoHistoryItem> videoHistoryByProject(LoginUser user, String projectId) {
        if (projectId == null || projectId.isBlank()) {
            return new ArrayList<>();
        }
        projectService.requireOwned(projectId, user);
        return toVideoHistoryItems(shotVideoHistoryMapper.selectList(new LambdaQueryWrapper<ShotVideoHistory>()
                .eq(ShotVideoHistory::getProjectId, projectId)
                .orderByDesc(ShotVideoHistory::getCreatedAt)));
    }

    /* ================= 镜头视频审核（v81 / v114） ================= */

    /** 审核某条镜头视频历史（candidate / approved / rejected）：
     *  - candidate：设为候选（不改变主视频）
     *  - approved：定稿，回写 shots.video_url，其余同镜头历史置 candidate
     *  - rejected：[v114] **直接删除**该历史记录 + 删除视频文件与封面（不再保留 rejected 记录）；
     *    若被拒版本恰是当前主视频，同步清空分镜主视频（避免引用已删除文件） */
    public Dtos.VideoHistoryItem reviewVideoHistory(LoginUser user, String historyId, String status) {
        String st = status == null ? "" : status.trim();
        if (!"candidate".equals(st) && !"approved".equals(st) && !"rejected".equals(st)) {
            throw ApiException.badRequest("审核状态只能是 candidate / approved / rejected");
        }
        ShotVideoHistory h = shotVideoHistoryMapper.selectById(historyId);
        if (h == null) {
            throw ApiException.notFound("视频历史记录不存在");
        }
        Shot shot = shotMapper.selectById(h.getShotId());
        if (shot == null) {
            throw ApiException.notFound("分镜不存在");
        }
        projectService.requireOwned(shot.getProjectId(), user);

        if ("rejected".equals(st)) {
            /* [v114] 拒绝 = 物理删除：历史记录 + 视频文件 + 首帧封面。
               被拒版本是当前主视频时，分镜主视频一并清空（否则指向已删除文件）。 */
            String videoUrl = h.getVideoUrl();
            String coverUrl = h.getCoverUrl();
            boolean isCurrentMain = shot.getVideoUrl() != null && shot.getVideoUrl().equals(videoUrl);
            shotVideoHistoryMapper.deleteById(historyId);
            if (videoUrl != null && !videoUrl.isBlank()) {
                storage.delete(videoUrl);
            }
            if (coverUrl != null && !coverUrl.isBlank()) {
                storage.delete(coverUrl);
            }
            if (isCurrentMain) {
                shotMapper.update(null, new LambdaUpdateWrapper<Shot>()
                        .eq(Shot::getId, h.getShotId())
                        .set(Shot::getVideoUrl, "")
                        .set(Shot::getVideoStatus, "pending"));
            }
            log.info("[v114] 视频历史已删除 historyId={} shot={} video={} cover={} wasMain={}",
                    historyId, h.getShotId(), videoUrl, coverUrl, isCurrentMain);
            return toVideoHistoryItem(h);
        }

        shotVideoHistoryMapper.update(null, new LambdaUpdateWrapper<ShotVideoHistory>()
                .eq(ShotVideoHistory::getId, historyId)
                .set(ShotVideoHistory::getReviewStatus, st));
        if ("approved".equals(st)) {
            /* 批准当前视频 -> 该镜头其余历史置候选（只有一条是定稿） */
            shotVideoHistoryMapper.update(null, new LambdaUpdateWrapper<ShotVideoHistory>()
                    .eq(ShotVideoHistory::getShotId, h.getShotId())
                    .ne(ShotVideoHistory::getId, historyId)
                    .set(ShotVideoHistory::getReviewStatus, "candidate"));
            /* 定稿回写分镜主视频 */
            shotMapper.update(null, new LambdaUpdateWrapper<Shot>()
                    .eq(Shot::getId, h.getShotId())
                    .set(Shot::getVideoUrl, h.getVideoUrl() == null ? "" : h.getVideoUrl())
                    .set(Shot::getVideoStatus, "done"));
        }
        h.setReviewStatus(st);
        log.info("[v81] 视频历史审核 historyId={} status={} shot={}", historyId, st, h.getShotId());
        return toVideoHistoryItem(h);
    }

    private Dtos.VideoHistoryItem toVideoHistoryItem(ShotVideoHistory h) {
        return new Dtos.VideoHistoryItem(h.getId(), h.getShotId(), h.getProjectId(), h.getUserId(),
                h.getVideoUrl(), h.getCoverUrl() == null ? "" : h.getCoverUrl(), h.getVideoStatus(), h.getModelCode(), h.getAspectRatio(),
                h.getResolution(), h.getDurationSec(), h.getPrompt(), h.getError(), h.getCreatedAt(),
                h.getReviewStatus() == null ? "" : h.getReviewStatus());
    }

    private List<Dtos.VideoHistoryItem> toVideoHistoryItems(List<ShotVideoHistory> rows) {
        List<Dtos.VideoHistoryItem> out = new ArrayList<>();
        if (rows == null) {
            return out;
        }
        for (ShotVideoHistory h : rows) {
            out.add(new Dtos.VideoHistoryItem(h.getId(), h.getShotId(), h.getProjectId(), h.getUserId(),
                    h.getVideoUrl(), h.getCoverUrl() == null ? "" : h.getCoverUrl(), h.getVideoStatus(), h.getModelCode(), h.getAspectRatio(),
                    h.getResolution(), h.getDurationSec(), h.getPrompt(), h.getError(), h.getCreatedAt(),
                    h.getReviewStatus() == null ? "" : h.getReviewStatus()));
        }
        return out;
    }

    /**
     * 生成参数快照（写回 shots.generation_params）。
     *
     * <p>[v288] 🔴 这个方法是**整体覆盖**语义：每提交一次视频生成，库里旧快照就被这一份全新 JSON 取代，
     * 本次没有显式写入的键全部消失。复刻流程的三个键（{@code depthVideoUrl} 深度动捕产物 /
     * {@code audioSourceUrl} 原声来源 / {@code keepAudio} 保留音乐开关）**是由落库那一步（commitDance）
     * 写进来的、本次提交根本不会重算**，于是「做完一次再点一次提交」就把它们抹掉：
     * <ul>
     *   <li>{@code depthVideoUrl} 没了 → {@link #submitRefVideoUrls} 回落成用户上传的**原始视频**
     *       → 上游看到真人原片，直接 {@code InputVideoSensitiveContentDetected}（用户报的「报真人的错」）；</li>
     *   <li>{@code keepAudio} 没了 → 保留音乐静默失效；{@code audioSourceUrl} 没了 → 连回退抽音轨的源都没了。</li>
     * </ul>
     * 所以复刻场景必须先把这三个键从旧快照**搬过来**，再覆盖本次字段。
     *
     * <p>[v288] 另一处：{@code mode} 原来恒写 {@code videoMode}（= 按图判出来的 reference2video），
     * 复刻分镜的 {@code mode} 因此被改写成 {@code reference2video} —— 而「重新制作」与前端面板
     * 都是靠 {@code generation_params.mode == "video_replica"} 认身份的，一改就再也认不出来。
     * 现在复刻场景传 {@code video_replica} 进来（见调用点），保持身份不变。
     *
     * @param prev 分镜**当前**的 generation_params（提交前读出来的那份）；可为 null
     */
    private String generationParamsJson(String aspectKey, String resKey, String modelCode, String mode, Object params, String prompt,
                                        int voiceCount, String refAudioUrl, String replicaMode, JsonNode prev) {
        return buildGenerationParamsJson(om, aspectKey, resKey, modelCode, mode, params, prompt,
                voiceCount, refAudioUrl, replicaMode, prev);
    }

    /**
     * [v288] {@link #generationParamsJson} 的**静态纯实现**（只为可验证而抽，逻辑完全一致）。
     *
     * <p>为什么值得抽：这段逻辑决定「第二次提交时库里还剩不剩 depthVideoUrl」，
     * 而线上验证它得真跑一次付费生成（视频 300 积分/次）。抽成静态函数后可以用探针
     * 直接喂两份 JSON 比对输出，**零成本**且能断言到具体键值。
     */
    static String buildGenerationParamsJson(ObjectMapper om, String aspectKey, String resKey, String modelCode,
                                            String mode, Object params, String prompt, int voiceCount,
                                            String refAudioUrl, String replicaMode, JsonNode prev) {
        ObjectNode n = om.createObjectNode();
        n.put("aspectRatio", aspectKey);
        n.put("resolution", resKey);
        n.put("model", modelCode);
        n.put("mode", mode);
        /* [v288] 复刻三件套：**无条件搬运**（不是「只在本次仍是复刻时搬」）。
           为什么不加 mode 判据：丢失是**不可逆**的 —— 深度动捕产物要用户重新上传原视频、
           在浏览器里现算一遍才有，一次误切模式就永久没了；而保留是无害的 ——
           这三个键的唯一消费者 {@link #submitRefVideoUrls} 第一行就是
           `if (!isReplica || gp == null) return refVideoUrls;`，非复刻路径**读都不会读**。
           （实测口径：用户切到参考生再切回复刻，深度图仍在。） */
        if (prev != null && prev.isObject()) {
            for (String carry : REPLICA_CARRY_KEYS) {
                JsonNode v = prev.get(carry);
                if (v != null && !v.isNull()) {
                    n.set(carry, v);
                }
            }
        }
        /* [v268] 本次分离出来的音轨（成片生成完成后据此回合成）。空 = 源视频没音轨 / 开关没开。 */
        if (refAudioUrl != null && !refAudioUrl.isBlank()) {
            n.put("refAudioUrl", refAudioUrl);
        }
        /* [v268] 复刻档位留在快照里，便于回溯「这条片子当时用的标准还是增强」 */
        if (replicaMode != null && !replicaMode.isBlank()) {
            n.put("replicaMode", replicaMode);
        }
        /* [v218] 本次实际下发的音色参考段数（0 = 未用音色）。前端/历史回溯据此判断
           「这条视频有没有锁音色」，不必再解析上游报文。 */
        if (voiceCount > 0) {
            n.put("voiceRefs", voiceCount);
        }
        /* [v66-问题2] 记录本次实际发送给上游的提示词（历史表回溯用；短句场景是组装后，非 prompt_video 原文） */
        n.put("prompt", prompt == null ? "" : prompt);
        if (params instanceof Map<?, ?> m) {
            ObjectNode pn = n.putObject("parameters");
            for (Map.Entry<?, ?> e : m.entrySet()) {
                if (e.getValue() instanceof Number num) {
                    pn.put(String.valueOf(e.getKey()), num.doubleValue());
                } else if (e.getValue() instanceof Boolean b) {
                    pn.put(String.valueOf(e.getKey()), b);
                } else {
                    pn.put(String.valueOf(e.getKey()), String.valueOf(e.getValue()));
                }
            }
        }
        return n.toString();
    }

    private JsonNode parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return om.readTree(raw);
        } catch (Exception e) {
            return null;
        }
    }

    /** 视频转存本地 Storage：下载 mp4 -> videos/{shotId}_{taskId前12}.mp4；失败回退原 URL */
    /**
     * [v268] 保留音乐：把提交前分离出来的音轨合成回成片。
     *
     * <p>三条容错口径（都不能让「回合成」这件事把成片搞丢）：
     * <ol>
     *   <li>gp 里没有 {@code refAudioUrl} → 说明没开「保留音乐」或源视频本身没音轨 → 原样返回；</li>
     *   <li>合成失败 → 原样返回**无声成片**，只记 warn。用户宁可要一条没声音的片子，
     *       也不能因为这一步挂了而看不到片；</li>
     *   <li>返回的 URL 才是最终落库 URL —— 调用方必须用返回值覆盖 {@code finalUrl}。</li>
     * </ol>
     */
    private String restoreReplicaAudio(JsonNode gp, String videoUrl, String shotId) {
        if (gp == null || videoUrl == null || videoUrl.isBlank()) {
            return videoUrl;
        }
        String audio = gp.path("refAudioUrl").asText("");
        if (audio.isBlank()) {
            return videoUrl;
        }
        try {
            String muxed = replicaMedia.muxAudioBack(videoUrl, audio);
            if (muxed != null && !muxed.equals(videoUrl)) {
                log.info("[v268] 保留音乐：成片已回合成音轨 shot={} audio={} → {}", shotId, audio, muxed);
                return muxed;
            }
            log.info("[v268] 保留音乐：回合成未产出新文件，沿用无声成片 shot={}", shotId);
            return videoUrl;
        } catch (Exception e) {
            log.warn("[v268] 音轨回合成异常，保留无声成片 shot={}: {}", shotId, e.toString());
            return videoUrl;
        }
    }

    private String persistVideoLocal(String shotId, String taskId, String sourceUrl) {
        try {
            if (sourceUrl == null || !sourceUrl.startsWith("http")) {
                return sourceUrl;
            }
            if (sourceUrl.contains("/files/")) {
                return sourceUrl;
            }
            byte[] data = download(sourceUrl);
            if (data == null || data.length == 0) {
                return sourceUrl;
            }
            if (data.length > MAX_VIDEO_BYTES) {
                return sourceUrl;
            }
            String clean = taskId.replaceAll("[^a-zA-Z0-9]", "");
            clean = clean.length() > 12 ? clean.substring(0, 12) : clean;
            /* [v147] 文件名追加短随机后缀：taskId 为空/重复/同前缀时仍可能撞名，
               LocalStorage.put 是覆盖写 → 同分镜多条历史 URL 相同 → 前端历史切换「换不动」。
               加随机后缀保证每次落库 URL 唯一（taskId 为空时也唯一）。 */
            String rnd = java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 6);
            String path = "videos/" + shotId + "_" + clean + "_" + rnd + ".mp4";
            return storage.put(path, data, "video/mp4");
        } catch (Exception e) {
            return sourceUrl;
        }
    }

    private byte[] download(String url) {
        try {
            HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(600))
                    .GET().build();
            HttpResponse<byte[]> res = http.send(req, HttpResponse.BodyHandlers.ofByteArray());
            if (res.statusCode() < 200 || res.statusCode() >= 300) {
                throw new IllegalStateException("HTTP " + res.statusCode());
            }
            return res.body();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private void writePollLog(String userId, ModelProvider prov, String modelCode, String upstream,
                              String taskId, ModelGatewayService.VideoPollResult pr, Date now) {
        try {
            ThirdPartyCallLog l = new ThirdPartyCallLog();
            l.setId(Secure.uuid());
            l.setUserId(userId);
            l.setNodeName("视频轮询");
            l.setProviderName(prov.getName() == null ? "" : prov.getName());
            l.setModelCode(modelCode);
            l.setUpstreamModel(upstream);
            l.setEndpoint(pr.endpoint());
            l.setMethod("GET");
            l.setRequestParams("{\"task_id\":\"" + taskId + "\"}");
            l.setStatusCode(pr.statusCode());
            l.setResponseBody(pr.responseBody());
            l.setError("failed".equals(pr.status()) ? (pr.reason() == null ? "视频生成失败" : pr.reason()) : "");
            l.setTaskId(taskId);
            l.setDurationMs(pr.latencyMs());
            l.setCreatedAt(now);
            thirdPartyLogMapper.insert(l);
        } catch (Exception ignored) {
            // 日志失败不影响主流程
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

    /**
     * [v64-问题1] 视频提示词增强组装：
     * 单用 prompt_video 原文（常为一句"沈浩手持文件…"）发给视频模型效果差。
     * 这里把镜头已有的多维度字段（景别/运镜/画面/动作/对白）结构化拼装：
     * - prompt_video 保留为画面主体（用户手写意图优先）
     * - visual_description 与 prompt_video 不同则补充（去重，避免"山雨欲来：全景…"重复两遍）
     * - motion_description / camera_movement 补充运镜动态
     * - character_action 补充角色动作
     * - dialogue 作为对白（图生视频时尤其中用：告诉模型说话内容）
     * 中文自然语言拼接，总长 ≤ 约 280 字，避免超长/重复。
     */
    private static String buildVideoPrompt(Shot shot) {
        String base = pick(shot.getPromptVideo(), shot.getVisualDescription(), shot.getTitle(), "");
        /* [v65-问题1优化] 若 prompt_video 已是 LLM 扩写后的专业提示词（长度≥40 且非纯单句），
           说明已含光影/运镜/动作/对白等完整信息，直接原样发送，避免再拼接造成冗余重复 */
        if (base.trim().length() >= 40) {
            return slice(base.trim(), 280);
        }
        StringBuilder sb = new StringBuilder();
        String visual = nz(shot.getVisualDescription());
        String motion = nz(shot.getMotionDescription());
        String camDesc = nz(shot.getCameraMovementDescription());
        String action = nz(shot.getCharacterAction());
        String dialogue = nz(shot.getDialogue());
        String shotSize = nz(shot.getShotSize());
        String camMove = nz(shot.getCameraMovement());

        /* 主体：prompt_video（用户意图） */
        if (!base.isBlank()) {
            sb.append(base.trim());
        }

        /* 运镜：camera_movement（如"推镜头"）+ motion_description（如"镜头推向文件特写"）
           去重：motion_description 若已被 prompt_video 涵盖则不重复拼 */
        String camPart = camMove.isBlank() ? "" : camMove.trim();
        String motionPart = motion.isBlank() ? "" : motion.trim();
        if (!motionPart.isBlank() && !base.contains(motionPart)) {
            appendSeg(sb, "运镜", motionPart);
        } else if (!camPart.isBlank() && !base.contains(camPart)) {
            appendSeg(sb, "运镜", camPart);
        }

        /* 画面补充：visual_description 与主体不同才拼 */
        if (!visual.isBlank() && !base.contains(visual.trim())) {
            appendSeg(sb, "画面", visual.trim());
        }

        /* 角色动作 */
        if (!action.isBlank() && !sb.toString().contains(action.trim())) {
            appendSeg(sb, "动作", action.trim());
        }

        /* 对白（视频生成常需要角色开口的画面，带上对白让模型生成口型/说话动作） */
        if (!dialogue.isBlank() && !sb.toString().contains(dialogue.trim())) {
            appendSeg(sb, "对白", dialogue.trim());
        }

        /* 景别兜底：前面都没有景别信息时补上（如"全景"） */
        if (!shotSize.isBlank() && !sb.toString().contains(shotSize.trim())) {
            appendSeg(sb, "景别", shotSize.trim());
        }

        String out = sb.toString().trim();
        return out.isBlank() ? shot.getTitle() == null ? "" : shot.getTitle() : slice(out, 280);
    }

    /** 追加 "xx：内容" 段落；内容为空或已在整体中出现过则跳过 */
    private static void appendSeg(StringBuilder sb, String label, String content) {
        String c = content == null ? "" : content.trim();
        if (c.isEmpty() || sb.indexOf(c) >= 0) {
            return;
        }
        if (sb.length() > 0 && sb.charAt(sb.length() - 1) != '，' && sb.charAt(sb.length() - 1) != '。') {
            sb.append("，");
        }
        sb.append(label).append("：").append(c);
    }

    private static String pick(String first, String second, String def) {
        if (first != null && !first.isBlank()) {
            return first;
        }
        if (second != null && !second.isBlank()) {
            return second;
        }
        return def;
    }

    private static String pick(String a, String b, String c, String def) {
        if (a != null && !a.isBlank()) {
            return a;
        }
        if (b != null && !b.isBlank()) {
            return b;
        }
        if (c != null && !c.isBlank()) {
            return c;
        }
        return def;
    }

    private static double pos(Double v, double def) {
        return v != null && v > 0 ? v : def;
    }

    private static String slice(String s, int max) {
        if (s == null) {
            return "";
        }
        int[] cps = s.codePoints().limit(max).toArray();
        return new String(cps, 0, cps.length);
    }

    private static String nz(String v) {
        return v == null ? "" : v;
    }

    private static String nz(String v, String def) {
        return v == null || v.isBlank() ? def : v;
    }

    /** [v151] 判断「逗号分隔的多值 video_sub_type」是否包含某个子类型。
     *  model_catalog.video_sub_type 由单值改多值（如 `image2video,reference2video`），
     *  取值一律走此方法（拆逗号 + trim + 忽略大小写），单值老数据天然兼容。 */
    public static boolean hasSubType(String videoSubType, String want) {
        if (videoSubType == null || videoSubType.isBlank() || want == null || want.isBlank()) {
            return false;
        }
        for (String p : videoSubType.split(",")) {
            if (want.equalsIgnoreCase(p.trim())) {
                return true;
            }
        }
        return false;
    }
}
