package com.yingju.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yingju.common.ApiException;
import com.yingju.dto.Dtos;
import com.yingju.entity.Episode;
import com.yingju.entity.Project;
import com.yingju.entity.RenderOutput;
import com.yingju.entity.RenderTimeline;
import com.yingju.entity.Scene;
import com.yingju.entity.Shot;
import com.yingju.mapper.EpisodeMapper;
import com.yingju.mapper.ProjectMapper;
import com.yingju.mapper.RenderOutputMapper;
import com.yingju.mapper.RenderTimelineMapper;
import com.yingju.mapper.SceneMapper;
import com.yingju.mapper.ShotMapper;
import com.yingju.security.LoginUser;
import com.yingju.storage.StorageService;
import com.yingju.util.MediaBin;
import com.yingju.util.Secure;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 成片合成服务（M2-① 剪辑合成，本地 FFmpeg 管线；v59 升级为剪辑工作台后端）：
 *  - 时间线：render_timelines 每（项目,集）一条，clips=[{shotId,in,out,muted}]；GET/PUT /projects/{id}/timeline
 *  - 触发：POST /projects/{id}/render（需项目归属）→ 建 render_outputs 记录（rendering）→ 异步渲染
 *  - 流程：取时间线片段（无时间线则回退「该集全部已出片分镜」）-> 按 in/out 裁剪
 *         -> 逐段 FFmpeg 烧录对白字幕 + 混入配音（muted 片段跳过配音）-> concat 拼接
 *         -> 输出 MP4 到本地存储（uploads/render/{projectId}_{epNo}_ {outputId}.mp4）
 *         -> 回写 render_outputs（done/url/时长）+ project.exportProgress/exportUrl（兼容旧接口）
 *  - 并发：单（项目,集）单飞锁，重复触发返回进行中
 *  - 失败：output.status=failed + error，project.exportProgress=-1
 */
@Slf4j
@Service
public class RenderService {

    private static final int MAX_SEGMENTS = 200;

    private final ProjectMapper projectMapper;
    private final EpisodeMapper episodeMapper;
    private final SceneMapper sceneMapper;
    private final ShotMapper shotMapper;
    private final RenderTimelineMapper timelineMapper;
    private final RenderOutputMapper outputMapper;
    private final StorageService storage;
    private final ObjectMapper om;

    private final String ffmpegBin;
    private final String ffprobeBin;
    private final String uploadsDir;
    /** [v59b] 中文字幕字体（可为空=自动探测；探测不到会告警，字幕会渲染成豆腐块） */
    private final String subtitleFont;
    private static final String[] SUBTITLE_FONT_CANDIDATES = {
            "C:/Windows/Fonts/msyh.ttc", "C:/Windows/Fonts/simhei.ttf", "C:/Windows/Fonts/simsun.ttc",
            "C:/Windows/Fonts/Deng.ttf", "/System/Library/Fonts/PingFang.ttc",
            "/usr/share/fonts/opentype/noto/NotoSansCJK-Regular.ttc",
            "/usr/share/fonts/truetype/wqy/wqy-zenhei.ttc",
    };
    private final ExecutorService renderExecutor = Executors.newFixedThreadPool(2);
    /**
     * [v283] 原 {@code renderInFlight}（进程内 Set）已删除：重启即清空 → rendering 行永久卡死；
     * 多实例各持一份 → 同一集会并行渲染。调度权改为 DB 认领 + 心跳，见 {@link RenderTaskClaimer}。
     */
    private final RenderTaskClaimer claimer;

    /**
     * [v285] 本进程收到 HTTP 提交时，是否直接开跑渲染。
     * <p>默认 true（单进程部署：提交即跑，零等待）。拆 web / worker 部署时 web 侧置 false，
     * 提交只落一条 pending 行，等 worker 认领执行 —— 这才叫「渲染挪出 Web 进程」；
     * 只把调度任务关掉而这里仍为 true，渲染照旧在 web 进程里跑，等于没挪。
     */
    private final boolean inlineSubmit;
    /** [v285] 本进程是否运行渲染调度（心跳 / 孤儿回收 / 捞取执行）。仅用于启动期自检告警。 */
    private final boolean dispatchEnabled;

    public RenderService(ProjectMapper projectMapper, EpisodeMapper episodeMapper,
                         SceneMapper sceneMapper, ShotMapper shotMapper,
                         RenderTimelineMapper timelineMapper, RenderOutputMapper outputMapper,
                         StorageService storage, ObjectMapper om, RenderTaskClaimer claimer,
                         @Value("${yingju.render.ffmpeg-bin:./ffmpeg/bin/ffmpeg.exe}") String ffmpegBin,
                         @Value("${yingju.render.ffprobe-bin:./ffmpeg/bin/ffprobe.exe}") String ffprobeBin,
                         @Value("${yingju.render.subtitle-font:}") String subtitleFontCfg,
                         @Value("${yingju.storage.local-dir:./uploads}") String uploadsDir,
                         @Value("${yingju.render.inline-submit:true}") boolean inlineSubmit,
                         @Value("${yingju.render.dispatch-enabled:true}") boolean dispatchEnabled) {
        this.projectMapper = projectMapper;
        this.episodeMapper = episodeMapper;
        this.sceneMapper = sceneMapper;
        this.shotMapper = shotMapper;
        this.timelineMapper = timelineMapper;
        this.outputMapper = outputMapper;
        this.storage = storage;
        this.om = om;
        this.claimer = claimer;
        this.ffmpegBin = MediaBin.resolve(ffmpegBin);
        this.ffprobeBin = MediaBin.resolve(ffprobeBin);
        this.uploadsDir = uploadsDir;
        this.inlineSubmit = inlineSubmit;
        this.dispatchEnabled = dispatchEnabled;
        this.subtitleFont = resolveSubtitleFont(subtitleFontCfg);
    }

    /**
     * [v285] 启动打印本进程的渲染执行权，便于一眼确认拆分部署是否真的生效
     * （api 应为 false/false，worker 应为 false/true，单进程应为 true/true）。
     * <p>「两者都 false」的告警放在 YingjuApplication 里做：那里能拿到 active profile，
     * 才能区分「拆分模式下的 api（正常）」与「单进程部署误配（真的会卡住）」——
     * 放在这里无脑告警的话，每次 api 重启都会喊一次，喊多了就没人看了。
     */
    @jakarta.annotation.PostConstruct
    public void logRenderCapability() {
        log.info("[render] 本进程执行渲染={} 运行渲染调度={}", inlineSubmit, dispatchEnabled);
        /* [v287] ffmpeg / ffprobe 启动自检。
           🔴 为什么要在这里做：2026-10-30 云端配置没生效 → 吃到 Windows 默认路径，直到用户点
           「跳舞复刻」才炸，报的还是「请重新点一次生成」（重试永远失败）。启动就验一次，
           坏了在日志第一屏就能看见，不用等用户来投诉。 */
        String ff = MediaBin.describe(ffmpegBin);
        if (ff == null) {
            log.error("[render] ⚠ ffmpeg 不可用（{}）：成片合成、参考视频转码、封面抽帧、音轨处理全部会失败。"
                    + "请确认 yingju.render.ffmpeg-bin 指向本机真实存在且可执行的文件。", ffmpegBin);
        } else {
            log.info("[render] ffmpeg 可用（{}）：{}", ffmpegBin, ff);
        }
        String fp = MediaBin.describe(ffprobeBin);
        if (fp == null) {
            log.error("[render] ⚠ ffprobe 不可用（{}）：视频时长/分辨率探测会失败，请确认 yingju.render.ffprobe-bin。", ffprobeBin);
        } else {
            log.info("[render] ffprobe 可用（{}）：{}", ffprobeBin, fp);
        }
    }

