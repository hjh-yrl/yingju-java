/* [v305] 项目体检引擎。
 *
 * 🔴 这个类的存在理由：让助手「算」而不是「猜」。
 *
 * 之前助手被问「哪个资产角色要优化」时，只能临时调 query_assets 捞几十条数据回来，
 * 然后靠模型自己从里面找问题 —— 数据一多就编，而且编的时候语气一样自信。
 * 模型没有稳定的判据，用户没法信。所以把「判定」从模型手里拿走，交给规则：
 * 这里是纯 SQL + 纯规则，不调模型、不花积分、几百毫秒返回确定结论。
 * 模型只负责把结论翻译成人话、排优先级、调工具去改。
 *
 * 🔴 判据不是拍脑袋定的 —— 每条都在真实数据上跑过命中率（2026-11-06，全库 102 分镜 / 587 资产 / 179 幕）：
 *
 *   保留（有效信号）：
 *     A1 分镜 asset_map 为空            102/102     → 全库没有一条分镜绑了资产，P0
 *     A2 done 但无配图/视频              21/21      → 状态说完成、产物没有，P0
 *     A3 video_status=failed             5/102     → P1
 *     A4 资产 review_status=draft        53/587    → 9%，有效少数派，P1
 *     A5 幕 dialogues 为空               28/179    → 16%，P2
 *     A6 场地/道具缺主图                 场地 64/92 缺、但 28 有图 → 真差距，P2（需前置条件）
 *     A7 集有幕但无分镜                  56/72     → 比例太高，只给 P2
 *
 *   废弃（明确不要实现，别再「补回来」）：
 *     ✗ 人物缺 ref_images     150/172 = 87%  常态不是问题，报了就是把用户淹没
 *     ✗ 分镜缺 prompt_image    91/102 = 89%  该字段已被 visual_description 取代，基本没在用
 *     ✗ 幕 characters 为空       0/179 =  0%  恒不命中，等于没这条规则
 *
 * 🔴 [v306] 剧本专项（S 系列）同样先量后写，四条原定规则里三条被否，理由都不是命中率而是「算不出来 / 算了没意义」：
 *
 *   落地：
 *     S1 幕里点了名的角色没有资产        41/152 幕 = 27%（引用级 111/542 = 20.5%）→ P1
 *        含平台人像库口径重算过，仍是 27%，不是被漏算压低的假信号
 *     S2 说话人不在本幕角色表里           8/129 幕 = 6.2%（引用级 8/457 = 1.8%）→ P1
 *        量级小但**每条都会直接做错画面**（人和声音对不上），所以给 P1 不给 P2
 *     S3 单条台词超长（>60 字）           9/130 幕 = 6.9%（16/518 条 = 3.1%）→ P1
 *        中文 TTS 每秒约 4~5 字，60 字就是 12 秒以上，一个镜头根本放不下；而且口型和时长都会崩
 *
 *   否决：
 *     ✗ 前 3 秒无冲突         算不出来。scripts.content 只有 {title, logline, outline}，**没有任何时间轴**，
 *                            做这条只能让模型读一遍大纲猜 —— 那就退回「猜」了，正是本类要消灭的东西
 *     ✗ 集缺 logline/core_conflict   49/78 = 63%，且**整项目全缺**（5 个项目 3/3、2/2 全空）→ 是「没生成大纲」的
 *                            中间态，不是问题。且 logline 只在重生成时进 prompt，core_conflict 纯展示，不影响出片
 *     ✗ 废话台词占比          <=4 字的只有 2.3%，且 p50=25 字、p90=48 字，数据本身健康 → 报了全是噪音
 *
 *   教训：命中率 >80% 或 =0% 的判据必须废弃。规则要能筛出「少数派」才有意义，
 *        否则助手一打开就是满屏红，用户当场不再相信它。
 *        另外**算不出来就别硬做**：让模型代劳等于把确定性判据换成概率猜测，宁可这条不做。
 */
package com.yingju.service.audit;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yingju.entity.Asset;
// [v307] A4 需要带出 imageId，才能让模型拼出合法的 review_asset_image 调用
import com.yingju.entity.AssetImage;
import com.yingju.entity.Episode;
import com.yingju.entity.Project;
import com.yingju.entity.Scene;
import com.yingju.entity.Shot;
// [v307] 同上
import com.yingju.mapper.AssetImageMapper;
import com.yingju.mapper.AssetMapper;
import com.yingju.mapper.EpisodeMapper;
import com.yingju.mapper.SceneMapper;
import com.yingju.mapper.ShotMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Slf4j
@Service
@RequiredArgsConstructor
public class ProjectAuditService {

