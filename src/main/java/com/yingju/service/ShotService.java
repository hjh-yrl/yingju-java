package com.yingju.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.yingju.common.ApiException;
import com.yingju.dto.Dtos;
import com.yingju.dto.Mappers;
import com.yingju.entity.ShotVideoHistory;
import com.yingju.storage.StorageService;
import lombok.extern.slf4j.Slf4j;
import com.yingju.entity.Scene;
import com.yingju.entity.ScriptTask;
import com.yingju.entity.Shot;
import com.yingju.entity.ShotLens;
import com.yingju.entity.ShotVideoHistory;
import com.yingju.mapper.SceneMapper;
import com.yingju.mapper.ScriptTaskMapper;
import com.yingju.mapper.ShotLensMapper;
import com.yingju.mapper.ShotMapper;
import com.yingju.mapper.ShotVideoHistoryMapper;
import com.yingju.security.LoginUser;
import com.yingju.service.director.DirectorDict;
import com.yingju.util.Secure;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap; // [v162] 视频任务颗粒度：批量索引 scene/episode/镜头数
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 分镜/任务侧栏服务（对齐线上 /shots、/video-tasks、/script-tasks 路由）。
 * 注：分镜批量生成 generate、视频生成 generate-video/video-task/cancel/regenerate 依赖
 * 模型渠道网关（withKeyGate/故障转移/轮询），归入下一批 LLM 基础设施后落地。
 */
@Slf4j
@Service
public class ShotService {

    private final ShotMapper shotMapper;
    private final SceneMapper sceneMapper;
    private final ScriptTaskMapper scriptTaskMapper;
    private final ProjectService projectService;
    /* [v63] 注入 ShotGenService：删除生成中的镜头时先取消视频生成（退款+重置），再物理删除 */
    private final ShotGenService shotGenService;
    /* [v115] 删除分镜时级联清理镜头（shot_lenses）与视频历史（shot_video_history） */
    private final ShotLensMapper shotLensMapper;
    private final ShotVideoHistoryMapper shotVideoHistoryMapper;
    /* [v120c] 删除分镜时同步删除存储对象（首帧图/视频/封面，MinIO/本地） */
    private final StorageService storage;
    /* [v120d] 删除分镜时连坐清理该分镜的资产引用（否则资产被幽灵引用锁死） */
    private final com.yingju.mapper.AssetReferenceMapper assetReferenceMapper;
    /* [v162] 视频任务颗粒度：需按 scene_id 取回集号(scene→episode)与镜头数(shot_lenses) */
    private final com.yingju.mapper.EpisodeMapper episodeMapper;

    public ShotService(ShotMapper shotMapper, SceneMapper sceneMapper,
                       ScriptTaskMapper scriptTaskMapper, ProjectService projectService,
                       ShotGenService shotGenService, ShotLensMapper shotLensMapper,
                       ShotVideoHistoryMapper shotVideoHistoryMapper, StorageService storage,
                       com.yingju.mapper.AssetReferenceMapper assetReferenceMapper,
                       /* [v162] 视频任务颗粒度：查 scene→episode 拿集号 */
                       com.yingju.mapper.EpisodeMapper episodeMapper) {
        this.shotMapper = shotMapper;
        this.sceneMapper = sceneMapper;
        this.scriptTaskMapper = scriptTaskMapper;
        this.projectService = projectService;
        this.shotGenService = shotGenService;
        this.shotLensMapper = shotLensMapper;
        this.shotVideoHistoryMapper = shotVideoHistoryMapper;
        this.storage = storage;
        this.assetReferenceMapper = assetReferenceMapper;
        this.episodeMapper = episodeMapper;
    }

    /* ---------------- 分镜 CRUD ---------------- */

    /** GET /shots?project_id=xx：项目内全部分镜（scene_no + shot_no 排序，上限 500） */
    public Dtos.ShotsResp listByProject(String projectId, LoginUser user) {
        if (projectId == null || projectId.isBlank()) {
            throw ApiException.badRequest("缺少 project_id 参数");
        }
        projectService.requireOwned(projectId, user);
        List<Shot> rows = shotMapper.selectList(new LambdaQueryWrapper<Shot>()
                .eq(Shot::getProjectId, projectId)
                .orderByAsc(Shot::getSceneNo)
                .orderByAsc(Shot::getShotNo)
                .last("limit 500"));
        return new Dtos.ShotsResp(mapShots(rows));
    }