    /**
     * [v59b] 解析中文字幕字体：配置优先，否则按候选列表探测。
     * 背景：本机 ffmpeg 的 fontconfig 无默认配置（Fontconfig error: Cannot load default config file），
     * drawtext 不带 fontfile 时会用无中文字形的兜底字体 → 字幕渲染成一排「豆腐块」白框。
     */
    private static String resolveSubtitleFont(String cfg) {
        if (cfg != null && !cfg.isBlank() && Files.exists(Paths.get(cfg.trim()))) {
            log.info("[render] 字幕字体（配置）：{}", cfg.trim());
            return cfg.trim();
        }
        for (String cand : SUBTITLE_FONT_CANDIDATES) {
            if (Files.exists(Paths.get(cand))) {
                log.info("[render] 字幕字体（自动探测）：{}", cand);
                return cand;
            }
        }
        log.warn("[render] 未找到可用中文字体（应配置 yingju.render.subtitle-font），字幕可能显示为方块");
        return null;
    }

    /** ffmpeg filter 内的字体路径转义：Windows 冒号需转义，配合单引号包裹 */
    private static String escapeFilterPath(String path) {
        return path.replace("\\", "/").replace(":", "\\:").replace("'", "\\'");
    }

    /* ================= 时间线（v59） ================= */

    /** GET /projects/{id}/timeline?episodeNo=N：已保存的时间线优先，否则按「该集已出片分镜」自动初始化 */
    public Dtos.TimelineResp getTimeline(LoginUser user, String projectId, Integer episodeNo) {
        requireOwned(projectId, user);
        int ep = episodeNo == null ? 0 : episodeNo;
        RenderTimeline row = findTimeline(projectId, ep);
        if (row != null) {
            return new Dtos.TimelineResp(ep, parseClips(row.getClips()),
                    row.getWithVoice() == null || row.getWithVoice() == 1,
                    row.getBurnSubtitle() == null || row.getBurnSubtitle() == 1, true);
        }
        List<Dtos.TimelineClipDto> clips = new ArrayList<>();
        for (Shot s : collectShots(projectId, episodeNo)) {
            clips.add(new Dtos.TimelineClipDto(s.getId(), 0.0, durationOf(s), false));
        }
        return new Dtos.TimelineResp(ep, clips, true, true, false);
    }

    /** PUT /projects/{id}/timeline：保存（upsert）时间线片段与混音开关 */
    public Dtos.TimelineResp saveTimeline(LoginUser user, Dtos.TimelineSaveReq req) {
        if (req == null || req.projectId() == null || req.projectId().isBlank()) {
            throw ApiException.badRequest("缺少 projectId");
        }
        requireOwned(req.projectId(), user);
        int ep = req.episodeNo() == null ? 0 : req.episodeNo();
        String json;
        try {
            json = om.writeValueAsString(req.clips() == null ? List.of() : req.clips());
        } catch (Exception e) {
            throw ApiException.badRequest("时间线数据格式不正确");
        }
        int withVoice = req.withVoice() == null || req.withVoice() ? 1 : 0;
        int burnSubtitle = req.burnSubtitle() == null || req.burnSubtitle() ? 1 : 0;
        RenderTimeline exist = findTimeline(req.projectId(), ep);
        if (exist == null) {
            RenderTimeline t = new RenderTimeline();
            t.setId(Secure.uuid());
            t.setProjectId(req.projectId());
            t.setEpisodeNo(ep);
            t.setClips(json);
            t.setWithVoice(withVoice);
            t.setBurnSubtitle(burnSubtitle);
            t.setUpdatedAt(new Date());
            timelineMapper.insert(t);
        } else {
            timelineMapper.update(null, new LambdaUpdateWrapper<RenderTimeline>()
                    .set(RenderTimeline::getClips, json)
                    .set(RenderTimeline::getWithVoice, withVoice)
                    .set(RenderTimeline::getBurnSubtitle, burnSubtitle)
                    .set(RenderTimeline::getUpdatedAt, new Date())
                    .eq(RenderTimeline::getId, exist.getId()));
        }
        log.info("[render] 时间线已保存 project={} ep={} clips={}", req.projectId(), ep,
                req.clips() == null ? 0 : req.clips().size());
        return new Dtos.TimelineResp(ep, parseClips(json), withVoice == 1, burnSubtitle == 1, true);
    }

    /* ================= 成片记录（v59） ================= */

    /** GET /projects/{id}/render-outputs?episodeNo=N：成片记录列表（每次组装一条，倒序） */
    public Dtos.RenderOutputsResp listOutputs(LoginUser user, String projectId, Integer episodeNo) {
        requireOwned(projectId, user);
        LambdaQueryWrapper<RenderOutput> qw = new LambdaQueryWrapper<RenderOutput>()
                .eq(RenderOutput::getProjectId, projectId)
                .orderByDesc(RenderOutput::getCreatedAt)
                .last("limit 50");
        if (episodeNo != null) {
            qw.eq(RenderOutput::getEpisodeNo, episodeNo);
        }
        List<Dtos.RenderOutputDto> out = new ArrayList<>();
        for (RenderOutput o : outputMapper.selectList(qw)) {
            out.add(new Dtos.RenderOutputDto(o.getId(), o.getEpisodeNo(), o.getUrl(), o.getDurationMs(),
                    o.getClipCount(), o.getWithVoice() == null || o.getWithVoice() == 1,
                    o.getStatus(), o.getProgress(), o.getError(), Secure.fmtCn(o.getCreatedAt())));
        }
        return new Dtos.RenderOutputsResp(out);
    }