    private final AssetMapper assetMapper;
    // [v307] 新增：A4 要判「草稿资产到底有没有候选图」，才能决定给 review_asset_image 还是 generate_assets_batch
    private final AssetImageMapper assetImageMapper;
    private final ShotMapper shotMapper;
    private final SceneMapper sceneMapper;
    private final EpisodeMapper episodeMapper;
    /** 只用来解析 scenes.characters / scenes.dialogues 两个 JSON 列，不注册成 Bean */
    private static final ObjectMapper JSON = new ObjectMapper();

    /** 严重度，按 ordinal 越小越急 */
    public enum Severity { P0, P1, P2 }

    /** 体检域，供「只看资产 / 只看剧本」过滤 */
    public enum Domain { script, asset, shot }

    /**
     * 一条体检结论。
     *
     * @param objectName 给人看的对象名（角色名 / 第几集第几幕 / 集号），模型直接拿它说话，不用再查
     * @param unit       数量单位（"个" / "集" / "幕"）。拼「N 个 · xxx」时用它对，
     *                   否则会出现「19 个 · 这一集有 4 幕」这种自相矛盾的文案（v305b 实测踩到）
     * @param toolName   能修这条问题的工具名（对应 AssistantToolRegistry），模型解释完可以直接动手
     * @param fixArgs    [v307] 该工具除主键外还需要的额外必填参数（如 review_asset_image 要 imageId）。
     *                   🔴 只有 objectId 一个键装不下所有工具：实测 A4 标了 review_asset_image，
     *                   但它必填 assetId+imageId，体检只给资产 ID → 模型拼不出合法调用，只能回「做不到」。
     *                   这里把额外键直接带出去，模型不用二次查询就能组装参数。
     */
    public record Issue(Domain domain,
                        Severity severity,
                        String code,
                        String objectId,
                        String objectName,
                        String unit,
                        String fact,
                        String suggest,
                        String toolName,
                        Map<String, Object> fixArgs) {

        /** 兼容旧调用（绝大多数规则只需要主键） */
        public Issue(Domain domain, Severity severity, String code, String objectId, String objectName,
                     String unit, String fact, String suggest, String toolName) {
            this(domain, severity, code, objectId, objectName, unit, fact, suggest, toolName, null);
        }
    }

    public record Report(String projectId,
                         String projectName,
                         List<Issue> issues,
                         Map<String, Integer> summary) {
    }

    /**
     * 跑一次完整体检。
     *
     * <p>🔴 调用方负责先做归属校验（ProjectService.requireOwned）—— 本类只算，不管权限。
     */
    public Report audit(String projectId, String projectName, Domain onlyDomain, Severity onlySeverity) {
        List<Issue> all = new ArrayList<>();
        /* 单条规则炸了不能拖垮整份体检：用户要的是「其余问题都告诉我」，
           而不是因为一条 SQL 报错就什么都看不到 */
        safe(all, () -> shotsWithoutAssetMap(projectId));
        safe(all, () -> doneButNoOutput(projectId));
        safe(all, () -> failedVideos(projectId));
        safe(all, () -> unreviewedAssets(projectId));
        /* [v307] scenesWithoutDialogue（A5）已废弃，见该规则位置的说明 */
        safe(all, () -> assetsWithoutImage(projectId));
        safe(all, () -> episodeNoShots(projectId));
        /* [v306] 剧本专项：按「会不会做错画面」来定，不按数量定 */
        safe(all, () -> rolesWithoutAsset(projectId));
        safe(all, () -> speakersNotInScene(projectId));
        safe(all, () -> tooLongDialogues(projectId));

        List<Issue> filtered = all.stream()
                .filter(i -> onlyDomain == null || i.domain() == onlyDomain)
                .filter(i -> onlySeverity == null || i.severity() == onlySeverity)
                /* 排序：先按严重度，再按域。模型拿到就是有优先级的清单，不用自己排 */
                .sorted(Comparator.comparing(Issue::severity).thenComparing(Issue::domain))
                .toList();

        Map<String, Integer> summary = new LinkedHashMap<>();
        for (Severity s : Severity.values()) {
            summary.put(s.name(), (int) filtered.stream().filter(i -> i.severity() == s).count());
        }
        summary.put("total", filtered.size());
        return new Report(projectId, projectName, filtered, summary);
    }

