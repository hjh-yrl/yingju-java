package com.yingju.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.yingju.common.ApiException;
import com.yingju.dto.Dtos;
import com.yingju.entity.ContentVersion;
import com.yingju.entity.Episode;
import com.yingju.entity.Scene;
import com.yingju.entity.Script;
import com.yingju.entity.Shot;
import com.yingju.entity.ShotLens;
import com.yingju.mapper.ContentVersionMapper;
import com.yingju.mapper.EpisodeMapper;
import com.yingju.mapper.SceneMapper;
import com.yingju.mapper.ScriptMapper;
import com.yingju.mapper.ShotLensMapper;
import com.yingju.mapper.ShotMapper;
import com.yingju.security.LoginUser;
import com.yingju.security.ProjectPerm;
import com.yingju.util.Secure;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * [v274] 剧本 / 分镜 的版本快照与回滚。
 *
 * <p>快照存**真实正文**：剧本 = episodes + scenes（对白在 scenes.dialogues 里），
 * 分镜 = shots + shot_lenses。`scripts.content` 只是目录摘要，不能当快照用。
 *
 * <p>回滚的两条硬规则：
 * <ol>
 *   <li><b>回滚前先给当前状态存一条</b>（source=rollback）—— 否则用户一回滚，
 *       当前未存的改动就永久没了，而「回滚」本该是可逆操作。</li>
 *   <li><b>尽量复用原 id</b>：幕按 (集号, 幕号) 匹配、分镜按 id 恢复。
 *       若改成「全删再重建」，所有 shots.scene_id / render_timelines 的引用会集体悬空。</li>
 * </ol>
 */
@Service
public class ContentVersionService {

    private static final Logger log = LoggerFactory.getLogger(ContentVersionService.class);

    public static final String KIND_SCRIPT = "script";
    public static final String KIND_STORYBOARD = "storyboard";

    /** 每个项目每类内容最多保留的自动版本数（手动存档不受限） */
    private static final int MAX_AUTO_VERSIONS = 30;

    private final ContentVersionMapper versionMapper;
    private final ProjectService projectService;
    private final EpisodeMapper episodeMapper;
    private final SceneMapper sceneMapper;
    private final ScriptMapper scriptMapper;
    private final ShotMapper shotMapper;
    private final ShotLensMapper shotLensMapper;
    private final ObjectMapper om;

    public ContentVersionService(ContentVersionMapper versionMapper, ProjectService projectService,
                                 EpisodeMapper episodeMapper, SceneMapper sceneMapper, ScriptMapper scriptMapper,
                                 ShotMapper shotMapper, ShotLensMapper shotLensMapper, ObjectMapper om) {
        this.versionMapper = versionMapper;
        this.projectService = projectService;
        this.episodeMapper = episodeMapper;
        this.sceneMapper = sceneMapper;
        this.scriptMapper = scriptMapper;
        this.shotMapper = shotMapper;
        this.shotLensMapper = shotLensMapper;
        this.om = om;
    }

    /* ---------------- 建快照 ---------------- */

    /** 存档当前状态。source: manual / generate / rewrite / import / rollback */
    public Dtos.VersionDto create(String projectId, String kind, LoginUser user, String source) {
        /* 存档是「写」动作：审片/只读不应该能建版本（会污染版本线） */
        projectService.requireAccessPublic(projectId, user, ProjectPerm.EDIT);
        return doCreate(projectId, kind, user.id(), source);
    }

    /** 内部用：不再校验权限（调用方已校验，或来自自动存档） */
    public Dtos.VersionDto doCreate(String projectId, String kind, String userId, String source) {
        String k = normalizeKind(kind);
        SnapshotResult snap = KIND_SCRIPT.equals(k) ? buildScriptSnapshot(projectId) : buildStoryboardSnapshot(projectId);
        int nextNo = nextVersionNo(projectId, k);
        ContentVersion v = new ContentVersion();
        v.setId(Secure.uuid());
        v.setProjectId(projectId);
        v.setKind(k);
        v.setVersionNo(nextNo);
        v.setSnapshot(snap.json());
        v.setItemCount(snap.itemCount());
        v.setSummary(snap.summary());
        v.setSource(source == null || source.isBlank() ? "manual" : source);
        v.setCreatedBy(userId);
        v.setCreatedAt(new Date());
        versionMapper.insert(v);
        log.info("[version] 项目 {} 存 {} 版本 v{}（{}）", projectId, k, nextNo, snap.summary());
        return toDto(v);
    }