    /** GET /shots/{id}：单分镜查询（v112 补，此前缺失导致 GET 500） */
    public Dtos.ShotResp getOne(String shotId, LoginUser user) {
        return new Dtos.ShotResp(Mappers.toShotDto(requireShot(shotId, user)));
    }

    /** POST /shots：手动添加分镜（v41 语义，序号默认场景内最大+1） */
    @Transactional
    public Dtos.ShotResp create(LoginUser user, Dtos.ShotCreateReq req) {
        if (req.projectId() == null || req.projectId().isBlank()) {
            throw ApiException.badRequest("缺少 projectId");
        }
        if (req.title() == null || req.title().trim().isEmpty()) {
            throw ApiException.badRequest("分镜名称不能为空");
        }
        if (req.sceneId() == null || req.sceneId().isBlank()) {
            throw ApiException.badRequest("缺少 sceneId（请在场景下添加分镜）");
        }
        projectService.requireOwned(req.projectId(), user);
        Scene scene = sceneMapper.selectById(req.sceneId());
        if (scene == null) {
            throw ApiException.notFound("场景不存在");
        }
        Shot max = shotMapper.selectOne(new LambdaQueryWrapper<Shot>()
                .eq(Shot::getSceneId, req.sceneId())
                .orderByDesc(Shot::getShotNo)
                .last("limit 1"));
        int shotNo = req.shotNo() != null && req.shotNo() > 0 ? req.shotNo() : (max == null ? 0 : max.getShotNo()) + 1;
        String prompt = req.prompt() == null ? "" : req.prompt().trim();
        double durationSec = req.durationSec() != null && req.durationSec() > 0 ? req.durationSec() : 2.0;

        Shot s = new Shot();
        s.setId(Secure.uuid());
        s.setProjectId(req.projectId());
        s.setSceneId(req.sceneId());
        s.setUserId(user.id());
        s.setSceneNo(scene.getSceneNo() == null ? "" : String.valueOf(scene.getSceneNo()));
        s.setShotNo(shotNo);
        s.setTitle(req.title().trim().substring(0, Math.min(60, req.title().trim().length())));
        s.setShotSize(req.shotSize() == null || req.shotSize().isBlank() ? "全景" : req.shotSize());
        /* [v161] 运镜必须归一化到 DirectorDict.MOVEMENT 枚举：前端下拉框只有这样才渲染得出值。
           原来直接存 req 原值 → 库里出现「缓慢推进/固定镜头」等自由文本 → Select 匹配不到 → 显示空白
           （用户报「分镜镜头的运镜没生成出来」的次因）。 */
        s.setCameraMovement(DirectorDict.normMovement(req.cameraMovement()));
        s.setVisualDescription(prompt);
        s.setMotionDescription("");
        s.setCameraMovementDescription("");
        s.setCharacterAction("");
        s.setOriginalDialogue("");
        s.setDialogue("");
        s.setNarration("");
        s.setSubtitleText("");
        s.setPromptImage("");
        s.setPromptVideo(prompt);
        s.setTtsVoice("青年男声");
        s.setTtsSpeed(BigDecimal.valueOf(1.0));
        s.setDurationSec(BigDecimal.valueOf(durationSec));
        s.setStartCharacterState(req.startCharacterState() == null ? "" : req.startCharacterState());
        s.setEndCharacterState(req.endCharacterState() == null ? "" : req.endCharacterState());
        s.setStatus("pending");
        s.setAssetMap("{}");
        s.setVideoStatus("pending");
        s.setVoiceStatus("pending");
        s.setVideoProgress(0);
        s.setRefImages("[]");
        s.setLinkedAssets("[]");
        Date now = new Date();
        s.setCreatedAt(now);
        s.setUpdatedAt(now);
        shotMapper.insert(s);
        return new Dtos.ShotResp(Mappers.toShotDto(shotMapper.selectById(s.getId())));
    }