    /** DELETE /projects/{id}/render-outputs/{outputId}：删除成片记录（并尽力删除磁盘文件） */
    public Dtos.OkResp deleteOutput(LoginUser user, String projectId, String outputId) {
        requireOwned(projectId, user);
        RenderOutput o = outputMapper.selectById(outputId);
        if (o == null || !projectId.equals(o.getProjectId())) {
            throw ApiException.notFound("成片记录不存在");
        }
        if ("rendering".equals(o.getStatus())) {
            throw ApiException.badRequest("该成片正在合成，请稍后再删除");
        }
        /* [v282] 原实现只删本地磁盘（localFileFor），而 MinIO 模式下 localFileFor 对公网 URL 返回 null
           → 存储对象永久残留：界面删掉了、空间不减、旧链接仍能被任何人访问（隐私 + 成本双泄漏）。
           改为走 storage.delete(url)：本地实现删文件、MinIO 实现 removeObject。
           下面的本地兜底保留：publicBase 配错时 LocalStorageService.delete 会返回 false，兜底还能删掉。 */
        if (o.getUrl() != null && !o.getUrl().isBlank()) {
            try {
                storage.delete(o.getUrl());
            } catch (Exception e) {
                log.warn("[render] 删除成片存储对象失败 url={}: {}", o.getUrl(), e.getMessage());
            }
        }
        String local = localFileFor(o.getUrl());
        if (local != null) {
            try {
                Files.deleteIfExists(Paths.get(local));
            } catch (Exception e) {
                log.warn("[render] 删除成片文件失败 {}: {}", local, e.getMessage());
            }
        }
        outputMapper.deleteById(outputId);
        /* [v59c] 数据一致性：若删除的正是项目 export_url 指向的成片，改指向该项目最新可用成片（没有则置空），
           避免前端/旧接口拿到已删除文件的失效链接 */
        try {
            String exportUrl = null;
            com.yingju.entity.Project proj = projectMapper.selectById(projectId);
            if (proj != null) {
                exportUrl = proj.getExportUrl();
            }
            if (exportUrl != null && exportUrl.equals(o.getUrl())) {
                RenderOutput latest = outputMapper.selectOne(new LambdaQueryWrapper<RenderOutput>()
                        .eq(RenderOutput::getProjectId, projectId)
                        .eq(RenderOutput::getStatus, "done")
                        .orderByDesc(RenderOutput::getCreatedAt)
                        .last("limit 1"));
                String next = latest == null || latest.getUrl() == null ? "" : latest.getUrl();
                projectMapper.update(null, new LambdaUpdateWrapper<Project>()
                        .set(Project::getExportUrl, next)
                        .set(Project::getUpdatedAt, new Date())
                        .eq(Project::getId, projectId));
                log.info("[render] export_url 已随成片删除改指：{} -> {}", outputId, next.isEmpty() ? "(空)" : next);
            }
        } catch (Exception e) {
            log.warn("[render] 修正 export_url 失败 {}: {}", outputId, e.getMessage());
        }
        return new Dtos.OkResp(true);
    }

    /* ================= 触发 / 查询 ================= */

    /** 触发单集成片渲染（异步）；同（项目,集）已在渲染则返回进行中；withVoice=false 不混入配音（v55） */
    public Dtos.RenderSubmitResp render(LoginUser user, String projectId, Integer episodeNo, Boolean withVoice,
                                        Boolean burnSubtitle) {
        requireOwned(projectId, user);
        if (!isFfmpegAvailable()) {
            throw new ApiException(500, "FFmpeg 未配置（" + ffmpegBin + "），无法合成成片");
        }
        boolean mixVoice = withVoice == null || withVoice;
        int ep = episodeNo == null ? 0 : episodeNo;
        /* 时间线片段：已保存优先，否则回退该集已出片分镜（整段）
           [v283] 抽到 buildClipPlan：定时推进 / 重启恢复要用同一套推导，不能再抄一份 */
        ClipPlan plan = buildClipPlan(projectId, episodeNo, burnSubtitle);
        List<Dtos.TimelineClipDto> clips = plan.clips();
        boolean burnSub = plan.burnSub();
        String outputId = Secure.uuid();
        RenderOutput o = new RenderOutput();
        o.setId(outputId);
        o.setProjectId(projectId);
        o.setEpisodeNo(ep);
        o.setUserId(user.id());
        o.setUrl("");
        o.setDurationMs(0);
        o.setClipCount(clips.size());
        o.setWithVoice(mixVoice ? 1 : 0);
        o.setBurnSubtitle(burnSub ? 1 : 0);
        o.setStatus("pending");
        o.setProgress(0);
        o.setRetryCount(0);
        o.setCreatedAt(new Date());
        o.setUpdatedAt(new Date());

        /* [v283] 两道闸门，缺一不可：
           ① reserveAndCreate 在事务里 FOR UPDATE 查重并插 pending 行——否则两个并发请求
              「都查不到已有任务」然后各插一条，最后还是并行渲染；
           ② claim 是 UPDATE ... WHERE status='pending' 的 CAS，affected==1 才算真抢到。
           注意这里不能写成「先查询判断有没有在跑」——那正是并发穿透的老路。 */
        String reserved = claimer.reserveAndCreate(o);
        if (reserved == null) {
            return new Dtos.RenderSubmitResp(true, "该集正在合成中，请稍候", null, 0, null);
        }
        /* [v283] 提交即把项目进度归零：原实现不重置，render-status 会先把上一次的 100 和旧 URL
           返回给前端，界面瞬间显示「已完成」。旧成片 URL 保留，用户仍能看到上一版。 */
        resetProjectProgress(projectId);

        /* [v285] 渲染执行体归属：
           · inline-submit=true（单进程部署）：本进程认领并立即开跑，用户零等待；
           · inline-submit=false（web / worker 拆分）：本进程**只落 pending 行，不 claim**。
             🔴 这里绝不能「先 claim 再交给别人跑」：认领后本进程不执行，这一行会以
             status=rendering + 本实例 owner 停在库里，只能等 60s 心跳超时被回收重跑
             → 用户白等一分钟。让 worker 从 pending 认领才是零浪费。 */
        if (!inlineSubmit) {
            log.info("[render] 已建单，等 worker 认领 output={} project={} ep={}", reserved, projectId, episodeNo);
            return new Dtos.RenderSubmitResp(true, "已开始合成", null, 0, reserved);
        }

        if (!claimer.claim(reserved)) {
            /* 落库后被别的实例抢走（极少见）：说明已有执行体在跑，不算失败 */
            return new Dtos.RenderSubmitResp(true, "该集正在合成中，请稍候", null, 0, null);
        }
        renderExecutor.submit(() -> runClaimed(reserved, projectId, episodeNo, mixVoice, burnSub, clips));
        return new Dtos.RenderSubmitResp(true, "已开始合成", null, 0, reserved);
    }

    /** [v283] 片段推导结果：时间线优先，回退到该集已出片分镜 */
    private record ClipPlan(List<Dtos.TimelineClipDto> clips, boolean burnSub) {
    }

    /**
     * [v283] 构建渲染片段清单。提交、定时推进、重启恢复三条路径共用，
     * 保证恢复出来的任务与用户当初提交的完全一致（不再凭当前时间线重新猜）。
     */
    private ClipPlan buildClipPlan(String projectId, Integer episodeNo, Boolean burnSubtitleOverride) {
        int ep = episodeNo == null ? 0 : episodeNo;
        List<Dtos.TimelineClipDto> clips = null;
        Boolean burnCfg = null;
        RenderTimeline tl = findTimeline(projectId, ep);
        if (tl != null) {
            clips = parseClips(tl.getClips());
            burnCfg = tl.getBurnSubtitle() == null || tl.getBurnSubtitle() == 1;
        }
        boolean burnSub = burnSubtitleOverride == null ? (burnCfg == null || burnCfg) : burnSubtitleOverride;
        if (clips == null || clips.isEmpty()) {
            List<Shot> shots = collectShots(projectId, episodeNo);
            if (shots.isEmpty()) {
                throw ApiException.badRequest("该集还没有已生成视频的分镜，无法合成");
            }
            clips = new ArrayList<>();
            for (Shot s : shots) {
                clips.add(new Dtos.TimelineClipDto(s.getId(), 0.0, durationOf(s), false));
            }
        }
        return new ClipPlan(clips, burnSub);
    }