    private int nextVersionNo(String projectId, String kind) {
        List<ContentVersion> last = versionMapper.selectList(new LambdaQueryWrapper<ContentVersion>()
                .eq(ContentVersion::getProjectId, projectId)
                .eq(ContentVersion::getKind, kind)
                .orderByDesc(ContentVersion::getVersionNo)
                .last("limit 1"));
        return last.isEmpty() || last.get(0).getVersionNo() == null ? 1 : last.get(0).getVersionNo() + 1;
    }

    /**
     * [v274b] 自动存档：在**会覆盖现有内容**的写入口（导入 / 生成 / 重写 / 分镜生成）之前各存一条，
     * 这样「导入把原剧本冲掉了」还能从版本历史找回。
     *
     * <p>三条自我保护（缺一条就会拖垮主流程）：
     * <ol>
     *   <li><b>绝不抛异常</b>：存档失败只 warn —— 用户点「导入」不能因为版本表写不进去就失败。</li>
     *   <li><b>空内容不存</b>：新项目第一次生成时 episodes 为 0，存下来全是空快照，只会把版本列表刷满。</li>
     *   <li><b>权限先校验</b>：无 EDIT 权限的用户不该在别人的项目里留版本行。</li>
     * </ol>
     */
    public void autoSnapshot(String projectId, String kind, LoginUser user, String source) {
        try {
            if (projectId == null || projectId.isBlank() || user == null) {
                return;
            }
            projectService.requireAccessPublic(projectId, user, ProjectPerm.EDIT);
            String k = normalizeKind(kind);
            if (!hasContent(projectId, k)) {
                return;
            }
            doCreate(projectId, k, user.id(), source);
            pruneAuto(projectId, k);
        } catch (Exception e) {
            log.warn("[version] 自动存档跳过（不影响主流程）：project={} kind={} {}", projectId, kind, e.getMessage());
        }
    }

    private boolean hasContent(String projectId, String kind) {
        if (KIND_SCRIPT.equals(kind)) {
            return episodeMapper.selectCount(new LambdaQueryWrapper<Episode>()
                    .eq(Episode::getProjectId, projectId)) > 0;
        }
        return shotMapper.selectCount(new LambdaQueryWrapper<Shot>()
                .eq(Shot::getProjectId, projectId)) > 0;
    }

    /**
     * 自动版本保留上限：只裁 source ∈ (generate/rewrite/import/auto) 的旧行，**手动存档一条不删**。
     * 快照是 mediumtext（一部 30 集的剧本约 200~400KB），不设上限一个月能长到几个 G。
     */
    private void pruneAuto(String projectId, String kind) {
        List<ContentVersion> autos = versionMapper.selectList(new LambdaQueryWrapper<ContentVersion>()
                .eq(ContentVersion::getProjectId, projectId)
                .eq(ContentVersion::getKind, kind)
                .ne(ContentVersion::getSource, "manual")
                .ne(ContentVersion::getSource, "rollback")
                .orderByDesc(ContentVersion::getVersionNo));
        if (autos.size() <= MAX_AUTO_VERSIONS) {
            return;
        }
        for (int i = MAX_AUTO_VERSIONS; i < autos.size(); i++) {
            versionMapper.deleteById(autos.get(i).getId());
        }
        log.info("[version] {} / {} 自动版本超上限，裁掉 {} 条旧快照", projectId, kind,
                autos.size() - MAX_AUTO_VERSIONS);
    }

    /* ---------------- 查询 ---------------- */

    public Dtos.VersionsResp list(String projectId, String kind, LoginUser user) {
        /* 看历史是读动作：只读成员也应能看到「有哪些版本」 */
        projectService.requireAccessPublic(projectId, user, ProjectPerm.VIEW);
        String k = normalizeKind(kind);
        List<ContentVersion> rows = versionMapper.selectList(new LambdaQueryWrapper<ContentVersion>()
                .eq(ContentVersion::getProjectId, projectId)
                .eq(ContentVersion::getKind, k)
                .orderByDesc(ContentVersion::getVersionNo));
        List<Dtos.VersionDto> out = new ArrayList<>();
        for (ContentVersion v : rows) {
            out.add(toDto(v));
        }
        return new Dtos.VersionsResp(out);
    }

