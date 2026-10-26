package com.yingju.service.workflow;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.yingju.dto.Dtos;
import com.yingju.entity.Episode;
import com.yingju.entity.Project;
import com.yingju.entity.Scene;
import com.yingju.entity.Script;
import com.yingju.entity.ScriptTask;
import com.yingju.entity.ScriptWorkflowStage;
import com.yingju.entity.User;
import com.yingju.mapper.EpisodeMapper;
import com.yingju.mapper.ProjectMapper;
import com.yingju.mapper.SceneMapper;
import com.yingju.mapper.ScriptLockMapper;
import com.yingju.mapper.ScriptMapper;
import com.yingju.mapper.ScriptTaskMapper;
import com.yingju.mapper.UserMapper;
import com.yingju.security.LoginUser;
import com.yingju.service.AssetService;
import com.yingju.service.ProjectService;
import com.yingju.service.workflow.WorkflowModels.BeatEpisode;
import com.yingju.service.workflow.WorkflowModels.BeatSheet;
import com.yingju.service.workflow.WorkflowModels.Brainstorm;
import com.yingju.service.workflow.WorkflowModels.CastSheet;
import com.yingju.service.workflow.WorkflowModels.WEp;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * [v184-剧本五阶段工作流] 编排器：把「{@link ScriptWorkflowService} 的单阶段能力」串成一条可跑的流水线。
 *
 * <p>职责边界：
 * <ul>
 *   <li><b>异步受理</b>（{@link #submitAsync}）：抢单飞闸门 → 预扣积分 → 建任务/子任务 → 起 daemon 线程
 *       立即返回，前端轮询任务中心看进度；</li>
 *   <li><b>后台执行</b>（{@link #runAsync}）：按 {@code script_workflow_stages} 顺序跑五阶段，
 *       每阶段写子任务进度，最后结算积分、释放闸门。</li>
 * </ul>
 *
 * <p>🔴 为什么必须异步：五阶段串行是 **23+ 次 LLM 调用**（Step3/Step4 各按集循环）。
 * 实测模型约 137 tokens/秒，10 集的 Step3+Step4 就要 ≈6 分钟，同步等 HTTP 必然超时
 * （v182 已踩过：205 秒响应被截断 → 任务永久 running）。
 *
 * <p>🔴 回退入口（三选一，运维随时可用）：
 * <ol>
 *   <li><b>配置回退</b>：把 {@code script_workflow_stages} 全部 enabled 置 0（或清空表）
 *       → {@code effectiveStages()} 返回空 → 自动走旧的「单次调用生成剧本」，零代码改动；</li>
 *   <li><b>代码回退</b>：源码备份在 {@code .backup/v184-workflow-baseline-20261015-1601/}；
 *       DB 基线在其中的 {@code db-baseline.sql}；</li>
 *   <li>单步回退：后台关掉某一步（如关 Step4 精修）即跳过该步，其余步骤照跑。</li>
 * </ol>
 */
@Service
public class ScriptGenOrchestrator {

    private static final Logger log = LoggerFactory.getLogger(ScriptGenOrchestrator.class);

    /** 单集/单阶段的 LLM 调用超时上限（毫秒）：Step3/Step4 按集跑，单次给 8 分钟足够 */
    private static final long STAGE_TIMEOUT_MS = 8 * 60 * 1000L;

    /**
     * [v184-性能] Step3/Step4 的**按集并发度**（默认 10 = 10 集一次全并发）。
     *
     * <p>实测数据（「测试项目123」10 集，deepseek-v4.1-flash，同一台机器）：
     * <table border="1">
     *   <tr><th>方案</th><th>总耗时</th><th>提速</th><th>429 限流</th></tr>
     *   <tr><td>串行（改造前）</td><td>2244s = 37.4 分钟</td><td>1×</td><td>—</td></tr>
     *   <tr><td>4 并发</td><td>753s = 12.6 分钟</td><td>3.0×</td><td>0</td></tr>
     *   <tr><td><b>10 并发（当前默认）</b></td><td><b>343s = 5.7 分钟</b></td><td><b>6.6×</b></td><td><b>0</b></td></tr>
     * </table>
     *
     * <p>为什么敢开 10：并发出网的实际闸门是 {@code KeyGate}（同 key 并发上限
     * {@code provider.key.concurrency}，默认 <b>10</b>、最小间隔默认 0），
     * 10 并发正好吃满它的许可、又不超过 —— 实测 24 次调用（10 初稿 + 10 精修 + 其他）
     * 零 429、零换渠道重试。超过 10 会被 KeyGate 排队（不会报错，但也白占线程）。
     *
     * <p>⚠️ 若上游换了更严的限流策略，把默认值调回 4 即可 —— 无需改代码：
     * 环境变量 {@code SCRIPT_EPISODE_CONCURRENCY} 或 JVM 参数
     * {@code -Dyingju.script.episode-concurrency} 都能覆盖（见 {@link #resolveConcurrency}）。
     */
    private static final int EPISODE_CONCURRENCY = resolveConcurrency();

    /**
     * [v194] 单集（Step3 初稿 / Step4 精修）**解析失败后的自动重试次数**，默认 1 次（= 最多跑 2 遍）。
     *
     * <p>🔴 为什么必须自动重试（用户报障 2026-10-16 17:59:57 的根因）：
     * 上游把输出预算大量分给思维链（该次实测 {@code reasoning_tokens=8779} /
     * {@code completion_tokens=11528}），正文 JSON 写到最后一个字段就断了、缺 2 层闭合括号
     * → {@code parseEpisodeJson} 返回空 → 抛「Step4 第 20/20 集精修无法解析」。
     *
     * <p>这类截断是**偶发**的（同样 prompt 重跑基本就过），但旧实现是「一集失败 = 整单失败」
     * —— 20 集里第 20 集挂掉，用户就要把 20 集全部重跑，**已成功的 19 集白花一次钱**。
     * 补一层自动重试后，用户在绝大多数情况下根本不会看到这个失败。
     *
     * <p>为什么默认只 1 次：重试必然要重新出网、重新烧 token，而截断属于低概率事件；
     * 连跑两遍都截断说明 prompt 或模型输出上限真有问题，再重试只是白烧钱 —— 那种情况该让
     * 用户看到失败并去调 prompt（见后台「剧本生成流程」页），而不是让系统无限重试。
     * 可用环境变量 {@code SCRIPT_EPISODE_RETRY} 或 JVM 参数
     * {@code -Dyingju.script.episode-retry} 覆盖（0 = 关闭自动重试）。
     */
    private static final int EPISODE_RETRY = resolveEpisodeRetry();

    /**
     * 解析自动重试次数，优先级：环境变量 {@code SCRIPT_EPISODE_RETRY}
     * &gt; JVM 参数 {@code -Dyingju.script.episode-retry} &gt; 默认 {@code 1}。
     *
     * <p>夹到 0..3：0 = 关闭（回到改造前行为）；上限 3 是因为每次重试都要重烧一遍该集的 token，
     * 再多就属于「烧钱掩盖问题」而不是「容错」了。
     */
    private static int resolveEpisodeRetry() {
        String raw = System.getenv("SCRIPT_EPISODE_RETRY");
        if (raw == null || raw.isBlank()) {
            raw = System.getProperty("yingju.script.episode-retry");
        }
        if (raw != null && !raw.isBlank()) {
            try {
                int v = Integer.parseInt(raw.trim());
                return Math.max(0, Math.min(3, v));
            } catch (NumberFormatException ignore) {
                log.warn("[v194] 自动重试次数配置无法解析，回退默认 1：{}", raw);
            }
        }
        return 1;
    }

    /**
     * 解析按集并发度，优先级：环境变量 {@code SCRIPT_EPISODE_CONCURRENCY}
     * &gt; JVM 参数 {@code -Dyingju.script.episode-concurrency} &gt; 默认 {@code 10}。
     *
     * <p>为什么做成可配置：并发度的上限由**上游限流**决定，而不是我们能拍脑袋定。
     * 做成可配置后可以用同一份 jar 实测 4/8/10 各档，看哪一档开始限流
     * （每轮实测约 6~13 分钟 + 300~400 积分）—— 本次就是靠它测出 10 并发零 429 的。
     */
    private static int resolveConcurrency() {
        String raw = System.getenv("SCRIPT_EPISODE_CONCURRENCY");
        if (raw == null || raw.isBlank()) {
            raw = System.getProperty("yingju.script.episode-concurrency");
        }
        if (raw != null && !raw.isBlank()) {
            try {
                int v = Integer.parseInt(raw.trim());
                /* 夹到 1..20：0/负数会让 ExecutorService 抛异常；超过 20 只会加剧限流，无意义 */
                return Math.max(1, Math.min(20, v));
            } catch (NumberFormatException ignore) {
                log.warn("[v184] 并发度配置无法解析，回退默认 10：{}", raw);
            }
        }
        return 10;
    }

    private final ScriptWorkflowService workflow;
    private final ScriptGenBilling billing;
    private final ScriptTaskMapper scriptTaskMapper;
    private final EpisodeMapper episodeMapper;
    private final SceneMapper sceneMapper;
    private final ScriptMapper scriptMapper;
    private final ProjectMapper projectMapper;
    private final UserMapper userMapper;
    private final ProjectService projectService;
    private final AssetService assetService;
    private final ScriptLockMapper scriptLockMapper;
    private final ObjectMapper om;

    /* [v184] 取消意图（协作式取消）。
       背景：任务中心把 5 个阶段子任务折叠到父卡下后，「取消」按钮的含义变成
       「停掉整个五阶段」，但编排线程当时**完全没有取消检查** —— 点了取消，
       DB 显示已取消，线程仍在跑 LLM、仍在累加 token，最后还会把状态覆盖回 done，
       并且照常扣满费用。这是必须补的洞。
       为什么用内存集合而不是只读 DB：编排线程与取消请求线程是**不同线程**，
       读 DB 要每步一次查询（且要跨事务可见性，麻烦）；用 ConcurrentHashMap 的 keySet
       跨线程可见、零开销。⚠️ 与 ShotGenService.cancelledTasks 同样的局限：
       只在**本进程**可见（单实例部署够用；多实例需换 Redis，此处不引入新依赖）。 */
    private final java.util.Set<String> cancelledTasks = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * [v184-P0] 本进程**正在推进**的剧本任务父 id 集合（闸门自愈判据）。
     *
     * <p>为什么需要它：闸门靠 {@code finally} 释放，而 {@code finally} 只在「线程正常走到出口」时执行。
     * 进程被强杀 / 崩溃 / 部署重启时 {@code finally} 不执行 → {@code script_gen_locks} 留永久残留行
     * → 该项目每次提交恒 409，**用户自己无法恢复**（实测踩到）。
     *
     * <p>自愈判据：抢锁失败时，若「持有闸门的任务」既不在本集合里（说明不是本进程在跑），
     * DB 里也不是 running（说明推进者已死）→ 判定为孤儿闸门 → 删掉重抢。
     * ⚠️ 局限：单实例部署才完全成立（多实例下会把「另一实例正常持有的锁」误判为孤儿）。
     * 本项目单实例；若将来多实例，须把判据换成「实例心跳」（如锁表加 heartbeat_at 列）。
     */
    private final java.util.Set<String> runningParents = java.util.concurrent.ConcurrentHashMap.newKeySet();

    public ScriptGenOrchestrator(ScriptWorkflowService workflow, ScriptGenBilling billing,
                                 ScriptTaskMapper scriptTaskMapper, EpisodeMapper episodeMapper,
                                 SceneMapper sceneMapper, ScriptMapper scriptMapper,
                                 ProjectMapper projectMapper, UserMapper userMapper,
                                 ProjectService projectService, AssetService assetService,
                                 ScriptLockMapper scriptLockMapper, ObjectMapper om) {
        this.workflow = workflow;
        this.billing = billing;
        this.scriptTaskMapper = scriptTaskMapper;
        this.episodeMapper = episodeMapper;
        this.sceneMapper = sceneMapper;
        this.scriptMapper = scriptMapper;
        this.projectMapper = projectMapper;
        this.userMapper = userMapper;
        this.projectService = projectService;
        this.assetService = assetService;
        this.scriptLockMapper = scriptLockMapper;
        this.om = om;
    }

    /** 五阶段是否已启用（false = 调用方应回退旧单次调用路径） */
    public boolean enabled() {
        return !workflow.effectiveStages().isEmpty();
    }

    /**
     * [v184] 登记「用户已取消某任务」的意图（可选调用，由取消接口在需要时调用）。
     *
     * <p>协作式取消：不中断线程（线程此刻阻塞在一次出网 LLM 调用上，强停只会留下
     * 「已扣费没结果」的半成品），而是在每个阶段/每集的**边界**检查一次。
     *
     * <p>⚠️ 主判据其实是 DB（见 {@link #isCancelledInDb}）：取消接口把
     * {@code script_tasks.status} 落成 suspended 后，编排线程读库即可感知 —— 这样
     * <b>跨实例也成立</b>（内存集合只在同进程可见）。此方法只是同进程下的快速通道，
     * 有它无它都正确，故取消接口**不强制**依赖本类（避免 ShotGenService ↔ Orchestrator 循环依赖）。
     *
     * @param taskId 父任务 id（= script_tasks.id，也是闸门的 task_id）
     */
    public void markCancelled(String taskId) {
        if (taskId != null && !taskId.isBlank()) {
            cancelledTasks.add(taskId);
        }
    }

    /** 该任务是否已被取消（内存标记，跨线程可见） */
    private boolean isCancelled(String taskId) {
        return taskId != null && !taskId.isBlank() && cancelledTasks.contains(taskId);
    }

    /* ================= 提交（异步受理） ================= */

    /**
     * 异步受理一次五阶段生成：立即返回 taskId，后台线程跑完整链路。
     *
     * <p>与传统「入口守卫」的区别：这里抢闸门用的是 <b>INSERT 主键冲突</b>，不是「先查再判」——
     * 后者在并发/双实例下会被穿透，用户连点两次就是双倍扣费。
     */
    public Dtos.ScriptGenResp submitAsync(LoginUser user, Dtos.ScriptGenReq req, Project project,
                                          int total, String taskId, String modelCode, String assetModel,
                                          boolean autoAsset) {
        /* ① 参数校验必须排在抢闸门**之前** —— 否则参数缺失时闸门已被占，
              任务永远卡「排队中」（历史踩过这个顺序坑）。 */
        if (total <= 0) {
            throw com.yingju.common.ApiException.badRequest("生成集数必须大于 0");
        }
        boolean isNew = taskId == null || taskId.isBlank();
        String tid = isNew ? com.yingju.util.Secure.uuid() : taskId;
        if (!acquireLock(project.getId(), tid, user.id())) {
            throw new com.yingju.common.ApiException(409, "该项目已有剧本生成任务在进行中，请等待完成或先取消");
        }
        /* [v184-P0] 登记本进程正在推进的父任务，供「抢锁失败辨孤儿」使用（见 runningParents 注释） */
        runningParents.add(tid);
        try {
            /* ② 预扣（乐观锁）。估算口径见 ScriptGenBilling.estimateTokens ——
                  [v184-P0] 原为 max(40000, total*8000)，实测低估 4.3 倍（10 集实耗 411 分 vs 预扣 96 分），
                  结算时走补扣路径会把余额扣成负数，故改为实测反推的 36000/集。 */
            int estTokens = ScriptGenBilling.estimateTokens(total);
            ScriptGenBilling.Bank bank = billing.preAuthorize(user.id(), estTokens);

            /* ③ 建父任务（剧本生成）+ 五个子任务（五阶段），子任务带 parentId 供任务中心折叠 */
            createTasks(user, project, tid, total, modelCode, bank.estCost());
            Date now = new Date();
            if (isNew) {
                ScriptTask parent = new ScriptTask();
                parent.setId(tid);
                parent.setUserId(user.id());
                parent.setProjectId(project.getId());
                parent.setModelName(modelCode == null ? "" : modelCode);
                /* [v185] 标题随**启用中的阶段数**动态生成（原为写死的「五阶段」）——
                   新增第 6 步「角色描绘」后，写死的标题会让用户看到的步数与任务中心里的
                   子任务行数对不上。阶段全停用时不带括注（此时走旧单次调用路径）。 */
                parent.setTaskLabel(stageCountLabel());
                parent.setTotal(total);
                parent.setDone(0);
                parent.setCurrentStep("排队中");
                parent.setStatus("running");
                parent.setCreatedAt(now);
                parent.setUpdatedAt(now);
                scriptTaskMapper.insert(parent);
            } else {
                patch(tid, "running", "排队中", 0, total, null);
            }

            /* ④ 起后台线程。必须 daemon（进程退出时不阻塞），且**不 detach**（走本进程线程） */
            String userId = user.id();
            String tenantId = user.tenantId();
            Thread t = new Thread(() -> runAsync(userId, tenantId, project.getId(), tid, total,
                    modelCode, assetModel, autoAsset, req.continuation()), "script-workflow-" + tid.substring(0, 8));
            t.setDaemon(true);
            t.start();
            log.info("[v184] 五阶段已受理 project={} task={} total={} estCost={}",
                    project.getId(), tid, total, bank.estCost());
            return new Dtos.ScriptGenResp(true, bank.estCost(), 0, balance(user.id()), total, 0,
                    false, false, null, List.of(), true, tid);
        } catch (RuntimeException e) {
            /* 受理阶段任何异常（含预扣后立刻失败）都要放闸门 + 退款，否则项目被永久锁死 */
            releaseLock(project.getId());
            String msg = e.getMessage() == null ? "受理失败" : e.getMessage();
            failTask(tid, msg);
            log.warn("[v184] 五阶段受理失败 project={} err={}", project.getId(), msg);
            throw e;
        }
    }

    /* ================= 后台执行 ================= */

    /**
     * 后台跑五阶段。
     *
     * <p>进度写法：父任务只报商品化的一句话（「第 3 步 · 第 12/50 集」），
     * 五个子任务各自报自己的状态 —— 这样任务中心既能看总进度，也能一眼看出卡在哪一步。
     */
    private void runAsync(String userId, String tenantId, String projectId, String parentTaskId, int total,
                          String modelCodeFromReq, String assetModel, boolean autoAsset, Boolean continuation) {
        try {
            runAsyncInner(userId, tenantId, projectId, parentTaskId, total, modelCodeFromReq,
                    assetModel, autoAsset, continuation);
        } finally {
            /* [v184-P0 修复] 🔴 闸门必须在**所有出口**释放。
               实测踩到的坑：原来只有「受理失败」和「用户取消」释放，成功与异常失败路径都没释放
               → script_gen_locks 里留下永久行 → 该项目**再也无法生成剧本**
               （第二次提交恒 409「该项目已有剧本生成任务在进行中」）。
               修复方式：把释放收进 finally，覆盖成功 / 取消 / 异常三条出口；
               释放本身幂等（DELETE WHERE project_id），重复调用无副作用。
               为什么不放在各分支里逐个补：出口会越来越多（每加一个取消检查点就是一个出口），
               逐个补必然再次漏掉 —— finally 是唯一不会漏的写法。 */
            releaseLock(projectId);
            runningParents.remove(parentTaskId);  /* [v184-P0] 与闸门同生命周期，防集合无限增长 */
        }
    }

    private void runAsyncInner(String userId, String tenantId, String projectId, String parentTaskId, int total,
                               String modelCodeFromReq, String assetModel, boolean autoAsset, Boolean continuation) {
        long t0 = System.currentTimeMillis();
        int usedTokens = 0;
        String modelName = "";
        String providerName = "";
        /* [v194] 本轮「失败集 + 因短路未跑的集」的集号。
           为什么是**方法内**变量而不是实例字段：编排器是单例 Bean，多个项目可以同时跑
           （闸门是按项目粒度的）→ 实例字段会跨任务串数据（A 项目的失败集写进 B 任务）。
           只在「按集循环有集失败」时被赋值，其余失败（如 Step2 解析失败）保持 null
           —— 那种情况不能写 failed_episodes，否则重试会被误导向「只补跑某几集」，
           而实际 Step0-2 的产物本身就不完整。 */
        List<Integer> failedEpisodes = null;
        List<ScriptWorkflowStage> stages = workflow.effectiveStages();
        int estCost = billing.cost(ScriptGenBilling.estimateTokens(total));  /* [v184] 与提交时的预扣口径必须一致 */
        try {
            Project project = projectMapper.selectById(projectId);
            if (project == null) {
                throw new com.yingju.common.ApiException(404, "项目不存在");
            }
            /* Step0 之后的代码会把 logline/background 覆写成「合并值」（供 Step1/2/3/4 当创作依据），
               故此处先把**可信原话**留一份 —— 回写项目时用它当基准，防止合并值被再次当原话拼进去。

               🔴 关键区分（两个变量用途不同，不能合并）：
                 · `logline`/`background`  = 给模型看的**创作输入**，允许回落（original 空则用当前值），
                   越丰富越好；
                 · `originalLogline`/`originalBackground` = 回写时的**基准 + 沉淀来源**，
                   **只取 original 列，绝不回落**。
               为什么必须区分：`projects.logline` 可能已被上一轮 AI **整列覆盖**且**不含任何可识别标记**
               （实测「测试项目123」的 logline 现在就是 AI 的「核心概念（走向名）」，stripAiSections
               剥不掉任何东西）。若允许回落并沉淀，这条 AI 内容就会被**永久固化成用户原话** ——
               此后每一轮都以 AI 产物为基准，越跑越偏，且用户永远看不到自己写的话。
               沉淀用户原话的唯一可靠入口是 ProjectService.create/update（用户实际输入的地方）。 */
            String originalLogline = nz(project.getLoglineOriginal());
            String originalBackground = nz(project.getBackgroundOriginal());
            String logline = originalLogline;
            String background = originalBackground;
            if (logline.isBlank()) {
                /* ⚠️ 回落只进 `logline`（创作输入），且必须剥 AI 段：
                   老项目（V18 前）logline 里混着上轮 AI 走向，直接当输入会让模型在 AI 产物上继续发散。 */
                logline = WorkflowModels.stripAiSections(nz(project.getLogline()));
            }
            if (background.isBlank()) {
                background = WorkflowModels.stripAiSections(nz(project.getBackground()));
            }
            if (logline.isBlank()) {
                logline = legacyLogline(projectId);
            }
            String brainstormText = "";
            /* [v184] 取消检查点①：进入 Step0 之前（用户在「排队中」就点了取消的常见场景，
               若这里不查，会白跑一整个 Step0 的 token） */
            if (checkCancelled(parentTaskId, "五阶段")) {
                settleCancelled(userId, tenantId, projectId, parentTaskId, estCost, 0, modelName, t0);
                return;
            }
            /* ===== Step0 脑洞重构：定基调，并把选定走向回写项目 ===== */
            /* [v184-体感] 🔴 父卡文案必须在**每步开始**就更新。
               实测踩到的坑：原来第一次 updateParentProgress 在 Step0/1/2 **全部跑完之后**（落库那句），
               而这三步串行要 228 秒（Step0 22s + Step1 136s + Step2 70s）——
               于是用户盯着任务中心看到的是一行「排队中」挂 3.8 分钟不动，
               体感「卡死了 / 根本没开始跑」。子任务其实一直在动，但折叠在父卡里看不见。 */
            updateParentProgress(parentTaskId, "第 1 步 · 重构脑洞中", 0, total);
            for (ScriptWorkflowStage st : stages) {
                if (ScriptWorkflowService.CODE_BRAINSTORM.equals(st.getStageCode())) {
                    markStage(parentTaskId, st, "running", "重构脑洞中", 0, 1);
                    ScriptWorkflowService.Resolved rm = workflow.resolveModel(userId, st.getModelCode());
                    modelName = rm.modelName();
                    ScriptWorkflowService.Stage<Brainstorm> sg = workflow.brainstorm(rm, userId, logline, background);
                    usedTokens += sg.tokens();
                    providerName = sg.providerName();
                    Brainstorm b = sg.payload();
                    if (b == null) {
                        throw new com.yingju.common.ApiException(502, "Step0 脑洞重构返回内容无法解析，请重试");
                    }
                    brainstormText = b.asText();
                    /* [v185] 传**原始值**而不是 logline/background —— 后者是上一轮的合并结果，
                       传进去就会累积（滚雪球）。这一步只影响项目表单的落库，不影响日志。 */
                    workflow.applyBrainstormToProject(project, b, originalLogline, originalBackground);
                    projectMapper.updateById(project);
                    /* 重构后的一句话概括/背景（= 用户原话 + 本轮 AI 走向）作为后续阶段的创作依据 */
                    logline = nz(project.getLogline());
                    background = nz(project.getBackground());
                    markStage(parentTaskId, st, "done", "已完成", 1, 1);
                    break;
                }
            }
            /* ===== Step1 故事大纲 ===== */
            String outline = "";
            /* [v184-体感] 父卡跟上（Step1 实测 136s，是三个串行前置里最慢的一步） */
            updateParentProgress(parentTaskId, "第 2 步 · 撰写故事大纲中", 0, total);
            /* [v184] 取消检查点②：Step0 之后（力保「不再继续烧钱」，已跑部分的 token 照实结算） */
            if (checkCancelled(parentTaskId, "故事大纲")) {
                settleCancelled(userId, tenantId, projectId, parentTaskId, estCost, usedTokens, modelName, t0);
                return;
            }
            for (ScriptWorkflowStage st : stages) {
                if (!ScriptWorkflowService.CODE_OUTLINE.equals(st.getStageCode())) {
                    continue;
                }
                markStage(parentTaskId, st, "running", "撰写大纲中", 0, 1);
                ScriptWorkflowService.Resolved rm = workflow.resolveModel(userId, st.getModelCode());
                modelName = rm.modelName();
                ScriptWorkflowService.Stage<String> sg = workflow.outline(rm, userId, logline, background,
                        brainstormText, total);
                usedTokens += sg.tokens();
                providerName = sg.providerName();
                outline = nz(sg.payload());
                markStage(parentTaskId, st, "done", "已完成", 1, 1);
                break;
            }
            /* ===== Step2 分集规划 ===== */
            BeatSheet beats = null;
            /* [v184-体感] 父卡跟上（Step2 实测 70s） */
            updateParentProgress(parentTaskId, "第 3 步 · 规划分集中", 0, total);
            /* [v184] 取消检查点③：Step1 之后 */
            if (checkCancelled(parentTaskId, "分集规划")) {
                settleCancelled(userId, tenantId, projectId, parentTaskId, estCost, usedTokens, modelName, t0);
                return;
            }
            for (ScriptWorkflowStage st : stages) {
                if (!ScriptWorkflowService.CODE_BEAT_SHEET.equals(st.getStageCode())) {
                    continue;
                }
                markStage(parentTaskId, st, "running", "切分剧集中", 0, 1);
                ScriptWorkflowService.Resolved rm = workflow.resolveModel(userId, st.getModelCode());
                modelName = rm.modelName();
                ScriptWorkflowService.Stage<BeatSheet> sg = workflow.beatSheet(rm, userId, logline, background,
                        outline, total);
                usedTokens += sg.tokens();
                providerName = sg.providerName();
                beats = sg.payload();
                if (beats == null) {
                    throw new com.yingju.common.ApiException(502, "Step2 分集规划返回内容无法解析，请重试");
                }
                markStage(parentTaskId, st, "done", "已完成", 1, 1);
                break;
            }
            /* ===== 落库：集骨架（Step2 规划）+ 大纲快照 ===== */
            /* [v184] 取消检查点④：Step2 之后、**落库之前** ——
               这里有个真实的取舍：取消时若已跑出 Step2 规划，其实是有产出的，
               但 insertEpisodes 会先 deleteEpisodesCascade 清掉原有集/幕。
               若取消后仍落库，用户点「取消」反而丢了原数据（更糟）→ 因此取消一律不落库，
               已消耗的 token 按实结算。 */
            if (checkCancelled(parentTaskId, "落库")) {
                settleCancelled(userId, tenantId, projectId, parentTaskId, estCost, usedTokens, modelName, t0);
                return;
            }
            Date now = new Date();
            deleteEpisodesCascade(projectId);
            List<Episode> epRows = insertEpisodes(projectId, total, beats, now);
            upsertScriptBasics(projectId, total, epRows, outline, brainstormText, beats, now);
            updateParentProgress(parentTaskId, "第 3 步 · 集骨架已生成", 0, total);

            /* ===== [v185] 第 6 步 · 角色描绘：与逐集生成**并行**跑 =====
               需求原文：「剧本生成的时候，把该剧本的人物角色描述也一起并行生成了……这样生成资产的时候才能准确」。

               为什么能并行（依赖已核实，不是想当然）：
                 · 它只读 Step2 已产出的「大纲（含人物关系表）+ 分集规划」，**不读** Step3/Step4 的幕内容；
                 · 它只写 scripts.content 的 characterDescriptions / characterRoles，
                   不碰 scenes / episodes / shots —— 与逐集循环的写入集合**零重叠**。

               🔴 唯一需要小心的地方是落库时序：本步写 scripts.content，而 upsertScriptBasics 也做
               同一列的「读-改-写」。两者若真的同时跑会互相覆盖 → 因此 **join 点必须放在收尾那次
               upsertScriptBasics 之前**（join 后本步已写完，收尾的读-改-写自然带上它，不会丢字段）。
               这也意味着收尾那次 upsertScriptBasics 不能提前到 join 之前。

               🔴 失败策略 = **降级不失败**：剧本本身已经生成好了，不该因为「角色描绘」这一步失败
               就让用户丢掉 6 分钟的剧本产物（那才是真正不可接受的）。失败时把子任务行标 failed +
               日志告警（用户看得见），剧本照常结算落库；用户仍可在剧本页用「一键生成全部角色描述」手工补。 */
            ScriptWorkflowStage castStage = find(stages, ScriptWorkflowService.CODE_CAST_PROFILE);
            final boolean wantCast = castStage != null;
            final java.util.concurrent.atomic.AtomicInteger castTokens =
                    new java.util.concurrent.atomic.AtomicInteger(0);
            final java.util.concurrent.atomic.AtomicReference<String> castProv =
                    new java.util.concurrent.atomic.AtomicReference<>("");
            final java.util.concurrent.atomic.AtomicReference<Exception> castErr =
                    new java.util.concurrent.atomic.AtomicReference<>();
            final java.util.concurrent.atomic.AtomicReference<CastSheet> castSheet =
                    new java.util.concurrent.atomic.AtomicReference<>();
            java.util.concurrent.CompletableFuture<Void> castFut = null;
            if (wantCast) {
                markStage(parentTaskId, castStage, "running", "角色描绘中", 0, 1);
                updateParentProgress(parentTaskId, "第 6 步 · 角色描绘中（与逐集生成并行）", 0, total);
                final String fCastModelCode = castStage.getModelCode();
                final String fCastLogline = logline;
                final String fCastBackground = background;
                final String fCastBrainstorm = brainstormText;
                final String fCastOutline = outline;
                final BeatSheet fCastBeats = beats;
                castFut = java.util.concurrent.CompletableFuture.runAsync(() -> {
                    try {
                        ScriptWorkflowService.Resolved rm = workflow.resolveModel(userId, fCastModelCode);
                        ScriptWorkflowService.Stage<CastSheet> sg = workflow.castProfile(rm, userId,
                                fCastLogline, fCastBackground, fCastBrainstorm, fCastOutline, fCastBeats);
                        castTokens.set(sg.tokens());
                        if (sg.providerName() != null && !sg.providerName().isBlank()) {
                            castProv.set(sg.providerName());
                        }
                        if (sg.payload() == null) {
                            throw new com.yingju.common.ApiException(502, "角色描绘返回内容无法解析");
                        }
                        CastSheet sheet = sg.payload();
                        castSheet.set(sheet);
                        /* 🔴 落库 + 置「已完成」都在**工作线程内**做，而不是等 join 时才做。
                           为什么（v185 第一版实测踩到）：原先只在 join 处 markStage(done)，
                           而 join 位于逐集生成全部结束之后 → 模型其实早就跑完了，
                           但任务中心里「角色描绘」子行会一直挂「角色描绘中」直到整单收尾，
                           用户看到的就是「这一步被逐集生成卡住了」，**并行的体感完全消失**
                           （实测 2 集项目：角色描绘实际 ~40s 完成，却到 389s 才翻 done）。
                           时序安全：本写与收尾那次 upsertScriptBasics 仍是先后关系
                           —— join 在它之前、收尾在其后，两者不会并发读改写同一个 scripts.content。 */
                        workflow.writeCastProfiles(projectId, sheet, new Date());
                        int castN = sheet.descMap().size();
                        markStage(parentTaskId, castStage, "done", "已完成 " + castN + " 个角色", 1, 1);
                        log.info("[v185] 第6步 角色描绘完成 project={} 角色数={} tokens={} 耗时={}ms",
                                projectId, castN, sg.tokens(), sg.latencyMs());
                    } catch (Exception ce) {
                        /* 只记录不外抛：外抛会让 join 抛 CompletionException，
                           与「降级不失败」的策略冲突，且异常原因要留给收尾处统一判定。 */
                        castErr.set(ce);
                    }
                }, (Runnable r) -> {
                    /* ⚠️ 这里的第二个参数是 Executor（void execute(Runnable)），**不是 ThreadFactory** ——
                       写成 ThreadFactory 的 `return th;` 会编译报「意外的返回值」。
                       必须自己 new Thread 并 start()，否则任务永远不跑（且不报错，最难查）。 */
                    Thread th = new Thread(r, "script-cast");
                    th.setDaemon(true);
                    th.start();
                });
            }

            /* ===== Step3 单集初稿 + Step4 剧本精修（按集**并发**） ===== */
            ScriptWorkflowStage draftStage = find(stages, ScriptWorkflowService.CODE_DRAFT);
            ScriptWorkflowStage polishStage = find(stages, ScriptWorkflowService.CODE_POLISH);
            boolean wantDraft = draftStage != null;
            boolean wantPolish = polishStage != null;
            if (wantDraft || wantPolish) {
                ScriptWorkflowService.Resolved rmDraft = wantDraft
                        ? workflow.resolveModel(userId, draftStage.getModelCode()) : null;
                ScriptWorkflowService.Resolved rmPolish = wantPolish
                        ? workflow.resolveModel(userId, polishStage.getModelCode()) : null;
                if (rmDraft != null) {
                    modelName = rmDraft.modelName();
                }
                /* [v184-性能] 🔴 改为**按集并发**（原来是一集一集串行）。
                   实测（「测试项目123」10 集，deepseek-v4.1-flash）：
                     Step3 单集 ≈37s、Step4 单集 ≈102s，串行合计 ≈23 分钟，其中 Step4 独占 65%
                     —— 用户直接反馈「太慢了」。
                   为什么可以并发：集与集之间**完全独立** —— 每集只读写自己那集的 scenes
                   （replaceScenes 按 episodeId 删+插），Step4 只读本集 Step3 的产物。
                   并发度取 4 的三条约束：
                     ① HikariCP 连接池默认 10（每线程要占连接写库）；
                     ② 上游 LLM 的 429 限流（本项目真实踩过 P0 429，不能一味拉高）；
                     ③ 单实例部署。
                   10 集 4 并发 → 总耗时约 2.5~3 分钟（提速约 8 倍）。
                   ⚠️ 并发安全前提（已逐项核实，不是想当然）：
                     · ScriptWorkflowService / ModelGatewayService 全 final 字段、
                       无可变实例状态（无 SimpleDateFormat / 计数器等非线程安全对象）；
                     · replaceScenes 按 episodeId 隔离，不同集互不干扰；
                     · 共享累计量（tokens/provider/进度）一律改用原子类型；
                     · script_tasks 的进度更新走 DB 行锁，最坏只是显示抖动，不影响正确性。 */
                final int conc = Math.min(EPISODE_CONCURRENCY, epRows.size());
                java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(
                        Math.max(1, conc), r -> {
                            Thread th = new Thread(r, "script-ep");
                            th.setDaemon(true);          /* 进程退出时不被这几条线程拖住 */
                            return th;
                        });
                /* 以下 final 副本是 lambda 捕获所必需（logline/background 在 Step0 后被重新赋值过，
                   不是 effectively final；直接用会被编译器拒绝，也容易读到半更新值）。 */
                final String fLogline = logline;
                final String fBackground = background;
                final String fOutline = outline;
                final BeatSheet fBeats = beats;
                final int fTotal = total;
                final boolean canDraft = wantDraft;
                final boolean canPolish = wantPolish;
                final java.util.concurrent.atomic.AtomicInteger usedAcc = new java.util.concurrent.atomic.AtomicInteger(0);
                final java.util.concurrent.atomic.AtomicInteger draftDone = new java.util.concurrent.atomic.AtomicInteger(0);
                final java.util.concurrent.atomic.AtomicInteger polishDone = new java.util.concurrent.atomic.AtomicInteger(0);
                final java.util.concurrent.atomic.AtomicReference<String> provRef = new java.util.concurrent.atomic.AtomicReference<>("");
                final java.util.concurrent.atomic.AtomicReference<Exception> firstErr = new java.util.concurrent.atomic.AtomicReference<>();
                /* [v194] 失败集号收集（并发写 → 必须用线程安全集合）。
                   为什么要收：一集失败即整单 failed，若不记下「是哪几集挂了」，
                   重试时只能整单重跑（已成功的集白花钱）。这是「只补跑失败集」的唯一依据。 */
                final java.util.Set<Integer> failedEps =
                        java.util.concurrent.ConcurrentHashMap.newKeySet();
                /* [v194] 未跑到的集（前面已有集失败 → 短路不再投喂）。它们没有产物，
                   重试时必须一并补跑，故与 failedEps 合并成「待补集」。 */
                final java.util.Set<Integer> skippedEps =
                        java.util.concurrent.ConcurrentHashMap.newKeySet();
                final List<Episode> epList = epRows;
                try {
                    List<java.util.concurrent.Future<?>> futs = new java.util.ArrayList<>();
                    for (int i = 0; i < epList.size(); i++) {
                        final int idx = i;
                        futs.add(pool.submit(() -> {
                            /* 快速短路：已有集失败 / 已被取消 → 未开始的集**不再投喂 LLM**（省钱 + 快停） */
                            if (firstErr.get() != null) {
                                /* [v194] 记下「因短路而没跑」的集号：它们没有产物，
                                   重试时必须补跑（否则重试完仍然缺这几集）。 */
                                skippedEps.add(epList.get(idx).getEpisodeNo() == null ? idx + 1
                                        : epList.get(idx).getEpisodeNo());
                                return;
                            }
                            if (checkCancelled(parentTaskId, "第" + (idx + 1) + "集")) {
                                return;
                            }
                            Episode ep = epList.get(idx);
                            int epNo = ep.getEpisodeNo() == null ? idx + 1 : ep.getEpisodeNo();
                            String label = "第 " + (idx + 1) + "/" + epList.size() + " 集";
                            try {
                                if (canDraft) {
                                    ScriptWorkflowService.Stage<WEp> sg = retryOnEmptyParse(
                                            () -> workflow.draft(rmDraft, userId, fLogline, fBackground,
                                                    fOutline, fBeats, epNo, fTotal),
                                            usedAcc, provRef, "Step3 " + label + "初稿");
                                    WEp drafted = sg.payload();
                                    if (drafted == null) {
                                        throw new com.yingju.common.ApiException(502,
                                                "Step3 " + label + "初稿无法解析"
                                                        + retryHint() + "，请重试");
                                    }
                                    workflow.replaceScenes(ep.getId(), drafted, new Date());
                                    int dn = draftDone.incrementAndGet();
                                    /* 父卡进度：并发下「已完成集数」用原子计数。
                                       🔴 [v184-并发] 不能直接用 dn（Step3 计数）当 done ——
                                       Step4 用的是另一个计数器（polishDone），两者交替写同一列
                                       → 进度会在 1..4 之间反复抖动甚至**回退**（用户会以为卡住了）。
                                       取两阶段的算术平均（向下取整）作为「已完成集数」：
                                       两计数器都只增 → 平均值恒单调不减 ✓，跑完 = (N+N)/2 = N ✓。 */
                                    int du = (dn + polishDone.get()) / 2;
                                    updateParentProgress(parentTaskId,
                                            parentStepLabel(canDraft, canPolish) + " · 已完成 "
                                                    + du + "/" + epList.size() + " 集",
                                            du, epList.size());
                                    markStage(parentTaskId, draftStage, "running",
                                            "已写 " + dn + "/" + epList.size() + " 集", dn, epList.size());
                                }
                                if (canPolish) {
                                    /* 取消检查放在 Step3→Step4 之间：长链路里多一个止损点 */
                                    if (firstErr.get() != null || checkCancelled(parentTaskId, label + "精修")) {
                                        return;
                                    }
                                    WEp src = loadEpisode(ep.getId(), epNo);
                                    if (src == null || src.scenes().isEmpty()) {
                                        throw new com.yingju.common.ApiException(502,
                                                "Step4 " + label + "找不到初稿内容，无法精修");
                                    }
                                    /* [v194] 自动重试：Step4 精修解析失败时重跑本集（同 Step3 口径）。 */
                                    ScriptWorkflowService.Stage<WEp> sg2 = retryOnEmptyParse(
                                            () -> workflow.polish(rmPolish, userId, fLogline, fBackground,
                                                    fBeats, epNo, src),
                                            usedAcc, provRef, "Step4 " + label + "精修");
                                    WEp polished = sg2.payload();
                                    if (polished == null) {
                                        throw new com.yingju.common.ApiException(502,
                                                "Step4 " + label + "精修无法解析"
                                                        + retryHint() + "，请重试");
                                    }
                                    workflow.replaceScenes(ep.getId(), polished, new Date());
                                    /* 精修后的标题/简介如有更新也回写（模型可能优化标题） */
                                    Episode fresh = episodeMapper.selectById(ep.getId());
                                    if (fresh != null) {
                                        String t = nz(polished.title());
                                        if (!t.isBlank()) {
                                            fresh.setTitle(t);
                                        }
                                        String lg = nz(polished.logline());
                                        if (!lg.isBlank()) {
                                            fresh.setLogline(lg);
                                        }
                                        fresh.setUpdatedAt(new Date());
                                        episodeMapper.updateById(fresh);
                                    }
                                    int pn = polishDone.incrementAndGet();
                                    int pu = (draftDone.get() + pn) / 2;
                                    updateParentProgress(parentTaskId,
                                            parentStepLabel(canDraft, canPolish) + " · 已完成 "
                                                    + pu + "/" + epList.size() + " 集",
                                            pu, epList.size());
                                    markStage(parentTaskId, polishStage, "running",
                                            "已精修 " + pn + "/" + epList.size() + " 集", pn, epList.size());
                                }
                            } catch (Exception ex) {
                                /* 只记首个错误（后续失败的往往是同因或连带），任务整体按失败收尾 */
                                firstErr.compareAndSet(null, ex);
                                /* [v194] 记下本集号 —— 重试时只补跑它，已成功的集不重跑、不重复扣费。
                                   注意「并发下可能多集同时失败」：集合是线程安全的，全部收下。 */
                                failedEps.add(epNo);
                            }
                        }));
                    }
                    for (java.util.concurrent.Future<?> f : futs) {
                        try {
                            f.get();
                        } catch (java.util.concurrent.ExecutionException ee) {
                            Throwable c = ee.getCause();
                            firstErr.compareAndSet(null,
                                    c instanceof Exception ? (Exception) c : new RuntimeException(c));
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    }
                } finally {
                    pool.shutdown();
                }
                usedTokens += usedAcc.get();
                String pv = provRef.get();
                if (pv != null && !pv.isBlank()) {
                    providerName = pv;
                }
                /* 失败优先于取消：真出错了要让用户看到原因（取消是用户自己的动作） */
                Exception fe = firstErr.get();
                if (fe != null) {
                    /* [v194] 记下「失败集 + 因短路未跑的集」。它们才是重试要补的范围；
                       已成功的集**不进这个名单** → 重试时不会被重跑、不会重复扣费。 */
                    if (!failedEps.isEmpty() || !skippedEps.isEmpty()) {
                        java.util.TreeSet<Integer> all = new java.util.TreeSet<>(failedEps);
                        all.addAll(skippedEps);
                        failedEpisodes = new java.util.ArrayList<>(all);
                    }
                    throw fe;
                }
                /* 并发期间被取消：已写好的集保留落库，未写的集没投喂 → 按已消耗结算。
                   ⚠️ usedTokens 上面已经 += usedAcc，这里**不能再加一次**（曾写错成
                   usedTokens + usedAcc.get()，等于把并发集消耗算双倍 → 多扣用户钱）。 */
                if (checkCancelled(parentTaskId, "并发收尾")) {
                    settleCancelled(userId, tenantId, projectId, parentTaskId, estCost,
                            usedTokens, modelName, t0, epList, fOutline, brainstormText, fBeats);
                    return;
                }
                if (wantDraft) {
                    markStage(parentTaskId, draftStage, "done", "全部完成", epRows.size(), epRows.size());
                }
                if (wantPolish) {
                    markStage(parentTaskId, polishStage, "done", "全部完成", epRows.size(), epRows.size());
                }
            }
            /* ===== [v185] 等第 6 步（角色描绘）收工，再进收尾 =====
               🔴 join 必须在这里、即**收尾那次 upsertScriptBasics 之前**：
               本步与 upsertScriptBasics 都对 scripts.content 做「读-改-写」，
               先 join 就能保证「本步写 characterDescriptions/characterRoles」→「收尾写 episodes/outline」
               是先后关系而不是竞争关系，两边字段都不会被对方覆盖掉。 */
            CastSheet castResult = null;
            boolean castOk = false;
            if (castFut != null) {
                try {
                    castFut.join();
                } catch (Exception ignore) {
                    /* runnable 内部已把异常吞进 castErr，这里不会拿到异常；兜底防未来改动破坏该约定 */
                }
                usedTokens += castTokens.get();
                String cpv = castProv.get();
                if (cpv != null && !cpv.isBlank()) {
                    providerName = cpv;
                }
                Exception ce = castErr.get();
                CastSheet cs = castSheet.get();
                if (ce != null) {
                    markStage(parentTaskId, castStage, "failed",
                            "失败：" + cutForStep(ce.getMessage(), 60), 0, 1);
                    log.warn("[v185] 第6步 角色描绘失败（剧本已保留，用户可手工补描述）project={} err={}",
                            projectId, ce.toString());
                } else if (cs == null) {
                    markStage(parentTaskId, castStage, "failed", "失败：未返回有效角色", 0, 1);
                    log.warn("[v185] 第6步 角色描绘未返回有效角色 project={}", projectId);
                } else {
                    workflow.writeCastProfiles(projectId, cs, new Date());
                    int castN = cs.descMap().size();
                    markStage(parentTaskId, castStage, "done", "已完成 " + castN + " 个角色", 1, 1);
                    log.info("[v185] 第6步 角色描绘完成 project={} 角色数={} tokens={}",
                            projectId, castN, castTokens.get());
                    castResult = cs;
                    castOk = true;
                }
            }

            /* ===== [v192] 第 6 步第二遍：角色描绘补漏 + 幽灵键对账 =====
               🔴 用户报障根因（2026-10-16）：「彩运照人心」20 集 79 幕里出现 27 个角色名，
               第 6 步只描绘了 5 个 → 角色信息页 22 张空卡（用户原话「我看还有空的啊」）。
               成因：第一遍的输入只有「一句话概括 + 背景 + 大纲 + 分集规划」，
               **不含逐集正文、不含 scenes.characters**，而大纲人物关系表只列 5 个主要角色。

               为什么第二遍必须放在**这里**（逐集生成已全部结束之后）：
                 · 幕（scenes）此时才存在 —— 第一遍启动时 deleteEpisodesCascade 刚把它清空过；
                 · 仍处于 castFut.join() 之后、收尾 upsertScriptBasics 之前 → 对 scripts.content
                   的「读-改-写」仍是先后关系，不会与收尾互相覆盖。

               失败策略 = **降级不失败**（与第一遍一致）：补漏挂了不能连坐已经生成好的剧本。 */
            if (wantCast && castOk) {
                try {
                    List<Scene> allScenes = workflow.listProjectScenes(projectId);
                    LinkedHashSet<String> present = new LinkedHashSet<>();
                    for (Scene sc : allScenes) {
                        for (String c : com.yingju.dto.Mappers.parseStringArray(sc.getCharacters())) {
                            if (c != null && !c.isBlank()) {
                                present.add(c.trim());
                            }
                        }
                    }
                    /* keep = 幕里出现过的名字 ∪ 第一遍产出的名字。
                       为什么要并上第一遍：第一遍的角色来自大纲人物表，**理论上**都该在幕里出现，
                       但模型偶尔会写一个「大纲有、正文没写进去」的名（或用了简称）——
                       那种条目留在描述里对用户无害（界面不渲染），但删了会丢第一遍的成果。
                       取并集是「宁可留、不可丢」的保守口径。 */
                    LinkedHashSet<String> keep = new LinkedHashSet<>(present);
                    if (castResult != null) {
                        keep.addAll(castResult.descMap().keySet());
                    }
                    Set<String> missing = new LinkedHashSet<>(present);
                    if (castResult != null) {
                        missing.removeAll(castResult.descMap().keySet());
                    }
                    CastSheet extra = null;
                    if (!missing.isEmpty()) {
                        log.info("[v192] 第6步补漏：幕里有 {} 个角色，第一遍描绘 {} 个，待补 {} 个 {}",
                                present.size(), castResult == null ? 0 : castResult.descMap().size(),
                                missing.size(), missing);
                        ScriptWorkflowService.Resolved rmExtra =
                                workflow.resolveModel(userId, castStage.getModelCode());
                        String digest = workflow.buildScenesDigest(allScenes, missing, 12000);
                        ScriptWorkflowService.Stage<CastSheet> extraStage = workflow.castProfileForMissing(
                                rmExtra, userId, logline, background, outline,
                                new ArrayList<>(missing), digest);
                        if (extraStage.payload() != null) {
                            extra = extraStage.payload();
                            usedTokens += extraStage.tokens();
                            if (extraStage.providerName() != null && !extraStage.providerName().isBlank()) {
                                providerName = extraStage.providerName();
                            }
                        }
                    }
                    workflow.reconcileCastProfiles(projectId, keep, extra, new Date());
                    /* 覆盖数 = 第一遍 + 补漏（都已被 keep 过滤过） */
                    int covered = castResult == null ? 0 : castResult.descMap().size();
                    if (extra != null) {
                        covered += extra.descMap().size();
                    }
                    markStage(parentTaskId, castStage, "done",
                            "已完成 " + covered + " 个角色", 1, 1);
                    log.info("[v192] 第6步补漏完成 project={} 幕内角色={} 待补={} 实补={} 合计覆盖={}",
                            projectId, present.size(), missing.size(),
                            extra == null ? 0 : extra.descMap().size(), covered);
                } catch (Exception ex) {
                    /* 降级不失败：剧本产物已完整，补漏/对账失败只留痕 */
                    log.warn("[v192] 第6步补漏/对账失败（剧本已保留，用户可手工补描述）project={} err={}",
                            projectId, ex.toString());
                }
            }
            /* ===== 收尾：终稿快照 + 结算 + 自动资产 ===== */
            /* [v184] 取消检查点⑥：全部阶段跑完、结算**之前**。
               为什么最后一个集之后还要查：用户点是「取消整单」，若此时仍按成功结算，
               任务卡会翻成「已完成」，与用户的取消意图矛盾（用户会以为取消没生效）。
               此时产物其实已完整 → 走取消收尾（快照保留 + 按实结算 + 状态 suspended）。 */
            if (checkCancelled(parentTaskId, "收尾")) {
                settleCancelled(userId, tenantId, projectId, parentTaskId, estCost, usedTokens,
                        modelName, t0, epRows, outline, brainstormText, beats);
                return;
            }
            upsertScriptBasics(projectId, total, epRows, outline, brainstormText, beats, new Date());
            if (usedTokens <= 0) {
                /* 上游没回 token 用量（异常降级）→ 按预扣同一个估算口径收，保持账目自洽 */
                usedTokens = ScriptGenBilling.estimateTokens(total);
            }
            long latency = System.currentTimeMillis() - t0;
            int balance = billing.settle(userId, projectId, estCost, usedTokens, tenantId, modelName,
                    providerName, latency, "stages=" + stages.size() + " eps=" + epRows.size());
            finishParent(parentTaskId, epRows.size(), total, balance, usedTokens);

            /* 自动资产生成（用户确认全自动；失败不回滚剧本，只记警告） */
            if (autoAsset) {
                tryAutoAsset(userId, projectId, assetModel);
            }
            log.info("[v184] 五阶段完成 project={} task={} 集数={} tokens={} 耗时={}ms",
                    projectId, parentTaskId, epRows.size(), usedTokens, latency);
        } catch (Exception e) {
            failAll(userId, projectId, parentTaskId, estCost, usedTokens, modelName, e, tenantId,
                    failedEpisodes);
        }
    }

    /* ================= [v194] 单集自动重试 ================= */

    /**
     * [v194] 对「解析失败」的单集调用自动重试：直到拿到非空 payload，或耗尽 {@link #EPISODE_RETRY} 次。
     *
     * <p>🔴 为什么必须在这一层做（用户报障 2026-10-16 17:59:57 的根因）：
     * 上游把输出预算大量分给了思维链（该次实测 {@code reasoning_tokens=8779} /
     * {@code completion_tokens=11528}），正文 JSON 写到最后一个字段就被截断、
     * 缺 2 层闭合括号 → {@code parseEpisodeJson} 返回空。
     * <b>这类失败在网关层完全重试不到</b>：HTTP 是 200，网关认为它是一次成功调用
     * （网关只重试网络/429/5xx，见 {@code ModelGatewayService.isRetryableFail}）。
     *
     * <p>而旧实现是「一集解析失败 = 整单失败」→ 用户把 20 集全部重跑，**已成功的 19 集白花钱**。
     *
     * <p>🔴 token 记账：**每次尝试**（含失败的）都照实累加 —— 上游确实跑了、确实烧了算力。
     * 只在成功那次累加会漏记失败尝试的 token，导致流水比实际少（对账偏少）。
     *
     * <p>为什么不对「调用异常」也重试：429/5xx/超时在网关内部已有「同渠道 retries 次 + 换渠道」
     * 两层重试，这里再叠一层只会放大上游压力、拉长整个任务的耗时。
     *
     * @param call    一次单集调用（每次重试都重新出网、重新算 token）
     * @param usedAcc 并发共享的 token 累加器
     * @param provRef 并发共享的 provider 记录（最后一次胜出）
     * @param what    日志/文案用的调用名（如「Step4 第 20/20 集精修」）
     * @return 最后一次尝试的结果（payload 可能仍为 null，由调用方抛错）
     */
    private ScriptWorkflowService.Stage<WEp> retryOnEmptyParse(
            java.util.function.Supplier<ScriptWorkflowService.Stage<WEp>> call,
            java.util.concurrent.atomic.AtomicInteger usedAcc,
            java.util.concurrent.atomic.AtomicReference<String> provRef,
            String what) {
        ScriptWorkflowService.Stage<WEp> last = null;
        for (int attempt = 0; attempt <= EPISODE_RETRY; attempt++) {
            last = call.get();
            usedAcc.addAndGet(last.tokens());
            if (last.providerName() != null && !last.providerName().isBlank()) {
                provRef.set(last.providerName());
            }
            if (last.payload() != null) {
                if (attempt > 0) {
                    log.info("[v194] {} 第 {} 次重试成功（tokens={}）", what, attempt, last.tokens());
                }
                return last;
            }
            if (attempt < EPISODE_RETRY) {
                log.warn("[v194] {} 返回内容无法解析（payload 为空），自动重试 {}/{}", what, attempt + 1, EPISODE_RETRY);
            }
        }
        return last;
    }

    /** [v194] 自动重试后仍失败时的错误文案后缀（重试已关闭时为空，避免出现「已自动重试 0 次」）。 */
    private static String retryHint() {
        return EPISODE_RETRY > 0 ? "（已自动重试 " + EPISODE_RETRY + " 次）" : "";
    }

    /* ================= [v194] 手动重试（只补跑失败集） ================= */

    /**
     * [v194] 重试失败的剧本生成任务：**只补跑失败的那几集**，已成功的集不重跑、不重复扣费。
     *
     * <p>🔴 为什么必须有这个入口（用户报障 2026-10-16 17:59:57）：
     * 20 集跑到 Step4 第 20 集时，上游输出被思维链占满预算截断（该次 {@code reasoning_tokens=8779}），
     * 正文 JSON 缺 2 层闭合括号 → 解析失败 → 整单 failed。旧实现下用户只能把 20 集**全部重跑**，
     * 已成功的 19 集白花一次钱（实测该单已扣 666 积分）。有了本入口，重试只补跑第 20 集。
     *
     * <p>复用原任务 id（不建新任务）：任务中心那行卡片直接由 failed 翻回 running 继续轮询，
     * 用户点「重试」所见即所得 —— 不新增一行重复任务、不需要刷新页面找新任务。
     *
     * <p>🔴 为什么不重跑整条五阶段：Step0-2（脑洞/大纲/分集规划）的产物在首次跑完时已落进
     * {@code scripts.content} 快照，而落库路径开头就 {@code deleteEpisodesCascade} 清空全部集
     * —— 重跑前置会把已成功的 19 集一并抹掉，完全违背「只补跑失败集」的初衷。
     * 故这里从快照读回创作输入（{@link ScriptWorkflowService#readRetryContext}），直接进 Step3/Step4。
     *
     * <p>计费与首次提交同一口径（{@link ScriptGenBilling#estimateTokens}）：按补跑集数预扣，
     * 跑完按真实 token 在 {@code billing.settle} 里多退少补 —— 两侧对称，流水不虚增。
     *
     * <p>⚠️ 不自动触发「资产生成」：首次提交时的 autoAsset 标志没落在任务行上，
     * 且出图是 200 积分/张的重动作，不该在一次「补一集」的重试里隐式发生。
     * 剧本补齐后用户可在资产页按需生成（前端按钮文案已说明）。
     */
    public Dtos.ScriptRetryResp retryFailedEpisodes(LoginUser user, String taskId) {
        if (taskId == null || taskId.isBlank()) {
            throw com.yingju.common.ApiException.badRequest("缺少任务 id");
        }
        ScriptTask task = scriptTaskMapper.selectById(taskId);
        if (task == null) {
            throw com.yingju.common.ApiException.notFound("任务不存在");
        }
        if (!user.id().equals(task.getUserId()) && !user.isAdmin()) {
            throw com.yingju.common.ApiException.forbidden("无权操作该任务");
        }
        String status = nz(task.getStatus());
        if (!"failed".equals(status)) {
            throw com.yingju.common.ApiException.badRequest("仅失败的任务可重试（当前：" + status + "）");
        }
        List<Integer> wantEps = parseEpisodesJson(task.getFailedEpisodes());
        if (wantEps.isEmpty()) {
            /* 失败集号为空 = 失败不在「按集循环」内（Step0/1/2 解析失败等）→ 前置产物本身不完整，
               「只补跑某几集」没有意义。宁可明确拒绝，也不能骗用户说重试过了。 */
            throw com.yingju.common.ApiException.badRequest(
                    "该任务的失败环节不在单集生成（可能是大纲/分集规划），请重新生成整部剧本");
        }
        String projectId = task.getProjectId();
        ScriptWorkflowService.RetryContext ctx = workflow.readRetryContext(projectId);
        if (!ctx.usable()) {
            throw com.yingju.common.ApiException.badRequest(
                    "缺少大纲/分集规划快照，无法只补跑单集，请重新生成整部剧本");
        }
        List<ScriptWorkflowStage> stages = workflow.effectiveStages();
        ScriptWorkflowStage draftStage = find(stages, ScriptWorkflowService.CODE_DRAFT);
        ScriptWorkflowStage polishStage = find(stages, ScriptWorkflowService.CODE_POLISH);
        if (draftStage == null && polishStage == null) {
            throw com.yingju.common.ApiException.badRequest("剧本生成的「初稿/精修」阶段已停用，无法重试");
        }
        /* 把失败集号映射到 episode 行；顺便判断「要不要连初稿一起重写」：
           scenes 非空 = 该集初稿已成功落库（失败发生在 Step4 精修后）→ 只跑精修；
           scenes 为空 = 该集连初稿都没产出（Step3 就失败）→ 初稿 + 精修都跑。
           ⚠️ 这条判据只看「该集有没有幕」，不看任何 tasks 状态 —— 状态可能是历史脏值，
              而产物（scenes）不会骗人。 */
        List<Episode> all = episodeMapper.selectList(new LambdaQueryWrapper<Episode>()
                .eq(Episode::getProjectId, projectId).orderByAsc(Episode::getEpisodeNo));
        List<Episode> targets = new java.util.ArrayList<>();
        boolean needDraft = false;
        for (Integer no : wantEps) {
            Episode hit = null;
            for (Episode e : all) {
                if (e.getEpisodeNo() != null && e.getEpisodeNo().equals(no)) {
                    hit = e;
                    break;
                }
            }
            if (hit == null) {
                continue;   /* 集已被删（用户手工删过集）→ 跳过，不能凭集号造一集出来 */
            }
            targets.add(hit);
            if (sceneMapper.selectCount(new LambdaQueryWrapper<Scene>()
                    .eq(Scene::getEpisodeId, hit.getId())) == 0) {
                needDraft = true;
            }
        }
        if (targets.isEmpty()) {
            throw com.yingju.common.ApiException.badRequest("失败的集已不存在，无法重试，请重新生成整部剧本");
        }
        /* 参数校验全部通过后才抢闸门（本项目铁律：校验必须排在 CAS/锁之前，
           否则参数出错时闸门已被占 → 任务永久卡「排队中」）。 */
        if (!acquireLock(projectId, taskId, user.id())) {
            throw new com.yingju.common.ApiException(409, "该项目已有剧本生成任务在进行中，请等待完成或先取消");
        }
        runningParents.add(taskId);
        int estTokens;
        int estCost;
        try {
            /* 预扣：按补跑集数估算（口径与首次提交一致）。数量级已实测：单集初稿+精修 ≈ 2.5 万 token */
            estTokens = ScriptGenBilling.estimateTokens(targets.size());
            ScriptGenBilling.Bank bank = billing.preAuthorize(user.id(), estTokens);
            estCost = bank.estCost();
        } catch (RuntimeException e) {
            /* 预扣失败（余额不足等）：必须把刚抢到的闸门放掉，否则项目被锁死 */
            releaseLock(projectId);
            runningParents.remove(taskId);
            throw e;
        }
        try {
            /* 父任务回 running：带 status='failed' 条件 —— 只允许「失败 → 重试」，
               防并发下把一个刚被取消/刚跑完的任务翻回进行中。 */
            scriptTaskMapper.update(null, new LambdaUpdateWrapper<ScriptTask>()
                    .set(ScriptTask::getStatus, "running")
                    .set(ScriptTask::getCurrentStep, "重试中 · 待补 " + targets.size() + " 集")
                    .set(ScriptTask::getDone, 0)
                    .set(ScriptTask::getTotal, targets.size())
                    .set(ScriptTask::getError, null)
                    .set(ScriptTask::getFailedEpisodes, null)
                    .set(ScriptTask::getUpdatedAt, new Date())
                    .eq(ScriptTask::getId, taskId)
                    .eq(ScriptTask::getStatus, "failed"));
            /* 子任务：把上一轮落成 failed 的行拉回 running（任务中心折叠后父卡下不再是红行）。
               ⚠️ 这里不能用 markStage —— 它对 running 目标带 `.eq(status,'running')` 条件，
               failed 行永远匹配不上（那是防「覆盖用户取消」的保护，此处场景不同）。 */
            scriptTaskMapper.update(null, new LambdaUpdateWrapper<ScriptTask>()
                    .set(ScriptTask::getStatus, "running")
                    .set(ScriptTask::getCurrentStep, "重试中")
                    .set(ScriptTask::getDone, 0)
                    .set(ScriptTask::getUpdatedAt, new Date())
                    .eq(ScriptTask::getParentId, taskId)
                    .eq(ScriptTask::getStatus, "failed"));
        } catch (RuntimeException e) {
            releaseLock(projectId);
            runningParents.remove(taskId);
            /* 状态没翻成功 → 钱必须退（预扣已经发生） */
            try {
                billing.refundAll(user.id(), projectId, estCost, nz(task.getModelName()), "重试受理失败");
            } catch (Exception be) {
                log.error("[v194] 重试受理失败退款异常 task={} err={}", taskId, be.toString());
            }
            throw e;
        }
        String userId = user.id();
        String tenantId = user.tenantId();
        final int fEstCost = estCost;
        Thread t = new Thread(() -> runRetryAsync(userId, tenantId, projectId, taskId, targets, ctx,
                draftStage, polishStage, fEstCost, nz(task.getModelName())),
                "script-retry-" + taskId.substring(0, 8));
        t.setDaemon(true);
        t.start();
        log.info("[v194] 重试受理 task={} project={} 补跑集={} estCost={} 需初稿={}",
                taskId, projectId, wantEps, estCost, needDraft);
        return new Dtos.ScriptRetryResp(true, taskId, wantEps,
                needDraft ? "full" : "polish", estCost, balance(user.id()));
    }

    /**
     * [v194] 重试的后台执行：对每个待补集跑「初稿（按需）+ 精修」，然后结算收尾。
     *
     * <p>并发口径与首次一致（{@link #EPISODE_CONCURRENCY}）：集与集完全独立，
     * 每集只读写自己那集的 scenes（{@code replaceScenes} 按 episodeId 隔离）。
     */
    private void runRetryAsync(String userId, String tenantId, String projectId, String parentTaskId,
                               List<Episode> targets, ScriptWorkflowService.RetryContext ctx,
                               ScriptWorkflowStage draftStage, ScriptWorkflowStage polishStage,
                               int estCost, String fallbackModelName) {
        long t0 = System.currentTimeMillis();
        final java.util.concurrent.atomic.AtomicInteger usedAcc = new java.util.concurrent.atomic.AtomicInteger(0);
        final java.util.concurrent.atomic.AtomicInteger doneAcc = new java.util.concurrent.atomic.AtomicInteger(0);
        final java.util.concurrent.atomic.AtomicReference<String> provRef = new java.util.concurrent.atomic.AtomicReference<>("");
        final java.util.concurrent.atomic.AtomicReference<String> modelRef = new java.util.concurrent.atomic.AtomicReference<>("");
        final java.util.concurrent.atomic.AtomicReference<Exception> firstErr = new java.util.concurrent.atomic.AtomicReference<>();
        final java.util.Set<Integer> failedEps = java.util.concurrent.ConcurrentHashMap.newKeySet();
        try {
            Project project = projectMapper.selectById(projectId);
            if (project == null) {
                throw new com.yingju.common.ApiException(404, "项目不存在");
            }
            String[] ci = creativeInput(project);
            final String fLogline = ci[0];
            final String fBackground = ci[1];
            final int fTotal = totalEpisodes(projectId, targets);
            int conc = Math.min(EPISODE_CONCURRENCY, Math.max(1, targets.size()));
            java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(conc, r -> {
                Thread th = new Thread(r, "script-retry-ep");
                th.setDaemon(true);
                return th;
            });
            try {
                List<java.util.concurrent.Future<?>> futs = new java.util.ArrayList<>();
                for (int i = 0; i < targets.size(); i++) {
                    final int idx = i;
                    futs.add(pool.submit(() -> {
                        if (firstErr.get() != null) {
                            return;
                        }
                        Episode ep = targets.get(idx);
                        int epNo = ep.getEpisodeNo() == null ? idx + 1 : ep.getEpisodeNo();
                        String label = "第 " + epNo + " 集";
                        try {
                            /* 该集有没有幕，决定要不要先补初稿 —— 每次现查（不缓存），
                               因为并发下别的集可能刚写完（同一集的两次写入不会并发，池里一集只投一次） */
                            long cnt = sceneMapper.selectCount(new LambdaQueryWrapper<Scene>()
                                    .eq(Scene::getEpisodeId, ep.getId()));
                            if (cnt == 0 && draftStage != null) {
                                ScriptWorkflowService.Resolved rm =
                                        workflow.resolveModel(userId, draftStage.getModelCode());
                                modelRef.set(rm.modelName());
                                ScriptWorkflowService.Stage<WEp> sg = retryOnEmptyParse(
                                        () -> workflow.draft(rm, userId, fLogline, fBackground,
                                                ctx.outline(), ctx.beats(), epNo, fTotal),
                                        usedAcc, provRef, "重试 Step3 " + label + "初稿");
                                WEp drafted = sg.payload();
                                if (drafted == null) {
                                    throw new com.yingju.common.ApiException(502,
                                            "重试 Step3 " + label + "初稿无法解析" + retryHint());
                                }
                                workflow.replaceScenes(ep.getId(), drafted, new Date());
                                log.info("[v194] 重试补初稿完成集 {}（该集原本无幕）", epNo);
                            }
                            if (polishStage != null) {
                                ScriptWorkflowService.Resolved rm2 =
                                        workflow.resolveModel(userId, polishStage.getModelCode());
                                modelRef.set(rm2.modelName());
                                final WEp src = loadEpisode(ep.getId(), epNo);
                                if (src == null || src.scenes().isEmpty()) {
                                    throw new com.yingju.common.ApiException(502,
                                            "重试 Step4 " + label + "找不到初稿内容，无法精修");
                                }
                                ScriptWorkflowService.Stage<WEp> sg2 = retryOnEmptyParse(
                                        () -> workflow.polish(rm2, userId, fLogline, fBackground,
                                                ctx.beats(), epNo, src),
                                        usedAcc, provRef, "重试 Step4 " + label + "精修");
                                WEp polished = sg2.payload();
                                if (polished == null) {
                                    throw new com.yingju.common.ApiException(502,
                                            "重试 Step4 " + label + "精修无法解析" + retryHint());
                                }
                                workflow.replaceScenes(ep.getId(), polished, new Date());
                                /* 精修后标题/简介可能被模型优化，与首次路径一致地回写 */
                                Episode fresh = episodeMapper.selectById(ep.getId());
                                if (fresh != null) {
                                    String ti = nz(polished.title());
                                    if (!ti.isBlank()) {
                                        fresh.setTitle(ti);
                                    }
                                    String lg = nz(polished.logline());
                                    if (!lg.isBlank()) {
                                        fresh.setLogline(lg);
                                    }
                                    fresh.setUpdatedAt(new Date());
                                    episodeMapper.updateById(fresh);
                                }
                            }
                            int d = doneAcc.incrementAndGet();
                            updateParentProgress(parentTaskId,
                                    "重试 · 已完成 " + d + "/" + targets.size() + " 集", d, targets.size());
                        } catch (Exception ex) {
                            firstErr.compareAndSet(null, ex);
                            failedEps.add(epNo);
                        }
                    }));
                }
                for (java.util.concurrent.Future<?> f : futs) {
                    try {
                        f.get();
                    } catch (java.util.concurrent.ExecutionException ee) {
                        Throwable c = ee.getCause();
                        firstErr.compareAndSet(null,
                                c instanceof Exception ? (Exception) c : new RuntimeException(c));
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            } finally {
                pool.shutdown();
            }
            int usedTokens = usedAcc.get();
            String pv = provRef.get();
            String modelName = nz(modelRef.get()).isBlank() ? nz(fallbackModelName) : modelRef.get();
            Exception fe = firstErr.get();
            if (fe != null) {
                /* 又失败：把新的失败集号写回 failed_episodes（用户能再点一次重试） */
                if (usedTokens <= 0) {
                    usedTokens = ScriptGenBilling.estimateTokens(targets.size());
                }
                failAll(userId, projectId, parentTaskId, estCost, usedTokens, modelName, fe, tenantId,
                        new java.util.ArrayList<>(new java.util.TreeSet<>(failedEps)));
                return;
            }
            if (usedTokens <= 0) {
                usedTokens = ScriptGenBilling.estimateTokens(targets.size());
            }
            /* 刷新剧本快照：每集的幕数可能变了（补初稿的集从 0 幕变成 3-5 幕），
               不刷新的话剧本页/集列表上的「幕数」会显示旧值。 */
            List<Episode> allFresh = episodeMapper.selectList(new LambdaQueryWrapper<Episode>()
                    .eq(Episode::getProjectId, projectId).orderByAsc(Episode::getEpisodeNo));
            upsertScriptBasics(projectId, allFresh.size(), allFresh, ctx.outline(), ctx.brainstorm(),
                    ctx.beats(), new Date());
            long latency = System.currentTimeMillis() - t0;
            int balance = billing.settle(userId, projectId, estCost, usedTokens, tenantId, modelName,
                    pv, latency, "retry eps=" + targets.size());
            /* 收尾按**全剧集数**报完成（不是本次补跑的集数）——
               用户看到的是「这部剧本现在完整了」，而不是「补跑了 1 集」。 */
            finishParent(parentTaskId, allFresh.size(), allFresh.size(), balance, usedTokens);
            clearFailedEpisodes(parentTaskId);
            log.info("[v194] 重试完成 task={} project={} 补跑集={} tokens={} 耗时={}ms",
                    parentTaskId, projectId, targets.size(), usedTokens, latency);
        } catch (Exception e) {
            failAll(userId, projectId, parentTaskId, estCost, usedAcc.get(), nz(fallbackModelName), e,
                    tenantId, new java.util.ArrayList<>(new java.util.TreeSet<>(failedEps)));
        } finally {
            releaseLock(projectId);
            runningParents.remove(parentTaskId);
        }
    }

    /** 清空 failed_episodes（重试成功后调用：不让上一轮的失败集号被下一轮误用）。 */
    private void clearFailedEpisodes(String taskId) {
        try {
            scriptTaskMapper.update(null, new LambdaUpdateWrapper<ScriptTask>()
                    .set(ScriptTask::getFailedEpisodes, null)
                    .set(ScriptTask::getUpdatedAt, new Date())
                    .eq(ScriptTask::getId, taskId));
        } catch (Exception e) {
            /* 辅助字段，写不掉不影响结果（成功态下重试入口本来就不会再出现） */
            log.warn("[v194] 清空失败集号失败 task={} err={}", taskId, e.toString());
        }
    }

    /** 解析 failed_episodes 的 JSON 数组（脏值/非数组/解析异常一律返回空列表，由调用方判「不可重试」）。 */
    private List<Integer> parseEpisodesJson(String raw) {
        List<Integer> out = new java.util.ArrayList<>();
        if (raw == null || raw.isBlank()) {
            return out;
        }
        try {
            com.fasterxml.jackson.databind.JsonNode n = om.readTree(raw);
            if (n != null && n.isArray()) {
                for (com.fasterxml.jackson.databind.JsonNode e : n) {
                    if (e != null && e.isNumber()) {
                        out.add(e.asInt());
                    } else if (e != null && e.isTextual()) {
                        try {
                            out.add(Integer.parseInt(e.asText().trim()));
                        } catch (NumberFormatException ignore) {
                            /* 单条脏值跳过，不能因为一条坏数据让整次重试不可用 */
                        }
                    }
                }
            }
        } catch (Exception e) {
            log.warn("[v194] failed_episodes 解析失败 raw={} err={}", raw, e.toString());
        }
        return out;
    }

    /** 项目当前总集数（用于重试收尾时报「全剧集数」，取不到时退化成本次补跑集数）。 */
    private int totalEpisodes(String projectId, List<Episode> fallback) {
        try {
            Long n = episodeMapper.selectCount(new LambdaQueryWrapper<Episode>()
                    .eq(Episode::getProjectId, projectId));
            if (n != null && n > 0) {
                return n.intValue();
            }
        } catch (Exception ignore) {
            /* 只是展示口径，查不到就用兜底值 */
        }
        return fallback == null ? 0 : fallback.size();
    }

    /**
     * 与首次生成**完全一致**的「一句话概括 + 背景」创作输入口径（首跑见 {@link #runAsyncInner} 的长注释）。
     *
     * <p>为什么要抽出来而不是复制：重试与首跑若口径不一致，同一集会被两种「设定」写出两套风格
     * （首跑用用户原话、重试用被 AI 覆盖过的 logline），剧情会接不上。
     * 口径三原则：① 只信 `*_original` 列；② 回落时剥 AI 段；③ 都没有才读旧数据。
     *
     * @return {@code [logline, background]}
     */
    private String[] creativeInput(Project project) {
        String logline = nz(project.getLoglineOriginal());
        String background = nz(project.getBackgroundOriginal());
        if (logline.isBlank()) {
            logline = WorkflowModels.stripAiSections(nz(project.getLogline()));
        }
        if (background.isBlank()) {
            background = WorkflowModels.stripAiSections(nz(project.getBackground()));
        }
        if (logline.isBlank()) {
            logline = legacyLogline(project.getId());
        }
        return new String[]{logline, background};
    }

    /* ================= 落库辅助 ================= */

    /** Step2 规划 → 集骨架（清空旧集后按 1..total 重建，缺规划的行也建出来保证集数守恒） */
    private List<Episode> insertEpisodes(String projectId, int total, BeatSheet beats, Date now) {
        List<Episode> out = new java.util.ArrayList<>();
        for (int i = 1; i <= total; i++) {
            BeatEpisode b = beats == null ? null : beats.byNo(i);
            Episode row = new Episode();
            row.setId(com.yingju.util.Secure.uuid());
            row.setProjectId(projectId);
            row.setEpisodeNo(i);
            row.setTitle(b == null || nz(b.title()).isBlank() ? "第" + i + "集" : b.title());
            row.setLogline(b == null ? "" : nz(b.hook()).isBlank() ? nz(b.intro()) : b.hook());
            row.setCoreConflict(b == null ? "" : nz(b.coreConflict()));
            row.setPositioning(b == null ? "" : nz(b.emotion()));
            row.setCreatedAt(now);
            row.setUpdatedAt(now);
            episodeMapper.insert(row);
            out.add(row);
        }
        return out;
    }

    /** 从 DB 把某一集读回成 WEp（Step4 的输入；也是「Step3 关掉时自动用现有幕当输入」的支撑） */
    private WEp loadEpisode(String episodeId, int episodeNo) {
        Episode e = episodeMapper.selectById(episodeId);
        if (e == null) {
            return null;
        }
        List<Scene> scenes = sceneMapper.selectList(new LambdaQueryWrapper<Scene>()
                .eq(Scene::getEpisodeId, episodeId)
                .orderByAsc(Scene::getSceneNo));
        List<WorkflowModels.WSc> out = new java.util.ArrayList<>();
        for (Scene s : scenes) {
            /* [v193-需求1] 把 place 一并读回 —— Step4 精修要拿到初稿判定的地点；
               老项目 place 为 null → 这里给 ""（与同级字段同口径），落库侧 blankToNull 再写 NULL。 */
            out.add(new WorkflowModels.WSc(s.getSceneNo() == null ? 0 : s.getSceneNo(), nz(s.getTitle()),
                    nz(s.getPlace()),
                    nz(s.getDayNight()), nz(s.getIndoorOutdoor()),
                    parseJsonArray(s.getCharacters()), parseJsonArray(s.getProps()),
                    nz(s.getContent()), nz(s.getSummary()), nz(s.getEndState()), nz(s.getShootNotes()),
                    List.of()));
        }
        return new WEp(episodeNo, nz(e.getTitle()), nz(e.getLogline()), nz(e.getCoreConflict()),
                nz(e.getPositioning()), out);
    }

    /** 写 scripts 快照：不覆盖 logline（那是项目级信息），只维护 episodes 清单 + outline/beatSheet */
    private void upsertScriptBasics(String projectId, int total, List<Episode> eps, String outline,
                                    String brainstormText, BeatSheet beats, Date now) {
        workflow.writeOutlineSnapshot(projectId, outline, brainstormText, beats, now);
        Script s = scriptMapper.selectById(projectId);
        if (s == null) {
            return;
        }
        try {
            com.fasterxml.jackson.databind.node.ObjectNode content = s.getContent() == null
                    || s.getContent().isBlank()
                    ? com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode()
                    : (com.fasterxml.jackson.databind.node.ObjectNode) new com.fasterxml.jackson.databind.ObjectMapper()
                    .readTree(s.getContent());
            com.fasterxml.jackson.databind.node.ArrayNode arr = content.putArray("episodes");
            for (Episode e : eps) {
                long cnt = sceneMapper.selectCount(new LambdaQueryWrapper<Scene>()
                        .eq(Scene::getEpisodeId, e.getId()));
                com.fasterxml.jackson.databind.node.ObjectNode o = arr.addObject();
                o.put("episodeNo", e.getEpisodeNo());
                o.put("title", nz(e.getTitle()));
                o.put("logline", nz(e.getLogline()));
                o.put("scenes", cnt);
            }
            if (!content.hasNonNull("title")) {
                content.put("title", total + "集短剧");
            }
            s.setContent(content.toString());
            s.setTotalEpisodes(total);
            s.setActualEpisodes(eps.size());
            s.setUpdatedAt(now);
            scriptMapper.updateById(s);
        } catch (Exception ex) {
            log.warn("[v184] 快照刷新失败 project={} err={}", projectId, ex.toString());
        }
    }

    private void deleteEpisodesCascade(String projectId) {
        List<Episode> eps = episodeMapper.selectList(new LambdaQueryWrapper<Episode>()
                .eq(Episode::getProjectId, projectId));
        List<String> ids = new java.util.ArrayList<>();
        for (Episode e : eps) {
            ids.add(e.getId());
        }
        if (!ids.isEmpty()) {
            List<Scene> scenes = sceneMapper.selectList(new LambdaQueryWrapper<Scene>()
                    .in(Scene::getEpisodeId, ids));
            List<String> sceneIds = new java.util.ArrayList<>();
            for (Scene s : scenes) {
                sceneIds.add(s.getId());
            }
            if (!sceneIds.isEmpty()) {
                projectService.deleteShotsStorage(new LambdaQueryWrapper<com.yingju.entity.Shot>()
                        .in(com.yingju.entity.Shot::getSceneId, sceneIds));
            }
            sceneMapper.delete(new LambdaQueryWrapper<Scene>().in(Scene::getEpisodeId, ids));
        }
        episodeMapper.delete(new LambdaQueryWrapper<Episode>().eq(Episode::getProjectId, projectId));
    }

    private void tryAutoAsset(String userId, String projectId, String assetModel) {
        try {
            User u = userMapper.selectById(userId);
            if (u == null) {
                return;
            }
            LoginUser lu = new LoginUser(u.getId(), nz(u.getUsername()), nz(u.getNickname()), u.getTenantId(),
                    nz(u.getRole()), u.getCredits() == null ? 0 : u.getCredits(), nz(u.getMemberLevel()),
                    nz(u.getStatus()));
            Dtos.BatchGenReq req = new Dtos.BatchGenReq(projectId, null,
                    assetModel == null || assetModel.isBlank() ? null : assetModel, null);
            assetService.scheduleBatch(lu, req);
        } catch (Exception e) {
            log.warn("[v184] 自动资产生成触发失败 project={} err={}", projectId, e.getMessage());
        }
    }

    /* ================= 闸门 / 任务 ================= */

    /**
     * 抢单飞闸门：靠 script_gen_locks 主键冲突。
     *
     * <p>为什么不用内存 Map：进程级，同机双实例会被穿透（第二个实例自己的 Map 里没这个 key → 放行）。
     * 表主键是数据库级的，天然跨实例。
     */
    private boolean acquireLock(String projectId, String taskId, String userId) {
        try {
            return scriptLockMapper.acquire(projectId, taskId, userId, new Date()) > 0;
        } catch (org.springframework.dao.DuplicateKeyException e) {
            /* [v184-P0] 抢锁失败 ≠ 一定有人在跑 —— 可能是**孤儿闸门**（进程被杀留下的残留行）。
               必须辨一次，否则项目被永久锁死、用户自己无法恢复（实测踩到：失败任务卡着 409）。
               判据：持有者任务既不在本进程 runningParents（不是我在跑），DB 里也不是 running（推进者已死）
                     → 孤儿 → 删掉重抢（只重试一次，避免死循环）。 */
            if (reclaimOrphanLock(projectId, taskId, userId)) {
                log.info("[v184-P0] 检测到孤儿闸门并已接管 project={} newTask={}", projectId, taskId);
                return true;
            }
            return false;
        } catch (Exception e) {
            /* 表不存在等异常：不能因此把功能堵死 → 放行并告警
               （迁移没跑时的降级；重复提交风险由前端按钮防抖 + 后端参数校验兜） */
            log.warn("[v184] 抢锁异常（降级放行）project={} err={}", projectId, e.toString());
            return true;
        }
    }

    /**
     * [v184-P0] 孤儿闸门判定 + 接管：返回 true 表示「原持有者是死的，我已删掉残留行并抢到锁」。
     *
     * <p>保守原则：**只要存疑就认为不是孤儿**（返回 false），绝不去抢一个可能真在跑的锁 ——
     * 误抢的代价是双倍扣费 + 重复落库，比 409 严重得多。因此要求「两个判据同时成立」：
     * <ol>
     *   <li>持有者任务不在本进程 {@code runningParents}（排除「我自己正在跑」）；</li>
     *   <li>DB 里该任务 status 不是 running（推进者已消失：进程重启/线程已结束）。</li>
     * </ol>
     * 另外拿不到锁持有者信息（行已被别人删掉等）时也重试一次抢占 —— 那种情况下抢失败会再次抛冲突，
     * 无害。
     */
    private boolean reclaimOrphanLock(String projectId, String newTaskId, String userId) {
        try {
            java.util.Map<String, Object> lock = scriptLockMapper.selectLock(projectId);
            if (lock == null) {
                /* 行在抛冲突后又被释放了（极小概率竞态）→ 直接重抢一次 */
                return scriptLockMapper.acquire(projectId, newTaskId, userId, new Date()) > 0;
            }
            Object holder = lock.get("taskId");
            String holderTask = holder == null ? null : holder.toString();
            if (holderTask == null || holderTask.isBlank()) {
                /* 无持有者信息（历史数据/手工插入）→ 视作孤儿 */
                scriptLockMapper.release(projectId);
                return scriptLockMapper.acquire(projectId, newTaskId, userId, new Date()) > 0;
            }
            if (runningParents.contains(holderTask)) {
                return false;   /* 本进程正在跑 → 真占用，不能抢 */
            }
            if (scriptLockMapper.countRunningTask(holderTask) > 0) {
                return false;   /* 任务还是 running（可能是另一实例/重启前遗留的活任务）→ 保守不抢 */
            }
            log.warn("[v184-P0] 闸门持有任务已非 running，判定为孤儿：holder={} project={}", holderTask, projectId);
            scriptLockMapper.release(projectId);
            return scriptLockMapper.acquire(projectId, newTaskId, userId, new Date()) > 0;
        } catch (org.springframework.dao.DuplicateKeyException e) {
            return false;       /* 重抢又冲突 = 别人刚抢到 → 正常拒绝 */
        } catch (Exception e) {
            log.warn("[v184-P0] 孤儿闸门判定异常（保守处理：不接管）project={} err={}", projectId, e.toString());
            return false;
        }
    }

    /**
     * [v184-P0] 启动自清理：把「进程被杀留下的孤儿闸门」全部删掉。
     *
     * <p>为什么必须在启动时清：进程刚起来，本进程**没有任何** runningParents →
     * 此刻表里所有闸门行必然都是上一世（或更早）的残留。留着就会让对应项目
     * 永远 409，用户无论怎么重试都生成不了剧本。
     *
     * <p>为什么不是「把 status=running 的任务标 failed」：那部分由
     * {@code PipelineService.reconcileOrphanTasksOnStartup()} 负责（它管 script_tasks 状态），
     * 本方法只负责**闸门**这一张表 —— 职责单一，互不干扰（那边的判据是 pipeline_id，
     * 对剧本五阶段任务不适用，所以这里必须单独清一次）。
     *
     * <p>由 {@code YingjuApplication.main} 调用，失败不阻断启动（与既有自恢复同风格）。
     */
    public void releaseOrphanLocksOnStartup() {
        try {
            List<java.util.Map<String, Object>> locks = scriptLockMapper.selectAllLocks();
            if (locks == null || locks.isEmpty()) {
                return;
            }
            int n = 0;
            for (java.util.Map<String, Object> l : locks) {
                Object pid = l.get("projectId");
                if (pid == null) {
                    continue;
                }
                scriptLockMapper.release(pid.toString());
                n++;
            }
            log.info("[v184-P0] 启动自清理：删除孤儿闸门 {} 条（进程重启后旧锁必然失效）", n);
        } catch (Exception e) {
            log.warn("[v184-P0] 启动清理孤儿闸门失败（不阻断启动）: {}", e.getMessage());
        }
    }

    private void releaseLock(String projectId) {
        try {
            scriptLockMapper.release(projectId);
        } catch (Exception e) {
            log.warn("[v184] 释放锁失败 project={} err={}", projectId, e.toString());
        }
    }

    /* ================= [v184] 取消（协作式） ================= */

    /** 边界检查：是否已被用户取消（是则打日志，调用方负责收尾） */
    private boolean checkCancelled(String parentTaskId, String where) {
        /* 双判据：
           ① 内存标记（markCancelled，零延迟，取消请求线程与本线程同进程时立即生效）；
           ② DB 状态（script_tasks.status=suspended）—— 兜住「取消接口没走到 markCancelled」
              以及多实例部署下本进程内存看不到的情况。
           两者取或：任一命中即认为已取消。DB 查询只在边界调用（每阶段/每集一次，共 ≤15 次），
           开销相对 LLM 调用可忽略。 */
        boolean hit = isCancelled(parentTaskId) || isCancelledInDb(parentTaskId);
        if (hit) {
            log.info("[v184] 检测到取消，在边界停止 parent={} where={}", parentTaskId, where);
        }
        return hit;
    }

    /** 读 DB 判取消（异常降级为「未取消」，不能因查询失败把正常任务停掉） */
    private boolean isCancelledInDb(String parentTaskId) {
        if (parentTaskId == null || parentTaskId.isBlank()) {
            return false;
        }
        try {
            ScriptTask t = scriptTaskMapper.selectById(parentTaskId);
            return t != null && ("suspended".equals(nz(t.getStatus())) || "cancelled".equals(nz(t.getStatus())));
        } catch (Exception e) {
            log.warn("[v184] 取消状态查询失败 parent={} err={}", parentTaskId, e.toString());
            return false;
        }
    }

    /**
     * 取消后的收尾：按**已消耗 token** 结账 + 剩余预扣退款 + 落任务终态。
     *
     * <p>语义与「失败」明确区分：取消是用户主动行为，不写 failed 日志、不退全款
     * （已跑的部分确实烧了 token），任务状态落 {@code suspended}（前端显示「已取消」）。
     *
     * @param epRows 若已完成集骨架落库，传进来把快照收尾；否则传 null（未落库，无需收尾）
     */
    private void settleCancelled(String userId, String tenantId, String projectId, String parentTaskId,
                                 int estCost, int usedTokens, String modelName, long t0) {
        settleCancelled(userId, tenantId, projectId, parentTaskId, estCost, usedTokens, modelName, t0,
                null, "", "", null);
    }

    private void settleCancelled(String userId, String tenantId, String projectId, String parentTaskId,
                                 int estCost, int usedTokens, String modelName, long t0,
                                 List<Episode> epRows, String outline, String brainstormText, BeatSheet beats) {
        long latency = System.currentTimeMillis() - t0;
        try {
            /* 已落库的集（Step3 跑了一部分就取消）→ 刷新快照，让剧本页看到已完成的部分，
                 而不是空白。未落库（Step2 前取消）则不动项目数据。 */
            if (epRows != null && !epRows.isEmpty()) {
                upsertScriptBasics(projectId, epRows.size(), epRows, nz(outline), nz(brainstormText),
                        beats, new Date());
            }
        } catch (Exception e) {
            log.warn("[v184] 取消收尾快照失败 project={} err={}", projectId, e.toString());
        }
        try {
            if (usedTokens <= 0) {
                billing.refundAll(userId, projectId, estCost, modelName, "用户取消");
            } else {
                billing.settlePartialThenFail(userId, projectId, estCost, usedTokens, tenantId,
                        modelName, "", latency, "用户取消（已消耗部分按实结算）");
            }
        } catch (Exception e) {
            log.error("[v184] 取消退款异常 project={} err={}", projectId, e.toString());
        }
        /* 子任务：把还挂着的 running/pending 落成 suspended（已 done 的保住不动） */
        try {
            scriptTaskMapper.update(null, new LambdaUpdateWrapper<ScriptTask>()
                    .set(ScriptTask::getStatus, "suspended")
                    .set(ScriptTask::getCurrentStep, "已取消")
                    .set(ScriptTask::getUpdatedAt, new Date())
                    .eq(ScriptTask::getParentId, parentTaskId)
                    .in(ScriptTask::getStatus, "running", "pending"));
        } catch (Exception e) {
            log.warn("[v184] 取消子任务状态失败 parent={} err={}", parentTaskId, e.toString());
        }
        try {
            scriptTaskMapper.update(null, new LambdaUpdateWrapper<ScriptTask>()
                    .set(ScriptTask::getStatus, "suspended")
                    .set(ScriptTask::getCurrentStep, "已取消")
                    .set(ScriptTask::getError, null)
                    .set(ScriptTask::getUpdatedAt, new Date())
                    .eq(ScriptTask::getId, parentTaskId));
        } catch (Exception e) {
            log.warn("[v184] 取消父任务状态失败 parent={} err={}", parentTaskId, e.toString());
        }
        releaseLock(projectId);  /* 可留：runAsync 的 finally 也会释放（幂等），这里提前释放让用户能立刻重试 */
        cancelledTasks.remove(parentTaskId);   /* 清理内存标记，避免同 id 重跑被误判 */
        log.info("[v184] 五阶段已取消 project={} task={} tokens={} 耗时={}ms",
                projectId, parentTaskId, usedTokens, latency);
    }

    private void createTasks(LoginUser user, Project project, String parentId, int total,
                             String modelCode, int estCost) {
        List<ScriptWorkflowStage> stages = workflow.effectiveStages();
        Date now = new Date();
        for (ScriptWorkflowStage st : stages) {
            ScriptTask child = new ScriptTask();
            child.setId(com.yingju.util.Secure.uuid());
            child.setUserId(user.id());
            child.setProjectId(project.getId());
            child.setParentId(parentId);
            child.setModelName(st.getModelCode() == null ? nz(modelCode) : st.getModelCode());
            child.setTaskLabel("剧本·" + nz(st.getStageName()));
            child.setTotal(st.getPerEpisode() != null && st.getPerEpisode() == 1 ? total : 1);
            child.setDone(0);
            child.setCurrentStep("等待中");
            child.setStatus("running");
            child.setCreatedAt(now);
            child.setUpdatedAt(now);
            scriptTaskMapper.insert(child);
        }
    }

    /** 录子任务进度（按 parentId + stageCode 定位子任务；stageCode 没落到列上，用 taskLabel 前缀匹配） */
    /**
     * [v185] 父卡标题：按**启用中的阶段数**动态生成（6 个阶段 → 「剧本生成（六阶段）」）。
     *
     * <p>为什么不能继续写死：新增第 6 步「角色描绘」后，写死的「五阶段」会与任务中心里
     * 实际列出的子任务行数对不上 —— 用户看到 6 行却说是五阶段，会以为少跑了一步或多跑了一步。
     * 读配置失败时退化成「剧本生成」（不阻断受理）。
     */
    private String stageCountLabel() {
        int n = 0;
        try {
            n = workflow.effectiveStages().size();
        } catch (Exception ignore) {
            /* 标题只是展示，读配置异常不该阻断提交 */
        }
        if (n <= 0) {
            return "剧本生成";
        }
        return "剧本生成（" + cnNum(n) + "阶段）";
    }

    private static String cnNum(int n) {
        String[] cn = {"零", "一", "二", "三", "四", "五", "六", "七", "八", "九", "十"};
        return n >= 0 && n < cn.length ? cn[n] : String.valueOf(n);
    }

    /**
     * [v184-并发] 父卡进度文案的「阶段名」部分。
     *
     * <p>并发后不再有「当前正在第几集」的概念（4 集在同时跑），所以文案从
     * 「第 4 步 · 写第 9/10 集」改成「第 4-5 步 · 已完成 n/N 集」。
     * 只开一步时退化成「第 4 步 · 已完成…」，信息不丢。
     */
    private String parentStepLabel(boolean canDraft, boolean canPolish) {
        if (canDraft && canPolish) {
            return "第 4-5 步";
        }
        if (canDraft) {
            return "第 4 步";
        }
        return "第 5 步";
    }

    /**
     * 写子任务进度。
     *
     * <p>⚠️ 必须先读再按现状判断，不能无脑 `updateById`：并发下在飞线程会用
     * 「running」覆盖用户刚落的 suspended（用户看到「已取消」又变「进行中」）。
     * 这里用带状态的 UPDATE —— 目标状态是 running 时要求当前也是 running；
     * 目标状态是终态时无条件写（终态优先级更高，允许 running/suspended → done/failed）。
     */
    private void markStage(String parentId, ScriptWorkflowStage st, String status, String step,
                           int done, int total) {
        try {
            List<ScriptTask> rows = scriptTaskMapper.selectList(new LambdaQueryWrapper<ScriptTask>()
                    .eq(ScriptTask::getParentId, parentId)
                    .likeRight(ScriptTask::getTaskLabel, "剧本·" + nz(st.getStageName())));
            for (ScriptTask t : rows) {
                LambdaUpdateWrapper<ScriptTask> w = new LambdaUpdateWrapper<ScriptTask>()
                        .set(ScriptTask::getStatus, status)
                        .set(ScriptTask::getCurrentStep, step)
                        .set(ScriptTask::getDone, done)
                        .set(ScriptTask::getUpdatedAt, new Date())
                        .eq(ScriptTask::getId, t.getId());
                if (total > 0) {
                    w.set(ScriptTask::getTotal, total);
                }
                if ("running".equals(status)) {
                    /* 只在「本来就在跑」时才写 running —— 防覆盖用户取消 */
                    w.eq(ScriptTask::getStatus, "running");
                }
                scriptTaskMapper.update(null, w);
            }
        } catch (Exception e) {
            log.warn("[v184] 子任务进度写入失败 parent={} stage={} err={}", parentId, st.getStageCode(), e.toString());
        }
    }

    private void updateParentProgress(String taskId, String step, int done, int total) {
        try {
            /* [v184] 🔴 必须带 `.eq(status,"running")`：否则用户点了取消（落成 suspended）之后，
               在飞的并发子线程仍会写一次进度，把状态**翻回 running**，
               用户看到「已取消」又变成「进行中」会以为取消没生效。
               进度是「锦上添花」，绝不能覆盖用户意图 —— 所以宁可这次进度写不进去。 */
            scriptTaskMapper.update(null, new LambdaUpdateWrapper<ScriptTask>()
                    .set(ScriptTask::getCurrentStep, step)
                    .set(ScriptTask::getStatus, "running")
                    .set(ScriptTask::getDone, done)
                    .set(ScriptTask::getTotal, total)
                    .set(ScriptTask::getUpdatedAt, new Date())
                    .eq(ScriptTask::getId, taskId)
                    .eq(ScriptTask::getStatus, "running"));
        } catch (Exception e) {
            log.warn("[v184] 父任务进度写入失败 task={} err={}", taskId, e.toString());
        }
    }

    private void finishParent(String taskId, int done, int total, int balance, int tokens) {
        try {
            /* [v184] 🔴 必须带 `.eq(status,"running")` 条件 —— 否则「用户刚点取消」与
               「线程刚跑完」并发时，这里会把已落成 suspended 的任务**覆盖回 done**，
               用户看到的取消就白点了（ShotGenService.patchTaskNonOverwriting 的同一教训）。 */
            scriptTaskMapper.update(null, new LambdaUpdateWrapper<ScriptTask>()
                    .set(ScriptTask::getStatus, "done")
                    .set(ScriptTask::getCurrentStep, "完成 · 消耗 " + tokens + " tokens")
                    .set(ScriptTask::getDone, done)
                    .set(ScriptTask::getTotal, total)
                    .set(ScriptTask::getError, null)
                    .set(ScriptTask::getUpdatedAt, new Date())
                    .eq(ScriptTask::getId, taskId)
                    .eq(ScriptTask::getStatus, "running"));
        } catch (Exception e) {
            log.warn("[v184] 父任务收尾失败 task={} err={}", taskId, e.toString());
        }
    }

    private void failAll(String userId, String projectId, String parentId, int estCost, int usedTokens,
                         String modelName, Exception e) {
        failAll(userId, projectId, parentId, estCost, usedTokens, modelName, e, null, null);
    }

    /**
     * 失败收口：结算 → 子任务落 failed → 父任务落 failed。
     *
     * @param failedEpisodes [v194] 本轮失败的集号（可为 null）。
     *                       非空时写入 {@code script_tasks.failed_episodes}，
     *                       供重试接口**只补跑这几集**；null/空表示失败不在「按集循环」内
     *                       （如 Step0/1/2 解析失败），此时不写该列 —— 那种情况整个前置链路都要重跑。
     */
    private void failAll(String userId, String projectId, String parentId, int estCost, int usedTokens,
                         String modelName, Exception e, String tenantId, List<Integer> failedEpisodes) {
        String reason = e instanceof com.yingju.common.ApiException
                ? nz(e.getMessage()) : "五阶段生成异常：" + e.getClass().getSimpleName();
        try {
            if (usedTokens <= 0) {
                /* 一点都没产出：全额退款（不能按「最小 1 积分」收钱） */
                billing.refundAll(userId, projectId, estCost, modelName, reason);
            } else {
                /* 已产出部分：按真实消耗结算，剩余退回 */
                /* [v184] 传 tenantId（此前传 null → 租户配额漏计，与成功路径口径不一致） */
                billing.settlePartialThenFail(userId, projectId, estCost, usedTokens, tenantId,
                        modelName, "", 0, reason);
            }
        } catch (Exception be) {
            log.error("[v184] 失败退款异常 project={} err={}", projectId, be.toString());
        }
        try {
            scriptTaskMapper.update(null, new LambdaUpdateWrapper<ScriptTask>()
                    .set(ScriptTask::getStatus, "failed")
                    .set(ScriptTask::getCurrentStep, "生成失败")
                    .set(ScriptTask::getError, reason)
                    .set(ScriptTask::getUpdatedAt, new Date())
                    .eq(ScriptTask::getParentId, parentId)
                    .eq(ScriptTask::getStatus, "running"));
        } catch (Exception ignored) {
            // 子任务状态更新失败不掩盖主错误
        }
        failTask(parentId, reason);
        /* [v194] 落「失败集号」——重试接口据此只补跑这几集（已成功的集不重跑、不重复扣费）。
           放在 failTask 之后、且**独立 try**：这是重试的辅助信息，写不进去也不能影响失败收口本身
           （失败收口是「钱与状态」的正事，绝不能因为一个辅助列的写入失败而中断）。 */
        if (failedEpisodes != null && !failedEpisodes.isEmpty()) {
            try {
                com.fasterxml.jackson.databind.node.ArrayNode arr = om.createArrayNode();
                for (Integer ep : failedEpisodes) {
                    if (ep != null) {
                        arr.add(ep);
                    }
                }
                scriptTaskMapper.update(null, new LambdaUpdateWrapper<ScriptTask>()
                        .set(ScriptTask::getFailedEpisodes, arr.toString())
                        .set(ScriptTask::getUpdatedAt, new Date())
                        .eq(ScriptTask::getId, parentId));
                log.warn("[v194] 已记录失败集号 task={} eps={}（重试时只补跑这几集）", parentId, arr);
            } catch (Exception ex) {
                log.error("[v194] 失败集号写入异常（不影响失败收口）task={} err={}", parentId, ex.toString());
            }
        }
        log.error("[v184] 五阶段失败 project={} task={} err={}", projectId, parentId, reason, e);
    }

    private void failTask(String taskId, String reason) {
        try {
            scriptTaskMapper.update(null, new LambdaUpdateWrapper<ScriptTask>()
                    .set(ScriptTask::getStatus, "failed")
                    .set(ScriptTask::getCurrentStep, "生成失败")
                    .set(ScriptTask::getError, com.yingju.service.workflow.WorkflowModels.cut(reason, 200))
                    .set(ScriptTask::getUpdatedAt, new Date())
                    .eq(ScriptTask::getId, taskId));
        } catch (Exception ignored) {
            // 任务状态写不进去也不能再抛：这里已是最后兜底
        }
    }

    private void patch(String taskId, String status, String step, int done, int total, String error) {
        updateParentProgress(taskId, step, done, total);
        if (error != null) {
            failTask(taskId, error);
        }
    }

    private int balance(String userId) {
        User u = userMapper.selectById(userId);
        return u == null || u.getCredits() == null ? 0 : u.getCredits();
    }

    /* ================= 文本/统计工具 ================= */

    private static ScriptWorkflowStage find(List<ScriptWorkflowStage> stages, String code) {
        for (ScriptWorkflowStage s : stages) {
            if (code.equals(s.getStageCode())) {
                return s;
            }
        }
        return null;
    }

    private static String beatsText(BeatSheet b) {
        if (b == null || b.episodes() == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (BeatEpisode e : b.episodes()) {
            sb.append(nz(e.title())).append(nz(e.emotion())).append(nz(e.hook()))
                    .append(nz(e.coreConflict())).append(nz(e.intro()));
        }
        return sb.toString();
    }

    private static String planText(BeatSheet b, int no) {
        return b == null ? "" : b.planText(no);
    }

    private static String scenesText(WEp e) {
        if (e == null || e.scenes() == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (WorkflowModels.WSc s : e.scenes()) {
            sb.append(nz(s.content()));
        }
        return sb.toString();
    }

    /**
     * token 兜底估算（仅当上游没返回 total_tokens 时使用）。
     * 公式与 {@code ScriptGenService} 在无用量时的兜底**完全一致**（1.6 字符/token），
     * 保证两条路径对同一份内容算出同一个数。
     */
    private static int estimateTokens(String in, String out) {
        int chars = (in == null ? 0 : in.length()) + (out == null ? 0 : out.length());
        return Math.max(1, (int) Math.ceil(chars / 1.6));
    }

    /** [v185] 子任务行 current_step 的短文案截断（列宽有限，异常长消息会把进度行挤爆）。 */
    private static String cutForStep(String s, int max) {
        String t = nz(s).replace('\n', ' ').trim();
        if (t.length() <= max) {
            return t;
        }
        return t.substring(0, max) + "…";
    }

    private static List<String> parseJsonArray(String raw) {
        List<String> out = new java.util.ArrayList<>();
        if (raw == null || raw.isBlank()) {
            return out;
        }
        try {
            com.fasterxml.jackson.databind.JsonNode n = new com.fasterxml.jackson.databind.ObjectMapper().readTree(raw);
            if (n.isArray()) {
                for (com.fasterxml.jackson.databind.JsonNode x : n) {
                    String v = x.asText();
                    if (v != null && !v.isBlank()) {
                        out.add(v.trim());
                    }
                }
            }
        } catch (Exception ignored) {
            // 非 JSON 的历史数据（早期用逗号分隔）→ 按分隔符兜底
            for (String p : raw.split("[,，、]")) {
                if (!p.isBlank()) {
                    out.add(p.trim());
                }
            }
        }
        return out;
    }

    private String legacyLogline(String projectId) {
        try {
            Script s = scriptMapper.selectById(projectId);
            if (s == null || s.getContent() == null || s.getContent().isBlank()) {
                return "";
            }
            com.fasterxml.jackson.databind.JsonNode n = new com.fasterxml.jackson.databind.ObjectMapper()
                    .readTree(s.getContent()).path("logline");
            return n.isMissingNode() || n.isNull() ? "" : nz(n.asText());
        } catch (Exception e) {
            return "";
        }
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }
}