    private void safe(List<Issue> out, java.util.function.Supplier<List<Issue>> rule) {
        try {
            out.addAll(rule.get());
        } catch (Exception e) {
            log.warn("[v305] 体检规则执行失败，跳过该条：{}", e.toString());
        }
    }

    /* ==================== A1：分镜没挂资产参考图（P0） ==================== */

    /**
     * [v307] 🔴 判定字段必须是 ref_images，不是 asset_map。
     *
     * <p>踩坑记录：v305 第一版判 {@code shots.asset_map}，理由是「assetId 映射」字段名看起来才对。
     * 实测全库 102 条 asset_map <b>100% 为空</b>，而 ref_images 有 43 条有值 ——
     * 因为分镜页挂资产实际写的是 {@code ref_images}（见 ShotMakePanel 的 refImages PATCH）。
     * 后果：这条 P0 天天误报「14 个分镜没绑资产」，用户照着修却修不动，
     * 与此同时**真挂了资产的镜也被判成没挂**。假阳性比漏报更伤信任。
     *
     * <p>🔴 判空必须五种形态齐全：NULL / '' / '[]' / '{}' / 'null'。
     *
     * <p>🔴 toolName 置空：助手没有「给分镜挂参考图」的工具（ref_images 是走分镜页的
     * 图片选择链路写入的，涉及素材库/人像库/首尾帧多来源）。硬塞一个做不到的工具名
     * 只会让模型当场回「我做不到」，所以这里明确标成「需手动处理」，由前端给出跳转。
     */
    private List<Issue> shotsWithoutAssetMap(String projectId) {
        List<Shot> shots = shotMapper.selectList(new LambdaQueryWrapper<Shot>()
                .eq(Shot::getProjectId, projectId));
        List<Issue> out = new ArrayList<>();
        for (Shot s : shots) {
            if (!isJsonEmpty(s.getRefImages())) {
                continue;
            }
            out.add(new Issue(Domain.shot, Severity.P0, "A1",
                    s.getId(), shotLabel(s), "个",
                    "没有挂任何资产参考图",
                    "到分镜页给这个镜头选上人物/场地/道具参考图，画面里角色长相才能前后一致",
                    ""));
        }
        return out;
    }

    /* ==================== A2：状态已 done 但产物缺失（P0） ==================== */

    /**
     * 状态说完成、产物却没有 —— 用户以为做完了，实际拿不到东西。
     * 实测：21 个 done 分镜，21 个无配图、20 个无视频。
     */
    private List<Issue> doneButNoOutput(String projectId) {
        List<Shot> shots = shotMapper.selectList(new LambdaQueryWrapper<Shot>()
                .eq(Shot::getProjectId, projectId)
                .eq(Shot::getStatus, "done"));
        List<Issue> out = new ArrayList<>();
        for (Shot s : shots) {
            boolean noImg = isBlank(s.getImageUrl());
            boolean noVid = isBlank(s.getVideoUrl());
            if (!noImg && !noVid) {
                continue;
            }
            String missing = noImg && noVid ? "配图和视频都没有" : (noImg ? "配图没有" : "视频没有");
            out.add(new Issue(Domain.shot, Severity.P0, "A2",
                    s.getId(), shotLabel(s), "个",
                    "状态标为已完成，但" + missing + "——产物是空的",
                    "重新生成该镜的配图/视频，或把状态改回待处理",
                    noImg ? "regenerate_shot" : "generate_shot_video"));
        }
        return out;
    }

    /* ==================== A3：视频生成失败（P1） ==================== */

    private List<Issue> failedVideos(String projectId) {
        List<Shot> shots = shotMapper.selectList(new LambdaQueryWrapper<Shot>()
                .eq(Shot::getProjectId, projectId)
                .eq(Shot::getVideoStatus, "failed"));
        List<Issue> out = new ArrayList<>();
        for (Shot s : shots) {
            /* 把上游真实失败原因带上：用户拿这句话就能判断是提示词问题还是额度问题 */
            String why = isBlank(s.getVideoError()) ? "" : "，失败原因：" + brief(s.getVideoError(), 120);
            out.add(new Issue(Domain.shot, Severity.P1, "A3",
                    s.getId(), shotLabel(s), "个",
                    "视频生成失败" + why,
                    "按失败原因修正后重试；若反复失败先别继续，避免反复烧积分",
                    "generate_shot_video"));
        }
        return out;
    }

    /* ==================== A4：资产还没审核（P1） ==================== */