    /** PATCH/PUT /shots/{id}：与线上一致的稀疏字段更新 */
    public Dtos.ShotResp update(String shotId, LoginUser user, JsonNode body) {
        Shot shot = requireShot(shotId, user);
        if (has(body, "sceneId")) shot.setSceneId(text(body, "sceneId"));
        if (has(body, "sceneNo")) shot.setSceneNo(String.valueOf(body.get("sceneNo").asText()));
        if (has(body, "shotNo")) shot.setShotNo(body.get("shotNo").asInt());
        if (has(body, "shotSize")) shot.setShotSize(text(body, "shotSize"));
        /* [v161] 归一化：见 create() 的说明。此路径是「分镜管理页改运镜」，同样要收敛。 */
        if (has(body, "cameraMovement")) shot.setCameraMovement(DirectorDict.normMovement(text(body, "cameraMovement")));
        if (has(body, "promptImage")) shot.setPromptImage(text(body, "promptImage"));
        if (has(body, "promptVideo")) shot.setPromptVideo(text(body, "promptVideo"));
        if (has(body, "dialogue")) shot.setDialogue(text(body, "dialogue"));
        if (has(body, "narration")) shot.setNarration(text(body, "narration"));
        if (has(body, "subtitleText")) shot.setSubtitleText(text(body, "subtitleText"));
        if (has(body, "ttsVoice")) shot.setTtsVoice(text(body, "ttsVoice"));
        if (has(body, "ttsSpeed")) shot.setTtsSpeed(BigDecimal.valueOf(body.get("ttsSpeed").asDouble()));
        if (has(body, "durationSec")) shot.setDurationSec(BigDecimal.valueOf(body.get("durationSec").asDouble()));
        if (has(body, "status")) shot.setStatus(text(body, "status"));
        if (has(body, "assetMap")) shot.setAssetMap(raw(body, "assetMap"));
        if (has(body, "imageUrl")) shot.setImageUrl(text(body, "imageUrl"));
        if (has(body, "videoStatus")) shot.setVideoStatus(text(body, "videoStatus"));
        if (has(body, "voiceStatus")) shot.setVoiceStatus(text(body, "voiceStatus"));
        /* [v59] 配音工作台：支持清除/替换配音音频与情感（voiceUrl 可空，清空传 ''） */
        if (has(body, "voiceUrl")) shot.setVoiceUrl(text(body, "voiceUrl"));
        if (has(body, "voiceEmotion")) shot.setVoiceEmotion(text(body, "voiceEmotion"));
        if (has(body, "videoUrl")) shot.setVideoUrl(text(body, "videoUrl"));
        if (has(body, "title")) shot.setTitle(text(body, "title"));
        if (has(body, "visualDescription")) shot.setVisualDescription(text(body, "visualDescription"));
        if (has(body, "motionDescription")) shot.setMotionDescription(text(body, "motionDescription"));
        if (has(body, "cameraMovementDescription")) shot.setCameraMovementDescription(text(body, "cameraMovementDescription"));
        if (has(body, "characterAction")) shot.setCharacterAction(text(body, "characterAction"));
        if (has(body, "originalDialogue")) shot.setOriginalDialogue(text(body, "originalDialogue"));
        /* [v271] skill 的 5 个维度：允许手改（用户/AI 助手都可能调整）。
           不接这 5 行的话，前端提交了也会被静默忽略 —— 界面看起来保存成功、刷新后变回原值。 */
        if (has(body, "composition")) shot.setComposition(text(body, "composition"));
        if (has(body, "lightingTone")) shot.setLightingTone(text(body, "lightingTone"));
        if (has(body, "comicEffect")) shot.setComicEffect(text(body, "comicEffect"));
        if (has(body, "transition")) shot.setTransition(text(body, "transition"));
        if (has(body, "remark")) shot.setRemark(text(body, "remark"));
        if (has(body, "refImages")) shot.setRefImages(raw(body, "refImages"));
        if (has(body, "refVideoUrl")) shot.setRefVideoUrl(text(body, "refVideoUrl"));
        /* [v221] 参考视频列表（≤3 段）：落 JSON 列，并把旧单值列同步成第一段
           （旧工作台/旧接口读的是 ref_video_url，不同步会出现「新 UI 有、旧页没有」） */
        if (has(body, "refVideoUrls")) {
            shot.setRefVideoUrls(raw(body, "refVideoUrls"));
            JsonNode varr = body.get("refVideoUrls");
            String firstVid = "";
            if (varr != null && varr.isArray()) {
                for (JsonNode n : varr) {
                    String u = n.asText("");
                    if (!u.isBlank()) {
                        firstVid = u.trim();
                        break;
                    }
                }
            }
            shot.setRefVideoUrl(firstVid);
        }
        if (has(body, "linkedAssets")) shot.setLinkedAssets(raw(body, "linkedAssets"));
        if (has(body, "generationParams")) shot.setGenerationParams(raw(body, "generationParams"));
        if (has(body, "firstFrameUrl")) shot.setFirstFrameUrl(text(body, "firstFrameUrl"));
        /* [v151] 尾帧图（首尾帧模式），与 firstFrameUrl 配对；不在白名单会 200 但值不变 */
        if (has(body, "lastFrameUrl")) shot.setLastFrameUrl(text(body, "lastFrameUrl"));
        if (has(body, "startCharacterState")) shot.setStartCharacterState(text(body, "startCharacterState"));
        if (has(body, "endCharacterState")) shot.setEndCharacterState(text(body, "endCharacterState"));
        shot.setUpdatedAt(new Date());
        shotMapper.updateById(shot);
        return new Dtos.ShotResp(Mappers.toShotDto(shotMapper.selectById(shotId)));
    }