    /** [v283] 已认领任务的执行体：提交路径与定时推进路径共用，收尾一律落终态 */
    private void runClaimed(String outputId, String projectId, Integer episodeNo, boolean mixVoice,
                            boolean burnSub, List<Dtos.TimelineClipDto> clips) {
        try {
            doRender(projectId, episodeNo, mixVoice, burnSub, outputId, clips);
        } catch (Exception e) {
            log.error("[render] 成片渲染失败 project={} ep={}: {}", projectId, episodeNo, e.getMessage());
            failOutput(outputId, projectId, e.getMessage());
        }
    }

    private void resetProjectProgress(String projectId) {
        try {
            projectMapper.update(null, new LambdaUpdateWrapper<Project>()
                    .set(Project::getExportProgress, 0)
                    .set(Project::getUpdatedAt, new Date())
                    .eq(Project::getId, projectId));
        } catch (Exception e) {
            log.warn("[render] 重置项目进度失败 project={}: {}", projectId, e.getMessage());
        }
    }

    /**
     * [v283] 定时推进：捞 pending 任务并执行。
     * <p>这是「服务重启后任务能继续」的落地方式——重启前 {@code rendering} 的行由心跳超时
     * 回收成 {@code pending}，再由本方法重新认领执行；用户不需要重新点一次合成。
     *
     * @return 本轮成功认领并提交执行的任务数
     */
    public int drivePending(int max) {
        List<RenderOutput> pending = claimer.listPending(max);
        int started = 0;
        for (RenderOutput o : pending) {
            if (!claimer.claim(o.getId())) {
                continue; // 被别的实例抢走了，正常
            }
            boolean mixVoice = o.getWithVoice() == null || o.getWithVoice() == 1;
            boolean burnSub = o.getBurnSubtitle() == null || o.getBurnSubtitle() == 1;
            try {
                ClipPlan plan = buildClipPlan(o.getProjectId(), o.getEpisodeNo(), burnSub);
                renderExecutor.submit(() -> runClaimed(o.getId(), o.getProjectId(), o.getEpisodeNo(),
                        mixVoice, burnSub, plan.clips()));
                started++;
                log.info("[render] 定时推进认领任务 output={} project={} ep={}", o.getId(), o.getProjectId(), o.getEpisodeNo());
            } catch (Exception e) {
                /* 已经 claim 成功就必须收口，否则这行永远停在 rendering 等心跳回收 → 死循环重试 */
                failOutput(o.getId(), o.getProjectId(), "无法恢复任务: " + e.getMessage());
            }
        }
        return started;
    }

    /** 查询渲染进度（project.exportProgress / exportUrl；v59 起单条进度看 render-outputs） */
    public Dtos.RenderStatusResp status(LoginUser user, String projectId) {
        Project p = requireOwned(projectId, user);
        int progress = p.getExportProgress() == null ? 0 : p.getExportProgress();
        return new Dtos.RenderStatusResp(progress, p.getExportUrl(), progress < 0);
    }

    /* ================= 渲染实现 ================= */

    private void doRender(String projectId, Integer episodeNo, boolean mixVoice, boolean burnSubtitle,
                          String outputId, List<Dtos.TimelineClipDto> clips) {
        int total = clips == null ? 0 : clips.size();
        if (total == 0) {
            failOutput(outputId, projectId, "时间线没有片段，无法合成");
            return;
        }
        Path workDir;
        try {
            /* [v283] 目录名加时间戳：任务被回收重跑时 outputId 不变，若沿用固定路径，
               上一轮残留的 ffmpeg 子进程（JVM 被 kill 时子进程不会跟着死）会和这一轮
               同时写同一批文件，产出损坏的成片且毫无报错。
               加唯一后缀后每轮互不干扰，残留目录由 cleanupWorkDir / 存储回收兜底。 */
            workDir = Paths.get(uploadsDir).toAbsolutePath().normalize()
                    .resolve("render").resolve(projectId + "_" + (episodeNo == null ? 0 : episodeNo) + "_" + outputId
                            + "_" + System.currentTimeMillis());
            Files.createDirectories(workDir);
        } catch (Exception e) {
            failOutput(outputId, projectId, "无法创建工作目录: " + e.getMessage());
            return;
        }
        List<String> segList = new ArrayList<>();
        /* [v59v] 统一输出规格：concat 是 -c copy 不重编码，各段参数必须一致。
           实测：分辨率/声道不一致时 concat **不报错**（exit=0、时长正确），
           不一致的流被静默拼进同一 track → 不合规 MP4，播放器表现不一致（花屏/音频错乱）。
           基准取「第一段」的实际规格，后续不一致的段做等比缩放 + 补边 / 帧率对齐。 */
        int[] targetSize = null;
        Double targetFps = null;
        int done = 0;
        int idx = 0;
        for (Dtos.TimelineClipDto c : clips) {
            idx++;
            Shot s = c.shotId() == null ? null : shotMapper.selectById(c.shotId());
            if (s == null) {
                failOutput(outputId, projectId, "时间线第 " + idx + " 段的镜头已不存在，请刷新时间线");
                return;
            }
            String src = localFileFor(s.getVideoUrl());
            if (src == null) {
                src = downloadToLocal(s.getVideoUrl(), workDir, "dl_" + done);
            }
            if (src == null) {
                failOutput(outputId, projectId, "第 " + idx + " 段（SH" + s.getShotNo() + "）视频不可用");
                return;
            }
            /* v59: 片段裁剪区间（in/out，秒）与配音静音标记 */
            Double cin = c.in();
            Double cout = c.out();
            boolean muted = c.muted() != null && c.muted();
            String voicePath = null;
            if (mixVoice && !muted && s.getVoiceUrl() != null && !s.getVoiceUrl().isBlank()) {
                voicePath = localFileFor(s.getVoiceUrl());
                if (voicePath == null) {
                    voicePath = downloadToLocal(s.getVoiceUrl(), workDir, "voice_" + done);
                }
            }
            String segOut = workDir.resolve("seg_" + done + ".mp4").toString();
            /* [v59v] 与基准规格对齐：尺寸不一致 → 等比缩放 + 居中补黑边（不裁画面、不拉伸） */
            int[] vs = probeSize(src);
            Double fps = probeFps(src);
            StringBuilder fit = new StringBuilder();
            if (targetSize == null && vs[0] > 0 && vs[1] > 0) {
                targetSize = new int[]{vs[0] - (vs[0] % 2), vs[1] - (vs[1] % 2)};
                targetFps = fps;
            }
            if (targetSize != null && vs[0] > 0 && vs[1] > 0
                    && (vs[0] != targetSize[0] || vs[1] != targetSize[1])) {
                fit.append("scale=").append(targetSize[0]).append(':').append(targetSize[1])
                        .append(":force_original_aspect_ratio=decrease,")
                        .append("pad=").append(targetSize[0]).append(':').append(targetSize[1])
                        .append(":(ow-iw)/2:(oh-ih)/2,setsar=1");
                log.info("[render] 片段 {} 尺寸 {}x{} ≠ 基准 {}x{}，统一缩放补边",
                        idx, vs[0], vs[1], targetSize[0], targetSize[1]);
            }
            /* [v59i] 关闭烧录字幕时传空串，burnSubtitle 内部会跳过 drawtext */
            String subtitle = burnSubtitle
                    ? cleanSubtitle(s.getSubtitleText() == null || s.getSubtitleText().isBlank()
                            ? s.getDialogue() : s.getSubtitleText())
                    : "";
            /* [v59v] 帧率不一致同样会破坏 concat copy 的一致性（播放端丢帧/变速） */
            String fpsArg = null;
            if (fps != null && targetFps != null && Math.abs(fps - targetFps) > 0.01) {
                fpsArg = String.format(java.util.Locale.ROOT, "%.3f", targetFps);
                log.info("[render] 片段 {} 帧率 {} ≠ 基准 {}，统一到基准", idx, fps, targetFps);
            }
            SegSpec spec = new SegSpec(fit.toString(), fit.length() > 0 ? targetSize : null, fpsArg);
            if (!burnSubtitle(src, segOut, subtitle, voicePath, cin, cout, spec)) {
                failOutput(outputId, projectId, "第 " + idx + " 段（SH" + s.getShotNo() + "）渲染失败");
                return;
            }
            segList.add(segOut);
            done++;
            int prog = Math.min(90, (int) Math.round(done * 90.0 / total));
            updateOutput(outputId, prog, "rendering", null);
            updateProgress(projectId, prog);
        }
        String outFile = workDir.resolve("final.mp4").toString();
        if (!concat(segList, outFile)) {
            failOutput(outputId, projectId, "视频拼接失败");
            return;
        }
        try {
            /* [v282] 流式上传。原实现在这里 Files.readAllBytes(整个成片) → storage.put(byte[])：
               500MB 成片先整块进堆，MinIO 侧再包一层 ByteArrayInputStream，两个并发渲染就是 1GB+，
               这是「两个大视频同时传就把服务撑爆」的直接原因。
               改为把文件流交给 putStream，堆占用与成片大小无关。
               ⚠️ 必须 try-with-resources：流不关的话 Windows 下后面的 cleanupWorkDir 删不掉文件，磁盘只涨不降。 */
            Path outPath = Paths.get(outFile);
            String path = "render/" + projectId + "_" + (episodeNo == null ? 0 : episodeNo) + "_" + outputId + ".mp4";
            String url;
            try (InputStream fileIn = Files.newInputStream(outPath)) {
                url = storage.putStream(path, fileIn, Files.size(outPath), "video/mp4");
            }
            int durMs = probeDurationMs(outFile);
            outputMapper.update(null, new LambdaUpdateWrapper<RenderOutput>()
                    .set(RenderOutput::getUrl, url)
                    .set(RenderOutput::getDurationMs, durMs)
                    .set(RenderOutput::getStatus, "done")
                    .set(RenderOutput::getProgress, 100)
                    .set(RenderOutput::getError, null)
                    .set(RenderOutput::getClipCount, total)
                    .set(RenderOutput::getUpdatedAt, new Date())
                    .eq(RenderOutput::getId, outputId));
            projectMapper.update(null, new LambdaUpdateWrapper<Project>()
                    .set(Project::getExportProgress, 100)
                    .set(Project::getExportUrl, url)
                    .set(Project::getUpdatedAt, new Date())
                    .eq(Project::getId, projectId));
            log.info("[render] 成片完成 project={} ep={} output={} clips={} dur={}ms url={}",
                    projectId, episodeNo, outputId, total, durMs, url);
            cleanupWorkDir(workDir);
        } catch (Exception e) {
            failOutput(outputId, projectId, "成片写入失败: " + e.getMessage());
        }
    }

