package com.yingju.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yingju.entity.Episode;
import com.yingju.entity.Project;
import com.yingju.entity.Scene;
import com.yingju.mapper.EpisodeMapper;
import com.yingju.mapper.SceneMapper;
import com.yingju.security.LoginUser;
import com.yingju.util.ScriptBlock;
import com.yingju.util.ScriptBlock.Kind;
import com.yingju.util.ScriptDocxWriter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * [v274] 剧本导出（Word / PDF）。
 *
 * <p>导出格式刻意做成**能被本项目自己的「导入剧本」原样吃回去**的形状 ——
 * 集标记、场景标记、人物/道具标记、对白、旁白全部落在
 * {@link ScriptImportService} 已有的正则上（第N集 / 场景： / 人物： / 道具： / （旁白）/ 角色：台词）。
 * 这样「导出 → 改 → 再导入」是个闭环，而不是一份只能看的死文档。
 * 改这里任何一行前缀都要同步回头看 ScriptImportService 的 RE_* 常量，否则闭环断掉。
 */
@Service
public class ScriptExportService {

    private static final Logger log = LoggerFactory.getLogger(ScriptExportService.class);

    private final ProjectService projectService;
    private final EpisodeMapper episodeMapper;
    private final SceneMapper sceneMapper;
    private final ObjectMapper objectMapper;

    public ScriptExportService(ProjectService projectService,
                               EpisodeMapper episodeMapper,
                               SceneMapper sceneMapper,
                               ObjectMapper objectMapper) {
        this.projectService = projectService;
        this.episodeMapper = episodeMapper;
        this.sceneMapper = sceneMapper;
        this.objectMapper = objectMapper;
    }

    /** 导出 Word（.docx） */
    public byte[] exportDocx(String projectId, LoginUser user, List<String> episodeIds) {
        List<ScriptBlock> blocks = build(projectId, user, episodeIds);
        return ScriptDocxWriter.write(blocks);
    }

    /** 供前端拼下载文件名用 */
    public String safeFileName(String projectId, LoginUser user) {
        /* [v274] 导出是读操作 → VIEW：只读成员按产品定义为「可见即可带走」 */
        Project p = projectService.requireVisible(projectId, user);
        String name = p.getName() == null ? "剧本" : p.getName();
        /* 文件名里出现 / \ : * ? " < > | 会让浏览器或某些系统存不下来 */
        String cleaned = name.replaceAll("[\\\\/:*?\"<>|\\r\\n]", "_").trim();
        if (cleaned.isEmpty()) {
            cleaned = "剧本";
        }
        return cleaned.length() > 60 ? cleaned.substring(0, 60) : cleaned;
    }

    /* ---------------- 装配 ---------------- */