    @Transactional
    public Dtos.OkResp delete(String shotId, LoginUser user) {
        Shot shot = requireShot(shotId, user);
        /* [v63-问题1] 生成中的镜头删除 = 先取消视频生成（退款+重置 pending/draft），再物理删除：
           否则后台生成任务继续跑，任务列表仍显示该任务（用户反馈"删了还在生成"） */
        if ("generating".equals(shot.getVideoStatus())) {
            try {
                shotGenService.cancelVideo(user, shotId);
            } catch (Exception e) {
                /* 取消失败不阻塞删除；日志留痕 */
                throw ApiException.badRequest("取消生成失败：" + e.getMessage());
            }
        }
        /* [v115] 级联删除该分镜的镜头与视频历史，避免留下孤儿数据 */
        /* [v120c] 删除前先同步删除存储对象（MinIO/本地）：分镜首帧图 + 视频 + 视频历史里的视频/封面 */
        deleteStorageQuiet(shot.getImageUrl());
        deleteStorageQuiet(shot.getFirstFrameUrl());
        deleteStorageQuiet(shot.getVideoUrl());
        List<ShotVideoHistory> vh = shotVideoHistoryMapper.selectList(
                new LambdaQueryWrapper<ShotVideoHistory>().eq(ShotVideoHistory::getShotId, shotId));
        for (ShotVideoHistory v : vh) {
            deleteStorageQuiet(v.getVideoUrl());
            deleteStorageQuiet(v.getCoverUrl());
        }
        shotLensMapper.delete(new LambdaQueryWrapper<ShotLens>().eq(ShotLens::getShotId, shotId));
        shotVideoHistoryMapper.delete(new LambdaQueryWrapper<ShotVideoHistory>().eq(ShotVideoHistory::getShotId, shotId));
        /* [v120d] 连坐清理该分镜的资产引用（否则资产被幽灵引用锁死无法删除） */
        assetReferenceMapper.delete(new LambdaQueryWrapper<com.yingju.entity.AssetReference>()
                .eq(com.yingju.entity.AssetReference::getShotId, shotId));
        shotMapper.deleteById(shotId);
        return new Dtos.OkResp(true);
    }

    /** [v120c] 静默删除存储对象：失败只告警不影响主流程；非本存储域 URL 自动跳过 */
    private void deleteStorageQuiet(String url) {
        if (url == null || url.isBlank()) {
            return;
        }
        try {
            storage.delete(url);
        } catch (Exception e) {
            log.warn("[shot] 删除存储对象失败（忽略）url={} err={}", url, e.toString());
        }
    }

    /* ---------------- 任务侧栏 ---------------- */