    private List<Shot> collectShots(String projectId, Integer episodeNo) {
        List<Shot> out = new ArrayList<>();
        List<Episode> eps;
        if (episodeNo == null) {
            eps = episodeMapper.selectList(new LambdaQueryWrapper<Episode>()
                    .eq(Episode::getProjectId, projectId)
                    .orderByAsc(Episode::getEpisodeNo));
        } else {
            eps = episodeMapper.selectList(new LambdaQueryWrapper<Episode>()
                    .eq(Episode::getProjectId, projectId)
                    .eq(Episode::getEpisodeNo, episodeNo)
                    .last("limit 1"));
        }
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
        List<String> sceneIds = new ArrayList<>();
        for (Scene s : scenes) {
            sceneIds.add(s.getId());
        }
        List<Shot> shots = shotMapper.selectList(new LambdaQueryWrapper<Shot>()
                .in(Shot::getSceneId, sceneIds));
        shots.sort(Comparator.comparing(Shot::getSceneNo, Comparator.nullsFirst(Comparator.naturalOrder()))
                .thenComparing(Shot::getShotNo, Comparator.nullsFirst(Comparator.naturalOrder())));
        for (Shot s : shots) {
            String vurl = s.getVideoUrl();
            boolean done = "done".equals(s.getStatus()) || "success".equals(s.getVideoStatus());
            if (vurl != null && !vurl.isBlank() && done) {
                out.add(s);
                if (out.size() >= MAX_SEGMENTS) {
                    break;
                }
            }
        }
        return out;
    }

    /** 本服务 URL（/files/...）转本地绝对路径；非本服务返回 null */
    private String localFileFor(String url) {
        if (url == null || !url.contains("/files/")) {
            return null;
        }
        int idx = url.indexOf("/files/");
        String rel = url.substring(idx + "/files/".length());
        Path base = Paths.get(uploadsDir).toAbsolutePath().normalize();
        Path target = base.resolve(rel).normalize();
        if (!target.startsWith(base) || !Files.exists(target)) {
            return null;
        }
        return target.toString();
    }

    private String downloadToLocal(String url, Path workDir, String prefix) {
        try {
            java.net.http.HttpClient http = java.net.http.HttpClient.newBuilder()
                    .connectTimeout(java.time.Duration.ofSeconds(10)).build();
            java.net.http.HttpRequest req = java.net.http.HttpRequest.newBuilder(java.net.URI.create(url))
                    .timeout(java.time.Duration.ofSeconds(300)).GET().build();
            java.net.http.HttpResponse<byte[]> res = http.send(req, java.net.http.HttpResponse.BodyHandlers.ofByteArray());
            if (res.statusCode() < 200 || res.statusCode() >= 300) {
                return null;
            }
            Path out = workDir.resolve(prefix + ".mp4");
            Files.write(out, res.body());
            return out.toString();
        } catch (Exception e) {
            log.warn("[render] 下载分镜视频失败 url={} err={}", url, e.getMessage());
            return null;
        }
    }

    /**
     * 烧录对白字幕到画面底部（drawtext，白字描边 + 半透明黑底），并混入配音音轨（v54）：
     *  - voicePath 非空：以配音音轨替换/混合音频（amix，配音为主）
     *  - voicePath 为空：保留视频原声（若有），保证 concat 可 copy
     *  [v59] inSec/outSec：片段裁剪区间（秒）；inSec>0 用输入侧 -ss 精确定位（重编码故精确），
     *        输出侧 -t 限定片段长度 → 支持工作台的「拆分 / 左侧移除 / 右侧移除」
     */
    /**
     * [v59v] 片段输出规格：为 concat `-c copy` 对齐各段参数。
     * vfPrefix 非空＝该段与基准尺寸不同，需等比缩放 + 补边；outSize 供字幕按输出尺寸算字号；fps 非空＝帧率对齐。
     */
    private record SegSpec(String vfPrefix, int[] outSize, String fps) {
    }