    public Dtos.VersionDetailDto detail(String versionId, LoginUser user) {
        ContentVersion v = requireVersion(versionId);
        projectService.requireAccessPublic(v.getProjectId(), user, ProjectPerm.VIEW);
        return new Dtos.VersionDetailDto(v.getId(), v.getVersionNo(), v.getSummary(),
                fmt(v.getCreatedAt()), v.getSnapshot());
    }

    public Dtos.OkResp delete(String versionId, LoginUser user) {
        ContentVersion v = requireVersion(versionId);
        projectService.requireAccessPublic(v.getProjectId(), user, ProjectPerm.EDIT);
        versionMapper.deleteById(versionId);
        return new Dtos.OkResp(true);
    }

    /* ---------------- 回滚 ---------------- */

    @Transactional
    public Dtos.VersionDto rollback(String versionId, LoginUser user) {
        ContentVersion v = requireVersion(versionId);
        String projectId = v.getProjectId();
        projectService.requireAccessPublic(projectId, user, ProjectPerm.EDIT);

        /* 规则一：先把当前状态存一条，保证这次回滚本身可逆 */
        Dtos.VersionDto safety = doCreate(projectId, v.getKind(), user.id(), "rollback");
        log.info("[version] 回滚 {}/{} 到 v{}；回滚前已存 v{} 作为可逆点",
                projectId, v.getKind(), v.getVersionNo(), safety.versionNo());

        if (KIND_SCRIPT.equals(v.getKind())) {
            restoreScript(projectId, v.getSnapshot());
        } else {
            restoreStoryboard(projectId, v.getSnapshot());
        }
        return safety;
    }

    /* ---------------- 剧本：序列化 ---------------- */

    private SnapshotResult buildScriptSnapshot(String projectId) {
        List<Episode> eps = episodeMapper.selectList(new LambdaQueryWrapper<Episode>()
                .eq(Episode::getProjectId, projectId)
                .orderByAsc(Episode::getEpisodeNo));
        List<String> epIds = new ArrayList<>();
        for (Episode e : eps) {
            epIds.add(e.getId());
        }
        Map<String, List<Scene>> byEp = new HashMap<>();
        if (!epIds.isEmpty()) {
            List<Scene> scenes = sceneMapper.selectList(new LambdaQueryWrapper<Scene>()
                    .in(Scene::getEpisodeId, epIds)
                    .orderByAsc(Scene::getSceneNo));
            for (Scene s : scenes) {
                byEp.computeIfAbsent(s.getEpisodeId(), x -> new ArrayList<>()).add(s);
            }
        }

        ObjectNode root = om.createObjectNode();
        Script script = scriptMapper.selectById(projectId);
        /* scripts.content 一并存（只有目录摘要），回滚时原样写回，避免「版本回滚了但目录没回去」 */
        root.put("scriptContent", script == null || script.getContent() == null ? "" : script.getContent());
        ArrayNode epArr = root.putArray("episodes");
        int sceneTotal = 0;
        int dlgTotal = 0;
        for (Episode e : eps) {
            ObjectNode eo = om.valueToTree(e);
            List<Scene> scenes = byEp.getOrDefault(e.getId(), new ArrayList<>());
            ArrayNode scArr = eo.putArray("scenes");
            for (Scene s : scenes) {
                scArr.add(om.valueToTree(s));
                sceneTotal++;
                dlgTotal += countDialogues(s.getDialogues());
            }
            epArr.add(eo);
        }
        String summary = eps.size() + " 集 " + sceneTotal + " 幕 " + dlgTotal + " 条对白";
        try {
            return new SnapshotResult(om.writeValueAsString(root), eps.size(), summary);
        } catch (Exception ex) {
            throw new IllegalStateException("剧本快照序列化失败", ex);
        }
    }