    /**
     * GET /video-tasks?status=all：视频生成任务列表。
     * - 默认（无 status / generating）：仅进行中任务（前端轮询用）
     * - status=all：全部历史任务（video_status != pending，含 done/failed），供刷新后恢复任务列表
     */
    public Dtos.VideoTasksResp videoTasks(LoginUser user, String status) {
        LambdaQueryWrapper<Shot> qw = new LambdaQueryWrapper<Shot>()
                .eq(Shot::getUserId, user.id())
                /* [v49-任务列表] 按创建时间倒序（谁后生成谁在前） */
                .orderByDesc(Shot::getCreatedAt)
                .last("limit 100");
        if ("all".equalsIgnoreCase(status)) {
            qw.ne(Shot::getVideoStatus, "pending");
        } else {
            qw.eq(Shot::getVideoStatus, "generating");
        }
        List<Shot> rows = shotMapper.selectList(qw);
        /* [v162] 任务颗粒度：批量取回「幕→集」与「镜头数」，避免逐条查库（N+1）。
           幕：一次 in 查 scenes；集：一次 in 查 episodes；镜头数：一次查 shot_lenses 后内存分组。 */
        Map<String, Scene> sceneById = new HashMap<>();
        Map<String, Integer> episodeNoById = new HashMap<>();
        Map<String, Integer> lensCountByShotId = new HashMap<>();
        List<String> sceneIds = rows.stream().map(Shot::getSceneId)
                .filter(id -> id != null && !id.isBlank()).distinct().collect(Collectors.toList());
        if (!sceneIds.isEmpty()) {
            for (Scene sc : sceneMapper.selectList(new LambdaQueryWrapper<Scene>().in(Scene::getId, sceneIds))) {
                sceneById.put(sc.getId(), sc);
            }
            List<String> epIds = sceneById.values().stream().map(Scene::getEpisodeId)
                    .filter(id -> id != null && !id.isBlank()).distinct().collect(Collectors.toList());
            if (!epIds.isEmpty()) {
                for (com.yingju.entity.Episode ep : episodeMapper.selectList(
                        new LambdaQueryWrapper<com.yingju.entity.Episode>().in(com.yingju.entity.Episode::getId, epIds))) {
                    episodeNoById.put(ep.getId(), ep.getEpisodeNo());
                }
            }
        }
        List<String> shotIds = rows.stream().map(Shot::getId).collect(Collectors.toList());
        if (!shotIds.isEmpty()) {
            for (ShotLens l : shotLensMapper.selectList(new LambdaQueryWrapper<ShotLens>().in(ShotLens::getShotId, shotIds))) {
                lensCountByShotId.merge(l.getShotId(), 1, Integer::sum);
            }
        }
        List<Dtos.VideoTaskItem> items = new ArrayList<>();
        for (Shot s : rows) {
            JsonNode gp = Mappers.parseNode(s.getGenerationParams());
            String model = gp == null ? "" : gp.path("model").asText("");
            String err = s.getVideoError() == null ? "" : s.getVideoError();
            Scene sc = s.getSceneId() == null ? null : sceneById.get(s.getSceneId());
            Integer epNo = sc == null ? null : episodeNoById.get(sc.getEpisodeId());
            items.add(new Dtos.VideoTaskItem(s.getId(), s.getProjectId(), s.getShotNo(),
                    s.getTitle(), s.getVideoStatus(),
                    s.getVideoProgress() == null ? 0 : s.getVideoProgress(),
                    model, Secure.fmtCn(s.getUpdatedAt()),
                    s.getVideoUrl() == null ? "" : s.getVideoUrl(), err,
                    Secure.fmtCn(s.getCreatedAt()),
                    /* [v58c] 任务开始时间取 video_started_at（提交时刻）；旧数据为空返回空串，
                       前端据此隐藏"开始时间/总耗时"，避免误用 shot.created_at 显示成几十分钟 */
                    Secure.fmtCn(s.getVideoStartedAt()),
                    /* [v162] 定位信息：集/幕/镜头数（前端据此显示 E01·SC02·SB03 并跳转）
                       ⚠️ 幕号取 Scene.sceneNo（Integer）；Shot.sceneNo 是 String（分镜自己存的幕号快照），
                       类型不同不能混用，否则编译期 String→Integer 报错。 */
                    sc == null ? null : sc.getEpisodeId(), epNo,
                    s.getSceneId(), sc == null ? null : sc.getSceneNo(),
                    lensCountByShotId.getOrDefault(s.getId(), 0)));
        }
        return new Dtos.VideoTasksResp(items);
    }