    /**
     * 草稿态资产不会进入下游。实测 587 条里 53 条 draft（9%）—— 有效的少数派。
     *
     * <p>[v307 自检] 🔴 必须按「有没有图」拆成<b>两个独立规则码</b>，不能一律说「去审核」：
     * 实测 53 条草稿里 <b>29 条根本没有图</b>（asset_images 里没有行），
     * 对它们说「批准这张图」是空话 —— {@code review_asset_image} 必填 imageId，
     * 而没有图就取不到 imageId，模型必然报「缺少 imageId」。
     *
     * <p>🔴 为什么要拆 code（A4a / A4b）而不是同一个 A4 里带两种 fixWith：
     * 体检结果是<b>按 code 聚合</b>的（一个 code 一条任务），聚合时取 <b>第一条</b>的
     * fixWith 当整组的修法。同一个 code 混两种工具 ⇒ 拿哪个取决于数据行的先后顺序 ——
     * 实测自检就是这里挂了：有图那条排在前面时整组标成 review_asset_image，
     * 没图的资产被引导去「批准一张不存在的图」；换个项目顺序反过来，
     * 同一个 code 在不同项目给出不同工具（跨项目漂移）。
     * 这不是聚合写坏了，是「一个 code 只能有一种语义」这条约束被违反了。
     */
    private List<Issue> unreviewedAssets(String projectId) {
        List<Asset> assets = assetMapper.selectList(new LambdaQueryWrapper<Asset>()
                .eq(Asset::getProjectId, projectId)
                .eq(Asset::getReviewStatus, "draft"));
        if (assets.isEmpty()) {
            return List.of();
        }
        /* 一次性把候选图捞出来，避免每条都查一次库 */
        Map<String, String> firstImageByAsset = new LinkedHashMap<>();
        List<AssetImage> imgs = assetImageMapper.selectList(new LambdaQueryWrapper<AssetImage>()
                .in(AssetImage::getAssetId, assets.stream().map(Asset::getId).toList())
                .orderByDesc(AssetImage::getCreatedAt));
        for (AssetImage img : imgs) {
            firstImageByAsset.putIfAbsent(img.getAssetId(), img.getId());
        }

        List<Issue> out = new ArrayList<>();
        for (Asset a : assets) {
            String imageId = firstImageByAsset.get(a.getId());
            if (imageId == null) {
                /* 没有候选图：先出图，别让用户去点一个不存在的「批准」。
                   🔴 独立码 A4b：这条的修法是「出图」，与 A4a「审核」是两件事 */
                out.add(new Issue(Domain.asset, Severity.P1, "A4b",
                        a.getId(), assetLabel(a), "个",
                        kindLabel(a.getKind()) + "资产还没有任何图，谈不上审核",
                        "先生成一张主图，确认形象满意后再批准；不然这个资产在分镜里用不了",
                        "generate_assets_batch"));
            } else {
                /* 有候选图：能直接批准。🔴 imageId 必须带出去，否则模型拼不出合法调用。
                   🔴 独立码 A4a：与 A4b 的修法不同，必须能各自聚合 */
                out.add(new Issue(Domain.asset, Severity.P1, "A4a",
                        a.getId(), assetLabel(a), "个",
                        kindLabel(a.getKind()) + "资产还是草稿状态，有一张候选图待审核",
                        "确认这张图没问题就批准；不满意就重绘，别让草稿流到成片里",
                        "review_asset_image",
                        Map.of("imageId", imageId)));
            }
        }
        return out;
    }

    /* ==================== A5「这一幕没有台词」：已废弃（v307） ==================== */

    /**
     * 🔴 [v307] 这条规则整个移除，不要加回来。三条独立的否决理由，任一条都足够：
     *
     * <p>1. <b>查错了字段。</b> 它判的是 {@code scenes.dialogues}，但配音链路
     *    （VoiceService / DigitalHumanFlowService）读的是 {@code shots.dialogue}。
     *    实测有 7 幕「幕层没台词、分镜层有台词」—— 报它们是纯粹的噪音。
     * <p>2. <b>修不了。</b> 当初写的修法是 update_scene，但 dialogues 既不在
     *    SceneUpdateReq 里、也不在前端剧本页的表单里（剧本页只能改 content 一段纯文本）。
     *    模型照着修只会回「我做不到」。
     * <p>3. <b>信号本身不成立。</b> 空镜、纯动作戏本来就该没有台词；且即便要补，
     *    用户实际操作路径是在剧本页改 content，而不是填结构化对白。
     *
     * <p>要重新启用，先解决「台词到底以哪个字段为准」这个前置问题（见 S3 的 v307 说明）。
     */