    private int countDialogues(String dialoguesJson) {
        if (dialoguesJson == null || dialoguesJson.isBlank()) {
            return 0;
        }
        try {
            JsonNode n = om.readTree(dialoguesJson);
            return n != null && n.isArray() ? n.size() : 0;
        } catch (Exception e) {
            return 0;
        }
    }

    /* ---------------- 剧本：恢复 ---------------- */

    private void restoreScript(String projectId, String snapshotJson) {
        JsonNode root;
        try {
            root = om.readTree(snapshotJson);
        } catch (Exception e) {
            throw new IllegalStateException("快照损坏，无法回滚", e);
        }
        if (root == null || !root.has("episodes")) {
            throw ApiException.badRequest("快照内容不完整，无法回滚");
        }

        /* scripts.content 一并写回 —— 它是目录摘要，不写回会出现「正文回去了、集标题还是新的」 */
        if (root.has("scriptContent")) {
            String content = root.get("scriptContent").asText("");
            if (!content.isBlank()) {
                Script sc = scriptMapper.selectById(projectId);
                if (sc != null) {
                    sc.setContent(content);
                    sc.setUpdatedAt(new Date());
                    scriptMapper.updateById(sc);
                }
            }
        }

        /* 现有集按集号建索引：靠 episodeNo 匹配才能保住 episode id，
           进而保住 scenes.episode_id 与 shots 的引用链 */
        List<Episode> curEps = episodeMapper.selectList(new LambdaQueryWrapper<Episode>()
                .eq(Episode::getProjectId, projectId));
        Map<Integer, Episode> byNo = new LinkedHashMap<>();
        for (Episode e : curEps) {
            if (e.getEpisodeNo() != null) {
                byNo.put(e.getEpisodeNo(), e);
            }
        }

        int updated = 0;
        int inserted = 0;
        for (JsonNode en : root.get("episodes")) {
            int no = en.path("episodeNo").asInt(1);
            Episode cur = byNo.remove(no);
            Episode target;
            if (cur != null) {
                target = cur;
                target.setTitle(en.path("title").asText(""));
                target.setLogline(nullable(en, "logline"));
                target.setCoreConflict(nullable(en, "coreConflict"));
                target.setPositioning(nullable(en, "positioning"));
                episodeMapper.updateById(target);
                updated++;
            } else {
                target = new Episode();
                /* 用快照里的 id：这样同一份快照反复回滚，幕与分镜的引用关系保持稳定 */
                String id = en.path("id").asText("");
                target.setId(id.isBlank() ? Secure.uuid() : id);
                target.setProjectId(projectId);
                target.setEpisodeNo(no);
                target.setTitle(en.path("title").asText(""));
                target.setLogline(nullable(en, "logline"));
                target.setCoreConflict(nullable(en, "coreConflict"));
                target.setPositioning(nullable(en, "positioning"));
                episodeMapper.insert(target);
                inserted++;
            }
            restoreScenes(target.getId(), en.path("scenes"));
        }

        /* 快照里没有的集 → 删掉（连同其幕与分镜）。
           语义上「回滚到那个版本」就该回到那个集数；用户若想找回，回滚前已自动存了一条。 */
        int removed = 0;
        for (Episode stale : byNo.values()) {
            deleteEpisodeCascade(stale.getId());
            removed++;
        }
        log.info("[version] 剧本回滚：更新 {} 集 / 新增 {} 集 / 删除 {} 集", updated, inserted, removed);
    }