    public Dtos.ScriptTaskListResp listScriptTasks(LoginUser user) {
        List<ScriptTask> rows = scriptTaskMapper.selectList(new LambdaQueryWrapper<ScriptTask>()
                .eq(ScriptTask::getUserId, user.id())
                .orderByDesc(ScriptTask::getUpdatedAt)
                /* [v187] 30 → 60：v187 起「角色描绘」一键任务 = 1 个父任务 + N 个角色子任务，
                   一个 30 角色的项目光这一单就 31 行 —— 取 30 会把父任务挤出列表，
                   任务中心的 parentId 折叠随即失效（子任务全被当成独立条目平铺）。
                   60 足以覆盖两个完整批次，代价只是列表多传几十行 JSON。 */
                .last("limit 60"));
        List<Dtos.ScriptTaskDto> out = new ArrayList<>();
        for (ScriptTask t : rows) {
            out.add(new Dtos.ScriptTaskDto(t.getId(), t.getStatus(),
                    t.getModelName() == null || t.getModelName().isBlank() ? "剧本生成" : t.getModelName(),
                    t.getProjectId(), t.getTotal() == null ? 0 : t.getTotal(),
                    t.getDone() == null ? 0 : t.getDone(), t.getCurrentStep() == null ? "" : t.getCurrentStep(),
                    t.getError() == null ? "" : t.getError(),
                    Secure.fmtCn(t.getUpdatedAt()), Secure.fmtCn(t.getCreatedAt()),
                    t.getTaskLabel() == null || t.getTaskLabel().isBlank() ? "剧本生成" : t.getTaskLabel(),
                    /* [V9] 子任务（分镜镜头生成）带父任务 id，前端任务中心据此折叠展示 */
                    t.getParentId(),
                    /* [V10] 一键流程 id，任务中心据此把同一流程的各阶段归组 */
                    t.getPipelineId(),
                    /* [v194] 失败集号 → 前端据此决定是否显示「重试」按钮
                       （非空即代表失败在按集循环内、可只补跑这几集）。
                       解析失败一律退化成空列表（= 不给按钮），宁可少给按钮也不能让用户点了报错。 */
                    parseEpisodes(t.getFailedEpisodes())));
        }
        return new Dtos.ScriptTaskListResp(out);
    }

    /**
     * [v194] 解析 {@code script_tasks.failed_episodes} 的 JSON 数组为集号列表。
     *
     * <p>容错优先：列可能是 null / 空串 / 历史脏值 / 被手工改坏 —— 一律退化成空列表，
     * 由前端按「空 = 不给重试按钮」处理。宁可少给一个按钮，也不能让用户点了才报错。
     */
    private List<Integer> parseEpisodes(String raw) {
        List<Integer> out = new ArrayList<>();
        if (raw == null || raw.isBlank()) {
            return out;
        }
        try {
            JsonNode n = new com.fasterxml.jackson.databind.ObjectMapper().readTree(raw);
            if (n != null && n.isArray()) {
                for (JsonNode e : n) {
                    if (e == null) {
                        continue;
                    }
                    if (e.isNumber()) {
                        out.add(e.asInt());
                    } else if (e.isTextual()) {
                        try {
                            out.add(Integer.parseInt(e.asText().trim()));
                        } catch (NumberFormatException ignore) {
                            /* 单条脏值跳过 */
                        }
                    }
                }
            }
        } catch (Exception ignore) {
            /* 解析失败退化成空列表（不给重试按钮） */
        }
        return out;
    }