    /* ==================== A6：场地/道具缺主图（P2，带前置条件） ==================== */

    /**
     * 🔴 前置条件不能省：只在「这个项目已经有资产图了」时才报。
     *
     * <p>不加这个条件，刚建的空项目会一次报出几百条「缺主图」—— 用户看到的是一片红，
     * 而实际上他只是还没开始生成而已。这不是问题，是正常进度。
     * 实测：场地 92 条里 64 条缺、但 28 条有图 → 说明生成流程是被用过的，缺的确实是差距。
     *
     * <p>人物不在此列：人物缺图已被废弃（87% 命中，是常态）。
     */
    private List<Issue> assetsWithoutImage(String projectId) {
        List<Asset> all = assetMapper.selectList(new LambdaQueryWrapper<Asset>()
                .eq(Asset::getProjectId, projectId));
        if (all.isEmpty()) {
            return List.of();
        }
        boolean anyImage = all.stream().anyMatch(a -> !isBlank(a.getImageUrl()));
        if (!anyImage) {
            /* 一张图都没有 = 还没开始生成，不是问题 */
            return List.of();
        }
        List<Issue> out = new ArrayList<>();
        for (Asset a : all) {
            String kind = a.getKind();
            /* 人物、以及非场地/道具的其它类型一律跳过 */
            if (!"场地".equals(kind) && !"道具".equals(kind)) {
                continue;
            }
            if (!isBlank(a.getImageUrl())) {
                continue;
            }
            /* 🔴 [v305b] code 必须按 kind 分开：场地和道具合成一条时，
               聚合后的文案只会取第一条的措辞，出现「274 个 · 道具还没有主图」
               但样本里混着场地的自相矛盾（实测踩到）。分开后口径才对得上。 */
            String code = "场地".equals(kind) ? "A6a" : "A6b";
            out.add(new Issue(Domain.asset, Severity.P2, code,
                    a.getId(), assetLabel(a), "个",
                    kind + "还没有主图",
                    "生成一张主图，否则这个" + kind + "在分镜里没法稳定出现",
                    "generate_assets_batch"));
        }
        return out;
    }
    /* ==================== A7：剧集有幕但完全没有分镜（P2） ==================== */

    /**
     * 实测 56/72（78%）—— 比例太高，说明「拆完幕还没做分镜」是常见中间态，
     * 不是异常。所以只给 P2 且按「集」聚合（不是每幕一条），避免刷屏。
     */
    private List<Issue> episodeNoShots(String projectId) {
        List<Episode> eps = episodeMapper.selectList(new LambdaQueryWrapper<Episode>()
                .eq(Episode::getProjectId, projectId));
        if (eps.isEmpty()) {
            return List.of();
        }
        List<Shot> shots = shotMapper.selectList(new LambdaQueryWrapper<Shot>()
                .eq(Shot::getProjectId, projectId)
                .select(Shot::getSceneId));
        java.util.Set<String> scenesWithShot = new java.util.HashSet<>();
        for (Shot s : shots) {
            if (s.getSceneId() != null) {
                scenesWithShot.add(s.getSceneId());
            }
        }
        List<Issue> out = new ArrayList<>();
        for (Episode e : eps) {
            List<Scene> scenes = sceneMapper.selectList(new LambdaQueryWrapper<Scene>()
                    .eq(Scene::getEpisodeId, e.getId()));
            if (scenes.isEmpty()) {
                continue;
            }
            boolean any = scenes.stream().anyMatch(sc -> scenesWithShot.contains(sc.getId()));
            if (any) {
                continue;
            }
            out.add(new Issue(Domain.script, Severity.P2, "A7",
                    e.getId(), "第" + e.getEpisodeNo() + "集"
                            + (isBlank(e.getTitle()) ? "" : "「" + brief(e.getTitle(), 20) + "」"), "集",
                    "有台词有幕了，但一个分镜都还没拆",
                    "按剧本生成本集分镜，否则后面没有画面可生成",
                    "generate_storyboard"));
        }
        return out;
    }

    /* ==================== S1：幕里点了名的角色，资产库里没有（P1） ==================== */

