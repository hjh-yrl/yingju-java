package com.yingju.service.assistant;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.yingju.common.ApiException;
import com.yingju.dto.Dtos;
import com.yingju.entity.Asset;
import com.yingju.entity.AssetImage;
import com.yingju.entity.AssistantToolCall;
import com.yingju.entity.Episode;
import com.yingju.entity.ModelCatalog;
import com.yingju.entity.Project;
import com.yingju.entity.Scene;
import com.yingju.entity.Shot;
import com.yingju.entity.User;
import com.yingju.mapper.AssetImageMapper;
import com.yingju.mapper.AssetMapper;
import com.yingju.mapper.AssistantToolCallMapper;
import com.yingju.mapper.EpisodeMapper;
import com.yingju.mapper.ModelCatalogMapper;
import com.yingju.mapper.SceneMapper;
import com.yingju.mapper.ShotMapper;
import com.yingju.mapper.UserMapper;
import com.yingju.security.LoginUser;
import com.yingju.service.AssetGenService;
import com.yingju.service.AssetService;
import com.yingju.service.ProjectService;
import com.yingju.service.ScriptGenService;
import com.yingju.service.ShotGenService;
import com.yingju.service.ShotService;
import com.yingju.util.Secure;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * [v250] 助手在「剧本 / 分镜 / 资产」三页的工具执行器。
 *
 * <p>🔴 与 {@link AssistantToolService} 分工：那边管项目级，这边管三页级。
 * 拆开的理由不是好看，是为了<b>把改动面压到最小</b>——
 * 现有 {@code AssistantToolService} 只多两个 if（委托 + 分发），
 * 项目那套已经验证过的逻辑一行没动。
 *
 * <p>🔴 四条铁律（比功能本身重要）：
 * <ol>
 *   <li><b>写操作一律不落地</b>：只算 diff/报价 + 落一条 pending，真正写入发生在
 *       {@link #confirm}。烧积分的工具在确认卡上标真价（后端计价函数算，不信模型）。</li>
 *   <li><b>能复用 Service 就绝不自己写 SQL</b>：尤其 {@code AssetService.reviewImage} ——
 *       它内部有 5 个隐藏副作用（其余图置候选、封面向上传播、v229 造型补漏、火山人像库镜像）。
 *       自己 UPDATE 一行 review_status 会把它们全漏掉，而且不报错，等下游视频生成才炸。</li>
 *   <li><b>字段白名单双层</b>：schema 里不暴露（模型传不进来）+ 执行前再过滤一遍（防手改报文）。</li>
 *   <li><b>归属校验不能省</b>：prepare 阶段自己校验，confirm 阶段复用 Service 内部校验，两道。</li>
 * </ol>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AssistantPageTools {

    private final ProjectService projectService;
    private final EpisodeMapper episodeMapper;
    private final SceneMapper sceneMapper;
    private final ShotMapper shotMapper;
    private final AssetMapper assetMapper;
    private final AssetImageMapper assetImageMapper;
    private final UserMapper userMapper;
    private final ShotService shotService;
    private final ShotGenService shotGenService;
    private final ScriptGenService scriptGenService;
    private final AssetService assetService;
    private final AssetGenService assetGenService;
    private final AssistantToolCallMapper toolCallMapper;
    private final ModelCatalogMapper catalogMapper;
    private final ObjectMapper om;

    /** 本类接管的工具集合 */
    private static final Set<String> HANDLED = Set.of(
            AssistantToolRegistry.T_QUERY_SCRIPT,
            AssistantToolRegistry.T_UPDATE_EPISODE,
            AssistantToolRegistry.T_REWRITE_EPISODE,
            AssistantToolRegistry.T_QUERY_STORYBOARD,
            AssistantToolRegistry.T_UPDATE_SHOT,
            AssistantToolRegistry.T_BATCH_UPDATE_SHOTS,
            AssistantToolRegistry.T_REGENERATE_SHOT,
            AssistantToolRegistry.T_GENERATE_SHOT_VIDEO,
            AssistantToolRegistry.T_QUERY_ASSETS,
            AssistantToolRegistry.T_UPDATE_ASSET,
            AssistantToolRegistry.T_REVIEW_ASSET_IMAGE,
            AssistantToolRegistry.T_REGENERATE_ASSET,
            /* [v252] 新建 */
            AssistantToolRegistry.T_CREATE_PROJECT,
            AssistantToolRegistry.T_CREATE_ASSET);

    public static boolean handles(String toolName) {
        return HANDLED.contains(toolName);
    }

    /** [v253] query_script 一次最多带出多少「幕」—— 防止一部 20 集的剧本把上下文撑爆 */
    private static final int SCENE_BUDGET = 60;

    /* ==================== 入口：模型调用 ==================== */

    public AssistantToolService.Outcome run(String toolName, JsonNode args, LoginUser user,
                                            String convId, String ctxProjectId) {
        try {
            return switch (toolName) {
                case AssistantToolRegistry.T_QUERY_SCRIPT -> queryScript(args, user, ctxProjectId);
                case AssistantToolRegistry.T_UPDATE_EPISODE -> prepareEpisodeUpdate(args, user, convId);
                case AssistantToolRegistry.T_REWRITE_EPISODE -> prepareRewrite(args, user, convId);
                case AssistantToolRegistry.T_QUERY_STORYBOARD -> queryStoryboard(args, user, ctxProjectId);
                case AssistantToolRegistry.T_UPDATE_SHOT -> prepareShotUpdate(args, user, convId);
                case AssistantToolRegistry.T_BATCH_UPDATE_SHOTS -> prepareBatchShotUpdate(args, user, convId);
                case AssistantToolRegistry.T_REGENERATE_SHOT -> prepareRegenerateShot(args, user, convId);
                case AssistantToolRegistry.T_GENERATE_SHOT_VIDEO -> prepareVideo(args, user, convId);
                case AssistantToolRegistry.T_QUERY_ASSETS -> queryAssets(args, user, ctxProjectId);
                case AssistantToolRegistry.T_UPDATE_ASSET -> prepareAssetUpdate(args, user, convId);
                case AssistantToolRegistry.T_REVIEW_ASSET_IMAGE -> prepareReviewImage(args, user, convId);
                case AssistantToolRegistry.T_REGENERATE_ASSET -> prepareRegenerateAsset(args, user, convId);
                /* [v252] 新建（零成本或按张计价，统一走 pendingRecord） */
                case AssistantToolRegistry.T_CREATE_PROJECT -> prepareCreateProject(args, user, convId);
                case AssistantToolRegistry.T_CREATE_ASSET -> prepareCreateAsset(args, user, convId, ctxProjectId);
                default -> new AssistantToolService.Outcome(false, err("未知工具 " + toolName), null, null);
            };
        } catch (ApiException e) {
            return new AssistantToolService.Outcome(false, err(e.getMessage()), null, null);
        } catch (Exception e) {
            log.warn("[assistant] 页面工具 {} 执行失败: {}", toolName, e.toString());
            return new AssistantToolService.Outcome(false, err("执行失败：" + e.getMessage()), null, null);
        }
    }

    /* ==================== 只读：剧本 ==================== */

    private AssistantToolService.Outcome queryScript(JsonNode args, LoginUser user, String ctx) {
        String pid = pickProjectId(args, ctx);
        projectService.requireOwned(pid, user);
        int onlyNo = args.path("episodeNo").asInt(-1);

        List<Episode> eps = episodeMapper.selectList(new LambdaQueryWrapper<Episode>()
                .eq(Episode::getProjectId, pid).orderByAsc(Episode::getEpisodeNo));
        List<Map<String, Object>> rows = new ArrayList<>();
        int sceneBudget = SCENE_BUDGET;
        for (Episode ep : eps) {
            if (onlyNo > 0 && ep.getEpisodeNo() != null && ep.getEpisodeNo() != onlyNo) {
                continue;
            }
            /* [v253] 🔴 必须把「幕」带出来（含 sceneId）。
               E2E 实测：模型要改幕/删幕/在幕下建分镜，全都要 sceneId，而这里以前只回剧集和幕数
               → 模型连查三轮也拿不到 id，只能告诉用户「做不到」。
               这不是模型笨，是**工具没给够信息**。 */
            List<Scene> scenes = sceneMapper.selectList(new LambdaQueryWrapper<Scene>()
                    .eq(Scene::getEpisodeId, ep.getId()).orderByAsc(Scene::getSceneNo));
            List<Map<String, Object>> sceneRows = new ArrayList<>();
            for (Scene s : scenes) {
                if (sceneBudget <= 0) {
                    break;
                }
                sceneBudget--;
                Map<String, Object> sm = new LinkedHashMap<>();
                sm.put("sceneId", s.getId());
                sm.put("sceneNo", s.getSceneNo());
                sm.put("title", brief(s.getTitle(), 60));
                sm.put("place", brief(s.getPlace(), 40));
                sceneRows.add(sm);
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("episodeId", ep.getId());
            m.put("episodeNo", ep.getEpisodeNo());
            m.put("title", ep.getTitle());
            m.put("logline", brief(ep.getLogline(), 200));
            m.put("coreConflict", brief(ep.getCoreConflict(), 200));
            m.put("positioning", brief(ep.getPositioning(), 200));
            m.put("sceneCount", scenes.size());
            m.put("scenes", sceneRows);
            if (scenes.size() > sceneRows.size()) {
                m.put("scenesTruncated", true);
            }
            rows.add(m);
            if (rows.size() >= 20 || sceneBudget <= 0) {
                break;
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("projectId", pid);
        out.put("count", rows.size());
        out.put("episodes", rows);
        if (rows.isEmpty()) {
            out.put("hint", "这个项目还没有剧集，需要先在剧本页生成剧本");
        } else {
            out.put("hint", "改剧集用 update_episode_fields；改幕用 update_scene（要 sceneId）；"
                    + "在幕下建分镜用 create_shot（要 sceneId）；重写整集用 rewrite_episode（花积分）");
        }
        return new AssistantToolService.Outcome(true, json(out), null, null);
    }

    /* ==================== 只读：分镜 ==================== */

    private AssistantToolService.Outcome queryStoryboard(JsonNode args, LoginUser user, String ctx) {
        String pid = pickProjectId(args, ctx);
        projectService.requireOwned(pid, user);
        int limit = args.path("limit").asInt(20);
        if (limit <= 0) {
            limit = 20;
        }
        limit = Math.min(limit, 40);
        int onlyEp = args.path("episodeNo").asInt(-1);
        String onlyScene = args.path("sceneNo").asText("").trim();

        /* 先拿本项目的幕（可带集号过滤），避免在 shots 上拼子查询字符串 */
        List<Episode> eps = episodeMapper.selectList(new LambdaQueryWrapper<Episode>()
                .eq(Episode::getProjectId, pid).orderByAsc(Episode::getEpisodeNo));
        Map<String, Integer> epNoById = new LinkedHashMap<>();
        List<String> epIds = new ArrayList<>();
        for (Episode ep : eps) {
            epNoById.put(ep.getId(), ep.getEpisodeNo() == null ? 0 : ep.getEpisodeNo());
            if (onlyEp <= 0 || (ep.getEpisodeNo() != null && ep.getEpisodeNo() == onlyEp)) {
                epIds.add(ep.getId());
            }
        }
        if (epIds.isEmpty()) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("count", 0);
            out.put("hint", "这个项目还没有分镜（或指定的集不存在）");
            return new AssistantToolService.Outcome(true, json(out), null, null);
        }
        List<Scene> scenes = sceneMapper.selectList(new LambdaQueryWrapper<Scene>()
                .in(Scene::getEpisodeId, epIds));
        Map<String, Scene> sceneById = new LinkedHashMap<>();
        Map<String, String> epIdByScene = new LinkedHashMap<>();
        List<String> sceneIds = new ArrayList<>();
        for (Scene sc : scenes) {
            if (!onlyScene.isEmpty() && !onlyScene.equals(String.valueOf(sc.getSceneNo()))) {
                continue;
            }
            sceneById.put(sc.getId(), sc);
            epIdByScene.put(sc.getId(), sc.getEpisodeId());
            sceneIds.add(sc.getId());
        }
        if (sceneIds.isEmpty()) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("count", 0);
            out.put("hint", "指定的幕不存在或还没有分镜");
            return new AssistantToolService.Outcome(true, json(out), null, null);
        }

        List<Shot> shots = shotMapper.selectList(new LambdaQueryWrapper<Shot>()
                .in(Shot::getSceneId, sceneIds)
                .orderByAsc(Shot::getSceneNo).orderByAsc(Shot::getShotNo));
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Shot s : shots) {
            if (rows.size() >= limit) {
                break;
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("shotId", s.getId());
            m.put("episodeNo", epNoById.getOrDefault(epIdByScene.get(s.getSceneId()), 0));
            m.put("sceneNo", s.getSceneNo());
            m.put("shotNo", s.getShotNo());
            m.put("shotSize", s.getShotSize());
            m.put("cameraMovement", s.getCameraMovement());
            m.put("durationSec", s.getDurationSec());
            m.put("title", s.getTitle());
            m.put("visualDescription", brief(s.getVisualDescription(), 160));
            m.put("dialogue", brief(s.getDialogue(), 160));
            m.put("hasVideo", s.getVideoUrl() != null && !s.getVideoUrl().isBlank());
            rows.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("count", rows.size());
        if (shots.size() > rows.size()) {
            out.put("truncated", "共 " + shots.size() + " 条，只返回前 " + rows.size() + " 条；可用 episodeNo/sceneNo 缩小范围");
        }
        out.put("shots", rows);
        if (rows.isEmpty()) {
            out.put("hint", "这个范围里还没有分镜");
        }
        return new AssistantToolService.Outcome(true, json(out), null, null);
    }

    /* ==================== 只读：资产 ==================== */

    private AssistantToolService.Outcome queryAssets(JsonNode args, LoginUser user, String ctx) {
        String pid = pickProjectId(args, ctx);
        projectService.requireOwned(pid, user);
        /* 🔴 [v251] kind 必须归一：模型以前照着旧 schema 传 character / location，
           而库里存的是「人物 / 场地 / 道具」，equalsIgnoreCase 匹配不上 → 明明有资产却回 0 条，
           模型据此回答「这个项目没有任何资产」。这是**假空**，比报错更难查。 */
        String rawKind = args.path("kind").asText("").trim();
        String kind = AssistantToolRegistry.normalizeAssetKind(rawKind);
        boolean kindUnknown = "".equals(kind);
        if (kindUnknown) {
            kind = null;
        }

        List<Asset> all = assetMapper.selectList(new LambdaQueryWrapper<Asset>()
                .eq(Asset::getProjectId, pid).eq(Asset::getUserId, user.id()));
        List<Map<String, Object>> rows = new ArrayList<>();
        /* 各类计数：不管有没有按 kind 过滤都回全量分布，
           这样模型能自己发现「我要的场地有 1 个」而不是靠猜 */
        Map<String, Integer> byKind = new LinkedHashMap<>();
        for (Asset a : all) {
            String k = a.getKind() == null ? "未分类" : String.valueOf(a.getKind());
            byKind.merge(k, 1, Integer::sum);
            if (kind != null && !kind.equals(String.valueOf(a.getKind()))) {
                continue;
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("assetId", a.getId());
            m.put("kind", a.getKind());
            m.put("name", a.getName());
            m.put("reviewStatus", a.getReviewStatus());
            m.put("hasCover", a.getImageUrl() != null && !a.getImageUrl().isBlank());
            m.put("description", brief(a.getDescription(), 160));
            /* 只带「有图的」明细，且最多 4 张 —— 资产图 id 是审核/重生成的必要入参 */
            List<AssetImage> imgs = assetImageMapper.selectList(new LambdaQueryWrapper<AssetImage>()
                    .eq(AssetImage::getAssetId, a.getId())
                    .orderByDesc(AssetImage::getCreatedAt));
            List<Map<String, Object>> imgRows = new ArrayList<>();
            for (AssetImage img : imgs) {
                if (imgRows.size() >= 4) {
                    break;
                }
                Map<String, Object> im = new LinkedHashMap<>();
                im.put("imageId", img.getId());
                im.put("reviewStatus", img.getReviewStatus());
                imgRows.add(im);
            }
            m.put("images", imgRows);
            m.put("imageCount", imgs.size());
            rows.add(m);
            if (rows.size() >= 30) {
                break;
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("projectId", pid);
        out.put("count", rows.size());
        out.put("assets", rows);
        out.put("byKind", byKind);
        if (kind != null) {
            out.put("kindFilter", kind);
        }
        if (kindUnknown) {
            /* 不静默返回空：告诉模型它给的分类不合法，并给出可选值，让它重试而不是断定「没有资产」 */
            out.put("kindNote", "kind「" + rawKind + "」不是有效分类，已忽略该过滤条件。有效值只有：人物 / 场地 / 道具");
        }
        if (rows.isEmpty()) {
            out.put("hint", kind == null
                    ? "这个项目还没有资产（资产从剧本的幕里拆解出来）"
                    : "这个项目没有「" + kind + "」类资产；其他类见 byKind");
        }
        return new AssistantToolService.Outcome(true, json(out), null, null);
    }

    /* ==================== 写：剧集字段 ==================== */

    private AssistantToolService.Outcome prepareEpisodeUpdate(JsonNode args, LoginUser user, String convId) {
        String epId = args.path("episodeId").asText("").trim();
        if (epId.isEmpty()) {
            return new AssistantToolService.Outcome(false, err("缺少 episodeId（先调 query_script 拿）"), null, null);
        }
        Episode ep = episodeMapper.selectById(epId);
        if (ep == null) {
            return new AssistantToolService.Outcome(false, err("剧集不存在"), null, null);
        }
        Project p = projectService.requireOwned(ep.getProjectId(), user);

        JsonNode patch = args.path("patch");
        if (!patch.isObject()) {
            return new AssistantToolService.Outcome(false, err("patch 必须是对象"), null, null);
        }
        Map<String, Object> applied = new LinkedHashMap<>();
        List<String> ignored = new ArrayList<>();
        for (var it = patch.fields(); it.hasNext(); ) {
            var e = it.next();
            String k = e.getKey();
            if (!AssistantToolRegistry.EDITABLE_EPISODE_FIELDS.contains(k)) {
                ignored.add(k);
                continue;
            }
            String v = e.getValue() == null || e.getValue().isNull() ? "" : e.getValue().asText("").trim();
            if (v.isEmpty()) {
                continue;
            }
            Integer max = AssistantToolRegistry.MAX_LEN.get(k);
            if (max != null && v.length() > max) {
                v = v.substring(0, max);
            }
            applied.put(k, v);
        }
        if (applied.isEmpty()) {
            return new AssistantToolService.Outcome(false,
                    err("没有可执行的修改（只允许 title/logline/coreConflict/positioning）"), null, null);
        }

        List<Map<String, Object>> changes = new ArrayList<>();
        for (Map.Entry<String, Object> e : applied.entrySet()) {
            String f = e.getKey();
            Object before = switch (f) {
                case "title" -> ep.getTitle();
                case "logline" -> ep.getLogline();
                case "coreConflict" -> ep.getCoreConflict();
                case "positioning" -> ep.getPositioning();
                default -> null;
            };
            Object after = e.getValue();
            if (before != null && String.valueOf(before).equals(String.valueOf(after))) {
                continue;
            }
            Map<String, Object> c = new LinkedHashMap<>();
            c.put("field", f);
            c.put("label", EPISODE_LABEL.getOrDefault(f, f));
            c.put("before", brief(String.valueOf(before == null ? "" : before), 80));
            c.put("after", brief(String.valueOf(after), 80));
            changes.add(c);
        }
        if (changes.isEmpty()) {
            return new AssistantToolService.Outcome(true, "{\"ok\":true,\"note\":\"新旧值相同，不需要改动\"}", null, null);
        }

        Map<String, Object> appliedJson = new LinkedHashMap<>();
        appliedJson.put("episodeId", epId);
        appliedJson.put("projectId", ep.getProjectId());
        appliedJson.put("patch", applied);

        Map<String, Object> diff = new LinkedHashMap<>();
        diff.put("target", "第 " + ep.getEpisodeNo() + " 集 · " + nvl(ep.getTitle()));
        diff.put("projectId", ep.getProjectId());
        diff.put("projectName", p.getName());
        diff.put("changes", changes);

        return pendingRecord(AssistantToolRegistry.T_UPDATE_EPISODE, convId, user, args, appliedJson, diff,
                ignored, "修改剧集字段", "第 " + ep.getEpisodeNo() + " 集 · " + nvl(ep.getTitle()), p.getName(), changes, 0);
    }

    /* ==================== 写：分镜字段 ==================== */

    private AssistantToolService.Outcome prepareShotUpdate(JsonNode args, LoginUser user, String convId) {
        String shotId = args.path("shotId").asText("").trim();
        if (shotId.isEmpty()) {
            return new AssistantToolService.Outcome(false, err("缺少 shotId（先调 query_storyboard 拿）"), null, null);
        }
        Shot shot = shotMapper.selectById(shotId);
        if (shot == null) {
            return new AssistantToolService.Outcome(false, err("分镜不存在"), null, null);
        }
        Project p = projectService.requireOwned(shot.getProjectId(), user);

        PatchResult pr = buildShotPatch(args.path("patch"), shot);
        if (!pr.ok()) {
            return new AssistantToolService.Outcome(false, err(pr.error()), null, null);
        }
        if (pr.changes().isEmpty()) {
            return new AssistantToolService.Outcome(true, "{\"ok\":true,\"note\":\"新旧值相同，不需要改动\"}", null, null);
        }

        Map<String, Object> appliedJson = new LinkedHashMap<>();
        appliedJson.put("shotId", shotId);
        appliedJson.put("projectId", shot.getProjectId());
        appliedJson.put("patch", pr.applied());

        Map<String, Object> diff = new LinkedHashMap<>();
        diff.put("target", "第 " + shot.getShotNo() + " 镜");
        diff.put("projectId", shot.getProjectId());
        diff.put("projectName", p.getName());
        diff.put("changes", pr.changes());

        return pendingRecord(AssistantToolRegistry.T_UPDATE_SHOT, convId, user, args, appliedJson, diff,
                pr.ignored(), "修改分镜", "第 " + shot.getShotNo() + " 镜", p.getName(), pr.changes(), 0);
    }

    private AssistantToolService.Outcome prepareBatchShotUpdate(JsonNode args, LoginUser user, String convId) {
        JsonNode idsNode = args.path("shotIds");
        if (!idsNode.isArray() || idsNode.isEmpty()) {
            return new AssistantToolService.Outcome(false, err("shotIds 必须是非空数组"), null, null);
        }
        List<String> ids = new ArrayList<>();
        for (JsonNode n : idsNode) {
            String v = n.asText("").trim();
            if (!v.isEmpty()) {
                ids.add(v);
            }
        }
        if (ids.isEmpty()) {
            return new AssistantToolService.Outcome(false, err("shotIds 为空"), null, null);
        }
        if (ids.size() > AssistantToolRegistry.BATCH_SHOT_LIMIT) {
            return new AssistantToolService.Outcome(false,
                    err("一次最多改 " + AssistantToolRegistry.BATCH_SHOT_LIMIT + " 条，你给了 " + ids.size()
                            + " 条。请分批，或让用户去分镜页批量操作"), null, null);
        }
        /* 🔴 预先校验全部归属：只要有一条不属于当前用户，整批拒绝（不做「部分成功」，
           否则模型会以为全改了，用户看到的却是改了一半） */
        List<Shot> shots = new ArrayList<>();
        String pid = null;
        for (String id : ids) {
            Shot s = shotMapper.selectById(id);
            if (s == null) {
                return new AssistantToolService.Outcome(false, err("分镜 " + id + " 不存在"), null, null);
            }
            if (pid == null) {
                pid = s.getProjectId();
            } else if (!pid.equals(s.getProjectId())) {
                return new AssistantToolService.Outcome(false, err("这批分镜不属于同一个项目，请分开处理"), null, null);
            }
            shots.add(s);
        }
        Project p = projectService.requireOwned(pid, user);

        List<Map<String, Object>> allChanges = new ArrayList<>();
        Map<String, Object> patchApplied = null;
        List<String> ignored = new ArrayList<>();
        for (Shot s : shots) {
            PatchResult pr = buildShotPatch(args.path("patch"), s);
            if (!pr.ok()) {
                return new AssistantToolService.Outcome(false, err(pr.error()), null, null);
            }
            if (patchApplied == null) {
                patchApplied = pr.applied();
                ignored = pr.ignored();
            }
            for (Map<String, Object> c : pr.changes()) {
                Map<String, Object> one = new LinkedHashMap<>(c);
                one.put("shotNo", s.getShotNo());
                allChanges.add(one);
            }
        }
        if (patchApplied == null || patchApplied.isEmpty() || allChanges.isEmpty()) {
            return new AssistantToolService.Outcome(true, "{\"ok\":true,\"note\":\"新旧值相同，不需要改动\"}", null, null);
        }

        Map<String, Object> appliedJson = new LinkedHashMap<>();
        appliedJson.put("shotIds", ids);
        appliedJson.put("projectId", pid);
        appliedJson.put("patch", patchApplied);

        Map<String, Object> diff = new LinkedHashMap<>();
        diff.put("target", ids.size() + " 个分镜");
        diff.put("projectId", pid);
        diff.put("projectName", p.getName());
        diff.put("changes", allChanges);

        return pendingRecord(AssistantToolRegistry.T_BATCH_UPDATE_SHOTS, convId, user, args, appliedJson, diff,
                ignored, "批量修改分镜", ids.size() + " 个分镜", p.getName(), allChanges, 0);
    }

    /** 分镜补丁的解析 + 校验 + diff（单条与批量共用，保证两边口径完全一致） */
    private PatchResult buildShotPatch(JsonNode patch, Shot shot) {
        if (patch == null || !patch.isObject()) {
            return new PatchResult(false, "patch 必须是对象", null, List.of(), List.of(), List.of());
        }
        Map<String, Object> applied = new LinkedHashMap<>();
        List<String> ignored = new ArrayList<>();
        List<String> rejected = new ArrayList<>();
        for (var it = patch.fields(); it.hasNext(); ) {
            var e = it.next();
            String k = e.getKey();
            if (!AssistantToolRegistry.EDITABLE_SHOT_FIELDS.contains(k)
                    && !AssistantToolRegistry.SHOT_NUMERIC_FIELDS.contains(k)) {
                ignored.add(k);
                continue;
            }
            JsonNode v = e.getValue();
            if (v == null || v.isNull()) {
                continue;
            }
            if (AssistantToolRegistry.SHOT_NUMERIC_FIELDS.contains(k)) {
                double d = v.asDouble(-1);
                if (d < AssistantToolRegistry.SHOT_MIN_SEC || d > AssistantToolRegistry.SHOT_MAX_SEC) {
                    rejected.add(k + " 必须在 " + AssistantToolRegistry.SHOT_MIN_SEC + "-"
                            + AssistantToolRegistry.SHOT_MAX_SEC + " 秒之间，收到 " + v.asText());
                    continue;
                }
                applied.put(k, Math.round(d * 10) / 10.0);
                continue;
            }
            String str = v.asText("").trim();
            if (str.isEmpty()) {
                continue;
            }
            Integer max = AssistantToolRegistry.MAX_LEN.get(k);
            if (max != null && str.length() > max) {
                str = str.substring(0, max);
            }
            applied.put(k, str);
        }
        if (!rejected.isEmpty()) {
            return new PatchResult(false, String.join("；", rejected), null, List.of(), ignored, rejected);
        }
        List<Map<String, Object>> changes = new ArrayList<>();
        for (Map.Entry<String, Object> e : applied.entrySet()) {
            String f = e.getKey();
            Object before = shotField(shot, f);
            Object after = e.getValue();
            if (before != null && String.valueOf(before).equals(String.valueOf(after))) {
                continue;
            }
            Map<String, Object> c = new LinkedHashMap<>();
            c.put("field", f);
            c.put("label", SHOT_LABEL.getOrDefault(f, f));
            c.put("before", brief(String.valueOf(before == null ? "" : before), 80));
            c.put("after", brief(String.valueOf(after), 80));
            changes.add(c);
        }
        return new PatchResult(true, null, applied, changes, ignored, rejected);
    }

    private Object shotField(Shot s, String f) {
        return switch (f) {
            case "title" -> s.getTitle();
            case "visualDescription" -> s.getVisualDescription();
            case "motionDescription" -> s.getMotionDescription();
            case "cameraMovementDescription" -> s.getCameraMovementDescription();
            case "dialogue" -> s.getDialogue();
            case "narration" -> s.getNarration();
            case "subtitleText" -> s.getSubtitleText();
            case "characterAction" -> s.getCharacterAction();
            case "shotSize" -> s.getShotSize();
            case "cameraMovement" -> s.getCameraMovement();
            case "durationSec" -> s.getDurationSec();
            default -> null;
        };
    }

    /* ==================== 写：资产 ==================== */

    private AssistantToolService.Outcome prepareAssetUpdate(JsonNode args, LoginUser user, String convId) {
        String assetId = args.path("assetId").asText("").trim();
        if (assetId.isEmpty()) {
            return new AssistantToolService.Outcome(false, err("缺少 assetId（先调 query_assets 拿）"), null, null);
        }
        Asset a = assetMapper.selectById(assetId);
        if (a == null || !user.id().equals(a.getUserId())) {
            return new AssistantToolService.Outcome(false, err("资产不存在或不属于你"), null, null);
        }
        JsonNode patch = args.path("patch");
        if (!patch.isObject()) {
            return new AssistantToolService.Outcome(false, err("patch 必须是对象"), null, null);
        }
        Map<String, Object> applied = new LinkedHashMap<>();
        List<String> ignored = new ArrayList<>();
        for (var it = patch.fields(); it.hasNext(); ) {
            var e = it.next();
            String k = e.getKey();
            if (!AssistantToolRegistry.EDITABLE_ASSET_FIELDS.contains(k)) {
                ignored.add(k);
                continue;
            }
            String v = e.getValue() == null || e.getValue().isNull() ? "" : e.getValue().asText("").trim();
            if (v.isEmpty()) {
                continue;
            }
            Integer max = AssistantToolRegistry.MAX_LEN.get(k);
            if (max != null && v.length() > max) {
                v = v.substring(0, max);
            }
            applied.put(k, v);
        }
        if (applied.isEmpty()) {
            return new AssistantToolService.Outcome(false,
                    err("没有可执行的修改（只允许 name/nameEn/description）"), null, null);
        }
        List<Map<String, Object>> changes = new ArrayList<>();
        for (Map.Entry<String, Object> e : applied.entrySet()) {
            String f = e.getKey();
            Object before = switch (f) {
                case "name" -> a.getName();
                case "nameEn" -> a.getNameEn();
                case "description" -> a.getDescription();
                default -> null;
            };
            Object after = e.getValue();
            if (before != null && String.valueOf(before).equals(String.valueOf(after))) {
                continue;
            }
            Map<String, Object> c = new LinkedHashMap<>();
            c.put("field", f);
            c.put("label", ASSET_LABEL.getOrDefault(f, f));
            c.put("before", brief(String.valueOf(before == null ? "" : before), 80));
            c.put("after", brief(String.valueOf(after), 80));
            changes.add(c);
        }
        if (changes.isEmpty()) {
            return new AssistantToolService.Outcome(true, "{\"ok\":true,\"note\":\"新旧值相同，不需要改动\"}", null, null);
        }

        Map<String, Object> appliedJson = new LinkedHashMap<>();
        appliedJson.put("assetId", assetId);
        appliedJson.put("projectId", a.getProjectId());
        appliedJson.put("patch", applied);

        Map<String, Object> diff = new LinkedHashMap<>();
        diff.put("target", nvl(a.getName()));
        diff.put("projectId", a.getProjectId());
        diff.put("projectName", "");
        diff.put("changes", changes);

        return pendingRecord(AssistantToolRegistry.T_UPDATE_ASSET, convId, user, args, appliedJson, diff,
                ignored, "修改资产", nvl(a.getName()), "", changes, 0);
    }

    private AssistantToolService.Outcome prepareReviewImage(JsonNode args, LoginUser user, String convId) {
        String assetId = args.path("assetId").asText("").trim();
        String imageId = args.path("imageId").asText("").trim();
        String status = args.path("status").asText("").trim();
        if (assetId.isEmpty() || imageId.isEmpty()) {
            return new AssistantToolService.Outcome(false, err("缺少 assetId 或 imageId"), null, null);
        }
        if (!"approved".equals(status) && !"rejected".equals(status)) {
            return new AssistantToolService.Outcome(false, err("status 只能是 approved 或 rejected"), null, null);
        }
        Asset a = assetMapper.selectById(assetId);
        if (a == null || !user.id().equals(a.getUserId())) {
            return new AssistantToolService.Outcome(false, err("资产不存在或不属于你"), null, null);
        }
        AssetImage img = assetImageMapper.selectById(imageId);
        if (img == null || !assetId.equals(img.getAssetId())) {
            return new AssistantToolService.Outcome(false, err("这张图不属于该资产"), null, null);
        }

        Map<String, Object> appliedJson = new LinkedHashMap<>();
        appliedJson.put("assetId", assetId);
        appliedJson.put("imageId", imageId);
        appliedJson.put("status", status);

        List<Map<String, Object>> changes = new ArrayList<>();
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("field", "reviewStatus");
        c.put("label", "图片审核");
        c.put("before", img.getReviewStatus());
        c.put("after", status);
        changes.add(c);

        Map<String, Object> diff = new LinkedHashMap<>();
        diff.put("target", nvl(a.getName()));
        diff.put("projectId", a.getProjectId());
        diff.put("projectName", "");
        diff.put("changes", changes);

        String title = "approved".equals(status) ? "批准这张图（将成为封面）" : "拒绝这张图";
        return pendingRecord(AssistantToolRegistry.T_REVIEW_ASSET_IMAGE, convId, user, args, appliedJson, diff,
                List.of(), title, nvl(a.getName()), "", changes, 0);
    }

    /* ==================== 写：烧积分 ==================== */

    private AssistantToolService.Outcome prepareRewrite(JsonNode args, LoginUser user, String convId) {
        String epId = args.path("episodeId").asText("").trim();
        String pid = args.path("projectId").asText("").trim();
        if (epId.isEmpty() || pid.isEmpty()) {
            return new AssistantToolService.Outcome(false, err("rewrite_episode 需要 episodeId 和 projectId"), null, null);
        }
        Episode ep = episodeMapper.selectById(epId);
        if (ep == null || !pid.equals(ep.getProjectId())) {
            return new AssistantToolService.Outcome(false, err("剧集不存在或不属于该项目"), null, null);
        }
        Project p = projectService.requireOwned(pid, user);

        int cost = scriptGenService.rewriteEstimateCredits();
        Integer balance = balanceOf(user.id());
        if (balance == null || balance < cost) {
            return new AssistantToolService.Outcome(false,
                    err("积分不足：需要 " + cost + "，当前 " + nvlInt(balance) + "。请先充值或改用不花钱的 update_episode_fields"),
                    null, null);
        }

        Map<String, Object> appliedJson = new LinkedHashMap<>();
        appliedJson.put("episodeId", epId);
        appliedJson.put("projectId", pid);
        appliedJson.put("credits", cost);

        List<Map<String, Object>> changes = new ArrayList<>();
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("field", "content");
        c.put("label", "本集正文（幕与分镜会被重写）");
        c.put("before", "现有 " + sceneMapper.selectCount(new LambdaQueryWrapper<Scene>()
                .eq(Scene::getEpisodeId, epId)) + " 幕");
        c.put("after", "由模型重新生成");
        changes.add(c);

        Map<String, Object> diff = new LinkedHashMap<>();
        diff.put("target", "第 " + ep.getEpisodeNo() + " 集 · " + nvl(ep.getTitle()));
        diff.put("projectId", pid);
        diff.put("projectName", p.getName());
        diff.put("changes", changes);

        return pendingRecord(AssistantToolRegistry.T_REWRITE_EPISODE, convId, user, args, appliedJson, diff,
                List.of(), "改写第 " + ep.getEpisodeNo() + " 集（会覆盖原内容）",
                "第 " + ep.getEpisodeNo() + " 集 · " + nvl(ep.getTitle()), p.getName(), changes, cost);
    }

    private AssistantToolService.Outcome prepareRegenerateShot(JsonNode args, LoginUser user, String convId) {
        String shotId = args.path("shotId").asText("").trim();
        if (shotId.isEmpty()) {
            return new AssistantToolService.Outcome(false, err("缺少 shotId"), null, null);
        }
        Shot shot = shotMapper.selectById(shotId);
        if (shot == null) {
            return new AssistantToolService.Outcome(false, err("分镜不存在"), null, null);
        }
        Project p = projectService.requireOwned(shot.getProjectId(), user);
        String aspect = blankOrDefault(p.getAspectRatio(), "9:16");
        String res = blankOrDefault(p.getVideoResolution(), "720P");
        int cost = shotGenService.regenerateEstimateCredits(aspect, res);
        Integer balance = balanceOf(user.id());
        if (balance == null || balance < cost) {
            return new AssistantToolService.Outcome(false,
                    err("积分不足：需要 " + cost + "，当前 " + nvlInt(balance)), null, null);
        }

        Map<String, Object> appliedJson = new LinkedHashMap<>();
        appliedJson.put("shotId", shotId);
        appliedJson.put("projectId", shot.getProjectId());
        appliedJson.put("credits", cost);

        List<Map<String, Object>> changes = new ArrayList<>();
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("field", "shot");
        c.put("label", "重生成第 " + shot.getShotNo() + " 镜（画面与台词会被覆盖）");
        c.put("before", brief(shot.getVisualDescription(), 60));
        c.put("after", "由模型重新生成");
        changes.add(c);

        Map<String, Object> diff = new LinkedHashMap<>();
        diff.put("target", "第 " + shot.getShotNo() + " 镜");
        diff.put("projectId", shot.getProjectId());
        diff.put("projectName", p.getName());
        diff.put("changes", changes);

        return pendingRecord(AssistantToolRegistry.T_REGENERATE_SHOT, convId, user, args, appliedJson, diff,
                List.of(), "重生成第 " + shot.getShotNo() + " 镜",
                "第 " + shot.getShotNo() + " 镜", p.getName(), changes, cost);
    }

    private AssistantToolService.Outcome prepareVideo(JsonNode args, LoginUser user, String convId) {
        String shotId = args.path("shotId").asText("").trim();
        if (shotId.isEmpty()) {
            return new AssistantToolService.Outcome(false, err("缺少 shotId"), null, null);
        }
        Shot shot = shotMapper.selectById(shotId);
        if (shot == null) {
            return new AssistantToolService.Outcome(false, err("分镜不存在"), null, null);
        }
        Project p = projectService.requireOwned(shot.getProjectId(), user);
        String aspect = blankOrDefault(p.getAspectRatio(), "9:16");
        String res = blankOrDefault(p.getVideoResolution(), "720P");
        int cost = shotGenService.videoEstimateCredits(aspect, res);
        Integer balance = balanceOf(user.id());
        if (balance == null || balance < cost) {
            return new AssistantToolService.Outcome(false,
                    err("积分不足：生成 1 条视频需要 " + cost + "，当前 " + nvlInt(balance)), null, null);
        }

        Map<String, Object> appliedJson = new LinkedHashMap<>();
        appliedJson.put("shotId", shotId);
        appliedJson.put("projectId", shot.getProjectId());
        appliedJson.put("aspectRatio", aspect);
        appliedJson.put("resolution", res);
        appliedJson.put("credits", cost);

        List<Map<String, Object>> changes = new ArrayList<>();
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("field", "video");
        c.put("label", "生成第 " + shot.getShotNo() + " 镜的视频（" + aspect + " · " + res + "）");
        c.put("before", shot.getVideoUrl() == null || shot.getVideoUrl().isBlank() ? "还没有视频" : "已有视频（会被替换）");
        c.put("after", "后台生成，去分镜页看进度");
        changes.add(c);

        Map<String, Object> diff = new LinkedHashMap<>();
        diff.put("target", "第 " + shot.getShotNo() + " 镜");
        diff.put("projectId", shot.getProjectId());
        diff.put("projectName", p.getName());
        diff.put("changes", changes);

        return pendingRecord(AssistantToolRegistry.T_GENERATE_SHOT_VIDEO, convId, user, args, appliedJson, diff,
                List.of(), "生成第 " + shot.getShotNo() + " 镜的视频",
                "第 " + shot.getShotNo() + " 镜", p.getName(), changes, cost);
    }

    private AssistantToolService.Outcome prepareRegenerateAsset(JsonNode args, LoginUser user, String convId) {
        String assetId = args.path("assetId").asText("").trim();
        String modelCode = args.path("modelCode").asText("").trim();
        if (assetId.isEmpty()) {
            return new AssistantToolService.Outcome(false, err("缺少 assetId"), null, null);
        }
        Asset a = assetMapper.selectById(assetId);
        if (a == null || !user.id().equals(a.getUserId())) {
            return new AssistantToolService.Outcome(false, err("资产不存在或不属于你"), null, null);
        }
        int cost = assetGenService.imageCreditCost();
        Integer balance = balanceOf(user.id());
        if (balance == null || balance < cost) {
            return new AssistantToolService.Outcome(false,
                    err("积分不足：生成 1 张资产图需要 " + cost + "，当前 " + nvlInt(balance)), null, null);
        }

        Map<String, Object> appliedJson = new LinkedHashMap<>();
        appliedJson.put("assetId", assetId);
        appliedJson.put("projectId", a.getProjectId());
        appliedJson.put("modelCode", modelCode.isEmpty() ? null : modelCode);
        appliedJson.put("credits", cost);

        List<Map<String, Object>> changes = new ArrayList<>();
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("field", "image");
        c.put("label", "重新生成「" + nvl(a.getName()) + "」的图");
        c.put("before", a.getImageUrl() == null || a.getImageUrl().isBlank() ? "还没有图" : "已有封面图");
        c.put("after", "新图进入候选，需要你审核后才成为封面");
        changes.add(c);

        Map<String, Object> diff = new LinkedHashMap<>();
        diff.put("target", nvl(a.getName()));
        diff.put("projectId", a.getProjectId());
        diff.put("projectName", "");
        diff.put("changes", changes);

        return pendingRecord(AssistantToolRegistry.T_REGENERATE_ASSET, convId, user, args, appliedJson, diff,
                List.of(), "重新生成资产图", nvl(a.getName()), "", changes, cost);
    }

    /* ==================== 确认后真正执行 ==================== */

    public Map<String, Object> confirm(AssistantToolCall row, LoginUser user) {
        JsonNode applied = readJson(row.getAppliedJson());
        return switch (row.getToolName()) {
            case AssistantToolRegistry.T_UPDATE_EPISODE -> doEpisodeUpdate(applied, user, row);
            case AssistantToolRegistry.T_UPDATE_SHOT -> doShotUpdate(applied, user, row);
            case AssistantToolRegistry.T_BATCH_UPDATE_SHOTS -> doBatchShotUpdate(applied, user, row);
            case AssistantToolRegistry.T_UPDATE_ASSET -> doAssetUpdate(applied, user, row);
            case AssistantToolRegistry.T_REVIEW_ASSET_IMAGE -> doReviewImage(applied, user, row);
            case AssistantToolRegistry.T_REWRITE_EPISODE -> doRewrite(applied, user, row);
            case AssistantToolRegistry.T_REGENERATE_SHOT -> doRegenerateShot(applied, user, row);
            case AssistantToolRegistry.T_GENERATE_SHOT_VIDEO -> doVideo(applied, user, row);
            case AssistantToolRegistry.T_REGENERATE_ASSET -> doRegenerateAsset(applied, user, row);
            /* [v252] 新建 */
            case AssistantToolRegistry.T_CREATE_PROJECT -> doCreateProject(applied, user, row);
            case AssistantToolRegistry.T_CREATE_ASSET -> doCreateAsset(applied, user, row);
            default -> throw ApiException.badRequest("未知操作：" + row.getToolName());
        };
    }

    private Map<String, Object> doEpisodeUpdate(JsonNode applied, LoginUser user, AssistantToolCall row) {
        String epId = applied.path("episodeId").asText("");
        Episode ep = episodeMapper.selectById(epId);
        if (ep == null) {
            throw ApiException.notFound("剧集不存在");
        }
        projectService.requireOwned(ep.getProjectId(), user);
        JsonNode patch = applied.path("patch");
        if (patch.has("title")) {
            ep.setTitle(patch.get("title").asText(""));
        }
        if (patch.has("logline")) {
            ep.setLogline(patch.get("logline").asText(""));
        }
        if (patch.has("coreConflict")) {
            ep.setCoreConflict(patch.get("coreConflict").asText(""));
        }
        if (patch.has("positioning")) {
            ep.setPositioning(patch.get("positioning").asText(""));
        }
        ep.setUpdatedAt(new Date());
        episodeMapper.updateById(ep);
        return done(row, Map.of("ok", true, "episodeId", epId, "episodeNo", nvlInt(ep.getEpisodeNo())));
    }

    private Map<String, Object> doShotUpdate(JsonNode applied, LoginUser user, AssistantToolCall row) {
        String shotId = applied.path("shotId").asText("");
        JsonNode body = toShotBody(applied.path("patch"));
        Dtos.ShotResp resp = shotService.update(shotId, user, body);
        return done(row, Map.of("ok", true, "shotId", shotId, "shot", resp.shot()));
    }

    private Map<String, Object> doBatchShotUpdate(JsonNode applied, LoginUser user, AssistantToolCall row) {
        JsonNode patch = applied.path("patch");
        JsonNode idsNode = applied.path("shotIds");
        List<String> okIds = new ArrayList<>();
        List<String> failed = new ArrayList<>();
        for (JsonNode n : idsNode) {
            String id = n.asText("");
            try {
                JsonNode body = toShotBody(patch);
                shotService.update(id, user, body);
                okIds.add(id);
            } catch (Exception e) {
                /* 单条失败不中断整批：回执里如实列出，用户能知道哪几条没改成 */
                failed.add(id + "：" + e.getMessage());
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", failed.isEmpty());
        out.put("updated", okIds.size());
        out.put("updatedIds", okIds);
        if (!failed.isEmpty()) {
            out.put("failed", failed);
        }
        return done(row, out);
    }

    private Map<String, Object> doAssetUpdate(JsonNode applied, LoginUser user, AssistantToolCall row) {
        String assetId = applied.path("assetId").asText("");
        JsonNode patch = applied.path("patch");
        Dtos.AssetPatchReq req = new Dtos.AssetPatchReq(
                str(patch, "name"),
                str(patch, "nameEn"),
                str(patch, "description"),
                null,   // 🔴 kind 禁止
                null,   // 🔴 imageUrl 禁止（封面只能通过审核产生）
                null,   // 🔴 tags 禁止
                null,   // 🔴 roleId 禁止
                null,   // 🔴 ageCode 禁止
                null,   // 🔴 ageName 禁止
                null,   // 🔴 projectId 禁止（归属不能由 AI 改）
                null,   // 🔴 refImages 禁止
                null,   // 🔴 voiceUrl 禁止
                null,   // 🔴 voiceEnabled 禁止
                null);  // 🔴 voiceDesc 禁止
        Dtos.AssetDto dto = assetService.update(user, assetId, req);
        return done(row, Map.of("ok", true, "assetId", assetId, "asset", dto));
    }

    private Map<String, Object> doReviewImage(JsonNode applied, LoginUser user, AssistantToolCall row) {
        String assetId = applied.path("assetId").asText("");
        String imageId = applied.path("imageId").asText("");
        String status = applied.path("status").asText("");
        /* 🔴 必须走 AssetService：它内部会重置其余图候选、封面向上/向下传播、镜像火山人像库。
           自己 UPDATE 一行会把这些全漏掉，而且不报错，等下游生成视频才炸。 */
        Dtos.AssetImageDto dto = assetService.reviewImage(user, assetId, imageId, status);
        return done(row, Map.of("ok", true, "assetId", assetId, "imageId", imageId,
                "status", status, "image", dto));
    }

    private Map<String, Object> doRewrite(JsonNode applied, LoginUser user, AssistantToolCall row) {
        String pid = applied.path("projectId").asText("");
        String epId = applied.path("episodeId").asText("");
        Dtos.ScriptRewriteResp resp = scriptGenService.rewriteEpisode(
                user, new Dtos.ScriptRewriteReq(pid, epId, null));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", resp.success());
        out.put("episodeId", epId);
        out.put("sceneCount", resp.sceneCount());
        out.put("credits", resp.credits());
        out.put("balance", resp.balance());
        if (resp.warning() != null) {
            out.put("warning", resp.warning());
        }
        return done(row, out);
    }

    private Map<String, Object> doRegenerateShot(JsonNode applied, LoginUser user, AssistantToolCall row) {
        String shotId = applied.path("shotId").asText("");
        Dtos.ShotRegenResp resp = shotGenService.regenerate(user, shotId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("shotId", shotId);
        out.put("credits", resp.credits());
        out.put("balance", resp.balance());
        out.put("shot", resp.shot());
        return done(row, out);
    }

    private Map<String, Object> doVideo(JsonNode applied, LoginUser user, AssistantToolCall row) {
        String shotId = applied.path("shotId").asText("");
        String aspect = applied.path("aspectRatio").asText("9:16");
        String res = applied.path("resolution").asText("720P");
        Dtos.ShotVideoGenReq req = new Dtos.ShotVideoGenReq(
                aspect, res, null, null, null, null, null, null, null, null);
        Dtos.ShotVideoSubmitResp resp = shotGenService.generateVideo(user, shotId, req);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", resp.ok() || Boolean.TRUE.equals(resp.success()));
        out.put("shotId", shotId);
        out.put("taskId", resp.taskId());
        out.put("status", resp.status());
        out.put("credits", resp.credits());
        out.put("balance", resp.balance());
        out.put("note", "视频是后台任务，请提醒用户去分镜页看进度");
        if (resp.warning() != null) {
            out.put("warning", resp.warning());
        }
        return done(row, out);
    }

    private Map<String, Object> doRegenerateAsset(JsonNode applied, LoginUser user, AssistantToolCall row) {
        String assetId = applied.path("assetId").asText("");
        JsonNode mc = applied.path("modelCode");
        String modelCode = mc.isNull() || mc.isMissingNode() ? null : mc.asText("");
        Dtos.AssetRegenResp resp = assetService.regenerate(user, assetId, modelCode, null, null, null, null);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("assetId", assetId);
        /* [v249b] AssetRegenResp 不带金额（只有 asset/simulated/warning）。
           credits 取确认时落库的那笔报价（就是本工具实际预扣的数），
           balance 扣完回读 —— 与其它工具的「余额」口径一致。 */
        out.put("credits", applied.path("credits").asInt(0));
        out.put("balance", balanceOf(user.id()));
        out.put("note", "新图在候选里，需要用户在资产页审核后才成为封面");
        return done(row, out);
    }

    /* ==================== 公共小工具 ==================== */

    private static final Map<String, String> EPISODE_LABEL = Map.of(
            "title", "本集标题", "logline", "本集梗概",
            "coreConflict", "核心冲突", "positioning", "本集定位");

    private static final Map<String, String> SHOT_LABEL = Map.ofEntries(
            Map.entry("title", "分镜标题"),
            Map.entry("visualDescription", "画面描述"),
            Map.entry("motionDescription", "动作描述"),
            Map.entry("cameraMovementDescription", "运镜描述"),
            Map.entry("dialogue", "台词"),
            Map.entry("narration", "旁白"),
            Map.entry("subtitleText", "字幕"),
            Map.entry("characterAction", "角色动作"),
            Map.entry("shotSize", "景别"),
            Map.entry("cameraMovement", "运镜"),
            Map.entry("durationSec", "时长（秒）"));

    private static final Map<String, String> ASSET_LABEL = Map.of(
            "name", "资产名", "nameEn", "英文名", "description", "描述");

    private record PatchResult(boolean ok, String error, Map<String, Object> applied,
                               List<Map<String, Object>> changes,
                               List<String> ignored, List<String> rejected) {
    }

    /** 统一落 pending + 构造确认卡（写操作只有这一条路，避免各处口径不一致） */
    /* [v253] 包内可见：新增的缺口工具复用同一套 pending/确认卡口径 */
    AssistantToolService.Outcome pendingRecord(String tool, String convId, LoginUser user,
                                                       JsonNode args, Map<String, Object> appliedJson,
                                                       Map<String, Object> diff, List<String> ignored,
                                                       String title, String target, String projectName,
                                                       List<Map<String, Object>> changes, int credits) {
        AssistantToolCall row = new AssistantToolCall();
        row.setId(Secure.uuid());
        row.setConversationId(convId);
        row.setUserId(user.id());
        row.setToolName(tool);
        row.setArgsJson(args.toString());
        row.setAppliedJson(json(appliedJson));
        row.setIgnoredKeys(String.join(",", ignored));
        row.setDiffJson(json(diff));
        row.setStatus("pending");
        row.setChargeCredits(credits);
        row.setCreatedAt(new Date());
        toolCallMapper.insert(row);

        Map<String, Object> confirm = new LinkedHashMap<>();
        confirm.put("toolCallId", row.getId());
        /* [v255] 带上工具名：前端「新建项目」确认后要接着导入用户拖入的剧本，
           只能靠机器可读的 toolName 判断，title 是给人看的文案不能当判据。 */
        confirm.put("toolName", tool);
        confirm.put("kind", credits > 0 ? "credits" : "fields");
        confirm.put("title", title);
        confirm.put("target", target);
        confirm.put("projectId", appliedJson.get("projectId"));
        confirm.put("projectName", projectName);
        confirm.put("changes", changes);
        confirm.put("ignoredFields", ignored);
        if (credits > 0) {
            Integer balance = balanceOf(user.id());
            confirm.put("credits", credits);
            confirm.put("balance", balance);
            confirm.put("balanceAfter", balance == null ? null : Math.max(0, balance - credits));
        }

        Map<String, Object> forModel = new LinkedHashMap<>();
        forModel.put("ok", true);
        forModel.put("status", "awaiting_user_confirmation");
        forModel.put("what", title);
        if (credits > 0) {
            forModel.put("credits", credits);
            forModel.put("note", "这是要花 " + credits + " 积分的操作，已提交待确认。"
                    + "回复里必须说明消耗多少积分，并让用户点确认卡；绝不能说已经执行完了。");
        } else {
            forModel.put("note", "改动已提交待用户确认，确认后才会真正写入。不要声称已经改好了。");
        }
        forModel.put("changes", changes);
        if (!ignored.isEmpty()) {
            forModel.put("ignoredFields", ignored);
        }
        return new AssistantToolService.Outcome(true, json(forModel), confirm, row.getId());
    }

    /** 把补丁转成 ShotService.update 需要的 JsonNode（只含白名单字段，双保险） */
    private JsonNode toShotBody(JsonNode patch) {
        ObjectNode body = om.createObjectNode();
        if (patch == null || !patch.isObject()) {
            return body;
        }
        for (var it = patch.fields(); it.hasNext(); ) {
            var e = it.next();
            String k = e.getKey();
            if (!AssistantToolRegistry.EDITABLE_SHOT_FIELDS.contains(k)
                    && !AssistantToolRegistry.SHOT_NUMERIC_FIELDS.contains(k)) {
                continue; // 🔴 第二道白名单
            }
            JsonNode v = e.getValue();
            if (v == null || v.isNull()) {
                continue;
            }
            if (AssistantToolRegistry.SHOT_NUMERIC_FIELDS.contains(k)) {
                body.put(k, v.asDouble());
            } else {
                body.put(k, v.asText());
            }
        }
        return body;
    }

    Map<String, Object> done(AssistantToolCall row, Map<String, Object> result) {
        row.setStatus("executed");
        row.setResultJson(json(result));
        row.setFinishedAt(new Date());
        toolCallMapper.updateById(row);
        Map<String, Object> out = new LinkedHashMap<>(result);
        out.putIfAbsent("diff", null);
        return out;
    }

    /* ==================== 写：新建项目 / 新建资产（v252） ==================== */

    /**
     * 新建项目。零成本，但仍走确认卡：建项目会给列表加一条，误建也要能拦住。
     * 🔴 名称/简介/背景只能用用户给的内容 —— 用户没说就留空（schema 里也写了这句），
     * 助手自己编一个「霸总的替身新娘」比建不出来更糟。
     */
    private AssistantToolService.Outcome prepareCreateProject(JsonNode args, LoginUser user, String convId) {
        String name = cut(args.path("name").asText("").trim(), 120);
        if (name.isEmpty()) {
            return new AssistantToolService.Outcome(false, err("缺少项目名称 name"), null, null);
        }
        String type = blankOrDefault(args.path("type").asText("").trim(), "短剧");
        int eps = args.path("totalEpisodes").asInt(1);
        eps = Math.min(Math.max(eps, 1), 10);   // 与 ProjectService.clampEpisodes 的 CRUD 上限一致
        String aspect = blankOrDefault(args.path("aspectRatio").asText("").trim(), "9:16");
        String res = blankOrDefault(args.path("videoResolution").asText("").trim(), "720P");
        String logline = cut(args.path("logline").asText("").trim(), 500);
        String background = cut(args.path("background").asText("").trim(), 2000);
        Boolean needScript = args.hasNonNull("needScript") ? args.get("needScript").asBoolean() : null;

        Map<String, Object> applied = new LinkedHashMap<>();
        applied.put("name", name);
        applied.put("type", type);
        applied.put("totalEpisodes", eps);
        applied.put("aspectRatio", aspect);
        applied.put("videoResolution", res);
        if (!logline.isEmpty()) {
            applied.put("logline", logline);
        }
        if (!background.isEmpty()) {
            applied.put("background", background);
        }
        if (needScript != null) {
            applied.put("needScript", needScript);
        }

        List<Map<String, Object>> changes = new ArrayList<>();
        changes.add(change("name", "项目名称", "（新项目）", name));
        changes.add(change("type", "类型", "（新项目）", type));
        changes.add(change("totalEpisodes", "计划集数", "（新项目）", String.valueOf(eps) + " 集"));
        changes.add(change("aspectRatio", "画面比例", "（新项目）", aspect));
        changes.add(change("videoResolution", "分辨率", "（新项目）", res));
        if (!logline.isEmpty()) {
            changes.add(change("logline", "一句话简介", "空", brief(logline, 80)));
        }
        if (!background.isEmpty()) {
            changes.add(change("background", "项目背景", "空", brief(background, 80)));
        }

        Map<String, Object> diff = new LinkedHashMap<>();
        diff.put("target", "新项目 · " + name);
        diff.put("projectName", name);
        diff.put("changes", changes);

        return pendingRecord(AssistantToolRegistry.T_CREATE_PROJECT, convId, user, args, applied, diff,
                List.of(), "新建项目", "新项目 · " + name, name, changes, 0);
    }

    /**
     * 新建资产。默认只建空壳（不传 model → AssetService.create 不会调图像生成 → 零积分）；
     * withImage=true 时才挑默认图像模型并标价。
     */
    private AssistantToolService.Outcome prepareCreateAsset(JsonNode args, LoginUser user,
                                                            String convId, String ctx) {
        String name = cut(args.path("name").asText("").trim(), 120);
        if (name.isEmpty()) {
            return new AssistantToolService.Outcome(false, err("缺少资产名称 name"), null, null);
        }
        String kind = AssistantToolRegistry.normalizeAssetKind(args.path("kind").asText(""));
        /* 🔴 [v307 自检] 缺 kind 必须报错，**绝不能**默认成「道具」。
           实测踩坑：schema 里 kind 是 required，但这里以前 `kind == null → "道具"`，
           于是模型少传一个键就静默建出一个「道具」—— 用户要的是「给角色苏薇建人物资产」，
           结果库里多一条叫「苏薇」的道具，体检照样报「角色不存在」，白建一顿还污染资产库。
           schema 说必填就必须真的必填，否则「必填」只是给模型看的装饰。 */
        if (kind == null) {
            return new AssistantToolService.Outcome(false,
                    err("缺少资产分类 kind（只能取 人物 / 场地 / 道具）"), null, null);
        }
        if (kind.isEmpty()) {
            return new AssistantToolService.Outcome(false,
                    err("kind 只能取 人物 / 场地 / 道具"), null, null);
        }
        String description = cut(args.path("description").asText("").trim(), 2000);
        String nameEn = cut(args.path("nameEn").asText("").trim(), 120);

        /* 归属：显式传了 projectId 就用它（空串=不归属，做成全局素材）；
           没传则回退到当前打开的项目 */
        String pid;
        if (args.has("projectId")) {
            pid = args.path("projectId").asText("").trim();
        } else {
            pid = ctx == null ? "" : ctx.trim();
        }
        if (!pid.isEmpty()) {
            projectService.requireOwned(pid, user);
        }

        boolean withImage = args.path("withImage").asBoolean(false);
        int cost = 0;
        String modelCode = null;
        if (withImage) {
            modelCode = defaultImageModelCode();
            if (modelCode == null) {
                return new AssistantToolService.Outcome(false,
                        err("当前没有可用的图像模型，出不了图；可以先只建资产（withImage=false）"), null, null);
            }
            cost = assetGenService.imageCreditCost();
            Integer bal = balanceOf(user.id());
            if (bal != null && bal < cost) {
                return new AssistantToolService.Outcome(false,
                        err("积分不足：出图需要 " + cost + "，当前 " + bal), null, null);
            }
        }

        Map<String, Object> applied = new LinkedHashMap<>();
        applied.put("name", name);
        applied.put("kind", kind);
        applied.put("projectId", pid);
        if (!description.isEmpty()) {
            applied.put("description", description);
        }
        if (!nameEn.isEmpty()) {
            applied.put("nameEn", nameEn);
        }
        if (modelCode != null) {
            applied.put("model", modelCode);
            applied.put("credits", cost);
        }

        List<Map<String, Object>> changes = new ArrayList<>();
        changes.add(change("name", "资产名称", "（新建）", name));
        changes.add(change("kind", "分类", "（新建）", kind));
        changes.add(change("projectId", "归属", "（新建）", pid.isEmpty() ? "不归属项目（全局素材）" : pid));
        if (!description.isEmpty()) {
            changes.add(change("description", "外观描述", "空", brief(description, 80)));
        }
        if (modelCode != null) {
            changes.add(change("image", "出图", "无", "生成 1 张（" + modelCode + "）"));
        }

        Map<String, Object> diff = new LinkedHashMap<>();
        diff.put("target", kind + " · " + name);
        diff.put("projectId", pid);
        diff.put("projectName", pid.isEmpty() ? "全局素材" : "");
        diff.put("changes", changes);

        String title = cost > 0 ? "新建" + kind + "并出图" : "新建" + kind + "（不含图）";
        return pendingRecord(AssistantToolRegistry.T_CREATE_ASSET, convId, user, args, applied, diff,
                List.of(), title, kind + " · " + name, pid.isEmpty() ? "全局素材" : "", changes, cost);
    }

    private Map<String, Object> doCreateProject(JsonNode applied, LoginUser user, AssistantToolCall row) {
        Dtos.ProjectResp resp = projectService.create(user, new Dtos.ProjectCreateReq(
                applied.path("name").asText(""),
                str(applied, "type"),
                applied.path("totalEpisodes").asInt(1),
                str(applied, "aspectRatio"),
                str(applied, "videoResolution"),
                str(applied, "logline"),
                str(applied, "background"),
                applied.hasNonNull("needScript") ? applied.get("needScript").asBoolean() : null));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("projectId", resp.project().id());
        out.put("name", resp.project().name());
        out.put("note", "项目已创建。下一步可以写剧本（需在剧本页生成），或让我帮你加资产");
        return done(row, out);
    }

    private Map<String, Object> doCreateAsset(JsonNode applied, LoginUser user, AssistantToolCall row) {
        String pid = applied.path("projectId").asText("");
        String modelCode = str(applied, "model");
        /* 🔴 必须走 AssetService.create：它统一处理 review_status=draft、visibility、
           有图时写 asset_images 历史、出图走 assetGenService 的预扣/退款链路。
           自己 insert 一行会漏掉这些，而且不报错。 */
        Dtos.AssetCreateResp resp = assetService.create(user, new Dtos.AssetCreateReq(
                applied.path("kind").asText("道具"),
                applied.path("name").asText(""),
                str(applied, "nameEn"),
                str(applied, "description"),
                null,             // 🔴 imageUrl 禁止（封面只能由出图/上传产生）
                null,             // 🔴 tags 禁止
                "private",        // 🔴 公开要走审核，助手不代劳
                pid.isEmpty() ? null : pid,
                modelCode,
                null, null, null)); // 🔴 roleId/ageCode/ageName 禁止（资产树结构不由 AI 造）

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("assetId", resp.asset() == null ? null : resp.asset().id());
        out.put("name", applied.path("name").asText(""));
        out.put("kind", applied.path("kind").asText(""));
        out.put("generated", resp.generated());
        if (modelCode != null) {
            out.put("credits", applied.path("credits").asInt(0));
            out.put("balance", balanceOf(user.id()));
        }
        out.put("note", resp.generated()
                ? "资产已创建并生成了 1 张图（草稿态，去资产页可审核）"
                : "资产已创建（暂无图，可以让我用 regenerate_asset 出图，按张扣积分）");
        if (resp.warning() != null && !resp.warning().isBlank()) {
            out.put("warning", resp.warning());
        }
        return done(row, out);
    }

    /** 挑默认图像模型：显式按 is_default 降序 + code 升序，不靠 SQL 返回顺序 */
    private String defaultImageModelCode() {
        ModelCatalog m = catalogMapper.selectOne(new LambdaQueryWrapper<ModelCatalog>()
                .eq(ModelCatalog::getModelType, "image")
                .eq(ModelCatalog::getStatus, "enabled")
                .orderByDesc(ModelCatalog::getIsDefault)
                .orderByAsc(ModelCatalog::getModelCode)
                .last("limit 1"));
        return m == null ? null : m.getModelCode();
    }

    static Map<String, Object> change(String field, String label, String before, String after) {
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("field", field);
        c.put("label", label);
        c.put("before", before);
        c.put("after", after);
        return c;
    }

    static String cut(String s, int max) {
        if (s == null) {
            return "";
        }
        String t = s.trim();
        return t.length() <= max ? t : t.substring(0, max);
    }

    Integer balanceOf(String userId) {
        User u = userMapper.selectById(userId);
        return u == null ? null : u.getCredits();
    }

    String pickProjectId(JsonNode args, String ctx) {
        String pid = args.path("projectId").asText("").trim();
        if (!pid.isEmpty()) {
            return pid;
        }
        if (ctx != null && !ctx.isBlank()) {
            return ctx;
        }
        throw ApiException.badRequest("缺少 projectId（请先调用 query_projects 拿到项目 ID）");
    }

    static String blankOrDefault(String v, String dft) {
        return v == null || v.isBlank() ? dft : v.trim();
    }

    static String nvl(String s) {
        return s == null ? "" : s;
    }

    static String nvlInt(Integer n) {
        return n == null ? "0" : String.valueOf(n);
    }

    static String brief(String s, int max) {
        if (s == null) {
            return "";
        }
        String one = s.replaceAll("\\s+", " ").trim();
        return one.length() <= max ? one : one.substring(0, max) + "…";
    }

    String str(JsonNode n, String key) {
        if (n == null || !n.has(key) || n.get(key).isNull()) {
            return null;
        }
        String s = n.get(key).asText("");
        return s.isBlank() ? null : s;
    }

    JsonNode readJson(String s) {
        try {
            return s == null || s.isBlank() ? om.createObjectNode() : om.readTree(s);
        } catch (Exception e) {
            return om.createObjectNode();
        }
    }

    String json(Object o) {
        try {
            return om.writeValueAsString(o);
        } catch (Exception e) {
            return "{}";
        }
    }

    String err(String msg) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("error", msg);
        return json(m);
    }
}