    private boolean burnSubtitle(String src, String out, String subtitle, String voicePath,
                                 Double inSec, Double outSec, SegSpec spec) {
        String preFilter = spec == null || spec.vfPrefix() == null ? "" : spec.vfPrefix();
        int[] outSize = spec == null ? null : spec.outSize();
        String fpsArg = spec == null ? null : spec.fps();
        List<String> cmd = new ArrayList<>();
        cmd.add(ffmpegBin);
        cmd.add("-y");
        double start = inSec == null ? 0 : Math.max(0, inSec);
        double dur = outSec == null || outSec <= 0 ? 0 : outSec - start;
        /* [v59w] 裁剪区间兜底：分镜视频被重新生成后时长可能变短，而时间线里存的是旧区间，
           此时 -ss 会超出源长度 → 该段输出 0 帧 → 整集成片报「第 N 段渲染失败」。
           只在**真的越界**时才收敛，未越界完全不动（避免给未指定 out 的段强加 -t）。 */
        if (start > 0.01 || dur > 0.01) {
            double srcDur = probeDurationMs(src) / 1000.0;
            if (srcDur > 0.05) {
                if (start >= srcDur) {
                    log.warn("[render] 裁剪起点 {}s 超出源时长 {}s，退回从头并取满整段", start, srcDur);
                    start = 0;
                    dur = 0;
                } else if (dur > srcDur - start) {
                    log.warn("[render] 裁剪终点 {}s 超出源时长 {}s，收敛为 {}s",
                            start + dur, srcDur, srcDur - start);
                    dur = srcDur - start;
                }
            }
        }
        if (start > 0.01) {
            cmd.add("-ss");
            cmd.add(String.format(java.util.Locale.ROOT, "%.3f", start));
        }
        cmd.add("-i");
        cmd.add(src);
        /* [v59u] 源视频是否有音轨：上游 AI 生成视频（可灵/即梦/Vidu 等）普遍无音轨，
           此时 [0:a] 引用会让 filter graph 直接失败 → 必须探测后走兜底分支 */
        boolean srcHasAudio = probeHasAudio(src);
        if (voicePath != null) {
            cmd.add("-i");
            cmd.add(voicePath);
        } else if (!srcHasAudio) {
            /* 不混配音又无音轨：补一条静音音轨，保证每段输出都有音频流（concat -c copy 更稳） */
            cmd.add("-f");
            cmd.add("lavfi");
            cmd.add("-i");
            cmd.add("anullsrc=r=44100:cl=stereo");
        }
        if (dur > 0.01) {
            cmd.add("-t");
            cmd.add(String.format(java.util.Locale.ROOT, "%.3f", dur));
        }
        /* [v59v] 帧率与基准不一致时统一到基准（放在输出选项区，与 -t 配合按秒对齐） */
        if (fpsArg != null) {
            cmd.add("-r");
            cmd.add(fpsArg);
        }
        /* [v59v] 尺寸对齐 filter（preFilter）与字幕 drawtext 串联；字幕字号按「输出尺寸」而非源尺寸算 */
        String vf = preFilter;
        if (subtitle != null && !subtitle.isEmpty()) {
            String sf = buildSubtitleFilter(src, subtitle, outSize);
            if (!sf.isEmpty()) {
                vf = vf.isEmpty() ? sf : vf + "," + sf;
            }
        }
        if (!vf.isEmpty()) {
            cmd.add("-vf");
            cmd.add(vf);
        }
        if (voicePath != null) {
            // 配音音轨混入：amix 配音优先（可调 volume），输出 AAC 44100 双声道
            // [v59u] apad 把配音补成无限静音 + amix duration=longest，音频长度改由「视频流」决定
            //        （原 duration=first 跟随原声长度，配音比画面短时会被 -shortest 截短整段画面）
            cmd.add("-filter_complex");
            if (srcHasAudio) {
                cmd.add("[1:a]aformat=sample_rates=44100:channel_layouts=stereo,volume=1.0,apad[v0];"
                        + "[0:a]aformat=sample_rates=44100:channel_layouts=stereo[v1];"
                        + "[v1][v0]amix=inputs=2:duration=longest:dropout_transition=0[aout]");
            } else {
                /* 无音轨：直接把配音铺底（apad 无限补静音，最终由 -shortest 交回视频长度） */
                cmd.add("[1:a]aformat=sample_rates=44100:channel_layouts=stereo,volume=1.0,apad[aout]");
            }
            cmd.add("-map");
            cmd.add("0:v");
            cmd.add("-map");
            cmd.add("[aout]");
        } else if (srcHasAudio) {
            /* [v59v] 统一音频参数：原样 copy 源音轨（可能是 48000/单声道）会与「有配音」段的
               44100/立体声不一致，而 concat -c copy 不报错、会把不一致的流静默拼进同一 track。
               同理加 apad：源音轨比画面短时（上游 AI 视频常见），-shortest 会把整段画面截短。 */
            cmd.add("-af");
            cmd.add("aformat=sample_rates=44100:channel_layouts=stereo,apad");
            cmd.add("-map");
            cmd.add("0:v");
            cmd.add("-map");
            cmd.add("0:a:0");
        } else {
            /* [v59u] 上面已补 anullsrc 静音输入（索引 1） */
            cmd.add("-map");
            cmd.add("0:v");
            cmd.add("-map");
            cmd.add("1:a");
        }
        cmd.add("-c:v");
        cmd.add("libx264");
        cmd.add("-preset");
        cmd.add("veryfast");
        cmd.add("-c:a");
        cmd.add("aac");
        cmd.add("-b:a");
        cmd.add("128k");
        cmd.add("-shortest");
        cmd.add("-movflags");
        cmd.add("+faststart");
        cmd.add("-pix_fmt");
        cmd.add("yuv420p");
        cmd.add(out);
        return run(cmd);
    }

    /**
     * [v59c] 构建自适应字幕 filter：
     *  - 字号按视频宽自适应（width*0.055，22~56）
     *  - 单行放不下时按分辨率折成两行（两条 drawtext 串联），避免长对白被画面左右裁掉
     *  - 超过两行容量则截断加省略号
     */
    private String buildSubtitleFilter(String src, String subtitle, int[] overrideSize) {
        /* [v59v] overrideSize 非空：该段被缩放 + 补边到基准尺寸，字号与 y 必须按「输出尺寸」算，
           否则字幕会偏小 / 落在补边的黑边上 */
        int[] size = overrideSize != null ? overrideSize : probeSize(src);
        int w = size[0] > 0 ? size[0] : 0;
        int h = size[1] > 0 ? size[1] : 0;
        int fontSize = w > 0 ? Math.max(22, Math.min(56, Math.round(w * 0.055f))) : 42;
        int maxChars = w > 0 ? Math.max(6, (int) Math.floor(w * 0.94 / fontSize)) : 17;
        List<String> lines = wrapText(subtitle, maxChars, 2);
        if (lines.isEmpty()) {
            return "";
        }
        int bottomPad = h > 0 ? Math.round(h * 0.075f) : 96;
        int lineGap = 14;
        String fontArg = subtitleFont == null ? "" : "fontfile='" + escapeFilterPath(subtitleFont) + "':";
        StringBuilder vf = new StringBuilder();
        for (int i = 0; i < lines.size(); i++) {
            int y = lines.size() == 1
                    ? h - bottomPad - fontSize
                    : (i == 0 ? h - bottomPad - fontSize * 2 - lineGap : h - bottomPad - fontSize);
            if (vf.length() > 0) {
                vf.append(',');
            }
            vf.append("drawtext=").append(fontArg)
              .append("text='").append(escapeDrawtext(lines.get(i))).append("':")
              .append("fontsize=").append(fontSize)
              .append(":fontcolor=white:borderw=3:bordercolor=black@0.8:")
              .append("box=1:boxcolor=black@0.35:boxborderw=12:")
              .append("x=(w-text_w)/2:y=").append(y);
        }
        return vf.toString();
    }