    /**
     * 🔴 口径必须包含平台人像库（{@code project_id IS NULL}），否则会把「用人像库里的角色」误判成「没建资产」。
     * 实测含平台库口径后仍是 41/152 幕 = 27%，说明这不是口径压出来的假信号。
     *
     * <p>🔴 只匹配**根角色**（{@code role_id IS NULL}）：人物的三级模型是
     * 「根角色 → 年龄段 → 造型」，只有根角色的 name 是角色名；
     * 造型叫「主造型」「造型2」，拿它来匹配等于没匹配。
     *
     * <p>为什么是 P1 而不是 P2：台词里点了名的角色没有形象，这一幕就只能出空镜或者猜一个脸，
     * 生成出来的画面和剧本是两个人 —— 直接影响出片，不是「建议优化」。
     */
    private List<Issue> rolesWithoutAsset(String projectId) {
        List<Episode> eps = episodeMapper.selectList(new LambdaQueryWrapper<Episode>()
                .eq(Episode::getProjectId, projectId));
        if (eps.isEmpty()) {
            return List.of();
        }
        Set<String> lib = roleNameLibrary(projectId);
        Map<String, Episode> epById = new LinkedHashMap<>();
        for (Episode e : eps) {
            epById.put(e.getId(), e);
        }
        List<Scene> scenes = sceneMapper.selectList(new LambdaQueryWrapper<Scene>()
                .in(Scene::getEpisodeId, eps.stream().map(Episode::getId).toList()));

        List<Issue> out = new ArrayList<>();
        /* [v307 自检] 角色名 → 出现过的幕列表（按名字去重聚合，见下面说明） */
        Map<String, List<Scene>> missingRoles = new LinkedHashMap<>();
        for (Scene sc : scenes) {
            List<String> chars = jsonStringArray(sc.getCharacters());
            if (chars.isEmpty()) {
                continue;
            }
            List<String> missing = new ArrayList<>();
            for (String n : chars) {
                if (!n.isBlank() && !lib.contains(n)) {
                    missing.add(n);
                }
            }
            if (missing.isEmpty()) {
                continue;
            }
            /* [v307 自检] 🔴 改成「每个角色一条，按角色名去重」，而不是「每幕一条」。
               两个约束同时要满足：
               ① 修法是 create_asset，它必填 name（角色名）→ 必须把角色名做成一条独立 issue，
                  否则合成「苏薇、老周…」时模型拿不到要建的到底是哪个名字，只能反问用户 = 修不了；
               ② 同一个角色常出现在很多幕（实测「苏薇」跨 4 幕）→ 按名字聚合，不能每幕刷一条，
                  否则一个角色能刷出几十行，用户看到的全是重复。
               所以按 roleName 归组，objectId 取第一次出现的幕（仅用于定位）。 */
            for (String roleName : missing) {
                missingRoles.computeIfAbsent(roleName, k -> new ArrayList<>()).add(sc);
            }
        }
        for (var e : missingRoles.entrySet()) {
            String roleName = e.getKey();
            List<Scene> where = e.getValue();
            Scene first = where.get(0);
            out.add(new Issue(Domain.script, Severity.P1, "S1",
                    first.getId(), roleName, "个",
                    "角色「" + roleName + "」在资产库里不存在，出现在 " + where.size() + " 幕",
                    "给这个角色建一个人物资产并出图，否则它在这几幕里没法稳定出现，只能出空镜或临时猜脸",
                    /* 修法必须是 create_asset：资产还不存在，generate_assets_batch 只认已有资产 ID。
                       角色名由 objectName 带出。🔴 kind 必须显式给出：create_asset 的必填键是
                       name + kind，只给名字模型还得自己猜分类（可能建成场地），fixArgs 里写死「人物」。 */
                    "create_asset",
                    Map.of("kind", "人物")));
        }
        return out;
    }

    /* ==================== S2：说话人不在本幕角色表里（P1） ==================== */

