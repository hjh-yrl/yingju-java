package com.yingju.dto;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yingju.entity.Asset;
import com.yingju.entity.Episode;
import com.yingju.entity.Project;
import com.yingju.entity.Scene;
import com.yingju.entity.Script;
import com.yingju.entity.Shot;
import com.yingju.entity.Storyboard;
import com.yingju.storage.StorageUrlRewriter;
import com.yingju.entity.User;
import com.yingju.util.Secure;

import java.util.ArrayList;
import java.util.List;

/**
 * 实体行 -> DTO（对齐线上 userToDto/projectToDto/sceneToDto/episodeListDto 语义）。
 */
public final class Mappers {

    private static final ObjectMapper OM = new ObjectMapper();

    private Mappers() {
    }

    public static JsonNode parseNode(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return OM.readTree(raw);
        } catch (JsonProcessingException e) {
            return null;
        }
    }

    /**
     * [v228] 读回「对象里含数组」的 JSON（典型：assets.ref_images =
     * {@code {"人物":[...],"服饰":[...],"发型":[...],"鞋子":[...],"prop":[...],"refCount":3}}）。
     *
     * <p>🔴 **别用 {@link #parseMap}**：它每个字段都调 `asText()`，数组节点会变成空串，
     * 于是「读回 → 改一项 → 回写」会把用户已有的参考图**全部清空**（复用写 A 的方法改坏 A 的老坑）。
     * 返回可写的 ObjectNode，配合 {@link #stringify} 回写，数组原样保留。
     */
    public static com.fasterxml.jackson.databind.node.ObjectNode objectNode(String raw) {
        JsonNode n = parseNode(raw);
        return (n != null && n.isObject())
                ? (com.fasterxml.jackson.databind.node.ObjectNode) n
                : OM.createObjectNode();
    }

    public static List<String> parseStringArray(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        try {
            JsonNode node = OM.readTree(raw);
            if (node.isArray()) {
                List<String> out = new ArrayList<>();
                node.forEach(n -> out.add(n.asText()));
                return out;
            }
        } catch (JsonProcessingException ignored) {
            // fallthrough
        }
        return List.of();
    }

    public static String stringify(JsonNode node) {
        return node == null ? null : node.toString();
    }

    /* [V10] 一键流程用：泛型 JSON 序列化（写 payload / shot_ids / video_shot_ids） */
    public static String jsonOf(Object v) {
        if (v == null) {
            return null;
        }
        try {
            return OM.writeValueAsString(v);
        } catch (JsonProcessingException e) {
            return null;
        }
    }

    /* [V10] 一键流程用：JSON 对象 → Map（读回 payload）；非对象/解析失败返回空 Map */
    public static java.util.Map<String, Object> parseMap(String raw) {
        java.util.Map<String, Object> out = new java.util.LinkedHashMap<>();
        if (raw == null || raw.isBlank()) {
            return out;
        }
        try {
            JsonNode n = OM.readTree(raw);
            if (n != null && n.isObject()) {
                n.fields().forEachRemaining(e -> out.put(e.getKey(),
                        e.getValue() == null || e.getValue().isNull() ? null : e.getValue().asText()));
            }
        } catch (JsonProcessingException ignored) {
            // 解析失败按空处理（回退后端默认值）
        }
        return out;
    }

    public static Dtos.UserDto toUserDto(User u, String tenantName) {
        return new Dtos.UserDto(
                u.getId(), u.getUsername(), u.getTenantId(),
                tenantName == null || tenantName.isBlank() ? "个人空间" : tenantName,
                u.getRole(), u.getCredits(), u.getMemberLevel(),
                u.getNickname() == null || u.getNickname().isBlank() ? u.getUsername() : u.getNickname(),
                Secure.fmtCn(u.getCreatedAt()),
                /* [v292] 手机号与邮箱：个人信息页展示/编辑用 */
                u.getPhone(),
                u.getEmail(),
                u.getEmailVerified() != null && u.getEmailVerified() == 1);
    }

    /**
     * [v133g] 日/夜 口径归一。全系统契约是 day/night（前端 DayNight 联合类型 + RadioPills value，
     * ShotGenService/AssetService 均用 equals("day"/"night") 判断），但 LLM 会按提示词返回「日/夜」，
     * 历史数据也存了中文 → 统一收敛为 day/night。
     */
    public static String normDayNight(String raw) {
        if (raw == null) {
            return null;
        }
        String v = raw.trim();
        if (v.isEmpty()) {
            return null;
        }
        if (v.contains("夜") || v.contains("晚") || "night".equalsIgnoreCase(v)) {
            return "night";
        }
        return "day";
    }

    /** [v133g] 内/外 口径归一，契约是 indoor/outdoor（同上） */
    public static String normIndoorOutdoor(String raw) {
        if (raw == null) {
            return null;
        }
        String v = raw.trim();
        if (v.isEmpty()) {
            return null;
        }
        if (v.contains("内") || "indoor".equalsIgnoreCase(v)) {
            return "indoor";
        }
        return "outdoor";
    }

    public static Dtos.SceneDto toSceneDto(Scene s) {
        return new Dtos.SceneDto(
                s.getId(), s.getEpisodeId(), s.getSceneNo(), nz(s.getTitle()),
                /* [v193-需求1] place 保持 null（不 nz 成 ""）—— 前端与出图侧用
                   `place || title` 回落，null/"" 都能命中兜底，但保留 null 便于判「老数据」。 */
                blankToNull(s.getPlace()),
                nz(normDayNight(s.getDayNight()), "day"), nz(normIndoorOutdoor(s.getIndoorOutdoor()), "indoor"),
                nz(s.getSummary()), parseStringArray(s.getCharacters()), parseStringArray(s.getProps()),
                nz(s.getContent()), nz(s.getEndState()), nz(s.getShootNotes()));
    }

    /** [v193-需求1] 空白 → null（与 ScriptWorkflowService.blankToNull 同语义） */
    private static String blankToNull(String v) {
        return v == null || v.isBlank() ? null : v;
    }

    public static Dtos.EpisodeDto toEpisodeDto(Episode e, List<Dtos.SceneDto> scenes) {
        List<Dtos.SceneDto> sc = scenes == null ? List.of() : scenes;
        return new Dtos.EpisodeDto(
                e.getId(), e.getProjectId(), e.getEpisodeNo(), nz(e.getTitle()),
                nz(e.getLogline()), nz(e.getCoreConflict()), nz(e.getPositioning()), sc);
    }

    /** projectToDto：N+1 查询（scripts/assets/storyboards）由 service 层负责 */
    /** [v162-2] 兼容旧调用点：不传幕数时按 0 处理（= 未知/无剧本）。
     *  新调用点请用 {@link #toProjectDto(Project, Script, List, Storyboard, int)} 传真实幕数，
     *  否则前端「默认选中第一个有剧本的项目」判据会失效。 */
    public static Dtos.ProjectDto toProjectDto(Project p, Script script, List<Asset> assets, Storyboard sb) {
        return toProjectDto(p, script, assets, sb, 0, null);
    }

    public static Dtos.ProjectDto toProjectDto(Project p, Script script, List<Asset> assets, Storyboard sb,
                                               int sceneCount) {
        return toProjectDto(p, script, assets, sb, sceneCount, null);
    }

    /**
     * [v181][bugfix] 带「真实产物计数」的构造：{@code progress} 由 service 层查产物表算好传入。
     * 列表接口原先只有 storyboards JSON（恒空）与 script.scenes（恒空），前端推不出进度
     * → 卡片只能读失修的死字段 current_node。null 时按 0 兜底。
     */
    public static Dtos.ProjectDto toProjectDto(Project p, Script script, List<Asset> assets, Storyboard sb,
                                               int sceneCount, ProjectProgress progress) {
        List<Dtos.ProjectAssetDto> assetDtos = new ArrayList<>();
        if (assets != null) {
            for (Asset a : assets) {
                assetDtos.add(new Dtos.ProjectAssetDto(
                        a.getId(), nz(a.getKind(), "道具"), nz(a.getName()), nz(a.getDescription()),
                        StorageUrlRewriter.rewrite(nz(a.getImageUrl())), nz(a.getStatus(), "pending")));
            }
        }
        return new Dtos.ProjectDto(
                p.getId(), p.getName(), nz(p.getType(), "短剧"), nz(p.getStatus(), "draft"),
                nz(p.getCurrentNode(), "script"), nz(p.getAspectRatio(), "9:16"),
                nz(p.getVideoResolution(), "720P"), p.getTenantId(), p.getOwnerId(),
                Secure.fmtCn(p.getCreatedAt()), Secure.fmtCn(p.getUpdatedAt()),
                script == null ? null : parseNode(script.getContent()),
                assetDtos,
                parseStoryboardArray(sb),
                parseNode(p.getSubtitles()),
                p.getTotalEpisodes() == null ? 3 : p.getTotalEpisodes(),
                p.getExportProgress() == null ? 0 : p.getExportProgress(),
                p.getExportUrl(),
                nz(p.getLogline()), nz(p.getBackground()),
                /* [v185] 用户原始输入（AI 永不写入）—— 前端置顶展示原话用。
                   ⚠️ 老数据（V18 迁移前）original 列为空时回落到合并值，前端至少不显示空白。 */
                nz(p.getLoglineOriginal()).isBlank() ? nz(p.getLogline()) : nz(p.getLoglineOriginal()),
                nz(p.getBackgroundOriginal()).isBlank() ? nz(p.getBackground()) : nz(p.getBackgroundOriginal()),
                /* [v280] 剧本标签：列是 json，解析失败一律空列表（标签脏了不该让整个项目打不开） */
                com.yingju.util.ScriptTags.fromJson(OM, p.getTags()),
                sceneCount,   /* [v162-2] 已生成幕数（前端选项目判据） */
                /* [v181] 分镜总数：卡片「分镜」节点判据（列表接口 storyboards JSON 恒空） */
                progress == null ? 0 : progress.shotCount,
                /* [v211] 是否需要剧本（老数据列为空时按「需要」兜底，行为不变） */
                p.getNeedScript() == null || p.getNeedScript());
    }

    /** [v181] 项目真实产物计数（service 层从产物表统计后传入 Mappers） */
    public record ProjectProgress(int shotCount) {
        public static final ProjectProgress EMPTY = new ProjectProgress(0);
    }

    /**
     * 旧版 storyboards 表内容是项目级 JSON（线上语义是分镜列表数组）。
     * 解析失败 / 非数组 / sb 为空 → 一律返回 null（前端会兜底为 []）。
     * 这样新建项目时 storyboards 字段为 null，避免前端 .find/.length 报错。
     */
    private static JsonNode parseStoryboardArray(Storyboard sb) {
        if (sb == null) {
            return null;
        }
        JsonNode n = parseNode(sb.getContent());
        if (n == null || !n.isArray()) {
            return null;
        }
        return n;
    }

    /** shotToDto（与线上字段一一对应；nullable 场景/URL 等由 jackson 配置省略） */
    public static Dtos.ShotDto toShotDto(Shot s) {
        return new Dtos.ShotDto(
                s.getId(), s.getProjectId(), s.getSceneId(), nz(s.getSceneNo()), s.getShotNo(),
                nz(s.getShotSize()), nz(s.getCameraMovement()), nz(s.getPromptImage()), nz(s.getPromptVideo()),
                nz(s.getDialogue()), nz(s.getNarration()), nz(s.getSubtitleText()), nz(s.getTtsVoice()),
                s.getTtsSpeed() == null ? 1.0 : s.getTtsSpeed().doubleValue(),
                s.getDurationSec() == null ? 5.0 : s.getDurationSec().doubleValue(),
                nz(s.getStartCharacterState()), nz(s.getEndCharacterState()),
                nz(s.getStatus(), "pending"), parseNode(s.getAssetMap()), s.getRefFrameAssetId(),
                /* [v135c] URL 重写为当前 publicBase */
                StorageUrlRewriter.rewrite(nzOrNull(s.getImageUrl())), nz(s.getVideoStatus(), "pending"), nz(s.getVoiceStatus(), "pending"),
                StorageUrlRewriter.rewrite(nzOrNull(s.getVideoUrl())), StorageUrlRewriter.rewrite(nzOrNull(s.getVoiceUrl())),
                s.getVideoProgress() == null ? 0 : s.getVideoProgress(), nz(s.getVideoError()),
                nz(s.getTitle()), nz(s.getVisualDescription()), nz(s.getMotionDescription()),
                nz(s.getCameraMovementDescription()), nz(s.getCharacterAction()), nz(s.getOriginalDialogue()),
                parseStringArray(s.getRefImages()), StorageUrlRewriter.rewrite(nz(s.getRefVideoUrl())),
                /* [v221] 参考视频列表：新列优先，空则回落旧单值列（历史数据 / 旧工作台写入的 blob 地址） */
                refVideoList(s),
                parseStringArray(s.getLinkedAssets()),
                parseNode(s.getGenerationParams()), StorageUrlRewriter.rewrite(nz(s.getFirstFrameUrl())),
                StorageUrlRewriter.rewrite(nz(s.getLastFrameUrl())),  /* [v151] 尾帧图 */
                /* [v271] skill 的 5 个维度：老数据是空串，前端按「未生成」显示即可 */
                nz(s.getComposition()), nz(s.getLightingTone()), nz(s.getComicEffect()),
                nz(s.getTransition()), nz(s.getRemark()));
    }

    private static String nz(String v) {
        return v == null ? "" : v;
    }

    /** [v221] 参考视频列表（≤3 段）：新列 ref_video_urls 优先，空则回落旧单值列 ref_video_url。
     *  口径与 ref_images 一致——输出前统一走 StorageUrlRewriter，避免切换存储后回显坏链。 */
    private static List<String> refVideoList(Shot s) {
        List<String> out = new ArrayList<>();
        for (String u : parseStringArray(s.getRefVideoUrls())) {
            if (u != null && !u.isBlank()) {
                out.add(StorageUrlRewriter.rewrite(u.trim()));
            }
        }
        if (out.isEmpty()) {
            String legacy = nz(s.getRefVideoUrl()).trim();
            if (!legacy.isEmpty()) {
                out.add(StorageUrlRewriter.rewrite(legacy));
            }
        }
        return out.size() > 3 ? new ArrayList<>(out.subList(0, 3)) : out;
    }

    /** 空串转 null（imageUrl/videoUrl 线上输出 undefined，配合非 null 省略） */
    private static String nzOrNull(String v) {
        return v == null || v.isBlank() ? null : v;
    }

    private static String nz(String v, String def) {
        return v == null || v.isBlank() ? def : v;
    }
}