    /** 可断行的标点（断在其后） */
    private static final String BREAK_AFTER = "，。！？；：、,。!?;:)）》」』… ";

    /**
     * [v59c] 折行：优先在标点处断（回看 maxChars/3 范围内找），否则按字数硬断；
     * 超出 maxLines 容量则截断并加省略号，避免字幕过长被画面裁切。
     */
    private static List<String> wrapText(String raw, int maxChars, int maxLines) {
        String text = raw == null ? "" : raw.trim();
        List<String> out = new ArrayList<>();
        if (text.isEmpty()) {
            return out;
        }
        int per = Math.max(1, maxChars);
        int lines = Math.max(1, maxLines);
        int capacity = per * lines;
        boolean truncated = text.length() > capacity;
        String body = truncated ? text.substring(0, Math.max(1, capacity - 1)) : text;
        int idx = 0;
        while (idx < body.length() && out.size() < lines) {
            int end = Math.min(body.length(), idx + per);
            /* 非最后一行时，回看 1/3 行宽找标点断点，读起来更自然 */
            if (end < body.length() && out.size() < lines - 1) {
                int lookback = Math.max(2, per / 3);
                for (int back = 0; back < lookback; back += 1) {
                    int pos = end - back;
                    if (pos <= idx + 1) {
                        break;
                    }
                    if (BREAK_AFTER.indexOf(body.charAt(pos - 1)) >= 0) {
                        end = pos;
                        break;
                    }
                }
            }
            out.add(body.substring(idx, end));
            idx = end;
        }
        if (truncated && !out.isEmpty()) {
            int last = out.size() - 1;
            out.set(last, out.get(last) + "…");
        }
        return out;
    }

    /** drawtext 文本转义（去换行由折行逻辑负责，这里只处理 filter 语法字符） */
    private static String escapeDrawtext(String text) {
        return text
                .replace("\\", "\\\\")
                .replace(":", "\\:")
                .replace("'", "\\'")
                .replace(",", "\\,")
                .replace("\"", "\\\"");
    }