    /**
     * 实测 8/129 幕 = 6.2%（引用级 8/457 = 1.8%）—— 量小但每一条都会让画面和声音对不上，
     * 所以给 P1。旁白/画外音/众人这类**不是实体角色**的 speaker 必须排除，否则误报会淹掉真信号。
     */
    private List<Issue> speakersNotInScene(String projectId) {
        List<Episode> eps = episodeMapper.selectList(new LambdaQueryWrapper<Episode>()
                .eq(Episode::getProjectId, projectId));
        if (eps.isEmpty()) {
            return List.of();
        }
        Map<String, Episode> epById = new LinkedHashMap<>();
        for (Episode e : eps) {
            epById.put(e.getId(), e);
        }
        List<Scene> scenes = sceneMapper.selectList(new LambdaQueryWrapper<Scene>()
                .in(Scene::getEpisodeId, eps.stream().map(Episode::getId).toList()));

        List<Issue> out = new ArrayList<>();
        for (Scene sc : scenes) {
            List<String> chars = jsonStringArray(sc.getCharacters());
            List<String> speakers = dialogueSpeakers(sc.getDialogues());
            if (chars.isEmpty() || speakers.isEmpty()) {
                continue;
            }
            Set<String> onStage = new HashSet<>(chars);
            Set<String> stray = new LinkedHashSet<>();
            for (String sp : speakers) {
                if (isNonEntitySpeaker(sp)) {
                    continue;
                }
                if (!onStage.contains(sp)) {
                    stray.add(sp);
                }
            }
            if (stray.isEmpty()) {
                continue;
            }
            out.add(new Issue(Domain.script, Severity.P1, "S2",
                    sc.getId(), sceneLabel(sc, epById), "幕",
                    "「" + String.join("、", stray) + "」在这一幕有台词，但没被列进本幕角色",
                    "把说话人补进这一幕的角色清单；否则配音有了、画面里却没有这个人",
                    "update_scene"));
        }
        return out;
    }

    /* ==================== S3：单条台词太长，一个镜头放不下（P1） ==================== */

    /**
     * 阈值 60 字：中文 TTS 每秒约 4~5 字，60 字≈12 秒以上，而分镜里单个镜头的时长上限默认 18 秒、
     * 均值更短，再叠加动作和镜头运动就必然超时，口型也会崩。
     *
     * <p>实测 16/518 条 = 3.1%，落在 9 个幕里。刻意不用「平均台词长度」这类指标 ——
     * 全库 p50=25 字、p90=48 字，整体是健康的，只有长尾那几条真会出问题。
     */
    private static final int DLG_TOO_LONG = 60;

    private List<Issue> tooLongDialogues(String projectId) {
        /* [v307] 🔴 判定字段从 scenes.dialogues 改成 shots.dialogue。
         *
         * v306 版查的是幕层 dialogues，理由是「台词天然属于幕」。但实测发现：
         * 真正被 TTS 念出来的是 {@code shots.dialogue}（见 VoiceService/DigitalHumanFlowService
         * 全部读 shot.getDialogue()），而 scenes.dialogues 只被体检、版本统计、Word 导出三处读取，
         * **从不进配音链路**。结果是：报出来的 16 条幕层长台词，和用户真正听到的口型对不上，
         * 两回事。
         *
         * 改成查分镜层后，还额外解决了「修不了」的问题：dialogue 在
         * EDITABLE_SHOT_FIELDS 白名单里，update_shot 能直接改。
         */
        List<Shot> shots = shotMapper.selectList(new LambdaQueryWrapper<Shot>()
                .eq(Shot::getProjectId, projectId));
        List<Issue> out = new ArrayList<>();
        for (Shot s : shots) {
            int len = visibleLength(s.getDialogue());
            if (len <= DLG_TOO_LONG) {
                continue;
            }
            out.add(new Issue(Domain.script, Severity.P1, "S3",
                    /* 对象名带上本条的真实字数：聚合后样本行会各自显示自己那条的字数，不会互相串 */
                    s.getId(), shotLabel(s) + "（" + len + " 字）", "个",
                    /* [v307] 🔴 fact 里不能带具体字数：聚合后前端会拼成「3 个这句台词 67 字…」，
                       而 3 条台词的长度各不相同，那个 67 只是第一条的 —— 和 v305b 踩过的
                       「聚合取第一条措辞」是同一个坑。字数放 samples 的对象名里，每条各自准确。 */
                    "台词超过 " + DLG_TOO_LONG + " 字，一个镜头念不完",
                    "拆成几条短句、或把这句话分到多个镜头；否则配音能念出来、画面时长和口型会对不上",
                    "update_shot"));
        }
        return out;
    }

    /* ==================== 剧本专项工具方法 ==================== */

    /**
     * 项目内可用作「角色名」的集合 = 本项目的根角色 + 平台人像库的根角色。
     *
     * <p>🔴 平台人像库 {@code project_id IS NULL} 必须算进来：用户完全可能直接挑平台角色来用，
     * 漏了它就会把「已经能用的角色」报成「没建资产」。
     */
    private Set<String> roleNameLibrary(String projectId) {
        Set<String> lib = new HashSet<>();
        List<Asset> own = assetMapper.selectList(new LambdaQueryWrapper<Asset>()
                .eq(Asset::getProjectId, projectId)
                .eq(Asset::getKind, "人物")
                .isNull(Asset::getRoleId)
                .select(Asset::getName));
        for (Asset a : own) {
            if (!isBlank(a.getName())) {
                lib.add(a.getName().trim());
            }
        }
        List<Asset> platform = assetMapper.selectList(new LambdaQueryWrapper<Asset>()
                .isNull(Asset::getProjectId)
                .eq(Asset::getKind, "人物")
                .isNull(Asset::getRoleId)
                .select(Asset::getName));
        for (Asset a : platform) {
            if (!isBlank(a.getName())) {
                lib.add(a.getName().trim());
            }
        }
        return lib;
    }

