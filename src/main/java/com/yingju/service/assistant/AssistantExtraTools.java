package com.yingju.service.assistant;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.yingju.common.ApiException;
import com.yingju.dto.Dtos;
import com.yingju.dto.Mappers;
import com.yingju.entity.Asset;
import com.yingju.entity.AssistantToolCall;
import com.yingju.entity.BillingConfig;
import com.yingju.entity.Episode;
import com.yingju.entity.Scene;
import com.yingju.entity.Shot;
import com.yingju.entity.ShotLens;
import com.yingju.entity.VoicePreset;
import com.yingju.mapper.AssetMapper;
import com.yingju.mapper.BillingConfigMapper;
import com.yingju.mapper.EpisodeMapper;
import com.yingju.mapper.SceneMapper;
import com.yingju.mapper.ShotLensMapper;
import com.yingju.mapper.ShotMapper;
import com.yingju.security.LoginUser;
import com.yingju.service.AssetGenService;
import com.yingju.service.AssetService;
import com.yingju.service.NarrationService;
import com.yingju.service.PipelineService;
import com.yingju.service.ProjectService;
import com.yingju.service.RenderService;
import com.yingju.service.ScriptGenService;
import com.yingju.service.ShotGenService;
import com.yingju.service.ShotLensService;
import com.yingju.service.ShotService;
import com.yingju.service.VisualStyleService;
import com.yingju.service.VoicePresetService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * [v253] 助手「缺口补齐」工具执行器：把 v252 之后剩下的 43 个系统能力接通。
 *
 * <p>🔴 与 {@link AssistantPageTools} 的分工：那边是 v250 的「三页 12 件套 + v252 新建」，
 * 这边是**全站其余能力**（导出 / 流水线 / 幕 / 镜头 / 提示词 / 视频历史 / 音色 / 配音任务）。
 * 两个类都只做「参数收敛 + 调 Service」，不写新 SQL。
 *
 * <p>🔴 四条铁律（与 {@code AssistantPageTools} 同源，这里再强调三条本类特有的坑）：
 * <ol>
 *   <li><b>确认卡只给「不可逆」和「花积分」</b>：用户明确说过「烧积分那一步让用户确认就行了」。
 *       纯新增（建集/建幕/建分镜/加镜头）、可逆调整（顺序、封面、音色、风格）直接执行，
 *       不再多按一次；删除、取消流水线、以及一切扣积分的动作**必须**过确认卡。</li>
 *   <li><b>价格一律后端算</b>：token 类（剧本/角色描绘/提示词/分镜脚本）成本是
 *       {@code estTokens × 倍率 × 单价} 且原文里带随机量，事前**只能给上限**，
 *       所以卡上必须写明「按 token 结算，实际以结算为准」——绝不假装这是精确价。</li>
 *   <li><b>🔴 复用 Service 时先看它有没有「顺手改别的字段」</b>：
 *       {@code ProjectService.updateScene} 末尾有一条无条件的 place 覆盖 UPDATE
 *       （为了让「清空地点」能落库）。也就是说**只传 title 会把 place 冲成 null**。
 *       本类因此在 prepare 阶段把库里现有的 place 原样带回去，避免静默改坏。</li>
 * </ol>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AssistantExtraTools {

    /** 复用 v250/v252 的 pending 落库 + 确认卡口径（同一个 helper，卡面才不会两套风格） */
    private final AssistantPageTools pageTools;

    private final ProjectService projectService;
    private final VisualStyleService visualStyleService;
    private final PipelineService pipelineService;
    private final RenderService renderService;
    private final ScriptGenService scriptGenService;
    private final ShotService shotService;
    private final ShotLensService shotLensService;
    private final ShotGenService shotGenService;
    private final AssetService assetService;
    private final AssetGenService assetGenService;
    private final NarrationService narrationService;
    private final VoicePresetService voicePresetService;

    private final EpisodeMapper episodeMapper;
    private final SceneMapper sceneMapper;
    private final ShotMapper shotMapper;
    private final ShotLensMapper lensMapper;
    private final AssetMapper assetMapper;
    private final BillingConfigMapper billingConfigMapper;
    private final ObjectMapper om;

    /** 本类接管的工具（43 个） */
    private static final Set<String> HANDLED = Set.of(
            /* 只读 7 */
            AssistantToolRegistry.T_QUERY_VISUAL_STYLES,
            AssistantToolRegistry.T_QUERY_RENDER_OUTPUTS,
            AssistantToolRegistry.T_QUERY_LENSES,
            AssistantToolRegistry.T_QUERY_VIDEO_HISTORY,
            AssistantToolRegistry.T_QUERY_ASSET_REFERENCES,
            AssistantToolRegistry.T_QUERY_VOICE_PRESETS,
            AssistantToolRegistry.T_QUERY_NARRATION,
            /* 项目 / 流水线 / 导出 8 */
            AssistantToolRegistry.T_DELETE_PROJECT,
            AssistantToolRegistry.T_SET_PROJECT_STYLE,
            AssistantToolRegistry.T_PAUSE_PIPELINE,
            AssistantToolRegistry.T_RESUME_PIPELINE,
            AssistantToolRegistry.T_CANCEL_PIPELINE,
            AssistantToolRegistry.T_COMPOSE_EPISODE,
            AssistantToolRegistry.T_DELETE_RENDER_OUTPUT,
            /* 剧本 / 幕 6 */
            AssistantToolRegistry.T_GENERATE_SCRIPT,
            AssistantToolRegistry.T_EXPAND_CHARACTERS,
            AssistantToolRegistry.T_CREATE_EPISODE,
            AssistantToolRegistry.T_DELETE_EPISODE,
            AssistantToolRegistry.T_CREATE_SCENE,
            AssistantToolRegistry.T_UPDATE_SCENE,
            AssistantToolRegistry.T_DELETE_SCENE,
            /* 分镜 / 镜头 / 提示词 / 视频 11 */
            AssistantToolRegistry.T_CREATE_SHOT,
            AssistantToolRegistry.T_DELETE_SHOT,
            AssistantToolRegistry.T_MOVE_SHOT,
            AssistantToolRegistry.T_CREATE_LENS,
            AssistantToolRegistry.T_UPDATE_LENS,
            AssistantToolRegistry.T_DELETE_LENS,
            AssistantToolRegistry.T_GENERATE_LENSES,
            AssistantToolRegistry.T_OPTIMIZE_SHOT_PROMPT,
            AssistantToolRegistry.T_EXPAND_SHOT_PROMPT,
            AssistantToolRegistry.T_GENERATE_STORYBOARD,
            AssistantToolRegistry.T_REVIEW_VIDEO_HISTORY,
            AssistantToolRegistry.T_CANCEL_SHOT_VIDEO,
            /* 资产 10 */
            AssistantToolRegistry.T_SET_ASSET_COVER,
            AssistantToolRegistry.T_DELETE_ASSET_IMAGE,
            AssistantToolRegistry.T_ADD_ASSET_REFERENCE,
            AssistantToolRegistry.T_EXPAND_ASSET_DESC,
            AssistantToolRegistry.T_APPLY_ASSET_VOICE,
            AssistantToolRegistry.T_CLEAR_ASSET_VOICE,
            AssistantToolRegistry.T_GENERATE_ASSETS_BATCH,
            AssistantToolRegistry.T_REVERSE_LOOK,
            /* 配音 2 */
            AssistantToolRegistry.T_RETRY_NARRATION,
            AssistantToolRegistry.T_CANCEL_NARRATION);

    public static boolean handles(String toolName) {
        return HANDLED.contains(toolName);
    }

    /* ==================== 入口：模型调用 ==================== */

    public AssistantToolService.Outcome run(String toolName, JsonNode args, LoginUser user,
                                            String convId, String ctxProjectId) {
        try {
            return switch (toolName) {
                /* ---- 只读 ---- */
                case AssistantToolRegistry.T_QUERY_VISUAL_STYLES -> queryStyles(args, user, ctxProjectId);
                case AssistantToolRegistry.T_QUERY_RENDER_OUTPUTS -> queryOutputs(args, user, ctxProjectId);
                case AssistantToolRegistry.T_QUERY_LENSES -> queryLenses(args, user);
                case AssistantToolRegistry.T_QUERY_VIDEO_HISTORY -> queryVideoHistory(args, user, ctxProjectId);
                case AssistantToolRegistry.T_QUERY_ASSET_REFERENCES -> queryRefs(args, user);
                case AssistantToolRegistry.T_QUERY_VOICE_PRESETS -> queryVoicePresets();
                case AssistantToolRegistry.T_QUERY_NARRATION -> queryNarration(user);
                /* ---- 直接执行（可逆 / 纯新增，不打扰用户） ---- */
                case AssistantToolRegistry.T_SET_PROJECT_STYLE -> doSetStyle(args, user, ctxProjectId);
                case AssistantToolRegistry.T_PAUSE_PIPELINE -> doPipeline(args, user, "pause");
                case AssistantToolRegistry.T_RESUME_PIPELINE -> doPipeline(args, user, "resume");
                case AssistantToolRegistry.T_CREATE_EPISODE -> doCreateEpisode(args, user, ctxProjectId);
                case AssistantToolRegistry.T_CREATE_SCENE -> doCreateScene(args, user);
                case AssistantToolRegistry.T_CREATE_SHOT -> doCreateShot(args, user);
                case AssistantToolRegistry.T_MOVE_SHOT -> doMoveShot(args, user);
                case AssistantToolRegistry.T_CREATE_LENS -> doCreateLens(args, user);
                case AssistantToolRegistry.T_SET_ASSET_COVER -> doSetCover(args, user);
                case AssistantToolRegistry.T_ADD_ASSET_REFERENCE -> doAddRef(args, user);
                case AssistantToolRegistry.T_APPLY_ASSET_VOICE -> doApplyVoice(args, user);
                case AssistantToolRegistry.T_CLEAR_ASSET_VOICE -> doClearVoice(args, user);
                case AssistantToolRegistry.T_REVIEW_VIDEO_HISTORY -> doReviewVideo(args, user);
                case AssistantToolRegistry.T_CANCEL_SHOT_VIDEO -> doCancelVideo(args, user);
                case AssistantToolRegistry.T_CANCEL_NARRATION -> doCancelNarration(args, user);
                /* ---- 需要确认：不可逆 or 花积分 ---- */
                case AssistantToolRegistry.T_DELETE_PROJECT -> prepareDeleteProject(args, user, convId);
                case AssistantToolRegistry.T_CANCEL_PIPELINE -> prepareCancelPipeline(args, user, convId);
                case AssistantToolRegistry.T_COMPOSE_EPISODE -> prepareCompose(args, user, convId, ctxProjectId);
                case AssistantToolRegistry.T_DELETE_RENDER_OUTPUT -> prepareDeleteOutput(args, user, convId, ctxProjectId);
                case AssistantToolRegistry.T_GENERATE_SCRIPT -> prepareGenerateScript(args, user, convId, ctxProjectId);
                case AssistantToolRegistry.T_EXPAND_CHARACTERS -> prepareExpandCharacters(args, user, convId, ctxProjectId);
                case AssistantToolRegistry.T_DELETE_EPISODE -> prepareDeleteEpisode(args, user, convId);
                case AssistantToolRegistry.T_UPDATE_SCENE -> prepareUpdateScene(args, user, convId);
                case AssistantToolRegistry.T_DELETE_SCENE -> prepareDeleteScene(args, user, convId);
                case AssistantToolRegistry.T_DELETE_SHOT -> prepareDeleteShot(args, user, convId);
                case AssistantToolRegistry.T_UPDATE_LENS -> prepareUpdateLens(args, user, convId);
                case AssistantToolRegistry.T_DELETE_LENS -> prepareDeleteLens(args, user, convId);
                case AssistantToolRegistry.T_OPTIMIZE_SHOT_PROMPT -> prepareOptimizePrompt(args, user, convId);
                case AssistantToolRegistry.T_EXPAND_SHOT_PROMPT -> prepareExpandPrompt(args, user, convId);
                case AssistantToolRegistry.T_GENERATE_STORYBOARD -> prepareGenerateStoryboard(args, user, convId, ctxProjectId);
                case AssistantToolRegistry.T_DELETE_ASSET_IMAGE -> prepareDeleteAssetImage(args, user, convId);
                case AssistantToolRegistry.T_EXPAND_ASSET_DESC -> prepareExpandAssetDesc(args, user, convId);
                case AssistantToolRegistry.T_GENERATE_ASSETS_BATCH -> prepareBatchAssets(args, user, convId, ctxProjectId);
                case AssistantToolRegistry.T_REVERSE_LOOK -> prepareReverseLook(args, user, convId);
                case AssistantToolRegistry.T_RETRY_NARRATION -> prepareRetryNarration(args, user, convId);
                default -> new AssistantToolService.Outcome(false, pageTools.err("未知工具 " + toolName), null, null);
            };
        } catch (ApiException e) {
            return new AssistantToolService.Outcome(false, pageTools.err(e.getMessage()), null, null);
        } catch (Exception e) {
            log.warn("[assistant] 缺口工具 {} 执行失败: {}", toolName, e.toString());
            return new AssistantToolService.Outcome(false,
                    pageTools.err("执行失败：" + e.getMessage()), null, null);
        }
    }

    /* ==================== 只读 ==================== */

    private AssistantToolService.Outcome queryStyles(JsonNode args, LoginUser user, String ctx) {
        String pid = text(args, "projectId");
        if (pid != null) {
            projectService.requireOwned(pid, user);
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        for (String scope : List.of("system", "user")) {
            for (Dtos.VisualStyleDto s : visualStyleService.list(user, scope).styles()) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("styleId", s.id());
                m.put("name", s.name());
                m.put("scope", s.scope());
                m.put("definition", pageTools.brief(s.definition(), 120));
                rows.add(m);
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("count", rows.size());
        out.put("styles", rows);
        if (pid != null) {
            Dtos.VisualStyleSelectionResp sel = visualStyleService.selection(user, pid);
            out.put("projectId", pid);
            out.put("selectedStyleId", sel == null ? null : sel.styleId());
            out.put("selectedStyleName", sel == null ? null : sel.styleName());
        }
        out.put("hint", rows.isEmpty() ? "还没有任何画面风格" : "选风格用 set_project_style（styleId 传空串 = 取消）");
        return new AssistantToolService.Outcome(true, pageTools.json(out), null, null);
    }

    private AssistantToolService.Outcome queryOutputs(JsonNode args, LoginUser user, String ctx) {
        String pid = pageTools.pickProjectId(args, ctx);
        int ep = args.path("episodeNo").asInt(1);
        Dtos.RenderOutputsResp resp = renderService.listOutputs(user, pid, Math.max(1, ep));
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Dtos.RenderOutputDto o : resp.outputs()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("outputId", o.id());
            m.put("episodeNo", o.episodeNo());
            m.put("durationMs", o.durationMs());
            m.put("clipCount", o.clipCount());
            m.put("withVoice", o.withVoice());
            m.put("status", o.status());
            m.put("progress", o.progress());
            m.put("error", o.error());
            m.put("url", o.url());
            rows.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("projectId", pid);
        out.put("episodeNo", ep);
        out.put("count", rows.size());
        out.put("outputs", rows);
        out.put("hint", rows.isEmpty()
                ? "这一集还没有成片。合成用 compose_episode（要该集分镜都已有视频）"
                : "删成片用 delete_render_output");
        return new AssistantToolService.Outcome(true, pageTools.json(out), null, null);
    }

    private AssistantToolService.Outcome queryLenses(JsonNode args, LoginUser user) {
        String shotId = requireId(args, "shotId", "分镜");
        Dtos.ShotLensListResp resp = shotLensService.list(user, shotId);
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Dtos.ShotLensDto l : resp.items()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("lensId", l.id());
            m.put("lensNo", l.lensNo());
            m.put("title", l.title());
            m.put("shotSize", l.shotSize());
            m.put("cameraPosition", l.cameraPosition());
            m.put("cameraMovement", l.cameraMovement());
            m.put("mood", l.mood());
            m.put("durationSec", l.durationSec());
            m.put("originalDialogue", pageTools.brief(l.originalDialogue(), 60));
            rows.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("shotId", shotId);
        out.put("count", rows.size());
        out.put("lenses", rows);
        out.put("hint", rows.isEmpty()
                ? "这个分镜还没有镜头。可以 create_shot_lens 手工加，或 generate_shot_lenses 让 AI 拆"
                : "改镜头用 update_shot_lens，删用 delete_shot_lens");
        return new AssistantToolService.Outcome(true, pageTools.json(out), null, null);
    }

    private AssistantToolService.Outcome queryVideoHistory(JsonNode args, LoginUser user, String ctx) {
        String shotId = text(args, "shotId");
        String pid = text(args, "projectId");
        List<Dtos.VideoHistoryItem> items;
        if (shotId != null) {
            items = shotGenService.videoHistory(user, shotId);
        } else {
            pid = pageTools.pickProjectId(args, ctx);
            items = shotGenService.videoHistoryByProject(user, pid);
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Dtos.VideoHistoryItem v : items) {
            if (rows.size() >= 30) {
                break;
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("historyId", v.id());
            m.put("shotId", v.shotId());
            m.put("status", v.videoStatus());
            m.put("reviewStatus", v.reviewStatus());
            m.put("modelCode", v.modelCode());
            m.put("aspectRatio", v.aspectRatio());
            m.put("resolution", v.resolution());
            m.put("durationSec", v.durationSec());
            m.put("videoUrl", v.videoUrl());
            m.put("error", v.error());
            rows.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("shotId", shotId);
        out.put("projectId", pid);
        out.put("count", rows.size());
        out.put("videos", rows);
        out.put("hint", rows.isEmpty() ? "还没有生成过视频" : "标记采用/弃用用 review_video_history");
        return new AssistantToolService.Outcome(true, pageTools.json(out), null, null);
    }

    private AssistantToolService.Outcome queryRefs(JsonNode args, LoginUser user) {
        String assetId = requireId(args, "assetId", "资产");
        Asset a = requireAsset(assetId);
        projectService.requireOwned(a.getProjectId(), user);
        JsonNode cfg = Mappers.parseNode(a.getRefImages());
        int total = 0;
        Map<String, Object> groups = new LinkedHashMap<>();
        if (cfg != null && cfg.isObject()) {
            for (var it = cfg.fields(); it.hasNext(); ) {
                var e = it.next();
                if (e.getValue() != null && e.getValue().isArray()) {
                    List<String> urls = new ArrayList<>();
                    for (JsonNode n : e.getValue()) {
                        urls.add(n.asText(""));
                    }
                    if (!urls.isEmpty()) {
                        groups.put(e.getKey(), urls);
                        total += urls.size();
                    }
                }
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("assetId", assetId);
        out.put("assetName", a.getName());
        out.put("kind", a.getKind());
        out.put("refCount", total);
        out.put("groups", groups);
        out.put("hint", total == 0
                ? "这个资产还没挂参考图。add_asset_reference 可以挂已有图片地址"
                : "参考图按分类分组（人物/服饰/发型/鞋子/prop），出图时会一起送给模型");
        return new AssistantToolService.Outcome(true, pageTools.json(out), null, null);
    }

    private AssistantToolService.Outcome queryVoicePresets() {
        List<VoicePreset> list = voicePresetService.listEnabled();
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Dtos.VoicePresetDto v : voicePresetService.toDtoList(list)) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("presetId", v.id());
            m.put("name", v.name());
            m.put("description", pageTools.brief(v.description(), 80));
            rows.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("count", rows.size());
        out.put("presets", rows);
        out.put("hint", rows.isEmpty()
                ? "系统还没有可用的音色预设"
                : "套音色用 apply_asset_voice（传 assetId + presetId），清掉用 clear_asset_voice");
        return new AssistantToolService.Outcome(true, pageTools.json(out), null, null);
    }

    private AssistantToolService.Outcome queryNarration(LoginUser user) {
        Dtos.NarrationTaskListResp resp = narrationService.list(user);
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Dtos.NarrationTaskBriefDto t : resp.tasks()) {
            if (rows.size() >= 20) {
                break;
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("taskId", t.id());
            m.put("status", t.status());
            m.put("currentStep", t.currentStep());
            m.put("fragmentCount", t.fragmentCount());
            m.put("projectId", t.projectId());
            m.put("error", t.error());
            rows.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("count", rows.size());
        out.put("tasks", rows);
        out.put("hint", rows.isEmpty() ? "还没有配音任务" : "失败的可 retry_narration，跑着的可 cancel_narration");
        return new AssistantToolService.Outcome(true, pageTools.json(out), null, null);
    }

    /* ==================== 直接执行（可逆 / 纯新增） ==================== */

    private AssistantToolService.Outcome doSetStyle(JsonNode args, LoginUser user, String ctx) {
        String pid = pageTools.pickProjectId(args, ctx);
        projectService.requireOwned(pid, user);
        String styleId = text(args, "styleId");
        /* 空串 = 取消选择（与页面「不限定风格」一致）；null 视为缺参数 */
        Dtos.VisualStyleSelectionResp resp = visualStyleService.setSelection(user,
                new Dtos.VisualStyleSelectionReq(pid, styleId == null || styleId.isBlank() ? null : styleId));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("projectId", pid);
        out.put("styleId", resp == null ? null : resp.styleId());
        out.put("styleName", resp == null ? null : resp.styleName());
        out.put("note", "画面风格已生效，后续出图/出视频都会带上它");
        return new AssistantToolService.Outcome(true, pageTools.json(out), null, null);
    }

    private AssistantToolService.Outcome doPipeline(JsonNode args, LoginUser user, String action) {
        String pipelineId = requireId(args, "pipelineId", "流水线");
        Dtos.PipelineDto dto = switch (action) {
            case "pause" -> pipelineService.pause(user, pipelineId);
            case "resume" -> pipelineService.resume(user, pipelineId);
            default -> throw ApiException.badRequest("不支持的动作");
        };
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("pipelineId", pipelineId);
        out.put("status", dto == null ? null : dto.status());
        out.put("note", "pause".equals(action)
                ? "已请求暂停，会在当前阶段跑完后停在边界"
                : "已恢复，幂等不会重复生成");
        return new AssistantToolService.Outcome(true, pageTools.json(out), null, null);
    }

    private AssistantToolService.Outcome doCreateEpisode(JsonNode args, LoginUser user, String ctx) {
        String pid = pageTools.pickProjectId(args, ctx);
        projectService.requireOwned(pid, user);
        String title = pageTools.cut(text(args, "title"), 120);
        String logline = pageTools.cut(text(args, "logline"), 500);
        Dtos.EpisodeResp resp = projectService.createEpisode(pid, user,
                new Dtos.EpisodeCreateReq(title, logline, null, null));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("projectId", pid);
        out.put("episodeId", resp.episode().id());
        out.put("episodeNo", resp.episode().episodeNo());
        out.put("title", resp.episode().title());
        return new AssistantToolService.Outcome(true, pageTools.json(out), null, null);
    }

    private AssistantToolService.Outcome doCreateScene(JsonNode args, LoginUser user) {
        String episodeId = requireId(args, "episodeId", "剧集");
        Dtos.SceneResp resp = projectService.createScene(user, episodeId, text(args, "title"));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("episodeId", episodeId);
        out.put("sceneId", resp.scene().id());
        out.put("sceneNo", resp.scene().sceneNo());
        return new AssistantToolService.Outcome(true, pageTools.json(out), null, null);
    }

    private AssistantToolService.Outcome doCreateShot(JsonNode args, LoginUser user) {
        String sceneId = requireId(args, "sceneId", "幕");
        String pid = projectIdOfScene(sceneId);
        projectService.requireOwned(pid, user);
        Integer shotNo = args.hasNonNull("shotNo") ? args.get("shotNo").asInt() : null;
        double dur = args.path("durationSec").asDouble(5.0);
        dur = Math.min(Math.max(dur, AssistantToolRegistry.SHOT_MIN_SEC), AssistantToolRegistry.SHOT_MAX_SEC);
        Dtos.ShotResp resp = shotService.create(user, new Dtos.ShotCreateReq(
                pid, sceneId,
                pageTools.cut(text(args, "title"), 120),
                shotNo,
                text(args, "prompt"),
                text(args, "shotSize"),
                null,
                dur,
                null, null));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("projectId", pid);
        out.put("sceneId", sceneId);
        out.put("shotId", resp.shot().id());
        out.put("shotNo", resp.shot().shotNo());
        return new AssistantToolService.Outcome(true, pageTools.json(out), null, null);
    }

    private AssistantToolService.Outcome doMoveShot(JsonNode args, LoginUser user) {
        String shotId = requireId(args, "shotId", "分镜");
        int shotNo = args.path("shotNo").asInt(0);
        if (shotNo <= 0) {
            throw ApiException.badRequest("shotNo 必须是从 1 开始的序号");
        }
        ObjectNode body = om.createObjectNode();
        body.put("shotNo", shotNo);
        shotService.update(shotId, user, body);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("shotId", shotId);
        out.put("shotNo", shotNo);
        return new AssistantToolService.Outcome(true, pageTools.json(out), null, null);
    }

    private AssistantToolService.Outcome doCreateLens(JsonNode args, LoginUser user) {
        String shotId = requireId(args, "shotId", "分镜");
        Dtos.ShotLensDto dto = shotLensService.create(user, shotId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("shotId", shotId);
        out.put("lensId", dto.id());
        out.put("lensNo", dto.lensNo());
        return new AssistantToolService.Outcome(true, pageTools.json(out), null, null);
    }

    private AssistantToolService.Outcome doSetCover(JsonNode args, LoginUser user) {
        String assetId = requireId(args, "assetId", "资产");
        String imageId = requireId(args, "imageId", "图片");
        /* 🔴 必须走 Service：内部有封面向上/向下传播、火山人像库镜像等副作用 */
        Dtos.AssetDto dto = assetService.setCover(user, assetId, imageId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("assetId", assetId);
        out.put("imageId", imageId);
        out.put("assetName", dto.name());
        return new AssistantToolService.Outcome(true, pageTools.json(out), null, null);
    }

    private AssistantToolService.Outcome doAddRef(JsonNode args, LoginUser user) {
        String assetId = requireId(args, "assetId", "资产");
        String url = requireId(args, "imageUrl", "参考图地址");
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            throw ApiException.badRequest("imageUrl 必须是已有图片的 http(s) 地址");
        }
        Asset a = requireAsset(assetId);
        projectService.requireOwned(a.getProjectId(), user);
        String category = blankToNull(text(args, "category"));
        if (category == null) {
            category = defaultRefCategory(a.getKind());
        }
        /* 复用 mergeRefImage：它内部有分片锁（多路并行写同一行 ref_images 也不会互相覆盖） */
        assetGenService.mergeRefImage(assetId, category, url.trim());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("assetId", assetId);
        out.put("category", category);
        out.put("imageUrl", url.trim());
        out.put("note", "已挂为参考图，下次出图会带上它");
        return new AssistantToolService.Outcome(true, pageTools.json(out), null, null);
    }

    private AssistantToolService.Outcome doApplyVoice(JsonNode args, LoginUser user) {
        String assetId = requireId(args, "assetId", "资产");
        String presetId = requireId(args, "presetId", "音色");
        Dtos.AssetDto dto = assetService.applyVoicePreset(user, assetId, presetId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("assetId", assetId);
        out.put("voiceDesc", dto.voiceDesc());
        return new AssistantToolService.Outcome(true, pageTools.json(out), null, null);
    }

    private AssistantToolService.Outcome doClearVoice(JsonNode args, LoginUser user) {
        String assetId = requireId(args, "assetId", "资产");
        assetService.clearVoice(user, assetId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("assetId", assetId);
        return new AssistantToolService.Outcome(true, pageTools.json(out), null, null);
    }

    private AssistantToolService.Outcome doReviewVideo(JsonNode args, LoginUser user) {
        String historyId = requireId(args, "historyId", "历史视频");
        String status = text(args, "status");
        if (status == null || !Set.of("approved", "rejected").contains(status)) {
            throw ApiException.badRequest("status 只能取 approved 或 rejected");
        }
        Dtos.VideoHistoryItem dto = shotGenService.reviewVideoHistory(user, historyId, status);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("historyId", historyId);
        out.put("reviewStatus", dto == null ? status : dto.reviewStatus());
        return new AssistantToolService.Outcome(true, pageTools.json(out), null, null);
    }

    private AssistantToolService.Outcome doCancelVideo(JsonNode args, LoginUser user) {
        String shotId = requireId(args, "shotId", "分镜");
        Dtos.ShotVideoCancelResp resp = shotGenService.cancelVideo(user, shotId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("shotId", shotId);
        out.put("resp", resp);
        return new AssistantToolService.Outcome(true, pageTools.json(out), null, null);
    }

    private AssistantToolService.Outcome doCancelNarration(JsonNode args, LoginUser user) {
        String taskId = requireId(args, "taskId", "配音任务");
        boolean ok = narrationService.cancel(user, taskId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", ok);
        out.put("taskId", taskId);
        out.put("note", ok ? "已请求取消" : "该任务当前不是运行态，无需取消");
        return new AssistantToolService.Outcome(true, pageTools.json(out), null, null);
    }

    /* ==================== 写：项目 / 流水线 / 导出（确认） ==================== */

    private AssistantToolService.Outcome prepareDeleteProject(JsonNode args, LoginUser user, String convId) {
        String pid = requireId(args, "projectId", "项目");
        var project = projectService.requireOwned(pid, user);
        long epCnt = episodeMapper.selectCount(new LambdaQueryWrapper<Episode>()
                .eq(Episode::getProjectId, pid));
        long assetCnt = assetMapper.selectCount(new LambdaQueryWrapper<Asset>()
                .eq(Asset::getProjectId, pid));

        List<Map<String, Object>> changes = new ArrayList<>();
        changes.add(AssistantPageTools.change("name", "项目", pageTools.nvl(project.getName()), "（删除）"));
        changes.add(AssistantPageTools.change("episodes", "剧集数", String.valueOf(epCnt), "0（一并删除）"));
        changes.add(AssistantPageTools.change("assets", "资产数", String.valueOf(assetCnt), "0（一并删除）"));
        changes.add(AssistantPageTools.change("script", "剧本/分镜", "—", "全部删除（不可恢复）"));

        Map<String, Object> applied = new LinkedHashMap<>();
        applied.put("projectId", pid);
        applied.put("projectName", project.getName());

        Map<String, Object> diff = diffOf("项目 · " + pageTools.nvl(project.getName()), pid,
                pageTools.nvl(project.getName()), changes);
        return pend(AssistantToolRegistry.T_DELETE_PROJECT, convId, user, args, applied, diff,
                "删除项目", "项目 · " + pageTools.nvl(project.getName()),
                pageTools.nvl(project.getName()), changes, 0);
    }

    private AssistantToolService.Outcome prepareCancelPipeline(JsonNode args, LoginUser user, String convId) {
        String pipelineId = requireId(args, "pipelineId", "流水线");
        Dtos.PipelineDto dto = pipelineService.detail(user, pipelineId);
        List<Map<String, Object>> changes = new ArrayList<>();
        changes.add(AssistantPageTools.change("status", "状态",
                dto == null ? "—" : pageTools.nvl(dto.status()), "cancelled"));
        changes.add(AssistantPageTools.change("keep", "已生成内容", "—", "保留，不删除"));

        Map<String, Object> applied = new LinkedHashMap<>();
        applied.put("pipelineId", pipelineId);
        applied.put("projectId", dto == null ? null : dto.projectId());

        Map<String, Object> diff = diffOf("流水线 · " + pipelineId, dto == null ? null : dto.projectId(),
                "", changes);
        return pend(AssistantToolRegistry.T_CANCEL_PIPELINE, convId, user, args, applied, diff,
                "取消流水线", "流水线 · " + pipelineId, "", changes, 0);
    }

    private AssistantToolService.Outcome prepareCompose(JsonNode args, LoginUser user,
                                                        String convId, String ctx) {
        String pid = pageTools.pickProjectId(args, ctx);
        var project = projectService.requireOwned(pid, user);
        int ep = Math.max(1, args.path("episodeNo").asInt(1));
        boolean withVoice = !args.hasNonNull("withVoice") || args.get("withVoice").asBoolean();
        boolean burnSub = args.hasNonNull("burnSubtitle") && args.get("burnSubtitle").asBoolean();

        List<Map<String, Object>> changes = new ArrayList<>();
        changes.add(AssistantPageTools.change("episodeNo", "集号", "—", "第 " + ep + " 集"));
        changes.add(AssistantPageTools.change("withVoice", "混入配音", "—", withVoice ? "是" : "否"));
        changes.add(AssistantPageTools.change("burnSubtitle", "烧录字幕", "—", burnSub ? "是" : "否"));
        changes.add(AssistantPageTools.change("credits", "积分", "—", "不消耗积分（本地 ffmpeg 合成）"));
        changes.add(AssistantPageTools.change("time", "耗时", "—", "几十秒到几分钟，期间别关页面"));

        Map<String, Object> applied = new LinkedHashMap<>();
        applied.put("projectId", pid);
        applied.put("projectName", project.getName());
        applied.put("episodeNo", ep);
        applied.put("withVoice", withVoice);
        applied.put("burnSubtitle", burnSub);

        Map<String, Object> diff = diffOf("第 " + ep + " 集成片", pid, pageTools.nvl(project.getName()), changes);
        return pend(AssistantToolRegistry.T_COMPOSE_EPISODE, convId, user, args, applied, diff,
                "合成成片", "第 " + ep + " 集", pageTools.nvl(project.getName()), changes, 0);
    }

    private AssistantToolService.Outcome prepareDeleteOutput(JsonNode args, LoginUser user,
                                                             String convId, String ctx) {
        String pid = pageTools.pickProjectId(args, ctx);
        String outputId = requireId(args, "outputId", "成片");
        var project = projectService.requireOwned(pid, user);
        Dtos.RenderOutputsResp resp = renderService.listOutputs(user, pid, null);
        String label = "成片 " + outputId;
        for (Dtos.RenderOutputDto o : resp.outputs()) {
            if (outputId.equals(o.id())) {
                label = "第 " + pageTools.nvlInt(o.episodeNo()) + " 集成片";
                break;
            }
        }
        List<Map<String, Object>> changes = new ArrayList<>();
        changes.add(AssistantPageTools.change("output", "成片", label, "（删除文件）"));

        Map<String, Object> applied = new LinkedHashMap<>();
        applied.put("projectId", pid);
        applied.put("projectName", project.getName());
        applied.put("outputId", outputId);

        Map<String, Object> diff = diffOf(label, pid, pageTools.nvl(project.getName()), changes);
        return pend(AssistantToolRegistry.T_DELETE_RENDER_OUTPUT, convId, user, args, applied, diff,
                "删除成片", label, pageTools.nvl(project.getName()), changes, 0);
    }

    /* ==================== 写：剧本 / 幕（确认） ==================== */

    /**
     * 生成整部剧本。🔴 成本 = 80000 token 预扣（node=script），原文里预扣是固定值
     * {@code estTokens=80000} —— 这点很关键：这里给的就不是「猜的价」，而是**实际预扣额**，
     * 结算时才按真实 token 多退少补。卡上仍要写「实际以结算为准」。
     */
    private AssistantToolService.Outcome prepareGenerateScript(JsonNode args, LoginUser user,
                                                               String convId, String ctx) {
        String pid = pageTools.pickProjectId(args, ctx);
        var project = projectService.requireOwned(pid, user);
        String theme = pageTools.cut(text(args, "theme"), 2000);
        if (theme == null || theme.isBlank()) {
            return new AssistantToolService.Outcome(false,
                    pageTools.err("缺少 theme（用户给的设定原话，不能自己编）"), null, null);
        }
        int eps = args.path("totalEpisodes").asInt(3);
        eps = Math.min(Math.max(eps, 1), 99);
        boolean cont = args.hasNonNull("continuation") && args.get("continuation").asBoolean();
        String genre = text(args, "genre");

        int credits = tokenCost("script", 80000);

        List<Map<String, Object>> changes = new ArrayList<>();
        changes.add(AssistantPageTools.change("theme", "主题", "—", pageTools.brief(theme, 100)));
        if (genre != null) {
            changes.add(AssistantPageTools.change("genre", "类型", "—", genre));
        }
        changes.add(AssistantPageTools.change("totalEpisodes", "集数", "—", eps + " 集"));
        changes.add(AssistantPageTools.change("continuation", "续写", "—", cont ? "接着已有内容写" : "重新生成"));
        changes.add(AssistantPageTools.change("billing", "计费", "—",
                "预扣 " + credits + " 积分，按实际 token 多退少补"));
        changes.add(AssistantPageTools.change("time", "耗时", "—", "1~3 分钟，期间别关页面"));

        Map<String, Object> applied = new LinkedHashMap<>();
        applied.put("projectId", pid);
        applied.put("projectName", project.getName());
        applied.put("theme", theme);
        applied.put("genre", genre);
        applied.put("totalEpisodes", eps);
        applied.put("continuation", cont);

        Map<String, Object> diff = diffOf("项目 · " + pageTools.nvl(project.getName()), pid,
                pageTools.nvl(project.getName()), changes);
        return pend(AssistantToolRegistry.T_GENERATE_SCRIPT, convId, user, args, applied, diff,
                "生成剧本", "项目 · " + pageTools.nvl(project.getName()),
                pageTools.nvl(project.getName()), changes, credits);
    }

    /** 角色描绘：单个 = 2000 token/人；全部 = 每人 2000 token，按库里角色数算总价 */
    private AssistantToolService.Outcome prepareExpandCharacters(JsonNode args, LoginUser user,
                                                                 String convId, String ctx) {
        String pid = pageTools.pickProjectId(args, ctx);
        var project = projectService.requireOwned(pid, user);
        String character = blankToNull(text(args, "character"));
        String model = blankToNull(text(args, "model"));

        int per = tokenCost("storyboard", 2000);
        int count = 1;
        if (character == null) {
            count = countProjectCharacters(pid);
            if (count <= 0) {
                return new AssistantToolService.Outcome(false, pageTools.err(
                        "这个项目还没有角色。请先在剧本各幕的「角色」字段里添加角色，再来描绘"), null, null);
            }
        }
        int credits = per * count;

        List<Map<String, Object>> changes = new ArrayList<>();
        changes.add(AssistantPageTools.change("scope", "范围", "—",
                character == null ? "全部 " + count + " 个角色" : "角色 · " + character));
        changes.add(AssistantPageTools.change("billing", "计费", "—",
                "每个角色约 " + per + " 积分，共 " + credits + " 积分（按 token 结算，实际以结算为准）"));
        changes.add(AssistantPageTools.change("result", "结果", "—", "外观描述写回剧本的角色表，供出图使用"));

        Map<String, Object> applied = new LinkedHashMap<>();
        applied.put("projectId", pid);
        applied.put("projectName", project.getName());
        applied.put("character", character);
        applied.put("model", model);

        String target = character == null ? "全部角色（" + count + " 个）" : "角色 · " + character;
        Map<String, Object> diff = diffOf(target, pid, pageTools.nvl(project.getName()), changes);
        return pend(AssistantToolRegistry.T_EXPAND_CHARACTERS, convId, user, args, applied, diff,
                "角色描绘", target, pageTools.nvl(project.getName()), changes, credits);
    }

    private AssistantToolService.Outcome prepareDeleteEpisode(JsonNode args, LoginUser user, String convId) {
        String episodeId = requireId(args, "episodeId", "剧集");
        Episode ep = episodeMapper.selectById(episodeId);
        if (ep == null) {
            throw ApiException.notFound("剧集不存在");
        }
        projectService.requireOwned(ep.getProjectId(), user);
        long sceneCnt = sceneMapper.selectCount(new LambdaQueryWrapper<Scene>()
                .eq(Scene::getEpisodeId, episodeId));
        long shotCnt = 0;
        List<Scene> scenes = sceneMapper.selectList(new LambdaQueryWrapper<Scene>()
                .eq(Scene::getEpisodeId, episodeId));
        for (Scene s : scenes) {
            shotCnt += shotMapper.selectCount(new LambdaQueryWrapper<Shot>()
                    .eq(Shot::getSceneId, s.getId()));
        }

        List<Map<String, Object>> changes = new ArrayList<>();
        changes.add(AssistantPageTools.change("episodeNo", "集号",
                "第 " + pageTools.nvlInt(ep.getEpisodeNo()) + " 集", "（删除）"));
        changes.add(AssistantPageTools.change("title", "标题", pageTools.nvl(ep.getTitle()), "—"));
        changes.add(AssistantPageTools.change("scenes", "幕数", String.valueOf(sceneCnt), "0（一并删除）"));
        changes.add(AssistantPageTools.change("shots", "分镜数", String.valueOf(shotCnt), "0（一并删除）"));

        Map<String, Object> applied = new LinkedHashMap<>();
        applied.put("episodeId", episodeId);
        applied.put("projectId", ep.getProjectId());

        String target = "第 " + pageTools.nvlInt(ep.getEpisodeNo()) + " 集";
        Map<String, Object> diff = diffOf(target, ep.getProjectId(), "", changes);
        return pend(AssistantToolRegistry.T_DELETE_EPISODE, convId, user, args, applied, diff,
                "删除剧集", target, "", changes, 0);
    }

    /**
     * 改一幕。
     * 🔴 这里必须把库里现有的 place 原样带上：{@code ProjectService.updateScene} 末尾有一条
     * <b>无条件</b>的 place 覆盖 UPDATE（为了支持「清空地点」），只传 title 会把 place 冲成 null。
     */
    private AssistantToolService.Outcome prepareUpdateScene(JsonNode args, LoginUser user, String convId) {
        String sceneId = requireId(args, "sceneId", "幕");
        Scene sc = sceneMapper.selectById(sceneId);
        if (sc == null) {
            throw ApiException.notFound("幕不存在");
        }
        String pid = projectIdOfScene(sceneId);
        projectService.requireOwned(pid, user);

        JsonNode patch = args.path("patch");
        if (patch == null || !patch.isObject() || patch.isEmpty()) {
            return new AssistantToolService.Outcome(false, pageTools.err("patch 不能为空"), null, null);
        }

        Map<String, Object> applied = new LinkedHashMap<>();
        List<Map<String, Object>> changes = new ArrayList<>();
        List<String> ignored = new ArrayList<>();
        for (var it = patch.fields(); it.hasNext(); ) {
            var e = it.next();
            String k = e.getKey();
            if (!SCENE_EDITABLE.contains(k)) {
                ignored.add(k);   // 🔴 第二道白名单
                continue;
            }
            /* [v307] characters 是 JSON 数组列（场景：《幕角色表》），与其它纯文本字段的比对方式不同：
               模型传 ["苏薇"]，库里存 "[\"苏薇\"]" —— 直接比字符串永远不相等，会每次都判成「有改动」。
               这里统一按「去重排序后的名字列表」比对，顺序不同不算改动。 */
            if ("characters".equals(k)) {
                List<String> beforeList = jsonStringArray(sc.getCharacters());
                List<String> afterList = new ArrayList<>();
                JsonNode v = e.getValue();
                if (v != null && v.isArray()) {
                    for (JsonNode n : v) {
                        String s = n.asText("").trim();
                        if (!s.isEmpty() && !afterList.contains(s)) {
                            afterList.add(s);
                        }
                    }
                }
                if (new HashSet<>(beforeList).equals(new HashSet<>(afterList))) {
                    continue;
                }
                applied.put(k, afterList);
                changes.add(AssistantPageTools.change(k, SCENE_LABEL.getOrDefault(k, k),
                        pageTools.brief(String.join("、", beforeList), 80),
                        pageTools.brief(String.join("、", afterList), 80)));
                continue;
            }
            String before = sceneField(sc, k);
            String after = e.getValue().isNull() ? "" : e.getValue().asText("");
            if (before.equals(after)) {
                continue;
            }
            applied.put(k, after);
            changes.add(AssistantPageTools.change(k, SCENE_LABEL.getOrDefault(k, k),
                    pageTools.brief(before, 80), pageTools.brief(after, 80)));
        }
        if (changes.isEmpty()) {
            /* [v307] 区分「改不了」与「本来就一样」（update_scene / update_shot_lens 同此口径）：
               - 有被拒字段 → 真错，必须报错让模型改正；
               - 只是新旧值相同 → 不是错，返回 ok 并明确说「不需要改动」，
                 与 update_shot 一致。否则模型会以为调用失败，反复重试或改口说做不了。 */
            if (!ignored.isEmpty()) {
                return new AssistantToolService.Outcome(false, pageTools.err(
                        "没有可改的内容（被拒绝的字段：" + String.join("、", ignored) + "）"), null, null);
            }
            return new AssistantToolService.Outcome(true,
                    "{\"ok\":true,\"note\":\"新旧值相同，不需要改动\"}", null, null);
        }
        applied.put("sceneId", sceneId);
        applied.put("projectId", pid);

        String target = "第 " + pageTools.nvlInt(sc.getSceneNo()) + " 幕 · " + pageTools.nvl(sc.getTitle());
        Map<String, Object> diff = diffOf(target, pid, "", changes);
        return pageTools.pendingRecord(AssistantToolRegistry.T_UPDATE_SCENE, convId, user, args,
                applied, diff, ignored, "修改幕", target, "", changes, 0);
    }

    private AssistantToolService.Outcome prepareDeleteScene(JsonNode args, LoginUser user, String convId) {
        String sceneId = requireId(args, "sceneId", "幕");
        Scene sc = sceneMapper.selectById(sceneId);
        if (sc == null) {
            throw ApiException.notFound("幕不存在");
        }
        String pid = projectIdOfScene(sceneId);
        projectService.requireOwned(pid, user);
        long shotCnt = shotMapper.selectCount(new LambdaQueryWrapper<Shot>()
                .eq(Shot::getSceneId, sceneId));

        List<Map<String, Object>> changes = new ArrayList<>();
        changes.add(AssistantPageTools.change("sceneNo", "幕号",
                "第 " + pageTools.nvlInt(sc.getSceneNo()) + " 幕", "（删除）"));
        changes.add(AssistantPageTools.change("title", "标题", pageTools.nvl(sc.getTitle()), "—"));
        changes.add(AssistantPageTools.change("shots", "分镜数", String.valueOf(shotCnt), "0（一并删除）"));

        Map<String, Object> applied = new LinkedHashMap<>();
        applied.put("sceneId", sceneId);
        applied.put("projectId", pid);

        String target = "第 " + pageTools.nvlInt(sc.getSceneNo()) + " 幕 · " + pageTools.nvl(sc.getTitle());
        Map<String, Object> diff = diffOf(target, pid, "", changes);
        return pend(AssistantToolRegistry.T_DELETE_SCENE, convId, user, args, applied, diff,
                "删除幕", target, "", changes, 0);
    }

    /* ==================== 写：分镜 / 镜头 / 提示词（确认） ==================== */

    private AssistantToolService.Outcome prepareDeleteShot(JsonNode args, LoginUser user, String convId) {
        String shotId = requireId(args, "shotId", "分镜");
        Shot shot = shotMapper.selectById(shotId);
        if (shot == null) {
            throw ApiException.notFound("分镜不存在");
        }
        projectService.requireOwned(shot.getProjectId(), user);

        List<Map<String, Object>> changes = new ArrayList<>();
        changes.add(AssistantPageTools.change("shotNo", "镜号",
                "第 " + pageTools.nvlInt(shot.getShotNo()) + " 镜", "（删除）"));
        changes.add(AssistantPageTools.change("title", "标题", pageTools.nvl(shot.getTitle()), "—"));
        changes.add(AssistantPageTools.change("video", "视频",
                pageTools.nvl(shot.getVideoUrl()).isEmpty() ? "还没有" : "已生成（一并删除）", "—"));

        Map<String, Object> applied = new LinkedHashMap<>();
        applied.put("shotId", shotId);
        applied.put("projectId", shot.getProjectId());

        String target = "第 " + pageTools.nvlInt(shot.getShotNo()) + " 镜 · " + pageTools.nvl(shot.getTitle());
        Map<String, Object> diff = diffOf(target, shot.getProjectId(), "", changes);
        return pend(AssistantToolRegistry.T_DELETE_SHOT, convId, user, args, applied, diff,
                "删除分镜", target, "", changes, 0);
    }

    private AssistantToolService.Outcome prepareUpdateLens(JsonNode args, LoginUser user, String convId) {
        String lensId = requireId(args, "lensId", "镜头");
        ShotLens lens = lensMapper.selectById(lensId);
        if (lens == null) {
            throw ApiException.notFound("镜头不存在");
        }
        Shot shot = shotMapper.selectById(lens.getShotId());
        projectService.requireOwned(shot == null ? null : shot.getProjectId(), user);

        JsonNode patch = args.path("patch");
        if (patch == null || !patch.isObject() || patch.isEmpty()) {
            return new AssistantToolService.Outcome(false, pageTools.err("patch 不能为空"), null, null);
        }
        Map<String, Object> applied = new LinkedHashMap<>();
        List<Map<String, Object>> changes = new ArrayList<>();
        List<String> ignored = new ArrayList<>();
        for (var it = patch.fields(); it.hasNext(); ) {
            var e = it.next();
            String k = e.getKey();
            if (!LENS_EDITABLE.contains(k)) {
                ignored.add(k);
                continue;
            }
            String before = lensField(lens, k);
            String after = e.getValue().isNull() ? "" : e.getValue().asText("");
            if (before.equals(after)) {
                continue;
            }
            applied.put(k, e.getValue().isNumber() ? (Object) e.getValue().asDouble() : after);
            changes.add(AssistantPageTools.change(k, LENS_LABEL.getOrDefault(k, k),
                    pageTools.brief(before, 80), pageTools.brief(after, 80)));
        }
        if (changes.isEmpty()) {
            /* [v307] 区分「改不了」与「本来就一样」（update_scene / update_shot_lens 同此口径）：
               - 有被拒字段 → 真错，必须报错让模型改正；
               - 只是新旧值相同 → 不是错，返回 ok 并明确说「不需要改动」，
                 与 update_shot 一致。否则模型会以为调用失败，反复重试或改口说做不了。 */
            if (!ignored.isEmpty()) {
                return new AssistantToolService.Outcome(false, pageTools.err(
                        "没有可改的内容（被拒绝的字段：" + String.join("、", ignored) + "）"), null, null);
            }
            return new AssistantToolService.Outcome(true,
                    "{\"ok\":true,\"note\":\"新旧值相同，不需要改动\"}", null, null);
        }
        applied.put("lensId", lensId);
        applied.put("projectId", shot == null ? null : shot.getProjectId());

        String target = "镜头 " + pageTools.nvlInt(lens.getLensNo()) + " · " + pageTools.nvl(lens.getTitle());
        Map<String, Object> diff = diffOf(target, shot == null ? null : shot.getProjectId(), "", changes);
        return pageTools.pendingRecord(AssistantToolRegistry.T_UPDATE_LENS, convId, user, args,
                applied, diff, ignored, "修改镜头", target, "", changes, 0);
    }

    private AssistantToolService.Outcome prepareDeleteLens(JsonNode args, LoginUser user, String convId) {
        String lensId = requireId(args, "lensId", "镜头");
        ShotLens lens = lensMapper.selectById(lensId);
        if (lens == null) {
            throw ApiException.notFound("镜头不存在");
        }
        Shot shot = shotMapper.selectById(lens.getShotId());
        projectService.requireOwned(shot == null ? null : shot.getProjectId(), user);

        List<Map<String, Object>> changes = new ArrayList<>();
        changes.add(AssistantPageTools.change("lensNo", "镜头号",
                pageTools.nvlInt(lens.getLensNo()), "（删除）"));
        changes.add(AssistantPageTools.change("title", "标题", pageTools.nvl(lens.getTitle()), "—"));

        Map<String, Object> applied = new LinkedHashMap<>();
        applied.put("lensId", lensId);
        applied.put("projectId", shot == null ? null : shot.getProjectId());

        String target = "镜头 " + pageTools.nvlInt(lens.getLensNo()) + " · " + pageTools.nvl(lens.getTitle());
        Map<String, Object> diff = diffOf(target, shot == null ? null : shot.getProjectId(), "", changes);
        return pend(AssistantToolRegistry.T_DELETE_LENS, convId, user, args, applied, diff,
                "删除镜头", target, "", changes, 0);
    }

    private AssistantToolService.Outcome prepareOptimizePrompt(JsonNode args, LoginUser user, String convId) {
        String shotId = requireId(args, "shotId", "分镜");
        String direction = pageTools.cut(text(args, "direction"), 200);
        if (direction == null || direction.isBlank()) {
            return new AssistantToolService.Outcome(false, pageTools.err("缺少 direction（优化方向）"), null, null);
        }
        Shot shot = shotMapper.selectById(shotId);
        if (shot == null) {
            throw ApiException.notFound("分镜不存在");
        }
        projectService.requireOwned(shot.getProjectId(), user);
        int credits = tokenCost("storyboard", 2500);

        List<Map<String, Object>> changes = new ArrayList<>();
        changes.add(AssistantPageTools.change("direction", "优化方向", "—", direction));
        changes.add(AssistantPageTools.change("prompt", "画面提示词",
                pageTools.brief(pageTools.nvl(shot.getPromptImage()), 80), "按方向重写后写回"));
        changes.add(AssistantPageTools.change("billing", "计费", "—",
                "约 " + credits + " 积分（按 token 结算，实际以结算为准）"));

        Map<String, Object> applied = new LinkedHashMap<>();
        applied.put("shotId", shotId);
        applied.put("projectId", shot.getProjectId());
        applied.put("direction", direction);

        String target = "第 " + pageTools.nvlInt(shot.getShotNo()) + " 镜";
        Map<String, Object> diff = diffOf(target, shot.getProjectId(), "", changes);
        return pend(AssistantToolRegistry.T_OPTIMIZE_SHOT_PROMPT, convId, user, args, applied, diff,
                "优化提示词", target, "", changes, credits);
    }

    private AssistantToolService.Outcome prepareExpandPrompt(JsonNode args, LoginUser user, String convId) {
        String shotId = requireId(args, "shotId", "分镜");
        Shot shot = shotMapper.selectById(shotId);
        if (shot == null) {
            throw ApiException.notFound("分镜不存在");
        }
        projectService.requireOwned(shot.getProjectId(), user);
        int credits = tokenCost("storyboard", 2500);

        List<Map<String, Object>> changes = new ArrayList<>();
        changes.add(AssistantPageTools.change("prompt", "画面提示词",
                pageTools.brief(pageTools.nvl(shot.getPromptImage()), 80), "扩写后写回（更详细）"));
        changes.add(AssistantPageTools.change("billing", "计费", "—",
                "约 " + credits + " 积分（按 token 结算，实际以结算为准）"));

        Map<String, Object> applied = new LinkedHashMap<>();
        applied.put("shotId", shotId);
        applied.put("projectId", shot.getProjectId());

        String target = "第 " + pageTools.nvlInt(shot.getShotNo()) + " 镜";
        Map<String, Object> diff = diffOf(target, shot.getProjectId(), "", changes);
        return pend(AssistantToolRegistry.T_EXPAND_SHOT_PROMPT, convId, user, args, applied, diff,
                "扩写提示词", target, "", changes, credits);
    }

    /** 生成分镜脚本：tokens = 40000~70000 随机 → 卡上给**上限**，并写明以结算为准 */
    private AssistantToolService.Outcome prepareGenerateStoryboard(JsonNode args, LoginUser user,
                                                                   String convId, String ctx) {
        String pid = pageTools.pickProjectId(args, ctx);
        String episodeId = requireId(args, "episodeId", "剧集");
        Episode ep = episodeMapper.selectById(episodeId);
        if (ep == null) {
            throw ApiException.notFound("剧集不存在");
        }
        if (!pid.equals(ep.getProjectId())) {
            throw ApiException.badRequest("这一集不属于该项目");
        }
        var project = projectService.requireOwned(pid, user);
        int limit = args.path("shotCountLimit").asInt(0);
        String prompt = pageTools.cut(text(args, "prompt"), 1000);
        int credits = tokenCost("storyboard", 70000);

        List<Map<String, Object>> changes = new ArrayList<>();
        changes.add(AssistantPageTools.change("episode", "目标集",
                "第 " + pageTools.nvlInt(ep.getEpisodeNo()) + " 集", "第 " + pageTools.nvlInt(ep.getEpisodeNo()) + " 集"));
        if (limit > 0) {
            changes.add(AssistantPageTools.change("shotCountLimit", "分镜数上限", "—", limit + " 个"));
        }
        if (prompt != null) {
            changes.add(AssistantPageTools.change("prompt", "额外要求", "—", pageTools.brief(prompt, 100)));
        }
        changes.add(AssistantPageTools.change("overwrite", "已有分镜", "—", "会被本集新分镜覆盖"));
        changes.add(AssistantPageTools.change("billing", "计费", "—",
                "预估上限 " + credits + " 积分（按 token 结算，实际以结算为准）"));
        changes.add(AssistantPageTools.change("time", "耗时", "—", "1~3 分钟，期间别关页面"));

        Map<String, Object> applied = new LinkedHashMap<>();
        applied.put("projectId", pid);
        applied.put("projectName", project.getName());
        applied.put("episodeId", episodeId);
        applied.put("shotCountLimit", limit);
        applied.put("prompt", prompt);

        String target = "第 " + pageTools.nvlInt(ep.getEpisodeNo()) + " 集分镜";
        Map<String, Object> diff = diffOf(target, pid, pageTools.nvl(project.getName()), changes);
        return pend(AssistantToolRegistry.T_GENERATE_STORYBOARD, convId, user, args, applied, diff,
                "生成分镜", target, pageTools.nvl(project.getName()), changes, credits);
    }

    /* ==================== 写：资产 / 音色 / 批量（确认） ==================== */

    private AssistantToolService.Outcome prepareDeleteAssetImage(JsonNode args, LoginUser user, String convId) {
        String assetId = requireId(args, "assetId", "资产");
        String imageId = requireId(args, "imageId", "图片");
        Asset a = requireAsset(assetId);
        projectService.requireOwned(a.getProjectId(), user);

        List<Map<String, Object>> changes = new ArrayList<>();
        changes.add(AssistantPageTools.change("image", "图片", "图片 " + imageId, "（删除，不可恢复）"));
        changes.add(AssistantPageTools.change("asset", "资产本身", pageTools.nvl(a.getName()), "保留不删"));

        Map<String, Object> applied = new LinkedHashMap<>();
        applied.put("assetId", assetId);
        applied.put("imageId", imageId);
        applied.put("projectId", a.getProjectId());

        Map<String, Object> diff = diffOf("资产 · " + pageTools.nvl(a.getName()), a.getProjectId(), "", changes);
        return pend(AssistantToolRegistry.T_DELETE_ASSET_IMAGE, convId, user, args, applied, diff,
                "删除资产图", "资产 · " + pageTools.nvl(a.getName()), "", changes, 0);
    }

    private AssistantToolService.Outcome prepareExpandAssetDesc(JsonNode args, LoginUser user, String convId) {
        String assetId = requireId(args, "assetId", "资产");
        Asset a = requireAsset(assetId);
        projectService.requireOwned(a.getProjectId(), user);
        String model = blankToNull(text(args, "model"));
        int credits = tokenCost("storyboard", 1300);

        List<Map<String, Object>> changes = new ArrayList<>();
        changes.add(AssistantPageTools.change("description", "外观描述",
                pageTools.brief(pageTools.nvl(a.getDescription()), 80), "扩写后写回（出图更准）"));
        changes.add(AssistantPageTools.change("billing", "计费", "—",
                "约 " + credits + " 积分（按 token 结算，实际以结算为准）"));

        Map<String, Object> applied = new LinkedHashMap<>();
        applied.put("assetId", assetId);
        applied.put("projectId", a.getProjectId());
        applied.put("model", model);

        Map<String, Object> diff = diffOf("资产 · " + pageTools.nvl(a.getName()), a.getProjectId(), "", changes);
        return pend(AssistantToolRegistry.T_EXPAND_ASSET_DESC, convId, user, args, applied, diff,
                "扩写资产描述", "资产 · " + pageTools.nvl(a.getName()), "", changes, credits);
    }

    /**
     * 批量生成资产图。
     * 🔴 候选在这里就用 {@code autoCandidates} 算好并**剔除已存在的**，
     * 这两个动作的原由：① 生成张数 = 花的钱，必须先算准了再报价；
     * ② {@code schedule(null)} 会重新抽一遍候选（含已生成过的），会造重复资产。
     */
    private AssistantToolService.Outcome prepareBatchAssets(JsonNode args, LoginUser user,
                                                            String convId, String ctx) {
        String pid = pageTools.pickProjectId(args, ctx);
        var project = projectService.requireOwned(pid, user);
        String types = blankToNull(text(args, "assetTypes"));
        String modelCode = blankToNull(text(args, "modelCode"));

        /* [v306] 按 ID 补图：体检清单里 A6a/A6b「缺主图」的标准修法。
           🔴 为什么必须单开这条分支：原逻辑走 autoCandidates 抽「剧本里还没有的新资产」，
           而 A6 说的是「已经有这个资产，只是没有图」—— 场景完全不同。
           实测「彩运照人心」有 274 个资产缺主图（226 道具 + 48 场地），
           这些资产早就存在，autoCandidates 一个都不会返回，于是旧实现报「没有可生成的新资产」，
           用户点了「修吧」永远修不掉。 */
        List<String> assetIds = new ArrayList<>();
        for (JsonNode n : args.path("assetIds")) {
            String s = n.asText("").trim();
            if (!s.isEmpty()) {
                assetIds.add(s);
            }
        }

        if (!assetIds.isEmpty()) {
            return prepareAssetIdsBackfill(pid, project, assetIds, modelCode, user, convId, args);
        }

        Dtos.AutoCandidatesResp cand = assetService.autoCandidates(user, pid, types);
        List<Dtos.BatchCandidate> todo = new ArrayList<>();
        List<Map<String, Object>> byKind = new ArrayList<>();
        Map<String, Integer> cnt = new LinkedHashMap<>();
        for (Dtos.CandidateDto c : cand.candidates()) {
            if (Boolean.TRUE.equals(c.existing())) {
                continue;   // 已存在的跳过，避免重复资产
            }
            todo.add(new Dtos.BatchCandidate(c.kind(), c.name(), c.desc()));
            cnt.merge(c.kind(), 1, Integer::sum);
        }
        if (todo.isEmpty()) {
            return new AssistantToolService.Outcome(false, pageTools.err(
                    "没有可生成的新资产（剧本里抽不到候选，或这些资产之前已经生成过）"), null, null);
        }
        int unit = assetGenService.imageCreditCost();
        int credits = unit * todo.size();
        Integer balance = pageTools.balanceOf(user.id());

        for (Map.Entry<String, Integer> e : cnt.entrySet()) {
            byKind.add(AssistantPageTools.change("count", e.getKey() + " 数量",
                    "—", e.getValue() + " 个"));
        }
        List<Map<String, Object>> changes = new ArrayList<>(byKind);
        changes.add(AssistantPageTools.change("total", "合计", "—",
                todo.size() + " 张图 × " + unit + " 积分 = " + credits + " 积分"));
        changes.add(AssistantPageTools.change("names", "前几个", "—",
                pageTools.brief(String.join("、", todo.stream().map(Dtos.BatchCandidate::name).limit(8).toList()), 120)));
        if (balance != null && balance < credits) {
            changes.add(AssistantPageTools.change("balance", "余额", String.valueOf(balance),
                    "不足（需 " + credits + "）"));
        }

        List<Map<String, Object>> candJson = new ArrayList<>();
        for (Dtos.BatchCandidate c : todo) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("kind", c.kind());
            m.put("name", c.name());
            m.put("desc", c.desc());
            candJson.add(m);
        }
        Map<String, Object> applied = new LinkedHashMap<>();
        applied.put("projectId", pid);
        applied.put("projectName", project.getName());
        applied.put("assetTypes", types);
        applied.put("modelCode", modelCode);
        applied.put("candidates", candJson);

        String target = "项目 · " + pageTools.nvl(project.getName());
        Map<String, Object> diff = diffOf(target, pid, pageTools.nvl(project.getName()), changes);
        return pend(AssistantToolRegistry.T_GENERATE_ASSETS_BATCH, convId, user, args, applied, diff,
                "批量生成资产图", target, pageTools.nvl(project.getName()), changes, credits);
    }

    /**
     * [v306] 按资产 ID 精确补图（体检清单 A6 的修法）。
     *
     * <p>🔴 三条硬约束：
     * <ol>
     *   <li><b>逐个校验归属</b>：assetId 是模型从体检清单里抄来的，但模型可能串项目。
     *       每个都必须落在当前项目下，否则整批拒绝 —— 不能「跳过别人的、修自己的」，
     *       那会让用户以为全修了。</li>
     *   <li><b>已有图的跳过、不重复扣费</b>：清单可能来自几分钟前，期间用户可能已经在资产页补过图。
     *       重复生成 = 白烧积分，而且会把已审核通过的图打回 draft。</li>
     *   <li><b>上限 {@code BATCH_ASSET_LIMIT}</b>：确认卡条目太多用户无法核对，
     *       批量确认就变成闭眼点确认。超了就如实拒绝并让他分批。</li>
     * </ol>
     */
    private AssistantToolService.Outcome prepareAssetIdsBackfill(String pid, com.yingju.entity.Project project,
                                                                 List<String> assetIds, String modelCode,
                                                                 LoginUser user, String convId, JsonNode args) {
        List<String> ids = new ArrayList<>(new java.util.LinkedHashSet<>(assetIds));
        if (ids.size() > AssistantToolRegistry.BATCH_ASSET_LIMIT) {
            return new AssistantToolService.Outcome(false, pageTools.err(
                    "一次最多补 " + AssistantToolRegistry.BATCH_ASSET_LIMIT + " 个资产的图（收到 " + ids.size()
                            + " 个）。请分批处理，或让用户去资产页勾选生成。"), null, null);
        }

        List<Map<String, Object>> todo = new ArrayList<>();
        List<Map<String, Object>> skipHasImage = new ArrayList<>();
        for (String id : ids) {
            /* 🔴 归属校验两步都要（与本文件 prepareReverseLook 一致）：
               requireAsset 只管「存在」，管不了「是不是你的」；必须再走 requireOwned。
               只判存在就等于允许助手跨租户给别人的资产出图。 */
            com.yingju.entity.Asset a = requireAsset(id);
            projectService.requireOwned(a.getProjectId(), user);
            /* 必须都属于这个项目：跨项目说明模型把清单串了 */
            if (!pid.equals(a.getProjectId())) {
                return new AssistantToolService.Outcome(false, pageTools.err(
                        "资产 " + id + " 不属于项目「" + pageTools.nvl(project.getName())
                                + "」。请只传本项目体检清单里的资产 ID。"), null, null);
            }
            if (a.getImageUrl() != null && !a.getImageUrl().isBlank()) {
                skipHasImage.add(Map.of("id", a.getId(), "name", pageTools.nvl(a.getName())));
                continue;
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", a.getId());
            m.put("name", pageTools.nvl(a.getName()));
            m.put("kind", pageTools.nvl(a.getKind()));
            todo.add(m);
        }

        if (todo.isEmpty()) {
            return new AssistantToolService.Outcome(false, pageTools.err(
                    "这些资产都已经有主图了（共跳过 " + skipHasImage.size() + " 个），不需要重新生成，"
                            + "重新生成会把已审核的图打回草稿并再扣一次积分。"), null, null);
        }

        int unit = assetGenService.imageCreditCost();
        int credits = unit * todo.size();
        Integer balance = pageTools.balanceOf(user.id());

        Map<String, Integer> cnt = new LinkedHashMap<>();
        for (Map<String, Object> m : todo) {
            cnt.merge(String.valueOf(m.get("kind")), 1, Integer::sum);
        }
        List<Map<String, Object>> changes = new ArrayList<>();
        for (Map.Entry<String, Integer> e : cnt.entrySet()) {
            changes.add(AssistantPageTools.change("count", e.getKey() + " 数量", "—", e.getValue() + " 个"));
        }
        changes.add(AssistantPageTools.change("total", "合计", "—",
                todo.size() + " 张图 × " + unit + " 积分 = " + credits + " 积分"));
        changes.add(AssistantPageTools.change("names", "前几个", "—",
                pageTools.brief(String.join("、", todo.stream().map(m -> String.valueOf(m.get("name")))
                        .limit(8).toList()), 120)));
        if (!skipHasImage.isEmpty()) {
            changes.add(AssistantPageTools.change("skip", "已有图跳过", "—",
                    skipHasImage.size() + " 个（不会重复扣费）"));
        }
        if (balance != null && balance < credits) {
            changes.add(AssistantPageTools.change("balance", "余额", String.valueOf(balance),
                    "不足（需 " + credits + "）"));
        }

        Map<String, Object> applied = new LinkedHashMap<>();
        applied.put("projectId", pid);
        applied.put("projectName", project.getName());
        applied.put("modelCode", modelCode);
        applied.put("assetIds", todo.stream().map(m -> String.valueOf(m.get("id"))).toList());
        applied.put("assetNames", todo.stream().map(m -> String.valueOf(m.get("name"))).toList());

        String target = "项目 · " + pageTools.nvl(project.getName());
        Map<String, Object> diff = diffOf(target, pid, pageTools.nvl(project.getName()), changes);
        return pend(AssistantToolRegistry.T_GENERATE_ASSETS_BATCH, convId, user, args, applied, diff,
                "补生成资产主图", target, pageTools.nvl(project.getName()), changes, credits);
    }

    private AssistantToolService.Outcome prepareReverseLook(JsonNode args, LoginUser user, String convId) {
        String assetId = requireId(args, "assetId", "资产");
        Asset a = requireAsset(assetId);
        projectService.requireOwned(a.getProjectId(), user);
        String sourceLookId = blankToNull(text(args, "sourceLookId"));
        if (sourceLookId == null) {
            sourceLookId = assetId;   // 没指定源造型时，用自己当源
        }
        String catsRaw = blankToNull(text(args, "categories"));
        List<String> cats = new ArrayList<>();
        if (catsRaw == null) {
            cats.addAll(AssetGenService.REVERSE_LOOK_CATEGORIES);
        } else {
            for (String s : catsRaw.split("[,，]")) {
                String t = s.trim();
                if (AssetGenService.REVERSE_LOOK_CATEGORIES.contains(t)) {
                    cats.add(t);
                }
            }
        }
        if (cats.isEmpty()) {
            return new AssistantToolService.Outcome(false, pageTools.err(
                    "categories 只能取 服饰 / 发型 / 鞋子"), null, null);
        }
        int unit = assetGenService.imageCreditCost();
        int credits = unit * cats.size();

        List<Map<String, Object>> changes = new ArrayList<>();
        changes.add(AssistantPageTools.change("target", "目标资产", pageTools.nvl(a.getName()), pageTools.nvl(a.getName())));
        changes.add(AssistantPageTools.change("source", "源造型", "—", sourceLookId));
        changes.add(AssistantPageTools.change("categories", "反推类别", "—", String.join("、", cats)));
        changes.add(AssistantPageTools.change("billing", "计费", "—",
                cats.size() + " 张 × " + unit + " 积分 = " + credits + " 积分"));

        Map<String, Object> applied = new LinkedHashMap<>();
        applied.put("assetId", assetId);
        applied.put("projectId", a.getProjectId());
        applied.put("sourceLookId", sourceLookId);
        applied.put("categories", cats);

        String target = "资产 · " + pageTools.nvl(a.getName());
        Map<String, Object> diff = diffOf(target, a.getProjectId(), "", changes);
        return pend(AssistantToolRegistry.T_REVERSE_LOOK, convId, user, args, applied, diff,
                "造型反推", target, "", changes, credits);
    }

    private AssistantToolService.Outcome prepareRetryNarration(JsonNode args, LoginUser user, String convId) {
        String taskId = requireId(args, "taskId", "配音任务");
        List<Map<String, Object>> changes = new ArrayList<>();
        changes.add(AssistantPageTools.change("task", "任务", taskId, "重新排队执行"));
        changes.add(AssistantPageTools.change("billing", "计费", "—",
                "重新合成会再次消耗积分，具体以结算为准"));

        Map<String, Object> applied = new LinkedHashMap<>();
        applied.put("taskId", taskId);

        Map<String, Object> diff = diffOf("配音任务 · " + taskId, null, "", changes);
        return pend(AssistantToolRegistry.T_RETRY_NARRATION, convId, user, args, applied, diff,
                "重试配音", "配音任务 · " + taskId, "", changes, 0);
    }

    /* ==================== 确认后真正执行 ==================== */

    public Map<String, Object> confirm(AssistantToolCall row, LoginUser user) {
        JsonNode applied = pageTools.readJson(row.getAppliedJson());
        return switch (row.getToolName()) {
            case AssistantToolRegistry.T_DELETE_PROJECT -> doDeleteProject(applied, user, row);
            case AssistantToolRegistry.T_CANCEL_PIPELINE -> doCancelPipeline(applied, user, row);
            case AssistantToolRegistry.T_COMPOSE_EPISODE -> doCompose(applied, user, row);
            case AssistantToolRegistry.T_DELETE_RENDER_OUTPUT -> doDeleteOutput(applied, user, row);
            case AssistantToolRegistry.T_GENERATE_SCRIPT -> doGenerateScript(applied, user, row);
            case AssistantToolRegistry.T_EXPAND_CHARACTERS -> doExpandCharacters(applied, user, row);
            case AssistantToolRegistry.T_DELETE_EPISODE -> doDeleteEpisode(applied, user, row);
            case AssistantToolRegistry.T_UPDATE_SCENE -> doUpdateScene(applied, user, row);
            case AssistantToolRegistry.T_DELETE_SCENE -> doDeleteScene(applied, user, row);
            case AssistantToolRegistry.T_DELETE_SHOT -> doDeleteShot(applied, user, row);
            case AssistantToolRegistry.T_UPDATE_LENS -> doUpdateLens(applied, user, row);
            case AssistantToolRegistry.T_DELETE_LENS -> doDeleteLens(applied, user, row);
            case AssistantToolRegistry.T_OPTIMIZE_SHOT_PROMPT -> doOptimizePrompt(applied, user, row);
            case AssistantToolRegistry.T_EXPAND_SHOT_PROMPT -> doExpandPrompt(applied, user, row);
            case AssistantToolRegistry.T_GENERATE_STORYBOARD -> doGenerateStoryboard(applied, user, row);
            case AssistantToolRegistry.T_DELETE_ASSET_IMAGE -> doDeleteAssetImage(applied, user, row);
            case AssistantToolRegistry.T_EXPAND_ASSET_DESC -> doExpandAssetDesc(applied, user, row);
            case AssistantToolRegistry.T_GENERATE_ASSETS_BATCH -> doBatchAssets(applied, user, row);
            case AssistantToolRegistry.T_REVERSE_LOOK -> doReverseLook(applied, user, row);
            case AssistantToolRegistry.T_RETRY_NARRATION -> doRetryNarration(applied, user, row);
            default -> throw ApiException.badRequest("未知操作：" + row.getToolName());
        };
    }

    private Map<String, Object> doDeleteProject(JsonNode applied, LoginUser user, AssistantToolCall row) {
        String pid = applied.path("projectId").asText("");
        projectService.delete(pid, user);
        return pageTools.done(row, Map.of("ok", true, "deletedProjectId", pid));
    }

    private Map<String, Object> doCancelPipeline(JsonNode applied, LoginUser user, AssistantToolCall row) {
        String pipelineId = applied.path("pipelineId").asText("");
        Dtos.PipelineDto dto = pipelineService.cancel(user, pipelineId);
        return pageTools.done(row, Map.of("ok", true, "pipelineId", pipelineId,
                "status", dto == null ? "cancelled" : pageTools.nvl(dto.status())));
    }

    private Map<String, Object> doCompose(JsonNode applied, LoginUser user, AssistantToolCall row) {
        String pid = applied.path("projectId").asText("");
        int ep = applied.path("episodeNo").asInt(1);
        boolean withVoice = !applied.hasNonNull("withVoice") || applied.get("withVoice").asBoolean();
        boolean burnSub = applied.hasNonNull("burnSubtitle") && applied.get("burnSubtitle").asBoolean();
        Dtos.RenderSubmitResp resp = renderService.render(user, pid, ep, withVoice, burnSub);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", resp.ok());
        out.put("message", resp.message());
        out.put("taskId", resp.taskId());
        out.put("progress", resp.progress());
        out.put("hint", "合成是异步的，用 query_render_outputs 看进度");
        return pageTools.done(row, out);
    }

    private Map<String, Object> doDeleteOutput(JsonNode applied, LoginUser user, AssistantToolCall row) {
        String pid = applied.path("projectId").asText("");
        String outputId = applied.path("outputId").asText("");
        renderService.deleteOutput(user, pid, outputId);
        return pageTools.done(row, Map.of("ok", true, "deletedOutputId", outputId));
    }

    private Map<String, Object> doGenerateScript(JsonNode applied, LoginUser user, AssistantToolCall row) {
        String pid = applied.path("projectId").asText("");
        Dtos.ScriptGenResp resp = scriptGenService.generate(user, new Dtos.ScriptGenReq(
                pid,
                applied.path("theme").asText(""),
                nullableText(applied, "genre"),
                applied.path("totalEpisodes").asInt(3),
                applied.path("continuation").asBoolean(false),
                null,       // model：交给后端按默认 chat 模型选
                null,       // taskId：助手这条链不挂任务中心（那一套是页面侧协作式取消用的）
                false,      // autoAsset：不在助手链路里连锁出图（成本不可控，要用户回页面自己点）
                null,
                null));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", resp.success());
        out.put("credits", resp.credits());
        out.put("tokens", resp.tokens());
        out.put("balance", resp.balance());
        out.put("totalEpisodes", resp.totalEpisodes());
        out.put("actualEpisodes", resp.actualEpisodes());
        out.put("simulated", resp.simulated());
        out.put("episodes", resp.episodes() == null ? 0 : resp.episodes().size());
        return pageTools.done(row, out);
    }

    private Map<String, Object> doExpandCharacters(JsonNode applied, LoginUser user, AssistantToolCall row) {
        String pid = applied.path("projectId").asText("");
        String character = nullableText(applied, "character");
        String model = nullableText(applied, "model");
        Map<String, Object> out = new LinkedHashMap<>();
        if (character == null) {
            Dtos.CharacterExpandAllResp resp = scriptGenService.expandAllCharacterDescriptions(
                    user, pid, new Dtos.CharacterExpandAllReq(model));
            out.put("ok", Boolean.TRUE.equals(resp.ok()));
            out.put("total", resp.total());
            out.put("taskId", resp.taskId());
            out.put("hint", "已提交后台并行处理，回剧本页可以看到逐个写入");
        } else {
            Dtos.CharacterDescExpandResp resp = scriptGenService.expandCharacterDescription(
                    user, pid, new Dtos.CharacterDescExpandReq(character, model));
            out.put("ok", Boolean.TRUE.equals(resp.ok()));
            out.put("character", resp.character());
            out.put("description", pageTools.brief(resp.description(), 300));
        }
        return pageTools.done(row, out);
    }

    private Map<String, Object> doDeleteEpisode(JsonNode applied, LoginUser user, AssistantToolCall row) {
        String episodeId = applied.path("episodeId").asText("");
        projectService.deleteEpisode(episodeId, user);
        return pageTools.done(row, Map.of("ok", true, "deletedEpisodeId", episodeId));
    }

    /**
     * 改幕。
     * 🔴 place 必须显式带上库里的现值（哪怕这次没改它）——
     * {@code updateScene} 末尾有 unconditional 的 place 覆盖 UPDATE。
     * 🔴 同时必须区分「这次没改 place」和「这次要把 place 清空」：
     * 用 {@code has("place")} 判断，而不是「值是否为空」——否则卡片上写着「地点 → 空」，
     * 执行时却回落成旧地名，静默说谎。
     */
    private Map<String, Object> doUpdateScene(JsonNode applied, LoginUser user, AssistantToolCall row) {
        String sceneId = applied.path("sceneId").asText("");
        Scene sc = sceneMapper.selectById(sceneId);
        if (sc == null) {
            throw ApiException.notFound("幕不存在");
        }
        Dtos.SceneUpdateReq req = new Dtos.SceneUpdateReq(
                null,
                applied.has("title") ? applied.get("title").asText("") : null,
                applied.has("place") ? applied.get("place").asText("") : sc.getPlace(),
                applied.has("dayNight") ? applied.get("dayNight").asText("") : null,
                applied.has("indoorOutdoor") ? applied.get("indoorOutdoor").asText("") : null,
                applied.has("summary") ? applied.get("summary").asText("") : null,
                /* [v307] characters 改为透传：S2（说话人不在本幕角色表）只能靠改这里修。
                   原先硬编码 null 是刻意的「AI 不改结构列」，但体检清单却指向 update_scene，
                   结果模型只能回「我做不到」—— 功能存在却用不了比没有更糟。
                   🔴 只在 applied 里真有值时才传，否则 null 会让 updateScene 跳写、保留原值。 */
                applied.has("characters") ? om.valueToTree(applied.get("characters")) : null,
                null,   // props 仍是结构列，未开放（需按「道具名+数量」的完整结构改，风险高）
                applied.has("content") ? applied.get("content").asText("") : null,
                applied.has("endState") ? applied.get("endState").asText("") : null,
                applied.has("shootNotes") ? applied.get("shootNotes").asText("") : null);
        Dtos.SceneResp resp = projectService.updateScene(sceneId, user, req);
        return pageTools.done(row, Map.of("ok", true, "sceneId", sceneId, "scene", resp.scene()));
    }

    private Map<String, Object> doDeleteScene(JsonNode applied, LoginUser user, AssistantToolCall row) {
        String sceneId = applied.path("sceneId").asText("");
        projectService.deleteScene(sceneId, user);
        return pageTools.done(row, Map.of("ok", true, "deletedSceneId", sceneId));
    }

    private Map<String, Object> doDeleteShot(JsonNode applied, LoginUser user, AssistantToolCall row) {
        String shotId = applied.path("shotId").asText("");
        shotService.delete(shotId, user);
        return pageTools.done(row, Map.of("ok", true, "deletedShotId", shotId));
    }

    private Map<String, Object> doUpdateLens(JsonNode applied, LoginUser user, AssistantToolCall row) {
        String lensId = applied.path("lensId").asText("");
        ObjectNode body = om.createObjectNode();
        for (var it = applied.fields(); it.hasNext(); ) {
            var e = it.next();
            String k = e.getKey();
            if (!LENS_EDITABLE.contains(k)) {
                continue;   // 🔴 第二道白名单
            }
            JsonNode v = e.getValue();
            if (v == null || v.isNull()) {
                continue;
            }
            if (v.isNumber()) {
                body.put(k, v.asDouble());
            } else {
                body.put(k, v.asText());
            }
        }
        Dtos.ShotLensDto dto = shotLensService.update(user, lensId, body);
        return pageTools.done(row, Map.of("ok", true, "lensId", lensId, "lens", dto));
    }

    private Map<String, Object> doDeleteLens(JsonNode applied, LoginUser user, AssistantToolCall row) {
        String lensId = applied.path("lensId").asText("");
        shotLensService.delete(user, lensId);
        return pageTools.done(row, Map.of("ok", true, "deletedLensId", lensId));
    }

    private Map<String, Object> doOptimizePrompt(JsonNode applied, LoginUser user, AssistantToolCall row) {
        String shotId = applied.path("shotId").asText("");
        String direction = applied.path("direction").asText("");
        Dtos.PromptExpandResp resp = shotGenService.optimizePrompt(user, shotId,
                new Dtos.PromptOptimizeReq(direction, null));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", resp.ok());
        out.put("prompt", pageTools.brief(resp.expandedPrompt(), 400));
        out.put("credits", resp.credits());
        out.put("balance", resp.balance());
        return pageTools.done(row, out);
    }

    private Map<String, Object> doExpandPrompt(JsonNode applied, LoginUser user, AssistantToolCall row) {
        String shotId = applied.path("shotId").asText("");
        Dtos.PromptExpandResp resp = shotGenService.expandPrompt(user, shotId,
                new Dtos.PromptExpandReq(null));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", resp.ok());
        out.put("prompt", pageTools.brief(resp.expandedPrompt(), 400));
        out.put("credits", resp.credits());
        out.put("balance", resp.balance());
        return pageTools.done(row, out);
    }

    private Map<String, Object> doGenerateStoryboard(JsonNode applied, LoginUser user, AssistantToolCall row) {
        String pid = applied.path("projectId").asText("");
        String episodeId = applied.path("episodeId").asText("");
        int limit = applied.path("shotCountLimit").asInt(0);
        String prompt = nullableText(applied, "prompt");
        Dtos.ShotsGenResp resp = shotGenService.generate(user, new Dtos.ShotsGenReq(
                pid, episodeId, null,
                null, null, null, null, null, null, null, null,
                limit > 0 ? limit : null,
                null,
                prompt,
                null), false);   // 🔴 autoLens 必须 false：镜头交给用户按需再拆
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", Boolean.TRUE.equals(resp.success()));
        out.put("count", resp.count());
        out.put("credits", resp.credits());
        out.put("balance", resp.balance());
        out.put("warning", resp.warning());
        return pageTools.done(row, out);
    }

    private Map<String, Object> doDeleteAssetImage(JsonNode applied, LoginUser user, AssistantToolCall row) {
        String assetId = applied.path("assetId").asText("");
        String imageId = applied.path("imageId").asText("");
        assetService.deleteImage(user, assetId, imageId);
        return pageTools.done(row, Map.of("ok", true, "assetId", assetId, "deletedImageId", imageId));
    }

    private Map<String, Object> doExpandAssetDesc(JsonNode applied, LoginUser user, AssistantToolCall row) {
        String assetId = applied.path("assetId").asText("");
        String model = nullableText(applied, "model");
        Dtos.PromptExpandResp resp = assetGenService.expandDescription(user, assetId,
                new Dtos.PromptExpandReq(model));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", resp.ok());
        out.put("description", pageTools.brief(resp.expandedPrompt(), 400));
        out.put("credits", resp.credits());
        out.put("balance", resp.balance());
        return pageTools.done(row, out);
    }

    private Map<String, Object> doBatchAssets(JsonNode applied, LoginUser user, AssistantToolCall row) {
        String pid = applied.path("projectId").asText("");
        String types = nullableText(applied, "assetTypes");
        String modelCode = nullableText(applied, "modelCode");

        /* [v306] 按 ID 补图分支：给**已有**资产重绘，不新建资产。
           🔴 走 assetService.regenerate（它内部自己扣费+留图历史+把 review_status 打回 draft），
           绝不能走 schedule —— schedule 会按候选**新建**资产，等于把 274 个缺图资产
           又建出 274 个同名新资产，越修越乱。 */
        List<String> assetIds = new ArrayList<>();
        for (JsonNode n : applied.path("assetIds")) {
            String s = n.asText("").trim();
            if (!s.isEmpty()) {
                assetIds.add(s);
            }
        }
        if (!assetIds.isEmpty()) {
            List<Map<String, Object>> done = new ArrayList<>();
            List<String> failed = new ArrayList<>();
            for (String id : assetIds) {
                try {
                    assetService.regenerate(user, id, modelCode, null, null, null, null);
                    done.add(Map.of("assetId", id, "ok", true));
                } catch (Exception ex) {
                    /* 单张失败不能拖垮整批：其余继续，最后如实报失败数与原因 */
                    failed.add(id + "：" + ex.getMessage());
                }
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", failed.isEmpty());
            out.put("total", assetIds.size());
            out.put("succeeded", done.size());
            out.put("failedCount", failed.size());
            if (!failed.isEmpty()) {
                out.put("failed", failed.subList(0, Math.min(5, failed.size())));
            }
            out.put("hint", failed.isEmpty()
                    ? "已提交 " + done.size() + " 张图的生成，去「资产」页能看进度；新图会回到草稿待审核。"
                    : "成功 " + done.size() + " 个、失败 " + failed.size() + " 个。失败原因见 failed。");
            return pageTools.done(row, out);
        }

        List<Dtos.BatchCandidate> candidates = new ArrayList<>();
        for (JsonNode n : applied.path("candidates")) {
            candidates.add(new Dtos.BatchCandidate(
                    n.path("kind").asText("道具"),
                    n.path("name").asText(""),
                    n.path("desc").asText("")));
        }
        AssetGenService.ScheduleResult r = assetGenService.schedule(user, pid, modelCode, types, candidates);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", r.started());
        out.put("taskId", r.taskId());
        out.put("total", r.total());
        out.put("warning", r.warning());
        out.put("hint", r.started()
                ? "已提交，去「资产生成任务」页能看进度"
                : "未能启动：" + pageTools.nvl(r.warning()));
        return pageTools.done(row, out);
    }

    private Map<String, Object> doReverseLook(JsonNode applied, LoginUser user, AssistantToolCall row) {
        String assetId = applied.path("assetId").asText("");
        String pid = applied.path("projectId").asText("");
        String sourceLookId = applied.path("sourceLookId").asText("");
        List<String> cats = new ArrayList<>();
        for (JsonNode n : applied.path("categories")) {
            cats.add(n.asText(""));
        }
        String modelCode = assetGenService.pickDefaultImageModelCode();
        AssetGenService.ReverseScheduleResult r = assetGenService.scheduleReverseLook(
                user.id(), pid, assetId, sourceLookId, null, modelCode, cats);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", r.ok());
        out.put("taskId", r.taskId());
        out.put("total", r.total());
        out.put("warning", r.warning());
        out.put("hint", r.ok() ? "已提交，完成后回资产页能看新图" : "未能启动：" + pageTools.nvl(r.warning()));
        return pageTools.done(row, out);
    }

    private Map<String, Object> doRetryNarration(JsonNode applied, LoginUser user, AssistantToolCall row) {
        String taskId = applied.path("taskId").asText("");
        String id = narrationService.retry(user, taskId);
        return pageTools.done(row, Map.of("ok", true, "taskId", id,
                "hint", "已重新排队，去配音任务列表能看进度"));
    }

    /* ==================== 内部工具 ==================== */

    /** 幕的可写字段（schema 里也只暴露这些，这里是第二道白名单） */
    private static final Set<String> SCENE_EDITABLE = new LinkedHashSet<>(List.of(
            "title", "place", "dayNight", "indoorOutdoor", "summary", "content", "endState", "shootNotes",
            /* [v307] characters：幕角色表。S2（说话人不在本幕角色表）的修法就是往这里加名字 ——
               原先不给这个字段，体检清单却写「用 update_scene 修」，模型只能回「我做不到」。
               🔴 只放 characters（字符串数组）；props 仍是结构列、dialogues 涉及台词时序，暂不开放。 */
            "characters"));

    private static final Map<String, String> SCENE_LABEL = Map.of(
            "title", "幕标题", "place", "地点", "dayNight", "日夜", "indoorOutdoor", "内外景",
            "summary", "概要", "content", "正文", "endState", "结尾状态", "shootNotes", "拍摄备注",
            "characters", "角色表");

    /** 镜头的可写字段（与 ShotLensService.update 的白名单一致） */
    private static final Set<String> LENS_EDITABLE = new LinkedHashSet<>(List.of(
            "title", "shotSize", "cameraPosition", "cameraMovement", "mood",
            "cameraDescription", "characterAction", "originalDialogue",
            "durationSec", "axis", "beat", "soundDesign"));

    private static final Map<String, String> LENS_LABEL = Map.ofEntries(
            Map.entry("title", "镜头标题"),
            Map.entry("shotSize", "景别"),
            Map.entry("cameraPosition", "机位角度"),
            Map.entry("cameraMovement", "运镜"),
            Map.entry("mood", "情绪"),
            Map.entry("cameraDescription", "画面描述"),
            Map.entry("characterAction", "人物动作"),
            Map.entry("originalDialogue", "台词"),
            Map.entry("durationSec", "时长（秒）"),
            Map.entry("axis", "轴线"),
            Map.entry("beat", "节拍"),
            Map.entry("soundDesign", "音效"));

    /** 统一落 pending（复用 AssistantPageTools 的口径，卡面只有一套样式） */
    private AssistantToolService.Outcome pend(String tool, String convId, LoginUser user, JsonNode args,
                                              Map<String, Object> applied, Map<String, Object> diff,
                                              String title, String target, String projectName,
                                              List<Map<String, Object>> changes, int credits) {
        return pageTools.pendingRecord(tool, convId, user, args, applied, diff, List.of(),
                title, target, projectName, changes, credits);
    }

    private static Map<String, Object> diffOf(String target, String projectId, String projectName,
                                              List<Map<String, Object>> changes) {
        Map<String, Object> diff = new LinkedHashMap<>();
        diff.put("target", target);
        diff.put("projectId", projectId);
        diff.put("projectName", projectName);
        diff.put("changes", changes);
        return diff;
    }

    /**
     * token 类成本估算 = 预估 token × 倍率 × 单价（与各 Service 里的算法同源）。
     * 🔴 只用于确认卡报价，**不参与真实扣费**（真实扣费在 Service 内）。
     */
    private int tokenCost(String nodeId, int estTokens) {
        BillingConfig rule = billingConfigMapper.selectById(nodeId);
        double mul = rule == null || rule.getTokenMultiplier() == null
                ? 1.2 : rule.getTokenMultiplier().doubleValue();
        double t2c = rule == null || rule.getTokenToCredit() == null
                ? 0.001 : rule.getTokenToCredit().doubleValue();
        int n = (int) Math.ceil(estTokens * mul * t2c);
        return Math.max(1, n);
    }

    /** 场景 → 剧集 → 项目（scenes 表没有 project_id，必须两跳） */
    private String projectIdOfScene(String sceneId) {
        Scene s = sceneMapper.selectById(sceneId);
        if (s == null) {
            throw ApiException.notFound("幕不存在");
        }
        Episode e = episodeMapper.selectById(s.getEpisodeId());
        if (e == null) {
            throw ApiException.notFound("幕所属剧集不存在");
        }
        return e.getProjectId();
    }

    /** 与 ScriptGenService.listProjectCharacters 同口径：集 → 幕 → characters 去重 */
    private int countProjectCharacters(String projectId) {
        List<Episode> eps = episodeMapper.selectList(new LambdaQueryWrapper<Episode>()
                .eq(Episode::getProjectId, projectId));
        if (eps.isEmpty()) {
            return 0;
        }
        List<String> epIds = new ArrayList<>();
        for (Episode e : eps) {
            epIds.add(e.getId());
        }
        List<Scene> scenes = sceneMapper.selectList(new LambdaQueryWrapper<Scene>()
                .in(Scene::getEpisodeId, epIds));
        Set<String> names = new LinkedHashSet<>();
        for (Scene s : scenes) {
            for (String c : Mappers.parseStringArray(s.getCharacters())) {
                if (c != null && !c.isBlank()) {
                    names.add(c.trim());
                }
            }
        }
        return names.size();
    }

    private Asset requireAsset(String assetId) {
        Asset a = assetMapper.selectById(assetId);
        if (a == null) {
            throw ApiException.notFound("资产不存在");
        }
        return a;
    }

    /** 参考图默认分类：人物资产挂「人物」，道具/场地挂 prop（与 ref_images 现有的 key 对齐） */
    private static String defaultRefCategory(String kind) {
        return "人物".equals(kind) ? "人物" : "prop";
    }

    private String sceneField(Scene s, String f) {
        return switch (f) {
            case "title" -> pageTools.nvl(s.getTitle());
            case "place" -> pageTools.nvl(s.getPlace());
            case "dayNight" -> pageTools.nvl(s.getDayNight());
            case "indoorOutdoor" -> pageTools.nvl(s.getIndoorOutdoor());
            case "summary" -> pageTools.nvl(s.getSummary());
            case "content" -> pageTools.nvl(s.getContent());
            case "endState" -> pageTools.nvl(s.getEndState());
            case "shootNotes" -> pageTools.nvl(s.getShootNotes());
            default -> "";
        };
    }

    /**
     * [v307] 把 scenes.characters 这类「JSON 字符串数组列」解析成名字列表。
     * 解析失败/不是数组一律返回空表 —— 库里存在 '{@code {}}' 这种历史脏值，
     * 抛异常会让「改角色表」整个失败，而正确行为是当作「当前没有角色」继续。
     */
    private List<String> jsonStringArray(String json) {
        if (json == null || json.isBlank()) {
            return new ArrayList<>();
        }
        List<String> out = new ArrayList<>();
        try {
            JsonNode n = om.readTree(json);
            if (n == null || !n.isArray()) {
                return out;
            }
            for (JsonNode x : n) {
                String s = x.isTextual() ? x.asText("") : "";
                if (!s.isBlank()) {
                    out.add(s.trim());
                }
            }
        } catch (Exception e) {
            return new ArrayList<>();
        }
        return out;
    }

    private String lensField(ShotLens l, String f) {
        return switch (f) {
            case "title" -> pageTools.nvl(l.getTitle());
            case "shotSize" -> pageTools.nvl(l.getShotSize());
            case "cameraPosition" -> pageTools.nvl(l.getCameraPosition());
            case "cameraMovement" -> pageTools.nvl(l.getCameraMovement());
            case "mood" -> pageTools.nvl(l.getMood());
            case "cameraDescription" -> pageTools.nvl(l.getCameraDescription());
            case "characterAction" -> pageTools.nvl(l.getCharacterAction());
            case "originalDialogue" -> pageTools.nvl(l.getOriginalDialogue());
            case "durationSec" -> l.getDurationSec() == null ? "" : l.getDurationSec().toPlainString();
            case "axis" -> pageTools.nvl(l.getAxis());
            case "beat" -> pageTools.nvl(l.getBeat());
            case "soundDesign" -> pageTools.nvl(l.getSoundDesign());
            default -> "";
        };
    }

    private static String requireId(JsonNode args, String key, String label) {
        String v = text(args, key);
        if (v == null || v.isBlank()) {
            throw ApiException.badRequest("缺少 " + key + "（" + label + " ID）");
        }
        return v.trim();
    }

    private static String text(JsonNode args, String key) {
        if (args == null || !args.has(key) || args.get(key).isNull()) {
            return null;
        }
        return args.get(key).asText("");
    }

    private static String nullableText(JsonNode n, String key) {
        if (n == null || !n.has(key) || n.get(key).isNull()) {
            return null;
        }
        String v = n.get(key).asText("");
        return v.isBlank() ? null : v;
    }

    private static String blankToNull(String v) {
        return v == null || v.isBlank() ? null : v.trim();
    }
}