    /** concat 拼接全部片段（demuxer 方式，不重编码） */
    private boolean concat(List<String> segments, String out) {
        Path listFile;
        try {
            listFile = Paths.get(out).getParent().resolve("concat.txt");
            StringBuilder sb = new StringBuilder();
            for (String seg : segments) {
                String p = Paths.get(seg).toAbsolutePath().normalize().toString();
                sb.append("file '").append(p.replace("'", "'\\''")).append("'\n");
            }
            Files.write(listFile, sb.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            log.warn("[render] 写 concat 列表失败: {}", e.getMessage());
            return false;
        }
        List<String> cmd = new ArrayList<>();
        cmd.add(ffmpegBin);
        cmd.add("-y");
        cmd.add("-f");
        cmd.add("concat");
        cmd.add("-safe");
        cmd.add("0");
        cmd.add("-i");
        cmd.add(listFile.toString());
        cmd.add("-c");
        cmd.add("copy");
        cmd.add("-movflags");
        cmd.add("+faststart");
        cmd.add(out);
        return run(cmd);
    }

    /** 执行 FFmpeg 命令，返回是否成功（exit 0） */
    private boolean run(List<String> cmd) {
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            Process proc = pb.start();
            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    sb.append(line).append('\n');
                    if (sb.length() > 4000) {
                        sb.setLength(0);
                    }
                }
            }
            int code = proc.waitFor();
            if (code != 0) {
                log.warn("[render] ffmpeg 失败 exit={} cmd={} tail={}", code, cmd.get(0),
                        sb.length() > 500 ? sb.substring(sb.length() - 500) : sb.toString());
                return false;
            }
            return true;
        } catch (Exception e) {
            log.warn("[render] ffmpeg 执行异常: {}", e.getMessage());
            return false;
        }
    }

    private void updateProgress(String projectId, int progress) {
        try {
            projectMapper.update(null, new LambdaUpdateWrapper<Project>()
                    .set(Project::getExportProgress, progress)
                    .set(Project::getUpdatedAt, new Date())
                    .eq(Project::getId, projectId));
        } catch (Exception e) {
            log.warn("[render] 更新进度失败: {}", e.getMessage());
        }
    }

    private void failProject(String projectId, String error) {
        try {
            projectMapper.update(null, new LambdaUpdateWrapper<Project>()
                    .set(Project::getExportProgress, -1)
                    .set(Project::getUpdatedAt, new Date())
                    .eq(Project::getId, projectId));
            log.warn("[render] 渲染失败 project={}: {}", projectId, error);
        } catch (Exception e) {
            log.warn("[render] 标记失败异常: {}", e.getMessage());
        }
    }

    /* ---------------- v59 时间线 / 成片记录辅助 ---------------- */

    private RenderTimeline findTimeline(String projectId, int episodeNo) {
        return timelineMapper.selectOne(new LambdaQueryWrapper<RenderTimeline>()
                .eq(RenderTimeline::getProjectId, projectId)
                .eq(RenderTimeline::getEpisodeNo, episodeNo)
                .last("limit 1"));
    }

    /** clips JSON → DTO 列表（容错：解析失败返回空列表，不阻断渲染） */
    private List<Dtos.TimelineClipDto> parseClips(String json) {
        if (json == null || json.isBlank()) {
            return new ArrayList<>();
        }
        try {
            List<Dtos.TimelineClipDto> list = om.readValue(json, new TypeReference<List<Dtos.TimelineClipDto>>() { });
            return list == null ? new ArrayList<>() : new ArrayList<>(list);
        } catch (Exception e) {
            log.warn("[render] 时间线解析失败: {}", e.getMessage());
            return new ArrayList<>();
        }
    }

    /** 分镜默认片段时长（秒） */
    private static double durationOf(Shot s) {
        return s.getDurationSec() == null ? 5.0 : s.getDurationSec().doubleValue();
    }

    private void updateOutput(String outputId, int progress, String status, String error) {
        try {
            outputMapper.update(null, new LambdaUpdateWrapper<RenderOutput>()
                    .set(RenderOutput::getProgress, progress)
                    .set(RenderOutput::getStatus, status)
                    .set(RenderOutput::getError, error)
                    .set(RenderOutput::getUpdatedAt, new Date())
                    .eq(RenderOutput::getId, outputId));
        } catch (Exception e) {
            log.warn("[render] 更新成片记录失败 {}: {}", outputId, e.getMessage());
        }
    }

    private void failOutput(String outputId, String projectId, String error) {
        String msg = error == null ? "合成失败" : (error.length() > 500 ? error.substring(0, 500) : error);
        updateOutput(outputId, 0, "failed", msg);
        failProject(projectId, msg);
    }

    /** [v59c] ffprobe 读取视频宽高（用于字幕字号/折行自适应）；失败返回 {0,0} */
    private int[] probeSize(String file) {
        try {
            ProcessBuilder pb = new ProcessBuilder(ffprobeBin, "-v", "error", "-select_streams", "v:0",
                    "-show_entries", "stream=width,height", "-of", "csv=p=0", file);
            pb.redirectErrorStream(true);
            Process proc = pb.start();
            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    sb.append(line.trim());
                }
            }
            proc.waitFor();
            String[] parts = sb.toString().split(",");
            if (parts.length >= 2) {
                return new int[]{Integer.parseInt(parts[0].trim()), Integer.parseInt(parts[1].trim())};
            }
        } catch (Exception e) {
            log.warn("[render] ffprobe 尺寸读取失败 {}: {}", file, e.getMessage());
        }
        return new int[]{0, 0};
    }

    /**
     * [v59u] 探测源视频是否含音频流。
     * 上游 AI 视频生成（可灵/即梦/Vidu 等）返回的 MP4 通常**没有音轨**，
     * 而混音 filter 若硬引用 [0:a] 会直接失败并导致「第 N 段渲染失败」→ 渲染前必须先判定。
     * 探测异常时返回 true（按旧行为处理），避免因探测本身失败而改变既有链路。
     */
    private boolean probeHasAudio(String file) {
        try {
            ProcessBuilder pb = new ProcessBuilder(ffprobeBin, "-v", "error", "-select_streams", "a:0",
                    "-show_entries", "stream=codec_name", "-of", "csv=p=0", file);
            pb.redirectErrorStream(true);
            Process proc = pb.start();
            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    sb.append(line.trim());
                }
            }
            proc.waitFor();
            return !sb.toString().isBlank();
        } catch (Exception e) {
            log.warn("[render] ffprobe 音轨探测失败 {}: {}", file, e.getMessage());
            return true;
        }
    }

    /**
     * [v59v] 读取视频帧率（r_frame_rate，形如 24/1、30000/1001）。
     * 帧率不一致同样会破坏 concat -c copy 的一致性（播放端丢帧/变速），失败返回 null（不做对齐）。
     */
    private Double probeFps(String file) {
        try {
            ProcessBuilder pb = new ProcessBuilder(ffprobeBin, "-v", "error", "-select_streams", "v:0",
                    "-show_entries", "stream=r_frame_rate", "-of", "csv=p=0", file);
            pb.redirectErrorStream(true);
            Process proc = pb.start();
            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    sb.append(line.trim());
                }
            }
            proc.waitFor();
            String s = sb.toString().trim();
            if (s.isEmpty()) {
                return null;
            }
            double v;
            if (s.contains("/")) {
                String[] p = s.split("/");
                double num = Double.parseDouble(p[0].trim());
                double den = Double.parseDouble(p[1].trim());
                v = den > 0 ? num / den : 0;
            } else {
                v = Double.parseDouble(s);
            }
            /* 合理性过滤：VFR / 异常 r_frame_rate（例如 1000/1）不能拿来当 -r 目标，否则帧数爆炸 */
            return (v >= 1 && v <= 120) ? v : null;
        } catch (Exception e) {
            log.warn("[render] ffprobe 帧率读取失败 {}: {}", file, e.getMessage());
            return null;
        }
    }

    /** ffprobe 读取媒体时长（ms）；失败返回 0（前端按片段时长估算） */
    private int probeDurationMs(String file) {
        try {
            ProcessBuilder pb = new ProcessBuilder(ffprobeBin, "-v", "error", "-show_entries",
                    "format=duration", "-of", "default=noprint_wrappers=1:nokey=1", file);
            pb.redirectErrorStream(true);
            Process proc = pb.start();
            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    sb.append(line.trim());
                }
            }
            proc.waitFor();
            double sec = Double.parseDouble(sb.toString().trim());
            return (int) Math.round(sec * 1000);
        } catch (Exception e) {
            log.warn("[render] ffprobe 时长读取失败 {}: {}", file, e.getMessage());
            return 0;
        }
    }

    /** 渲染成功后的工作目录清理：仅保留已入库的成片文件，删除 seg_*.mp4、concat.txt、本地 final.mp4（失败时保留便于排查） */
    /**
     * [v283] 清理过期的渲染临时目录。
     * <p>为什么需要：成功路径会调 {@link #cleanupWorkDir}，但任务失败、进程被杀、
     * 或工作目录加了唯一后缀后残留的目录没人收，磁盘只涨不降（实测本地已积 46MB）。
     * 按「最后修改时间超过 N 小时」判定，正在渲染的目录因为 ffmpeg 持续写入不会被误删。
     *
     * @return 清理掉的目录数
     */
    public int cleanStaleWorkDirs(int olderThanHours) {
        Path root = Paths.get(uploadsDir).toAbsolutePath().normalize().resolve("render");
        if (!Files.isDirectory(root)) {
            return 0;
        }
        long threshold = System.currentTimeMillis() - olderThanHours * 3600_000L;
        int removed = 0;
        try (java.util.stream.Stream<Path> list = Files.list(root)) {
            for (Path p : (Iterable<Path>) list::iterator) {
                try {
                    if (!Files.isDirectory(p)) {
                        continue; // 兼容老版本直接落在 render/ 下的散文件，不动
                    }
                    if (Files.getLastModifiedTime(p).toMillis() > threshold) {
                        continue;
                    }
                    cleanupWorkDir(p);
                    removed++;
                } catch (Exception e) {
                    log.debug("[render] 清理临时目录跳过 {}: {}", p.getFileName(), e.getMessage());
                }
            }
        } catch (Exception e) {
            log.warn("[render] 扫描渲染临时目录失败: {}", e.getMessage());
        }
        return removed;
    }

    private void cleanupWorkDir(Path workDir) {
        if (workDir == null) {
            return;
        }
        try {
            if (!Files.exists(workDir)) {
                return;
            }
            try (java.util.stream.Stream<Path> walk = Files.walk(workDir)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                    try {
                        Files.deleteIfExists(p);
                    } catch (Exception ignored) {
                        // 单个文件删除失败不影响主流程
                    }
                });
            }
            log.info("[render] 已清理渲染临时目录 {}", workDir.getFileName());
        } catch (Exception e) {
            log.warn("[render] 清理临时目录失败 {}: {}", workDir, e.getMessage());
        }
    }

    private boolean isFfmpegAvailable() {
        try {
            ProcessBuilder pb = new ProcessBuilder(ffmpegBin, "-version");
            pb.redirectErrorStream(true);
            Process proc = pb.start();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                while (br.readLine() != null) {
                    // 读到内容即说明可执行
                }
            }
            int code = proc.waitFor();
            return code == 0;
        } catch (Exception e) {
            log.warn("[render] FFmpeg 不可用: {}", e.getMessage());
            return false;
        }
    }

    /** 清洗字幕文本：去换行/超长截断（drawtext 单行，避免溢出） */
    private static String cleanSubtitle(String raw) {
        if (raw == null) {
            return "";
        }
        String s = raw.replaceAll("[\\r\\n]+", " ").trim();
        int[] cps = s.codePoints().limit(60).toArray();
        return new String(cps, 0, cps.length);
    }

    private Project requireOwned(String projectId, LoginUser user) {
        Project p = projectMapper.selectById(projectId);
        if (p == null) {
            throw ApiException.notFound("项目不存在");
        }
        if (!p.getOwnerId().equals(user.id()) && !user.isAdmin()) {
            throw ApiException.forbidden("无权访问该项目");
        }
        return p;
    }
}