    /** scenes.characters 形如 ["李云龙", "赵刚"] */
    private static List<String> jsonStringArray(String json) {
        JsonNode n = parseJson(json);
        if (n == null || !n.isArray()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (JsonNode x : n) {
            String s = x.isTextual() ? x.asText() : "";
            if (!s.isBlank()) {
                out.add(s.trim());
            }
        }
        return out;
    }

    /** scenes.dialogues 形如 [{"line": "...", "speaker": "..."}] */
    private static List<String> dialogueSpeakers(String json) {
        JsonNode n = parseJson(json);
        if (n == null || !n.isArray()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (JsonNode d : n) {
            String sp = d.path("speaker").asText("").trim();
            if (!sp.isEmpty()) {
                out.add(sp);
            }
        }
        return out;
    }

    /** 不是「实体角色」的 speaker：没有脸，不该要求它出现在角色表里 */
    private static boolean isNonEntitySpeaker(String sp) {
        return switch (sp) {
            case "旁白", "画外音", "内心", "内心独白", "字幕", "众人", "全班",
                 "全场", "群众", "广播", "电话音", "系统音", "VO", "" -> true;
            default -> false;
        };
    }

    /** 只数「看得见的字」，标点和空白不算 —— 否则一串「……」也能凑够长度 */
    private static int visibleLength(String s) {
        if (s == null) {
            return 0;
        }
        int n = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isWhitespace(c)) {
                continue;
            }
            if ("，。！？、…—·,.!?;:；：\"'“”‘’()（）[]【】《》".indexOf(c) >= 0) {
                continue;
            }
            n++;
        }
        return n;
    }

    private static JsonNode parseJson(String json) {
        if (json == null) {
            return null;
        }
        String t = json.trim();
        if (t.isEmpty() || "null".equals(t)) {
            return null;
        }
        try {
            return JSON.readTree(t);
        } catch (Exception e) {
            /* 脏数据不能让整条规则炸掉，静默跳过 —— safe() 里再兜一层 */
            return null;
        }
    }

    private static String sceneLabel(Scene sc, Map<String, Episode> epById) {
        Episode e = epById.get(sc.getEpisodeId());
        String epNo = e == null ? "?" : String.valueOf(e.getEpisodeNo());
        return "第" + epNo + "集 第" + (sc.getSceneNo() == null ? "?" : sc.getSceneNo()) + "幕"
                + (isBlank(sc.getTitle()) ? "" : "「" + brief(sc.getTitle(), 20) + "」");
    }

    /* ==================== 工具方法 ==================== */

    /**
     * 🔴 判 JSON 字段是否为空，五种形态缺一不可。
     * 只判 NULL/''/'[]' 会把 '{}' 当成有内容 —— 实测漏报 100%。
     */
    static boolean isJsonEmpty(String v) {
        if (v == null) {
            return true;
        }
        String t = v.trim();
        return t.isEmpty() || "[]".equals(t) || "{}".equals(t) || "null".equals(t);
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }

    private static String brief(String s, int max) {
        if (s == null) {
            return "";
        }
        String one = s.replaceAll("\\s+", " ").trim();
        return one.length() <= max ? one : one.substring(0, max) + "…";
    }

    private static String kindLabel(String kind) {
        return isBlank(kind) ? "" : kind;
    }

    private static String assetLabel(Asset a) {
        String kind = kindLabel(a.getKind());
        String name = isBlank(a.getName()) ? "（未命名）" : brief(a.getName(), 24);
        return isBlank(kind) ? name : kind + "「" + name + "」";
    }

    private static String shotLabel(Shot s) {
        StringBuilder sb = new StringBuilder();
        sb.append("第").append(s.getSceneNo() == null ? "?" : s.getSceneNo()).append("幕");
        sb.append(" 第").append(s.getShotNo() == null ? "?" : s.getShotNo()).append("镜");
        if (!isBlank(s.getTitle())) {
            sb.append("「").append(brief(s.getTitle(), 18)).append("」");
        }
        return sb.toString();
    }
}