    private List<ScriptBlock> build(String projectId, LoginUser user, List<String> episodeIds) {
        Project project = projectService.requireVisible(projectId, user);

        LambdaQueryWrapper<Episode> ew = new LambdaQueryWrapper<Episode>()
                .eq(Episode::getProjectId, projectId)
                .orderByAsc(Episode::getEpisodeNo);
        if (episodeIds != null && !episodeIds.isEmpty()) {
            ew.in(Episode::getId, episodeIds);
        }
        List<Episode> episodes = episodeMapper.selectList(ew);

        List<ScriptBlock> out = new ArrayList<>();
        out.add(ScriptBlock.of(Kind.TITLE, project.getName()));

        String logline = project.getLogline();
        if (logline != null && !logline.isBlank()) {
            out.add(ScriptBlock.of(Kind.META, singleLine(logline)));
        }
        out.add(ScriptBlock.blank());

        if (episodes.isEmpty()) {
            out.add(ScriptBlock.of(Kind.META, "（该项目还没有任何分集内容）"));
            return out;
        }

        /* 一次查全部幕再按集分组，避免「每集一次查询」的 N+1 */
        List<String> epIds = new ArrayList<>();
        for (Episode e : episodes) {
            epIds.add(e.getId());
        }
        List<Scene> allScenes = sceneMapper.selectList(new LambdaQueryWrapper<Scene>()
                .in(Scene::getEpisodeId, epIds)
                .orderByAsc(Scene::getSceneNo));
        Map<String, List<Scene>> byEpisode = new HashMap<>();
        for (Scene s : allScenes) {
            byEpisode.computeIfAbsent(s.getEpisodeId(), k -> new ArrayList<>()).add(s);
        }

        for (Episode ep : episodes) {
            String title = ep.getTitle() == null ? "" : ep.getTitle().trim();
            /* 严格的导入正则：`第 N 集` 后面可以跟任意标题（含冒号），这里保持同一形状 */
            out.add(ScriptBlock.of(Kind.EPISODE,
                    "第" + (ep.getEpisodeNo() == null ? 1 : ep.getEpisodeNo()) + "集"
                            + (title.isEmpty() ? "" : " " + singleLine(title))));

            /* ⚠️ 刻意**不导出** episodes.logline / scenes.summary。
               原因：导入侧没有对应字段，而 `RE_DLG` 的排除列表只有「场景|Scene|人物|道具|第」——
               写成「本集梗概：xxx」会被当成一条 speaker="本集梗概" 的对白落库，
               导出→导入一轮就凭空多出脏台词。这两个字段在界面上本来就能看，
               导出的东西必须保证「每一行都能双向映射」，否则宁可不带。 */

            List<Scene> scenes = byEpisode.get(ep.getId());
            if (scenes == null || scenes.isEmpty()) {
                out.add(ScriptBlock.of(Kind.META, "（本集暂无场景）"));
                out.add(ScriptBlock.blank());
                continue;
            }

            for (Scene sc : scenes) {
                /* 「场景：」后面跟地点。place 是 v193 才有的新列，老数据为 NULL → 回落叙事标题，
                   宁可语义略怪也不能让场景行消失（导入侧靠这一行开新场景）。 */
                String sceneName = !isBlank(sc.getPlace()) ? sc.getPlace().trim()
                        : (sc.getTitle() == null ? "未命名场景" : sc.getTitle().trim());
                out.add(ScriptBlock.of(Kind.SCENE, "场景：" + singleLine(sceneName)));

                List<String> chars = jsonArray(sc.getCharacters());
                if (!chars.isEmpty()) {
                    out.add(ScriptBlock.of(Kind.META, "人物：" + String.join("、", chars)));
                }
                List<String> props = jsonArray(sc.getProps());
                if (!props.isEmpty()) {
                    out.add(ScriptBlock.of(Kind.META, "道具：" + String.join("、", props)));
                }

                appendDialogues(out, sc.getDialogues());
                out.add(ScriptBlock.blank());
            }
            out.add(ScriptBlock.blank());
        }
        return out;
    }

    /**
     * dialogues 形如 {@code [{"speaker":"陈峰","line":"..."}]}。
     * speaker 为「旁白」时输出 {@code （旁白）台词} —— 导入侧的旁白正则是括号包裹的关键词，
     * 写成「旁白：台词」虽然也能被对白规则吃掉，但会被还原成 speaker=旁白的对白，
     * 与原始数据结构不一致，二次导入后旁白语义就丢了。
     */
    private void appendDialogues(List<ScriptBlock> out, String dialoguesJson) {
        if (isBlank(dialoguesJson)) {
            return;
        }
        JsonNode arr;
        try {
            arr = objectMapper.readTree(dialoguesJson);
        } catch (Exception e) {
            log.warn("[script-export] dialogues 解析失败，跳过该幕对白：{}", e.getMessage());
            return;
        }
        if (arr == null || !arr.isArray()) {
            return;
        }
        for (JsonNode node : arr) {
            String speaker = node.path("speaker").asText("").trim();
            String line = singleLine(node.path("line").asText(""));
            if (line.isEmpty()) {
                continue;
            }
            if (speaker.isEmpty() || "旁白".equals(speaker)) {
                out.add(ScriptBlock.of(Kind.NARRATION, "（旁白）" + line));
            } else {
                out.add(ScriptBlock.of(Kind.DIALOGUE, speaker + "：" + line));
            }
        }
    }

    private List<String> jsonArray(String json) {
        Set<String> out = new LinkedHashSet<>();
        if (isBlank(json)) {
            return new ArrayList<>();
        }
        try {
            JsonNode arr = objectMapper.readTree(json);
            if (arr != null && arr.isArray()) {
                for (JsonNode n : arr) {
                    String v = n.asText("").trim();
                    if (!v.isEmpty()) {
                        out.add(v);
                    }
                }
            }
        } catch (Exception e) {
            /* 老数据里可能有非 JSON 的脏值（早期版本直接存过逗号分隔串）→ 退化成按分隔符切 */
            Arrays.stream(json.split("[,，、]"))
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .forEach(out::add);
        }
        return new ArrayList<>(out);
    }

    /**
     * 压成单行 —— 台词里只要有换行，导出后就会被导入侧的**行级**正则切成两条，
     * 「导出→导入」闭环立刻破相（一条台词变成「前半句被当对白 + 后半句被当未分类」）。
     */
    private static String singleLine(String s) {
        if (s == null) {
            return "";
        }
        return s.replaceAll("[\\r\\n]+", " ").replaceAll("\\s{2,}", " ").trim();
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