    private void restoreScenes(String episodeId, JsonNode scenesNode) {
        if (scenesNode == null || !scenesNode.isArray()) {
            return;
        }
        List<Scene> curScenes = sceneMapper.selectList(new LambdaQueryWrapper<Scene>()
                .eq(Scene::getEpisodeId, episodeId));
        Map<Integer, Scene> byNo = new LinkedHashMap<>();
        for (Scene s : curScenes) {
            if (s.getSceneNo() != null) {
                byNo.put(s.getSceneNo(), s);
            }
        }
        for (JsonNode sn : scenesNode) {
            int no = sn.path("sceneNo").asInt(1);
            Scene cur = byNo.remove(no);
            Scene target = cur == null ? new Scene() : cur;
            if (cur == null) {
                String id = sn.path("id").asText("");
                target.setId(id.isBlank() ? Secure.uuid() : id);
                target.setEpisodeId(episodeId);
            }
            target.setSceneNo(no);
            target.setTitle(sn.path("title").asText(""));
            target.setPlace(nullable(sn, "place"));
            target.setDayNight(sn.path("dayNight").asText("day"));
            target.setIndoorOutdoor(sn.path("indoorOutdoor").asText("indoor"));
            target.setSummary(nullable(sn, "summary"));
            /* characters / props / dialogues 是 JSON 列：原样写回，不解析不重排，
               避免 JSON 往返把字段顺序或空值语义改掉。空串会被 MySQL 当非法 JSON → 全程不写空串。 */
            target.setCharacters(jsonOrNull(sn, "characters"));
            target.setProps(jsonOrNull(sn, "props"));
            target.setDialogues(jsonOrNull(sn, "dialogues"));
            target.setContent(nullable(sn, "content"));
            target.setEndState(nullable(sn, "endState"));
            target.setShootNotes(nullable(sn, "shootNotes"));
            target.setUpdatedAt(new Date());
            if (cur == null) {
                sceneMapper.insert(target);
            } else {
                sceneMapper.updateById(target);
            }
        }
        for (Scene stale : byNo.values()) {
            deleteSceneCascade(stale.getId());
        }
    }

    /** 删集（含幕、分镜、镜头）—— 与 ProjectService.deleteEpisode 同一口径 */
    private void deleteEpisodeCascade(String episodeId) {
        List<Scene> scenes = sceneMapper.selectList(new LambdaQueryWrapper<Scene>()
                .eq(Scene::getEpisodeId, episodeId));
        for (Scene s : scenes) {
            deleteSceneCascade(s.getId());
        }
        episodeMapper.deleteById(episodeId);
    }

    private void deleteSceneCascade(String sceneId) {
        List<Shot> shots = shotMapper.selectList(new LambdaQueryWrapper<Shot>()
                .eq(Shot::getSceneId, sceneId));
        List<String> shotIds = new ArrayList<>();
        for (Shot s : shots) {
            shotIds.add(s.getId());
        }
        if (!shotIds.isEmpty()) {
            shotLensMapper.delete(new LambdaQueryWrapper<ShotLens>().in(ShotLens::getShotId, shotIds));
            shotMapper.delete(new LambdaQueryWrapper<Shot>().in(Shot::getId, shotIds));
        }
        sceneMapper.deleteById(sceneId);
    }

    /* ---------------- 分镜：序列化 / 恢复 ---------------- */

    private SnapshotResult buildStoryboardSnapshot(String projectId) {
        List<Shot> shots = shotMapper.selectList(new LambdaQueryWrapper<Shot>()
                .eq(Shot::getProjectId, projectId)
                .orderByAsc(Shot::getSceneNo)
                .orderByAsc(Shot::getShotNo));
        List<String> shotIds = new ArrayList<>();
        for (Shot s : shots) {
            shotIds.add(s.getId());
        }
        Map<String, List<ShotLens>> lensByShot = new HashMap<>();
        if (!shotIds.isEmpty()) {
            List<ShotLens> lenses = shotLensMapper.selectList(new LambdaQueryWrapper<ShotLens>()
                    .in(ShotLens::getShotId, shotIds)
                    .orderByAsc(ShotLens::getLensNo));
            for (ShotLens l : lenses) {
                lensByShot.computeIfAbsent(l.getShotId(), x -> new ArrayList<>()).add(l);
            }
        }
        ObjectNode root = om.createObjectNode();
        ArrayNode arr = root.putArray("shots");
        for (Shot s : shots) {
            ObjectNode so = om.valueToTree(s);
            ArrayNode la = so.putArray("lenses");
            for (ShotLens l : lensByShot.getOrDefault(s.getId(), new ArrayList<>())) {
                la.add(om.valueToTree(l));
            }
            arr.add(so);
        }
        String summary = shots.size() + " 个分镜";
        try {
            return new SnapshotResult(om.writeValueAsString(root), shots.size(), summary);
        } catch (Exception ex) {
            throw new IllegalStateException("分镜快照序列化失败", ex);
        }
    }