    @Transactional
    public Dtos.TaskCreatedResp createScriptTask(LoginUser user, Dtos.ScriptTaskCreateReq req) {
        String projectId = req.projectId() == null ? "" : req.projectId();
        projectService.requireOwned(projectId, user);
        int total = Math.max(0, req.total() == null ? 0 : req.total());
        /* [v58c] modelName 只存模型名；任务标题由 taskLabel 承载（原先前端把"分镜生成"塞进 modelName，
           任务中心又硬编码"剧本生成"，导致分镜任务标题错显） */
        String modelName = req.modelName() == null ? "" : req.modelName().trim();
        String taskLabel = req.taskLabel() == null || req.taskLabel().isBlank() ? "剧本生成" : req.taskLabel().trim();
        /* [V9] 子任务归属：分镜生成完成后自动登记的「分镜镜头生成」会带父任务 id，
           任务中心据此把镜头进度折叠在分镜生成下面，避免用户以为「分镜完成 = 镜头也完成」。 */
        String parentId = req.parentId() == null || req.parentId().isBlank() ? null : req.parentId().trim();
        /* [V10] 一键流程归属：各阶段任务都带 pipelineId，任务中心可按流程折叠展示 */
        String pipelineId = req.pipelineId() == null || req.pipelineId().isBlank() ? null : req.pipelineId().trim();
        ScriptTask task = new ScriptTask();
        task.setId(Secure.uuid());
        task.setUserId(user.id());
        task.setProjectId(projectId);
        task.setParentId(parentId);
        task.setPipelineId(pipelineId);
        task.setModelName(modelName);
        task.setTaskLabel(taskLabel);
        task.setTotal(total);
        task.setDone(0);
        task.setCurrentStep("LLM 生成中");
        task.setStatus("running");
        Date now = new Date();
        task.setCreatedAt(now);
        task.setUpdatedAt(now);
        scriptTaskMapper.insert(task);
        return new Dtos.TaskCreatedResp(new Dtos.TaskIdResp(task.getId()));
    }

    /** PATCH /script-tasks/{id}：进度上报（done/currentStep/status/error） */
    public Dtos.OkResp patchScriptTask(String taskId, LoginUser user, JsonNode body) {
        ScriptTask task = scriptTaskMapper.selectById(taskId);
        if (task == null) {
            throw ApiException.notFound("任务不存在");
        }
        if (!task.getUserId().equals(user.id()) && !user.isAdmin()) {
            throw new ApiException(403, "无权操作该任务");
        }
        if (has(body, "done")) task.setDone(Math.max(0, body.get("done").asInt()));
        if (has(body, "currentStep")) task.setCurrentStep(String.valueOf(body.get("currentStep").asText()));
        if (has(body, "status")) {
            String newStatus = String.valueOf(body.get("status").asText());
            /* [v182][bugfix] 终态保护：后端已把任务置 done（= 剧本真实落库成功）后，
               不再接受前端把它降级成 failed。
               背景：剧本生成响应耗时长（实测 130s+），响应体在传输途中被截断时，
               前端 catch 会补写一条 failed —— 若不拦，会把后端已经写对的 done 覆盖成
               「失败」，出现「数据已落库却显示失败」这种更糟的自相矛盾。
               为什么以 done 为权威：done 是后端在 upsertScript 落库成功那一刻写的，
               有真实数据支撑；而前端的 failed 只代表「这次 HTTP 往返没能正常结束」。 */
            if ("failed".equals(newStatus)) {
                ScriptTask fresh = scriptTaskMapper.selectById(taskId);
                if (fresh != null && "done".equals(fresh.getStatus())) {
                    return new Dtos.OkResp(true);   // 忽略本次降级，保留真实终态 done
                }
            }
            task.setStatus(newStatus);
        }
        if (has(body, "error")) task.setError(body.get("error").isNull() ? "" : body.get("error").asText());
        task.setUpdatedAt(new Date());
        scriptTaskMapper.updateById(task);
        return new Dtos.OkResp(true);
    }

    /* ---------------- 内部 ---------------- */

    private Shot requireShot(String shotId, LoginUser user) {
        Shot shot = shotMapper.selectById(shotId);
        if (shot == null) {
            throw ApiException.notFound("分镜不存在");
        }
        // 归属校验（缺失 404 / 越权 403 由 requireOwned 抛出）
        projectService.requireOwned(shot.getProjectId(), user);
        return shot;
    }

    private List<Dtos.ShotDto> mapShots(List<Shot> rows) {
        List<Dtos.ShotDto> out = new ArrayList<>();
        for (Shot s : rows) {
            out.add(Mappers.toShotDto(s));
        }
        return out;
    }

    private static boolean has(JsonNode node, String field) {
        return node != null && node.has(field) && !node.get(field).isNull();
    }

    private static String text(JsonNode node, String field) {
        return node.get(field).isTextual() ? node.get(field).asText() : node.get(field).toString();
    }

    private static String raw(JsonNode node, String field) {
        JsonNode v = node.get(field);
        return v == null || v.isNull() ? null : v.toString();
    }
}