    private void restoreStoryboard(String projectId, String snapshotJson) {
        JsonNode root;
        try {
            root = om.readTree(snapshotJson);
        } catch (Exception e) {
            throw new IllegalStateException("快照损坏，无法回滚", e);
        }
        if (root == null || !root.has("shots")) {
            throw ApiException.badRequest("快照内容不完整，无法回滚");
        }
        List<Shot> curShots = shotMapper.selectList(new LambdaQueryWrapper<Shot>()
                .eq(Shot::getProjectId, projectId));
        Map<String, Shot> byId = new LinkedHashMap<>();
        for (Shot s : curShots) {
            byId.put(s.getId(), s);
        }
        int updated = 0;
        int inserted = 0;
        for (JsonNode sn : root.get("shots")) {
            String id = sn.path("id").asText("");
            Shot cur = id.isBlank() ? null : byId.remove(id);
            Shot target;
            try {
                target = om.treeToValue(sn, Shot.class);
            } catch (Exception e) {
                throw new IllegalStateException("分镜快照损坏，无法回滚", e);
            }
            if (target == null) {
                continue;
            }
            target.setId(id.isBlank() ? Secure.uuid() : id);
            target.setProjectId(projectId);
            if (cur == null) {
                shotMapper.insert(target);
                inserted++;
            } else {
                shotMapper.updateById(target);
                updated++;
            }
            /* 镜头按分镜整体替换：镜头的 id 是 varchar(64) 复合语义，逐条 upsert 收益不大，
               而且镜头没有外部引用（timeline 引用的是 shot），整替最不容易出错 */
            shotLensMapper.delete(new LambdaQueryWrapper<ShotLens>().eq(ShotLens::getShotId, target.getId()));
            for (JsonNode ln : sn.path("lenses")) {
                ShotLens lens;
                try {
                    lens = om.treeToValue(ln, ShotLens.class);
                } catch (Exception e) {
                    continue;
                }
                if (lens == null) {
                    continue;
                }
                lens.setShotId(target.getId());
                lens.setProjectId(projectId);
                if (lens.getId() == null || lens.getId().isBlank()) {
                    lens.setId(Secure.uuid());
                }
                shotLensMapper.insert(lens);
            }
        }
        /* 快照里没有的分镜 → 删除（镜头连坐） */
        for (Shot stale : byId.values()) {
            shotLensMapper.delete(new LambdaQueryWrapper<ShotLens>().eq(ShotLens::getShotId, stale.getId()));
            shotMapper.deleteById(stale.getId());
        }
        log.info("[version] 分镜回滚：更新 {} / 新增 {} / 删除 {}", updated, inserted, byId.size());
    }

    /* ---------------- 工具 ---------------- */

    private ContentVersion requireVersion(String versionId) {
        ContentVersion v = versionMapper.selectById(versionId);
        if (v == null) {
            throw ApiException.notFound("版本不存在");
        }
        return v;
    }

    private static String normalizeKind(String kind) {
        String k = kind == null ? "" : kind.trim();
        if (KIND_STORYBOARD.equals(k)) {
            return KIND_STORYBOARD;
        }
        return KIND_SCRIPT;
    }

    /** JSON 列：null 保持 null；空串 / 非法内容一律写 null，绝不写空串（MySQL JSON 列不接受空串） */
    private static String jsonOrNull(JsonNode n, String field) {
        JsonNode v = n.get(field);
        if (v == null || v.isNull()) {
            return null;
        }
        String s = v.isTextual() ? v.asText() : v.toString();
        if (s == null || s.isBlank()) {
            return null;
        }
        return s;
    }

    private static String nullable(JsonNode n, String field) {
        JsonNode v = n.get(field);
        if (v == null || v.isNull()) {
            return null;
        }
        return v.asText();
    }

    private static String fmt(Date d) {
        return d == null ? "" : new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(d);
    }

    private Dtos.VersionDto toDto(ContentVersion v) {
        return new Dtos.VersionDto(v.getId(), v.getKind(), v.getVersionNo() == null ? 0 : v.getVersionNo(),
                v.getItemCount() == null ? 0 : v.getItemCount(), v.getSummary(), v.getSource(), fmt(v.getCreatedAt()));
    }

    private record SnapshotResult(String json, int itemCount, String summary) {
    }
}
