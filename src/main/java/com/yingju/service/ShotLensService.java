package com.yingju.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yingju.common.ApiException;
import com.yingju.dto.Dtos;
import com.yingju.entity.ModelCatalog;
import com.yingju.entity.Shot;
import com.yingju.entity.ShotLens;
import com.yingju.entity.Scene;
import com.yingju.mapper.ModelCatalogMapper;
import com.yingju.mapper.ShotLensMapper;
import com.yingju.mapper.ShotMapper;
import com.yingju.mapper.SceneMapper;
import com.yingju.security.LoginUser;
import com.yingju.service.director.DirectorDict;
import com.yingju.service.director.DirectorRuleValidator;
import com.yingju.util.Secure;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
/* [v160] 镜头落库原子化：原来 delete 旧镜头 + 循环 insert 之间没有事务保护，
   一旦 insert 中途抛异常（生产曾因 shot_lenses 缺 axis/beat/sound_design 列触发
   SQL 1054 → DataAccessException → 503），**旧镜头已删、新镜头没写** →
   用户看到「生成日志成功且有内容，但分镜镜头是空的」。
   加 @Transactional 后整体回滚，最坏情况也只是保留旧数据，绝不出现空窗。 */
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;   // [v174-需求9] 模板变量表（键数超过 Map.of 上限）
import java.util.List;
import java.util.Map;   // [v174-需求9] 提示词模板占位符

/**
 * [v89] 分镜镜头（一个分镜拆多个镜头 SH01/SH02...）。
 * <p>
 * 用户口径：「SB01 相当于一个分镜，SH01 是 SB01 的分镜镜头」——
 * 列表/生成都是**针对某个分镜**，而不是整个场景的分镜列表。
 * 镜头生成走 LLM（不可用/失败时本地按 3 秒一镜兜底拆分）。
 */
@Service
public class ShotLensService {

    private static final Logger log = LoggerFactory.getLogger(ShotLensService.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    /** 本地兜底：每个镜头默认 3 秒 */
    private static final double DEFAULT_LENS_SEC = 2.0;
    private static final int MAX_LENS = 8;

    /** 本地兜底的景别/运镜模板（轮转使用）。
     *  [v148] 去除原有的「特写」默认项——用户反馈「多了很多无意义的特写」。
     *  改为 6 项里只保留 1 项近景，其余以中景/中近景/全景为主（特写由 LLM 按剧情需要决定）。
     *  [v154] 运镜改为 {@link DirectorDict#MOVEMENT} 枚举值（原「推近/跟拍/拉远」非法）；
     *  并补齐导演表 3 字段：[0]景别 [1]运镜 [2]运镜描述 [3]轴线 [4]节拍 [5]声音设计。 */
    private static final String[][] FALLBACK_TPL = {
            {"全景", "固定", "镜头固定交代环境与人物关系", "-", "铺垫", "环境声"},
            {"中景", "推", "镜头缓缓推近，聚焦人物情绪", "-", "推进", "环境声"},
            {"中近景", "跟", "镜头跟随人物动作平移", "LR", "推进", "音效为主"},
            {"中景", "固定", "镜头稳定交代对话双方", "RL", "冲突", "环境声"},
            {"远景", "拉", "镜头拉远收束画面", "-", "回落", "静场"},
            {"近景", "环绕", "镜头环绕人物，增强张力", "-", "爆发", "音效为主"},
    };

    private final ShotLensMapper lensMapper;
    private final ShotMapper shotMapper;
    private final ModelCatalogMapper catalogMapper;
    private final ModelGatewayService gateway;
    private final ProjectService projectService;
    /* [v138] 镜头生成需要原始剧本内容作为上下文 */
    private final SceneMapper sceneMapper;
    /** [v174-需求9] 分镜镜头生成的提示词模板（node=lens_generate 可后台配置） */
    private final PromptTemplateService promptTemplateService;

    public ShotLensService(ShotLensMapper lensMapper, ShotMapper shotMapper, ModelCatalogMapper catalogMapper,
                           ModelGatewayService gateway, ProjectService projectService, SceneMapper sceneMapper,
                           PromptTemplateService promptTemplateService) {
        this.lensMapper = lensMapper;
        this.shotMapper = shotMapper;
        this.catalogMapper = catalogMapper;
        this.gateway = gateway;
        this.projectService = projectService;
        this.sceneMapper = sceneMapper;
        this.promptTemplateService = promptTemplateService;
    }

    /* ================= 对外接口 ================= */

    /** 某个分镜的镜头列表 */
    public Dtos.ShotLensListResp list(LoginUser user, String shotId) {
        Shot shot = requireShot(shotId, user);
        return new Dtos.ShotLensListResp(listRows(shot.getId()));
    }

    /** 手动新增一个镜头（接在该分镜现有镜头之后） */
    public Dtos.ShotLensDto create(LoginUser user, String shotId) {
        Shot shot = requireShot(shotId, user);
        List<ShotLens> exist = listEntities(shot.getId());
        ShotLens e = new ShotLens();
        e.setId(Secure.uuid());
        e.setShotId(shot.getId());
        e.setProjectId(shot.getProjectId());
        e.setLensNo(exist.size() + 1);
        e.setTitle("镜头 " + (exist.size() + 1));
        e.setShotSize(exist.isEmpty() ? "全景" : "中景");
        e.setCameraPosition("平视");
        e.setCameraMovement("固定");
        e.setMood("");
        e.setCameraDescription("");
        e.setCharacterAction("");
        e.setOriginalDialogue("");
        /* [v154 导演表] 新字段默认值：轴线 -、节拍 推进、声音 环境声 */
        e.setAxis("-");
        e.setBeat("推进");
        e.setSoundDesign("环境声");
        e.setDurationSec(BigDecimal.valueOf(DEFAULT_LENS_SEC).setScale(1, RoundingMode.HALF_UP));
        Date now = new Date();
        e.setCreatedAt(now);
        e.setUpdatedAt(now);
        lensMapper.insert(e);
        return toDto(e);
    }

    /** 编辑某个镜头（只改传入的字段） */
    public Dtos.ShotLensDto update(LoginUser user, String lensId, JsonNode body) {
        ShotLens e = requireLens(lensId, user);
        if (has(body, "title")) e.setTitle(text(body, "title"));
        /* [v154] 景别/机位/运镜一律过枚举归一化，脏值不再落库 */
        if (has(body, "shotSize")) e.setShotSize(DirectorDict.normShotSize(text(body, "shotSize")));
        if (has(body, "cameraPosition")) e.setCameraPosition(DirectorDict.normAngle(text(body, "cameraPosition")));
        if (has(body, "cameraMovement")) e.setCameraMovement(DirectorDict.normMovement(text(body, "cameraMovement")));
        if (has(body, "mood")) e.setMood(text(body, "mood"));
        if (has(body, "cameraDescription")) e.setCameraDescription(text(body, "cameraDescription"));
        if (has(body, "characterAction")) e.setCharacterAction(text(body, "characterAction"));
        /* [v140] 旁白已废除独立字段（前端不再发送 narration），统一放入 originalDialogue */
        if (has(body, "originalDialogue")) e.setOriginalDialogue(text(body, "originalDialogue"));
        /* [v154 导演表] 三个新字段：值做枚举归一化，避免前端/脚本写入脏值 */
        if (has(body, "axis")) e.setAxis(DirectorDict.normAxis(text(body, "axis")));
        if (has(body, "beat")) e.setBeat(DirectorDict.normBeat(text(body, "beat")));
        if (has(body, "soundDesign")) e.setSoundDesign(DirectorDict.normSound(text(body, "soundDesign")));
        if (has(body, "durationSec")) {
            e.setDurationSec(BigDecimal.valueOf(Math.max(0.5, body.get("durationSec").asDouble()))
                    .setScale(1, RoundingMode.HALF_UP));
        }
        if (has(body, "lensNo")) e.setLensNo(body.get("lensNo").asInt());
        e.setUpdatedAt(new Date());
        lensMapper.updateById(e);
        return toDto(e);
    }

    /** 删除某个镜头，并重排序号 */
    public Dtos.OkResp delete(LoginUser user, String lensId) {
        ShotLens e = requireLens(lensId, user);
        lensMapper.deleteById(e.getId());
        renumber(e.getShotId());
        return new Dtos.OkResp(true);
    }

    /**
     * 镜头生成：针对该分镜生成镜头列表（会替换该分镜现有镜头）。
     * count<=0 时按分镜时长 / 3 秒自动决定镜头数；LLM 不可用则本地兜底拆分。
     * <p>[v160] 加事务：delete 旧镜头 + insert 新镜头必须原子。否则 insert 失败时
     * 旧镜头已被删除，表现为「分镜镜头变空」（生产 503 事故的次生伤害）。
     */
    @Transactional
    public Dtos.ShotLensListResp generate(LoginUser user, String shotId, Dtos.ShotLensGenReq req) {
        Shot shot = requireShot(shotId, user);
        double shotDur = shot.getDurationSec() == null || shot.getDurationSec().doubleValue() <= 0
                ? DEFAULT_LENS_SEC : shot.getDurationSec().doubleValue();
        /* [v139] 单个镜头（lens）的目标/最大时长：优先取请求参数（联动镜头会透传分镜生成时的
           镜头时长设置），否则回退默认单镜时长。 */
        double lensAvg = req != null && req.lensAvg() != null && req.lensAvg() > 0
                ? req.lensAvg() : DEFAULT_LENS_SEC;
        double lensMax = req != null && req.lensMax() != null && req.lensMax() > 0
                ? req.lensMax() : Math.max(lensAvg, 6.0);
        int count = req == null || req.count() == null ? 0 : req.count();
        if (count <= 0) {
            count = (int) Math.round(shotDur / Math.max(0.5, lensAvg));
        }
        count = Math.max(1, Math.min(MAX_LENS, count));
        String extra = req == null || req.prompt() == null ? "" : req.prompt().trim();

        /* [v138] 先取出「本分镜对应的剧本片段」——LLM 与本地兜底都以它为唯一内容来源，
           不再把整幕剧本（可能上千字）整段喂进去，避免镜头内容跑出该分镜的剧情范围。 */
        String segment = scriptSegment(shot);

        List<ShotLens> drafts = null;
        ModelCatalog modelRow = resolveChatModel(req == null ? null : req.model());
        if (modelRow != null) {
            try {
                String prompt = buildPrompt(shot, count, extra, segment, lensAvg, lensMax, null);
                ModelGatewayService.ChatResult res = gateway.invokeChat(modelRow, prompt, user.id(), "分镜镜头", null);
                if (res.ok() && !res.simulated() && res.content() != null && !res.content().isBlank()) {
                    drafts = parseLenses(res.content(), count, shotDur, shot, lensMax);
                } else if (!res.ok()) {
                    log.warn("[v89] 镜头生成 LLM 调用失败：{}", res.reason());
                }
            } catch (Exception ex) {
                log.warn("[v89] 镜头生成 LLM 异常，走本地拆分：{}", ex.getMessage());
            }
        }
        if (drafts == null || drafts.isEmpty()) {
            drafts = localSplit(count, shotDur, shot, segment);
        } else {
            /* [v138] 覆盖校验：片段里的对白/旁白一条都不许丢，缺失的按轮转补齐到镜头 */
            ensureCoverage(drafts, segment);
        }
        /* [v138] 镜头信息填写完整：任何字段为空都补上可用默认值，避免前端出现空白行 */
        for (int i = 0; i < drafts.size(); i++) {
            fillBlanks(drafts.get(i), shot, i + 1, lensAvg);
        }
        /* [v148] 台词去重 + 景别矫正 → [v154] 统一迁入 DirectorRuleValidator（12 条硬规则）。
           ⚠️ 顺序铁律：ensureCoverage → DirectorRuleValidator → normalizeDurations。
           校验器不碰 durationSec，所以放在时长归一化之前；反过来则末镜兜底会破坏已校验的时长分布。 */
        boolean firstOfScene = isFirstShotOfScene(shot);
        DirectorRuleValidator.Result vr = DirectorRuleValidator.validate(drafts,
                new DirectorRuleValidator.Ctx(firstOfScene, dialogueLinesOf(segment)));
        for (DirectorRuleValidator.Violation v : vr.autoFixed()) {
            log.info("[v154] 自动修 R{}：镜{}「{}」— {}", v.ruleNo(), v.lensIndex() + 1,
                    slice(nz(v.lensTitle()), 18), v.reason());
        }
        /* [v154 P0-4] 回炉重试：只重生成「违规且无法自动修」的镜头，带失败原因进 prompt。
           预算 2 次/次生成（避免买单多次 LLM）；用尽或失败则退回确定性修复，绝不阻塞生成。 */
        int regenBudget = 2;
        for (DirectorRuleValidator.Violation v : vr.needRegen()) {
            int i = v.lensIndex();
            if (i < 0 || i >= drafts.size()) {
                log.info("[v154] 待回炉 R{}：{}（非单镜问题，跳过）", v.ruleNo(), v.reason());
                continue;
            }
            ShotLens target = drafts.get(i);
            boolean ok = regenBudget > 0 && modelRow != null
                    && regenerateLens(user, modelRow, shot, segment, target, i, drafts.size(), v.reason());
            if (ok) {
                regenBudget--;
                continue;
            }
            fallbackFix(target, v);
            log.info("[v154] 回炉未成，退回确定性修复 R{}：镜{}「{}」— {}", v.ruleNo(), i + 1,
                    slice(nz(target.getTitle()), 18), v.reason());
        }
        /* [v154] 回炉是整镜替换，可能把已 autoFix 的字段改回违规值 → 二次校验只补自动修。
            此处**不再触发回炉**，否则会形成「回炉→违规→回炉」的无限循环与重复计费。 */
        for (DirectorRuleValidator.Violation v : DirectorRuleValidator.revalidateAndFix(drafts,
                new DirectorRuleValidator.Ctx(firstOfScene, dialogueLinesOf(segment)))) {
            log.info("[v154] 二次自动修 R{}：镜{}「{}」— {}", v.ruleNo(), v.lensIndex() + 1,
                    slice(nz(v.lensTitle()), 18), v.reason());
        }
        /* [v147e] 镜头时长归一化：LLM（parseLenses 每镜独立钳制）与本地兜底（localSplit 的 each
           四舍五入到 0.5 倍数）产出的各镜时长总和都可能 ≠ 分镜总时长
           （实测 8 镜 1.5+1.5+2+2+2+2+2.5+2.5=16s ≠ 分镜 15s）→ 模板回退时间行会超出总时长。
           按比例缩放 + 末镜兜底对齐，保证 SUM(duration_sec) == shot.duration_sec。 */
        normalizeDurations(drafts, shotDur);

        /* 替换该分镜现有镜头 */
        lensMapper.delete(new LambdaQueryWrapper<ShotLens>().eq(ShotLens::getShotId, shot.getId()));
        Date now = new Date();
        int no = 1;
        for (ShotLens d : drafts) {
            d.setId(Secure.uuid());
            d.setShotId(shot.getId());
            d.setProjectId(shot.getProjectId());
            d.setLensNo(no++);
            d.setCreatedAt(now);
            d.setUpdatedAt(now);
            lensMapper.insert(d);
        }
        return new Dtos.ShotLensListResp(listRows(shot.getId()));
    }

    /* ================= 内部 ================= */

    private List<ShotLens> listEntities(String shotId) {
        return lensMapper.selectList(new LambdaQueryWrapper<ShotLens>()
                .eq(ShotLens::getShotId, shotId)
                .orderByAsc(ShotLens::getLensNo));
    }

    private List<Dtos.ShotLensDto> listRows(String shotId) {
        List<Dtos.ShotLensDto> out = new ArrayList<>();
        for (ShotLens e : listEntities(shotId)) {
            out.add(toDto(e));
        }
        return out;
    }

    /** 删除后重排 lensNo，保证 SH01/SH02 连续 */
    private void renumber(String shotId) {
        List<ShotLens> rows = listEntities(shotId);
        int i = 1;
        for (ShotLens e : rows) {
            if (e.getLensNo() == null || e.getLensNo() != i) {
                e.setLensNo(i);
                e.setUpdatedAt(new Date());
                lensMapper.updateById(e);
            }
            i++;
        }
    }

    /**
     * [v147e] 镜头时长归一化：保证各镜时长总和 == 分镜总时长。
     * 生成链路各镜时长独立产生，实测可能总和超/欠分镜时长（8 镜 16s vs 分镜 15s），
     * 导致「本镜头总时长：15.0s」与实际累加（模板时间行 0→16.0s）不一致。
     * 算法：先按比例缩放使总和恰好等于 shotDur；缩放后的值四舍五入到 0.1；
     * 末镜取「剩余」兜底，保证累计严格对齐（±0.1 内）。
     */
    private void normalizeDurations(List<ShotLens> drafts, double shotDur) {
        if (drafts == null || drafts.isEmpty()) {
            return;
        }
        double total = 0;
        for (ShotLens d : drafts) {
            double v = d.getDurationSec() == null ? 0 : d.getDurationSec().doubleValue();
            total += Math.max(0, v);
        }
        if (total <= 0) {
            return;
        }
        double scale = shotDur / total;
        double acc = 0;
        for (int i = 0; i < drafts.size(); i++) {
            ShotLens d = drafts.get(i);
            double raw = Math.max(0, d.getDurationSec() == null ? 0 : d.getDurationSec().doubleValue());
            double target = raw * scale;
            double rounded = BigDecimal.valueOf(target).setScale(1, RoundingMode.HALF_UP).doubleValue();
            if (i == drafts.size() - 1) {
                /* 末镜兜底：剩余全部时长，保证累计 == shotDur */
                double remain = Math.round((shotDur - acc) * 10) / 10.0;
                rounded = Math.max(0.5, remain);
            }
            d.setDurationSec(BigDecimal.valueOf(rounded).setScale(1, RoundingMode.HALF_UP));
            acc += rounded;
        }
    }

    /* [v154] dedupeDialogue / normalizeShotSizes 已迁入 DirectorRuleValidator（R11 / R01+R02）；
       本类不再保留旧实现，避免两处口径漂移。 */

    private Shot requireShot(String shotId, LoginUser user) {
        Shot shot = shotMapper.selectById(shotId);
        if (shot == null) {
            throw ApiException.notFound("分镜不存在");
        }
        projectService.requireOwned(shot.getProjectId(), user);
        return shot;
    }

    private ShotLens requireLens(String lensId, LoginUser user) {
        ShotLens e = lensMapper.selectById(lensId);
        if (e == null) {
            throw ApiException.notFound("镜头不存在");
        }
        projectService.requireOwned(e.getProjectId(), user);
        return e;
    }

    private ModelCatalog resolveChatModel(String modelCode) {
        String code = modelCode == null ? "" : modelCode.trim();
        if (!code.isEmpty()) {
            ModelCatalog row = catalogMapper.selectOne(new LambdaQueryWrapper<ModelCatalog>()
                    .eq(ModelCatalog::getModelCode, code)
                    .eq(ModelCatalog::getStatus, "enabled")
                    .last("limit 1"));
            if (row != null) {
                return row;
            }
            /* 指定模型不可用时不报错，退回默认模型（镜头生成属于增强能力，不应阻断） */
            log.warn("[v89] 指定的镜头生成模型不可用，改用默认 chat 模型：{}", code);
        }
        ModelCatalog row = catalogMapper.selectOne(new LambdaQueryWrapper<ModelCatalog>()
                .eq(ModelCatalog::getModelType, "chat")
                .eq(ModelCatalog::getStatus, "enabled")
                .eq(ModelCatalog::getIsDefault, 1)
                .last("limit 1"));
        if (row == null) {
            row = catalogMapper.selectOne(new LambdaQueryWrapper<ModelCatalog>()
                    .eq(ModelCatalog::getModelType, "chat")
                    .eq(ModelCatalog::getStatus, "enabled")
                    .last("limit 1"));
        }
        return row;
    }

    /** [v138] 把**该分镜对应的剧本片段** + 分镜自身字段喂给 LLM，要求拆成 count 个镜头并逐镜给出
     *  机位/运镜/情绪/动作/旁白/对白/时长。
     *  <p>v138 变更：原先贴的是**整幕**剧本（上千字），LLM 会把整幕剧情都塞进这一个分镜的镜头里 →
     *  镜头内容不贴合该分镜；现改为只贴 `scriptSegment(shot)` 切出的片段，并要求
     *  「片段外的情节一律不得出现」「片段内每条对白/旁白都要落到某个镜头」。
     *
     *  <p>[v154] 新增 {@code fixHint}：回炉重试时把上一版的失败原因追加到 prompt 末尾
     *  （{@code null} 表示首次生成）。 */
    private String buildPrompt(Shot shot, int count, String extra, String segment, double lensAvg, double lensMax,
                               String fixHint) {
        double shotDur = shot.getDurationSec() == null ? DEFAULT_LENS_SEC : shot.getDurationSec().doubleValue();
        StringBuilder sb = new StringBuilder();
        sb.append("你是专业短剧摄影指导。请把这**一个分镜**拆解成 ").append(count).append(" 个镜头（机位/运镜层面的拆分）。\n\n");

        if (shot.getSceneId() != null && !shot.getSceneId().isBlank()) {
            Scene scene = sceneMapper.selectById(shot.getSceneId());
            if (scene != null) {
                sb.append("【所属幕】第").append(scene.getSceneNo()).append("幕《").append(nz(scene.getTitle())).append("》\n\n");
            }
        }

        /* [v138] 唯一内容来源：该分镜对应的剧本片段（不是整幕） */
        if (segment != null && !segment.isBlank()) {
            sb.append("【本分镜对应的剧本原文（唯一内容来源，镜头的动作/对白/旁白必须严格取自这里）】\n");
            sb.append(segment).append("\n\n");
        }

        sb.append("【当前分镜已有信息（与上段剧本同源，可参考对齐）】\n");
        sb.append("分镜标题：").append(nz(shot.getTitle())).append('\n');
        sb.append("景别：").append(nz(shot.getShotSize())).append('\n');
        sb.append("运镜：").append(nz(shot.getCameraMovement())).append('\n');
        sb.append("画面描述：").append(nz(shot.getVisualDescription())).append('\n');
        sb.append("运动描述：").append(nz(shot.getMotionDescription())).append('\n');
        sb.append("人物动作：").append(nz(shot.getCharacterAction())).append('\n');
        /* [v138] 分镜自身字段可能越界（分镜生成阶段偶尔把整幕内容并进一个分镜），
           只贴能落在**本片段**里的对白/旁白，避免把片段外情节灌进镜头。
           [v140] 旁白不再单独列字段，改为（旁白）前缀并入原文对白。 */
        String selfLines = inSegmentOnly(shot.getOriginalDialogue(), segment);
        String selfNar = inSegmentOnly(shot.getNarration(), segment);
        if (!selfNar.isEmpty()) {
            selfLines = (selfLines.isEmpty() ? "" : selfLines + "\n") + "（旁白）" + selfNar;
        }
        sb.append("原文对白（含旁白）：").append(selfLines).append("\n\n");

        sb.append("【核心要求】\n");
        sb.append("- 镜头总数必须为 ").append(count).append(" 个\n");
        /* [v139] 镜头时长：单镜目标 lensAvg、最大 lensMax；之和约等于分镜时长 shotDur */
        sb.append("- 各镜头时长之和约 ").append(shotDur).append(" 秒；单镜目标 ").append(lensAvg)
                .append(" 秒、最大 ").append(lensMax)
                .append(" 秒（durationSec 取 0.5 的倍数）\n");
        sb.append("- 机位/景别要有变化与节奏，不要每个镜头都一样\n");
        /* [v139] 语义化标题：禁止机位/序号拼接 */
        sb.append("- **title 必须是语义化的画面标题（如「林深抬手关停光屏」「镜墟影像成形」），严禁「全景·固定」「镜头1」这类机位/序号拼接**\n");
        if (segment != null && !segment.isBlank()) {
            sb.append("- **只允许使用上面「本分镜对应的剧本原文」里的内容，严禁引入该片段之外的情节、人物、场景或台词**\n");
            sb.append("- **剧本原文中的每一条对白与每一条旁白都必须分派到某个镜头，一条都不许遗漏、不许改写、不许缩写**：\n");
            /* [v140] 旁白与对白统一写入 originalDialogue；旁白加（旁白）前缀 */
            sb.append("  - 「角色：台词」原样写入 originalDialogue（保留「角色：」前缀）\n");
            sb.append("  - 「【旁白】xxx」也写入 originalDialogue，前面加「（旁白）」前缀，如「（旁白）2147年深夜...」\n");
            /* [v148] 一条台词只能落在一个镜头：此前实测 LLM 把同一句台词复制到该分镜全部 5 个镜头，
               导致「10 秒分镜的镜头列表里只有一句台词」。 */
            sb.append("- **同一条台词（含同一句旁白）只能出现在一个镜头的 originalDialogue 里，严禁在多个镜头重复出现**\n");
            sb.append("  - 镜头数与台词条数不相等时：**没有台词的镜头 originalDialogue 必须留空字符串 \"\"**，\n");
            sb.append("    用 characterAction / cameraDescription 描写动作与画面，不要靠重复台词占位\n");
            sb.append("  - 若本片段只有 1 条台词而需拆多个镜头，则该台词放在最贴合的 1 个镜头，其余镜头留空\n");
            sb.append("- **characterAction 必须取自片段里的动作/神态描写，禁止凭空编造**\n");
        }
        /* [v148] 景别分配硬约束：此前 LLM 大量堆特写/大特写（实测整项目 90 镜里特写+大特写 18 个、加近景 17 个占 39%），
           用户明确反馈「多了很多无意义的特写」。配额与 normalizeShotSizes 的 size/6 口径保持一致。 */
        int closeUpQuota = count / 6;
        sb.append("- **景别必须克制且服务于叙事**：\n");
        sb.append("  - 对话/陈述类镜头优先用 中景 / 中近景 / 近景，让人和场景关系看得清\n");
        if (closeUpQuota <= 0) {
            sb.append("  - **本次共 ").append(count)
                    .append(" 个镜头，镜头数偏少，一律不要使用 特写 / 大特写**——10 秒左右的短分镜用中景/近景把人物关系讲清即可\n");
        } else {
            sb.append("  - **特写 / 大特写整条列表最多 ").append(closeUpQuota)
                    .append(" 个**，只用在关键情绪点或关键道具（如「手悬停签署区」）；没有关键点时一个都不要用\n");
        }
        sb.append("  - 禁止把「特写」当成默认景别；禁止连续两个镜头用同一个景别；同一空间内不要反复推近到特写\n");
        /* [v154 导演表] 把场面调度从"自由发挥"改为"填枚举表"：字段值域固定，输出可校验、可复用、可回归。
           实测自由文本下 LLM 自创「特写眼睛」「面部特写」「双人中景」「中全景」「缓慢推进」「固定镜头」
           「摇摄」「缓推」等值，无法校验也无法统计——这是「镜头语言差」的直接来源。 */
        sb.append("- **【导演表】以下字段必须严格从给定值域中选取，禁止自创、禁止加修饰词**：\n");
        sb.append("  - shotSize 景别（8 选 1）：").append(DirectorDict.join(DirectorDict.SHOT_SIZE)).append('\n');
        sb.append("  - cameraPosition 机位角度（6 选 1）：").append(DirectorDict.join(DirectorDict.ANGLE)).append('\n');
        sb.append("  - cameraMovement 运镜（9 选 1）：").append(DirectorDict.join(DirectorDict.MOVEMENT)).append('\n');
        sb.append("  - axis 轴线（3 选 1）：LR=画面内主体由左向右 / RL=由右向左 / -=无轴线关系。\n");
        sb.append("    **两人对话的两个镜头必须一正一反（一个 LR 一个 RL）才算正反打**；单人镜、空镜一律用 `-`\n");
        sb.append("  - beat 节拍（5 选 1）：").append(DirectorDict.join(DirectorDict.BEAT))
                .append("（铺垫=交代信息 / 推进=事件推动 / 冲突=对立升级 / 爆发=情绪顶点 / 回落=收束）\n");
        sb.append("  - soundDesign 声音（4 选 1）：").append(DirectorDict.join(DirectorDict.SOUND)).append('\n');
        sb.append("  - **beat=爆发 的镜头景别不得用 大远景/远景/全景（情绪顶不上去），运镜不得用 升降/环绕**\n");
        sb.append("- **每个镜头的字段都要填写完整，禁止留空串**：title / shotSize / cameraPosition / cameraMovement / mood / cameraDescription / characterAction / axis / beat / soundDesign 均不得为空\n");
        if (extra != null && !extra.isEmpty()) {
            sb.append("- 补充要求：").append(extra).append('\n');
        }
        sb.append("\n严格只返回一个 JSON 对象，禁止任何额外文字或 markdown 代码块标记，结构：\n");
        /* [v140] 去掉独立的 narration 字段，旁白通过（旁白）前缀放入 originalDialogue */
        /* [v154] 追加 axis / beat / soundDesign 三个导演表字段 */
        sb.append("{\"lenses\":[{\"title\":\"语义化画面标题\",\"shotSize\":\"景别\",\"cameraPosition\":\"机位角度\",")
                .append("\"cameraMovement\":\"运镜类型\",\"mood\":\"镜头情绪\",\"cameraDescription\":\"运镜描述\",")
                .append("\"characterAction\":\"人物动作\",")
                .append("\"originalDialogue\":\"角色：台词（有旁白时加 （旁白）内容）\",\"durationSec\":3.0,")
                .append("\"axis\":\"LR或RL或-\",\"beat\":\"节拍\",\"soundDesign\":\"声音设计\"}]}");
        if (fixHint != null && !fixHint.isBlank()) {
            sb.append("\n【上一版该镜未通过校验，必须修正】\n").append(fixHint).append('\n');
        }
        /* [v174-需求9] 内置文案 + 后台模板覆盖（node=lens_generate）。
           模板里可用的占位符见下方 tplVars 的键；后台改了模板立即对所有新生成生效。 */
        Map<String, String> tplVars = new LinkedHashMap<>();
        tplVars.put("count", String.valueOf(count));
        tplVars.put("shotDuration", String.valueOf(shotDur));
        tplVars.put("lensAvg", String.valueOf(lensAvg));
        tplVars.put("lensMax", String.valueOf(lensMax));
        tplVars.put("closeUpQuota", String.valueOf(closeUpQuota));
        tplVars.put("segment", segment == null ? "" : segment);
        tplVars.put("shotTitle", nz(shot.getTitle()));
        tplVars.put("shotSize", nz(shot.getShotSize()));
        tplVars.put("cameraMovement", nz(shot.getCameraMovement()));
        tplVars.put("visualDescription", nz(shot.getVisualDescription()));
        tplVars.put("motionDescription", nz(shot.getMotionDescription()));
        tplVars.put("characterAction", nz(shot.getCharacterAction()));
        tplVars.put("dialogue", selfLines == null ? "" : selfLines);
        /* 占位符对齐后台模板：含前缀/换行的整段由 Java 拼好，模板里不做条件判断 */
        tplVars.put("extraPart", (extra == null || extra.isEmpty()) ? "" : "- 补充要求：" + extra + "\n");
        tplVars.put("fixHintPart", (fixHint == null || fixHint.isBlank())
                ? "" : "\n【上一版该镜未通过校验，必须修正】\n" + fixHint + "\n");
        return promptTemplateService.applyOrDefault(PromptTemplateService.NODE_LENS, sb.toString(), tplVars);
    }

    /* ================= [v154 P0-4] 回炉重试：只重生成违规单镜 ================= */

    /**
     * 重新生成单个镜头，带上一版的失败原因。成功后**就地替换** {@code target} 的内容。
     *
     * <p>这里直接复用 {@link #buildPrompt}，把「镜头总数」压成 1、把一个「只能使用该镜台词」的
     * 约束作为 {@code extra} 传入，并用 {@code fixHint} 明确告知上一版哪里没通过校验。
     * 之所以不另写一套精简 prompt：镜头级校验的真实语境（所属幕 / 剧本片段 / 分镜已有信息 /
     * 景别配额 / 枚举值域）都在原 prompt 里，另写会漏，反而更容易生成出格内容。
     *
     * @return true = 已用 LLM 结果替换 target；false = 调用方须退回确定性修复
     */
    private boolean regenerateLens(LoginUser user, ModelCatalog modelRow, Shot shot, String segment,
                                   ShotLens target, int idx, int count, String reason) {
        try {
            String keep = nz(target.getOriginalDialogue()).trim();
            StringBuilder extra = new StringBuilder();
            extra.append("**只输出 1 个镜头，且这个镜头必须承载下面这些台词，不得增删改**：");
            extra.append(keep.isEmpty() ? "（本镜头无台词，originalDialogue 必须留空字符串 \"\"）" : "\n" + keep);
            if (!nz(target.getCameraDescription()).isBlank()) {
                extra.append("\n本镜画面须延续：").append(slice(nz(target.getCameraDescription()), 80));
            }
            String hint = "问题：" + reason
                    + "\n请保持台词与画面事件不变，只修正上述机位/景别/运镜/节拍问题。"
                    + "axis 两人对话须与对手机位相反（LR ↔ RL），单人镜用 -。";
            String prompt = buildPrompt(shot, 1, extra.toString(), segment, target.getDurationSec() == null
                    ? DEFAULT_LENS_SEC : target.getDurationSec().doubleValue(), 30.0, hint);
            ModelGatewayService.ChatResult res = gateway.invokeChat(modelRow, prompt, user.id(), "分镜镜头", null);
            if (!res.ok() || res.simulated() || res.content() == null || res.content().isBlank()) {
                return false;
            }
            List<ShotLens> one = parseLenses(res.content(), 1, target.getDurationSec() == null
                    ? DEFAULT_LENS_SEC : target.getDurationSec().doubleValue(), shot, 30.0);
            if (one.isEmpty()) {
                return false;
            }
            ShotLens n = one.get(0);
            /* 只替换镜头语言相关字段；title 保留原值（回炉不该换标题，否则用户列表跳动），
               台词保留原值（若 LLM 漏了则宁可继续用旧的，也不丢剧本内容）。 */
            target.setShotSize(n.getShotSize());
            target.setCameraPosition(n.getCameraPosition());
            target.setCameraMovement(n.getCameraMovement());
            target.setMood(nz(n.getMood()).isBlank() ? target.getMood() : n.getMood());
            target.setCameraDescription(nz(n.getCameraDescription()).isBlank()
                    ? target.getCameraDescription() : n.getCameraDescription());
            target.setAxis(n.getAxis());
            target.setBeat(n.getBeat());
            target.setSoundDesign(n.getSoundDesign());
            log.info("[v154] 回炉成功：镜{}「{}」— {}", idx + 1, slice(nz(target.getTitle()), 18), reason);
            return true;
        } catch (Exception ex) {
            log.warn("[v154] 回炉异常：{}", ex.getMessage());
            return false;
        }
    }

    /** [v154] 回炉未成时的确定性兜底：按违规原因做最小可用的硬修。 */
    private static void fallbackFix(ShotLens d, DirectorRuleValidator.Violation v) {
        switch (v.ruleNo()) {
            case 5, 6 -> d.setAxis("-".equals(nz(d.getAxis())) ? "LR" : oppositeAxis(d.getAxis()));
            case 8 -> d.setShotSize("近景");
            case 10 -> {
                /* 台词丢失：修正不了分派（需要知道是哪条），交由 ensureCoverage 负责，这里不动 */
            }
            case 12 -> d.setBeat("推进");
            default -> {
                /* 其余规则均有 autoFix 覆盖，走到这里说明是新规则，不做动作以免误改 */
            }
        }
    }

    private static String oppositeAxis(String axis) {
        if ("LR".equals(axis)) {
            return "RL";
        }
        if ("RL".equals(axis)) {
            return "LR";
        }
        return "LR";
    }

    /** [v154] 该分镜是否为其所属幕的第一个分镜（用于 R07 幕首建立镜头）。 */
    private boolean isFirstShotOfScene(Shot shot) {
        if (shot == null || shot.getSceneId() == null || shot.getSceneId().isBlank()) {
            return false;
        }
        Integer minNo = shotMapper.selectList(new LambdaQueryWrapper<Shot>()
                        .eq(Shot::getSceneId, shot.getSceneId())
                        .select(Shot::getShotNo))
                .stream()
                .map(Shot::getShotNo)
                .filter(java.util.Objects::nonNull)
                .min(Integer::compareTo)
                .orElse(null);
        return minNo == null || minNo.equals(shot.getShotNo());
    }

    /** [v154] 取该分镜剧本片段里的全部台词/旁白原文（R10 台词零丢失用）。 */
    private List<String> dialogueLinesOf(String segment) {
        List<String> out = new ArrayList<>();
        for (ScriptLine ln : parseScriptLines(segment)) {
            if (SL_KIND_ACTION.equals(ln.kind())) {
                continue;
            }
            String t = nz(ln.text()).trim();
            if (!t.isEmpty()) {
                out.add(SL_KIND_NARRATION.equals(ln.kind()) ? "（旁白）" + t : ln.raw());
            }
        }
        return out;
    }

    /**
     * [v154] 原始机位文本是否已被 angle 完全覆盖（避免 cameraDescription 里塞冗余
     * 「机位：平视」）。归一化结果和原文相同、或原文本来就是枚举值，都算冗余。
     */
    private static boolean isAngleRedundant(String raw, String angle) {
        String r = nz(raw).trim();
        return r.isEmpty() || r.equals(angle) || DirectorDict.ANGLE.contains(r);
    }

    /** [v138] 把分镜自身的多行文本裁剪到「能在本分镜片段里命中」的行。
     *  <p>背景：分镜生成阶段 LLM 偶尔会把整幕旁白/对白并进某一个分镜（实测 SB1 拿到全幕 5 条旁白），
     *  这些越界行若原样贴进镜头 prompt，镜头内容就会跑到别的分镜的剧情上——正是用户反馈的
     *  「镜头内容不贴合剧本」。片段（scriptSegment）是唯一权威，越界行一律剔除。 */
    private String inSegmentOnly(String text, String segment) {
        String t = nz(text).trim();
        if (t.isEmpty()) {
            return "";
        }
        List<ScriptLine> seg = parseScriptLines(segment);
        if (seg.isEmpty()) {
            return t;
        }
        StringBuilder sb = new StringBuilder();
        for (String ln : t.split("\\r?\\n")) {
            String s = ln.trim();
            if (s.isEmpty()) {
                continue;
            }
            boolean hit = false;
            for (ScriptLine sl : seg) {
                if (matches(sl.raw(), s) || matches(sl.text(), s) || matches(s, sl.text())) {
                    hit = true;
                    break;
                }
            }
            if (hit) {
                if (sb.length() > 0) {
                    sb.append('\n');
                }
                sb.append(s);
            }
        }
        return sb.toString();
    }

    /** 解析 LLM 返回的镜头 JSON（容忍 markdown 代码块包裹） */
    private List<ShotLens> parseLenses(String content, int count, double shotDur, Shot shot, double lensMax) {
        int s = content.indexOf('{');
        int e = content.lastIndexOf('}');
        if (s < 0 || e <= s) {
            return new ArrayList<>();
        }
        List<ShotLens> out = new ArrayList<>();
        try {
            JsonNode root = JSON.readTree(content.substring(s, e + 1));
            JsonNode arr = root.path("lenses");
            if (!arr.isArray()) {
                return out;
            }
            for (JsonNode n : arr) {
                ShotLens d = new ShotLens();
                d.setTitle(slice(n.path("title").asText(""), 120));
                /* [v154 导演表] 景别/机位/运镜一律走枚举归一化：LLM 自由文本下会自创
                   「特写眼睛」「双人中景」「缓慢推进」「固定镜头」，归一化后再落库。
                   机位原文（「正面偏右」「工人正面，略仰」）若能提供额外信息则并入 cameraDescription，
                   避免归一化成「平视」后丢失 LLM 的构图意图。 */
                d.setShotSize(DirectorDict.normShotSize(n.path("shotSize").asText("")));
                String rawPos = n.path("cameraPosition").asText("");
                String angle = DirectorDict.normAngle(rawPos);
                d.setCameraPosition(angle);
                d.setCameraMovement(slice(DirectorDict.normMovement(n.path("cameraMovement").asText("")), 64));
                d.setMood(slice(n.path("mood").asText(""), 255));
                String camDesc = n.path("cameraDescription").asText("");
                if (!isAngleRedundant(rawPos, angle)) {
                    camDesc = (camDesc.isBlank() ? "" : camDesc + "；") + "机位：" + slice(rawPos, 40);
                }
                d.setCameraDescription(camDesc);
                d.setCharacterAction(n.path("characterAction").asText(""));
                /* [v154] 导演表 3 字段：轴线 / 节拍 / 声音设计，全部走枚举归一化 */
                d.setAxis(DirectorDict.normAxis(n.path("axis").asText("")));
                d.setBeat(DirectorDict.normBeat(n.path("beat").asText("")));
                d.setSoundDesign(slice(DirectorDict.normSound(n.path("soundDesign").asText("")), 64));
                /* [v140] 旁白统一并入 originalDialogue：若 LLM 仍返回 narration 则拼到对白前面加（旁白） */
                String dlg = n.path("originalDialogue").asText("");
                String nar = n.path("narration").asText("");
                if (!nar.isBlank()) {
                    dlg = (dlg.isBlank() ? "" : dlg + "\n") + "（旁白）" + nar;
                }
                d.setOriginalDialogue(dlg);
                double dur = n.path("durationSec").asDouble(DEFAULT_LENS_SEC);
                if (dur <= 0) {
                    dur = shotDur / Math.max(1, count);
                }
                /* [v139] 单镜时长钳到 (0.5, lensMax]，lensMax 由镜头时长设置决定 */
                d.setDurationSec(BigDecimal.valueOf(Math.max(0.5, Math.min(Math.max(1.0, lensMax), dur)))
                        .setScale(1, RoundingMode.HALF_UP));
                if (d.getTitle().isEmpty()) {
                    /* [v139] 语义化标题：优先对白/动作，避免「镜头N 全景」式机位名 */
                    d.setTitle(semanticTitle(d.getOriginalDialogue(), "",
                            d.getCharacterAction(), "镜头 " + (out.size() + 1)));
                }
                out.add(d);
                if (out.size() >= MAX_LENS) {
                    break;
                }
            }
        } catch (Exception ex) {
            log.warn("[v89] 镜头 JSON 解析失败：{}", ex.getMessage());
            out.clear();
        }
        return out;
    }

    /** [v138] 本地兜底拆分：按 count 均分分镜时长，景别/运镜轮转。
     *  同时把**该分镜剧本片段**里的对白/旁白按轮转分摊到各镜头，保证片段内容不丢。 */
    private List<ShotLens> localSplit(int count, double shotDur, Shot shot, String segment) {
        List<ScriptLine> lines = parseScriptLines(segment);
        List<String> dialogues = new ArrayList<>();
        List<String> narrations = new ArrayList<>();
        List<String> actions = new ArrayList<>();
        for (ScriptLine ln : lines) {
            if (SL_KIND_DIALOGUE.equals(ln.kind())) {
                dialogues.add(ln.raw());
            } else if (SL_KIND_NARRATION.equals(ln.kind())) {
                narrations.add(ln.raw());
            } else {
                actions.add(ln.raw());
            }
        }
        List<ShotLens> out = new ArrayList<>();
        double each = Math.max(0.5, Math.round((shotDur / count) * 2) / 2.0);
        for (int i = 0; i < count; i++) {
            String[] tpl = FALLBACK_TPL[i % FALLBACK_TPL.length];
            ShotLens d = new ShotLens();
            /* [v148] fallback 不再回填「分镜级整句台词」：片段里对白池为空时若回退到
               shot.getOriginalDialogue()，会把同一句台词复制到全部镜头（与 LLM 路径同类缺陷）。
               改为留空串，由 characterAction / cameraDescription 承载画面信息。 */
            String dlg = pickRoundRobin(dialogues, i, count, "");
            String nar = pickRoundRobin(narrations, i, count, "");
            String act = actions.isEmpty()
                    ? nz(shot.getCharacterAction()) : actions.get(i % actions.size());
            /* [v139] 语义化标题：旁白/对白/动作提炼，替代「镜头N 全景·固定」机位名 */
            d.setTitle(semanticTitle(dlg, nar, act, "镜头 " + (i + 1)));
            d.setShotSize(tpl[0]);
            d.setCameraMovement(tpl[1]);
            d.setCameraPosition(i == 0 ? "平视" : "侧拍");
            d.setMood(i == 0 ? "平稳、交代" : "推进、聚焦");
            d.setCameraDescription(tpl[2]);
            /* [v154 导演表] 兜底拆分也须填齐 3 个新字段（模板第 3-5 项） */
            d.setAxis(tpl[3]);
            d.setBeat(tpl[4]);
            d.setSoundDesign(tpl[5]);
            /* [v140] 旁白以（旁白）前缀并入原文对白 */
            if (!nar.isEmpty()) {
                dlg = (dlg.isEmpty() ? "" : dlg + "\n") + "（旁白）" + nar;
            }
            d.setOriginalDialogue(dlg);
            d.setCharacterAction(act);
            d.setDurationSec(BigDecimal.valueOf(each).setScale(1, RoundingMode.HALF_UP));
            out.add(d);
        }
        return out;
    }

    /** [v138] 把池子里的条目按 count 步长轮转分派给第 i 个镜头；池子为空时回退 fallback。 */
    private static String pickRoundRobin(List<String> pool, int i, int count, String fallback) {
        if (pool == null || pool.isEmpty()) {
            return fallback;
        }
        StringBuilder sb = new StringBuilder();
        for (int k = i; k < pool.size(); k += Math.max(1, count)) {
            if (sb.length() > 0) {
                sb.append('\n');
            }
            sb.append(pool.get(k));
        }
        return sb.length() == 0 ? fallback : sb.toString();
    }

    /* ================= [v138] 剧本片段切分 / 覆盖校验 ================= */

    public static final String SL_KIND_NARRATION = "narration";
    public static final String SL_KIND_DIALOGUE = "dialogue";
    public static final String SL_KIND_ACTION = "action";
    /** 【x】里出现这些字符 → 视为正文里的方括号（如「【协议生效·AI纪元元年】」），不算剧本标记 */
    private static final String MARK_BAD_CHARS = "，。！？；、：·…“”()（）\"'";

    /** 剧本行/单元：raw 原样保留（回填 DB 与匹配用），kind 三值 narration/dialogue/action */
    public record ScriptLine(String raw, String kind, String speaker, String text) {
    }

    /**
     * [v138] 解析 scene.content 为剧本单元。兼容两种剧本格式：
     * <ul>
     *   <li><b>一行一句</b>：`【场景】…` / `【旁白】…` / `角色：台词`（ScriptGenService 产出）</li>
     *   <li><b>整段内联</b>：`【场景】…【林深】（动作）台词【旁白】…【镜墟】（动作）台词`（导入/AI 直出）</li>
     * </ul>
     * 做法：先按 `【x】` 标记（x 为 2~6 字且不含标点）把每行/每段切成单元，再逐单元归类。
     * ⚠️ 内联格式若整行只当一条 action（旧行为），该幕所有分镜的「剧本片段」都会退化成整幕，
     * 镜头内容也就无从贴合——这是 v138 必须兼容的原因。
     */
    public List<ScriptLine> parseScriptLines(String content) {
        List<ScriptLine> out = new ArrayList<>();
        if (content == null || content.isBlank()) {
            return out;
        }
        for (String para : content.split("\\r?\\n")) {
            String p = para.trim();
            if (p.isEmpty()) {
                continue;
            }
            /* [v274] 🔴 以 △/▲/○ 开头的整段是**画面描述段**，里面的单元都不算台词。
               这是比「猜方括号里的词」更硬的依据 —— 剧本用 △ 明确声明了这一行是画面描述，
               哪怕它里面带冒号（`△ [特写] 微信弹出苏薇的文字：别来国贸`）也不是台词。
               不认这条的话，这类行会被 speakerColon 判成对白，句数虚高（实测 66 句里 30 句是动作）。
               例外：单元以 **【** 开头时仍走正常归类 —— 那是「内联格式」的台词标记
               （`△ 林深推开门。【林深】执行归零`），方括号 [景别] 才是画面描述。 */
            boolean actionPara = isActionPara(p);
            for (String unit : splitScriptUnits(p)) {
                String u = unit.trim();
                /* [v138] 纯演出指示行（如「【旁白】【片段结束，黑屏】」）既不可播报也不该当动作，
                   直接丢弃——否则会被当成旁白要求镜头发声。 */
                if (u.isEmpty() || isStageMarkLine(u)) {
                    continue;
                }
                ScriptLine ln = (actionPara && !u.startsWith("【"))
                        ? new ScriptLine(u, SL_KIND_ACTION, "", u)
                        : classify(u);
                if (ln != null) {
                    out.add(ln);
                }
            }
        }
        return out;
    }

    /** [v274] 是否是「画面描述段」：中文剧本约定 —— 以 △/▲/○ 等符号开头的行是动作/画面描述。
     *  <p>这一条比按方括号里的词判断更可靠：景别词表不可能穷尽（`[推]`、`[拉背]`…），
     *  但 △ 是作者显式写下的声明。 */
    private static boolean isActionPara(String p) {
        if (p == null || p.isEmpty()) {
            return false;
        }
        char c = p.charAt(0);
        return c == '△' || c == '▲' || c == '○' || c == '●' || c == '◇' || c == '◆';
    }

    /** [v138] 是否是「纯演出指示」行：剥掉【旁白】/【画外音】前缀后，整条被一对【】包裹、
     *  内部不含括号与「：」——这类文本是分镜/演出提示（如「【片段结束，黑屏】」），
     *  不是剧本内容。 */
    private static boolean isStageMarkLine(String raw) {
        String s = raw == null ? "" : raw.trim();
        for (String pre : new String[]{"【旁白】", "[旁白]", "【画外音】", "[画外音]"}) {
            if (s.startsWith(pre)) {
                s = s.substring(pre.length()).trim();
                break;
            }
        }
        if (s.length() < 3 || s.length() > 30) {
            return false;
        }
        if (!s.startsWith("【") || !s.endsWith("】")) {
            return false;
        }
        String inner = s.substring(1, s.length() - 1);
        return inner.indexOf('【') < 0 && inner.indexOf('】') < 0 && inner.indexOf('：') < 0;
    }

    /** 按「【标记】」把一段文本切成单元（标记条件见 MARK_BAD_CHARS / 长度 2~6） */
    private static List<String> splitScriptUnits(String p) {
        List<String> out = new ArrayList<>();
        int start = 0;
        int i = 0;
        while (i < p.length()) {
            char open = p.charAt(i);
            if (open == '【' || open == '[') {
                char closeCh = open == '【' ? '】' : ']';
                int close = p.indexOf(closeCh, i + 1);
                if (close > i) {
                    if (i > start && isMarker(p.substring(i + 1, close))) {
                        out.add(p.substring(start, i));
                        start = i;
                    }
                    i = close + 1;
                    continue;
                }
            }
            i++;
        }
        out.add(p.substring(start));
        return out;
    }

    /** 是否是剧本标记名（排除正文里恰好用方括号的短语） */
    private static boolean isMarker(String mark) {
        if (mark.length() < 2 || mark.length() > 6) {
            return false;
        }
        for (int i = 0; i < mark.length(); i++) {
            if (MARK_BAD_CHARS.indexOf(mark.charAt(i)) >= 0) {
                return false;
            }
        }
        return true;
    }

    /** 单个单元归类：旁白 / 对白（【角色】… 或 角色：…）/ 场景动作。
     *  text 只用于「覆盖度匹配」——对白若带前置动作括号 `【林深】（抬手）台词`，
     *  匹配键取括号之后的**台词本身**（模型常省略动作括号，带上会误判为缺失）。 */
    private static ScriptLine classify(String t) {
        if (t.isEmpty()) {
            return null;
        }
        for (String pre : new String[]{"【旁白】", "[旁白]", "【画外音】", "[画外音]"}) {
            if (t.startsWith(pre)) {
                return new ScriptLine(t, SL_KIND_NARRATION, "", stripLeadAct(t.substring(pre.length()).trim()));
            }
        }
        if (t.startsWith("【") || t.startsWith("[")) {
            char open = t.charAt(0);
            char closeCh = open == '【' ? '】' : ']';
            int close = t.indexOf(closeCh, 1);
            String mark = close > 1 ? t.substring(1, close) : "";
            if (close > 1 && isMarker(mark)) {
                String rest = t.substring(close + 1).trim();
                if (!isActionMark(mark)) {
                    return new ScriptLine(t, SL_KIND_DIALOGUE, mark, stripLeadAct(rest));
                }
                /* [v274] 🔴 动作标记（景别/运镜）后面，可能还挂着真正的台词：
                   `[近景] 胡帕：我清醒。` 必须算对白，不能整行当动作丢掉。
                   所以剥掉标记后**重新归类**，只有剩下还是动作才判 ACTION。
                   注意 raw 仍保留原文（覆盖度匹配要用原文比对）。 */
                ScriptLine inner = classify(rest);
                if (inner != null
                        && (SL_KIND_DIALOGUE.equals(inner.kind()) || SL_KIND_NARRATION.equals(inner.kind()))) {
                    return new ScriptLine(t, inner.kind(), inner.speaker(), inner.text());
                }
                return new ScriptLine(t, SL_KIND_ACTION, "", t);
            }
            return new ScriptLine(t, SL_KIND_ACTION, "", t);
        }
        int c = speakerColon(t);
        if (c > 0) {
            return new ScriptLine(t, SL_KIND_DIALOGUE, t.substring(0, c).trim(),
                    stripLeadAct(t.substring(c + 1).trim()));
        }
        return new ScriptLine(t, SL_KIND_ACTION, "", t);
    }

    /** 剥掉正文最前面的动作括号：`（缓缓抬起手）我签下这个名字` → `我签下这个名字` */
    private static String stripLeadAct(String body) {
        if (body.isEmpty()) {
            return body;
        }
        char c0 = body.charAt(0);
        if (c0 != '（' && c0 != '(') {
            return body;
        }
        char close = c0 == '（' ? '）' : ')';
        int idx = body.indexOf(close, 1);
        if (idx <= 0 || idx > 80) {
            return body;
        }
        String rest = body.substring(idx + 1).trim();
        return rest.isEmpty() ? body : rest;
    }

    /** 场景类标记（【场景】【动作】【画面】…）应算 action 而不是「角色名」 */
    private static boolean isActionMark(String mark) {
        /* [v274] 🔴 必须包含**景别**与**运镜**。
           剧本常见写法 `△ [中景] 胡帕把彩票摊在柜台上…`：parseScriptLines 会先按方括号切开，
           得到 `[中景] 胡帕把…`；若「中景」不在本表里，就会被当成**角色名** → 整行动作描述
           被判成 DIALOGUE。后果是连锁的：对白句数虚高（实测 66 句里有 30 句是动作）、
           分镜数跟着虚高、时长估算把动作描写也读出来（2181 字正文被算成 1930 字台词）、
           分镜对白里混进动作描写。
           判据：不会有人拿「近景」「俯拍」当角色名，所以加进动作词表是安全的。 */
        for (String k : new String[]{
                /* 原有：剧本显式标记 */
                "场景", "动作", "画面", "镜头", "时间", "地点", "音乐", "音效", "备注", "字幕",
                /* [v274] 景别（AI 分镜/漫剧的受控词表，见 clipshot-manju skill） */
                "远景", "全景", "中全景", "中景", "近景", "特写", "大特写",
                /* [v274] 运镜 */
                "固定", "固定机位", "慢推", "慢拉", "横移", "跟拍", "环绕",
                "俯拍", "仰拍", "推镜", "拉镜", "定格", "手持", "航拍", "摇镜"}) {
            if (k.equals(mark)) {
                return true;
            }
        }
        return false;
    }

    /** 找「角色：」的分界位置（全角/半角冒号都支持）；角色名里含标点时判为普通叙述，返回 -1 */
    private static int speakerColon(String t) {
        int idx = -1;
        for (int i = 0; i < t.length(); i++) {
            char ch = t.charAt(i);
            if (ch == '：' || ch == ':') {
                idx = i;
                break;
            }
        }
        if (idx <= 0 || idx > 12) {
            return -1;
        }
        String sp = t.substring(0, idx);
        for (String bad : new String[]{"，", "。", "！", "？", "；", "、", "“", "”", "…"}) {
            if (sp.contains(bad)) {
                return -1;
            }
        }
        return idx;
    }

    /* ================= [v149] 分镜 = 「每 3-4 句对白一组」=================
     * 用户口径（硬规则）：
     *   「一个分镜要有 3-4 句对白」——示例里 SC1 共 7 句对白 → 拆 **2 个分镜**（4 句 + 3 句），
     *   而不是按行等比例切成 6 个（旧逻辑每个分镜只承载 1 句，10 秒分镜里只有一句台词）。
     * 因此：
     *   ① 分镜数 = ceil(该幕可承载内容条数 / 3.5)，即**按对白句数**决定，不再按字数÷时长；
     *   ② 切分点 = 按 (k+1)×total/rows 四舍五入，每段落在 3-4 条之间（首段优先取 4）；
     *   ③ 分镜生成与镜头切分必须共用同一套下标算法，否则两边对不齐。
     */

    /** [v149] 每个分镜承载的对白/旁白条数上限（用户规则：3-4 句，硬上限 4） */
    public static final int SPB_MAX = 4;
    /** [v149] 每个分镜承载的对白/旁白条数下限（用户规则：3-4 句，软下限 3） */
    public static final int SPB_MIN = 3;

    /**
     * [v149] 该幕应拆几个分镜 —— **按「对白/旁白条数」算**（不再按字数÷时长）。
     * <p>公式 {@code ceil(total / 4)}（SPB_MAX = 每镜上限 4 句）：取「最少能容纳」的分镜数，
     * 让每段落在 3-4 句之间。配合「均分余数前倾」的 {@link #shotBoundaries}，
     * **任何一段都不会少于 3 句**（幕内对白不足 3 句时除外）。
     * <pre>
     *   1-4 句 → 1 个分镜      5 句 → 1 个分镜（见下方特判）
     *   6 句 → 2 个（3+3）      7 句 → 2 个（4+3）← 用户示例
     *   8 句 → 2 个（4+4）      9 句 → 3 个（3+3+3）
     *  10 句 → 3 个（4+3+3）   13 句 → 4 个（4+3+3+3）
     *  27 句 → 7 个（4×6+3）
     * </pre>
     * <p><b>5 句特判为 1 个分镜</b>：5 拆两段只能是 3+2，会产生 2 句的碎片段（违反规则）；
     * 宁可让这 1 个分镜多承载 1 句，也不产出碎片 —— 这是全表唯一的「超 4 句」例外。
     *
     * @param total 该幕可承载的对白 + 旁白条数（已剔除纯动作行）
     * @return ≥ 1
     */
    public static int shotCountForLines(int total) {
        if (total <= SPB_MAX + 1) {
            /* 1-5 句：无法切出 2 个「都 ≥3 句」的段 → 只给 1 个分镜 */
            return 1;
        }
        return Math.max(1, (int) Math.ceil(total / (double) SPB_MAX));
    }

    /**
     * [v149] 把 totalCnt 条内容切成 rows 段，返回每段的起始下标（长度 rows+1，末项 = totalCnt）。
     * <p>切分策略 <b>均分余数前倾</b>：base = totalCnt / rows，rem = totalCnt % rows，
     * 前 rem 段各 base+1 条、其余 base 条 —— 这样每段条数差不超过 1，且**优先让前面的段
     * 拿到 4 句**（与用户示例「7 句 → 4 + 3」一致）。
     * <pre>
     *   7 切 2 → 4 + 3      10 切 3 → 4 + 3 + 3     13 切 4 → 4 + 3 + 3 + 3
     *   5 切 2 → 3 + 2      11 切 3 → 4 + 4 + 3     27 切 7 → 4×6 + 3
     * </pre>
     * <p><b>这是分镜生成、镜头切分、本地兜底的唯一权威口径</b>，三处必须同调，
     * 否则分镜片段与镜头内容对不上。
     *
     * @param totalCnt 内容总条数（≥ 0）
     * @param rows     段数（≥ 1）
     * @return 长度 rows+1 的切分下标；totalCnt==0 时返回全 0
     */
    public static int[] shotBoundaries(int totalCnt, int rows) {
        int r = Math.max(1, rows);
        int[] b = new int[r + 1];
        if (totalCnt <= 0) {
            return b;
        }
        int base = totalCnt / r;
        int rem = totalCnt % r;
        int acc = 0;
        for (int k = 0; k < r; k++) {
            acc += base + (k < rem ? 1 : 0);
            b[k + 1] = Math.min(totalCnt, acc);
        }
        b[r] = totalCnt;
        return b;
    }

    /** [v149] 内容条数 → 该幕分镜数（便捷重载，与 {@link #shotCountForLines} 同义）。 */
    public static int shotRowsForLines(int totalCnt) {
        return shotCountForLines(totalCnt);
    }

    /**
     * [v149] 一个「可承载内容」单元：kind = dialogue / narration。action（场景描述）不占分镜句数配额。
     */
    public record ScriptUnit(int rawIndex, String kind, String raw) {
    }

    /**
     * [v149] 取该幕里**可承载的内容单元**（对白 + 旁白，按原顺序；纯动作行不参与 3-4 句配额）。
     * <p>与 {@link #parseScriptLines} 同源，区别只是过滤掉 action —— 用户规则数的是「对白句数」，
     * 场景描写（【场景】…）不该占一句台词。
     */
    public List<ScriptUnit> scriptUnits(String content) {
        List<ScriptUnit> out = new ArrayList<>();
        List<ScriptLine> lines = parseScriptLines(content);
        for (int i = 0; i < lines.size(); i++) {
            ScriptLine ln = lines.get(i);
            if (SL_KIND_DIALOGUE.equals(ln.kind()) || SL_KIND_NARRATION.equals(ln.kind())) {
                out.add(new ScriptUnit(i, ln.kind(), ln.raw()));
            }
        }
        return out;
    }

    /**
     * [v149] 该幕每个分镜应承载的**内容条数**（按需要在 3-4 之间），rows = 分镜数。
     * 供「镜头数 = 分镜里几句台词」类展示/校验使用。
     */
    public static int[] shotUnitCounts(int totalCnt, int rows) {
        int[] b = shotBoundaries(totalCnt, rows);
        int[] out = new int[Math.max(1, rows)];
        for (int k = 0; k < out.length; k++) {
            out[k] = Math.max(0, b[k + 1] - b[k]);
        }
        return out;
    }

    /**
     * [v138] 取「该分镜对应的剧本片段」。
     * <p>[v149] 切分口径改为「每分镜 3-4 句对白」（见 {@link #shotBoundaries}）：
     * 先把本幕可承载内容（对白+旁白）按 3-4 条一组切段，再按该分镜在本幕分镜列表中的序号取对应段，
     * 各段首尾相接且合并 = 整幕。
     * <p>③ 仍用分镜自身对白做锚点校正（对白命中某行时把该行并入片段），抵消边界偏差。
     * <p>无法定位（无 sceneId / 无剧本 / 分镜不在本幕）时返回空串（prompt 会退化为仅用分镜字段）。
     */
    private String scriptSegment(Shot shot) {
        if (shot == null || shot.getSceneId() == null || shot.getSceneId().isBlank()) {
            return "";
        }
        Scene scene = sceneMapper.selectById(shot.getSceneId());
        if (scene == null) {
            return "";
        }
        List<ScriptLine> lines = parseScriptLines(scene.getContent());
        int n = lines.size();
        if (n == 0) {
            return "";
        }
        List<Shot> siblings = shotMapper.selectList(new LambdaQueryWrapper<Shot>()
                .eq(Shot::getSceneId, shot.getSceneId())
                .orderByAsc(Shot::getShotNo));
        int total = Math.max(1, siblings.size());
        int idx = -1;
        for (int i = 0; i < siblings.size(); i++) {
            if (siblings.get(i).getId().equals(shot.getId())) {
                idx = i;
                break;
            }
        }
        if (idx < 0) {
            /* 兜底：用全局 shotNo 推不出本幕内序号时，按整幕返回（宁多勿缺） */
            idx = 0;
            total = 1;
        }
        /* [v149] 切分口径：先把「对白+旁白」（可承载内容）按每段 3-4 条切分，
           再把段边界映射回原始行下标 —— 场景描写等 action 行不占句数配额。
           第 1 个分镜含幕首的场景描写行（lineStart=0），其余分镜从对应单元行开始。 */
        List<ScriptUnit> units = scriptUnits(scene.getContent());
        int un = units.size();
        int start;
        int end;
        if (un == 0) {
            /* 整幕没有任何对白/旁白（纯场景描写）→ 片段退化为整幕 */
            start = 0;
            end = n;
        } else {
            int[] b = shotBoundaries(un, total);
            int k = Math.min(idx, total - 1);
            start = k == 0 ? 0 : unitLineIndex(units, b[k], n);
            end = unitLineIndex(units, b[k + 1], n);
        }
        start = Math.max(0, Math.min(n - 1, start));
        end = Math.min(n, Math.max(end, start + 1));

        /* 锚点校正：分镜自身对白若能在某行命中，把该行并入本片段 */
        int anchor = -1;
        if (!nz(shot.getOriginalDialogue()).isBlank()) {
            for (int i = 0; i < n; i++) {
                if (matches(lines.get(i).raw(), shot.getOriginalDialogue())
                        || matches(lines.get(i).text(), shot.getOriginalDialogue())) {
                    anchor = i;
                    break;
                }
            }
        }
        if (anchor >= 0 && (anchor < start || anchor >= end)) {
            start = Math.max(0, Math.min(start, anchor));
            end = Math.min(n, Math.max(end, anchor + 1));
        }
        StringBuilder sb = new StringBuilder();
        for (int i = start; i < end; i++) {
            sb.append(lines.get(i).raw()).append('\n');
        }
        return sb.toString().trim();
    }

    /** [v149] 第 u 个内容单元对应的原始行下标（越界返回 n = 行数，用于取段尾）。 */
    private static int unitLineIndex(List<ScriptUnit> units, int u, int n) {
        if (u <= 0) {
            return 0;
        }
        return u < units.size() ? units.get(u).rawIndex() : n;
    }

    /**
     * [v138] 覆盖校验：剧本片段里的每一条对白/旁白都必须能在某个镜头里找到。
     * 缺失的条目按轮转补齐（旁白 → narration，对白 → originalDialogue），
     * 保证用户口径「剧本里面的全部内容旁白对话要有展示」。
     */
    private void ensureCoverage(List<ShotLens> drafts, String segment) {
        if (drafts == null || drafts.isEmpty() || segment == null || segment.isBlank()) {
            return;
        }
        List<ScriptLine> lines = parseScriptLines(segment);
        int idx = 0;
        int filled = 0;
        for (ScriptLine ln : lines) {
            if (SL_KIND_ACTION.equals(ln.kind()) || ln.text().isBlank()) {
                continue;
            }
            boolean found = false;
            for (ShotLens d : drafts) {
                /* [v140] 旁白与对白统一从 originalDialogue 匹配 */
                String hay = nz(d.getOriginalDialogue());
                if (matches(hay, ln.text())) {
                    found = true;
                    break;
                }
            }
            if (found) {
                continue;
            }
            ShotLens target = drafts.get(idx % drafts.size());
            idx++;
            if (SL_KIND_NARRATION.equals(ln.kind())) {
                /* [v140] 旁白写入 originalDialogue，加（旁白）前缀 */
                String cur = nz(target.getOriginalDialogue());
                target.setOriginalDialogue(cur.isEmpty() ? "（旁白）" + ln.text() : cur + "\n（旁白）" + ln.text());
            } else {
                String cur = nz(target.getOriginalDialogue());
                target.setOriginalDialogue(cur.isEmpty() ? ln.raw() : cur + "\n" + ln.raw());
            }
            filled++;
            log.info("[v138] 剧本条目补齐到镜头 {}：{}", target.getLensNo(), slice(ln.raw(), 28));
        }
        if (filled > 0) {
            log.info("[v138] 镜头覆盖校验：补齐 {} 条剧本旁白/对白", filled);
        }
    }

    /** [v138] 阶梯式包含匹配：依次用 12/10/8 字前缀探测，命中任一即视为已覆盖。
     *  取较长前缀是为了避免误判（误判 = 丢掉一条剧本内容）。
     *  ⚠️ 比较前**剔除所有空白**：LLM 常把「2147 年」写成「2147年」，
     *  若不归一化会把已覆盖的旁白误判为缺失、重复追加。 */
    private static boolean matches(String hay, String text) {
        if (hay == null || hay.isEmpty() || text == null || text.isEmpty()) {
            return false;
        }
        String h = stripSpace(hay);
        if (h.isEmpty()) {
            return false;
        }
        for (int n : new int[]{12, 10, 8}) {
            String k = firstKey(text, n);
            if (k.length() >= 6 && h.contains(k)) {
                return true;
            }
        }
        return false;
    }

    /** 剔除所有空白字符（匹配归一化用） */
    private static String stripSpace(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!Character.isWhitespace(c)) {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    /** 取文本前 n 个非空白字符，用于包含匹配 */
    private static String firstKey(String s, int n) {
        if (s == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length() && sb.length() < n; i++) {
            char c = s.charAt(i);
            if (Character.isWhitespace(c)) {
                continue;
            }
            sb.append(c);
        }
        return sb.toString();
    }

    /** [v138] 镜头信息填写完整：任何字段为空都补上可用默认值，避免前端出现空白行。
     *  对白/旁白允许为空（片段内确实没有时不应硬造），只在有分镜级内容时回填。 */
    private void fillBlanks(ShotLens d, Shot shot, int no, double lensAvg) {
        if (nz(d.getShotSize()).isBlank()) {
            d.setShotSize("中景");
        }
        if (nz(d.getTitle()).isBlank()) {
            /* [v139] 语义化标题，避免「镜头N 景别」机位名 */
            d.setTitle(semanticTitle(d.getOriginalDialogue(), "",
                    d.getCharacterAction(), "镜头 " + no));
        }
        if (nz(d.getCameraPosition()).isBlank()) {
            d.setCameraPosition("平视");
        }
        if (nz(d.getCameraMovement()).isBlank()) {
            d.setCameraMovement("固定");
        }
        if (nz(d.getMood()).isBlank()) {
            d.setMood("平稳、叙述");
        }
        if (nz(d.getCameraDescription()).isBlank()) {
            d.setCameraDescription(d.getCameraMovement() + "，画面平稳，突出主体与情绪");
        }
        /* [v154 导演表] 3 个新字段兜底（LLM 未返回或返回空时） */
        if (nz(d.getAxis()).isBlank()) {
            d.setAxis("-");
        }
        if (nz(d.getBeat()).isBlank()) {
            d.setBeat("推进");
        }
        if (nz(d.getSoundDesign()).isBlank()) {
            d.setSoundDesign("环境声");
        }
        if (nz(d.getCharacterAction()).isBlank()) {
            d.setCharacterAction(nz(shot.getCharacterAction()));
        }
        if (nz(d.getCharacterAction()).isBlank()) {
            d.setCharacterAction(nz(shot.getVisualDescription()));
        }
        if (d.getDurationSec() == null || d.getDurationSec().doubleValue() <= 0) {
            /* [v139] 默认单镜时长 = 镜头时长设置（而非写死 3 秒） */
            d.setDurationSec(BigDecimal.valueOf(Math.max(0.5, lensAvg)).setScale(1, RoundingMode.HALF_UP));
        }
    }

    private Dtos.ShotLensDto toDto(ShotLens e) {
        return new Dtos.ShotLensDto(e.getId(), e.getShotId(), e.getProjectId(), e.getLensNo(), nz(e.getTitle()),
                nz(e.getShotSize()), nz(e.getCameraPosition()), nz(e.getCameraMovement()), nz(e.getMood()),
                nz(e.getCameraDescription()), nz(e.getCharacterAction()),
                nz(e.getOriginalDialogue()), e.getDurationSec(),
                /* [v154 导演表] 三个新字段（空值兜底，前端 Select 不留空） */
                nz(e.getAxis()).isEmpty() ? "-" : nz(e.getAxis()),
                nz(e.getBeat()).isEmpty() ? "推进" : nz(e.getBeat()),
                nz(e.getSoundDesign()).isEmpty() ? "环境声" : nz(e.getSoundDesign()));
    }

    private static boolean has(JsonNode node, String field) {
        return node != null && node.has(field) && !node.get(field).isNull();
    }

    private static String text(JsonNode node, String field) {
        return node.get(field).isTextual() ? node.get(field).asText() : node.get(field).toString();
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    private static String slice(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max);
    }

    /** 取多行文本的第一行（跳过空行） */
    private static String firstLine(String s) {
        for (String ln : nz(s).split("\\r?\\n")) {
            String t = ln.trim();
            if (!t.isEmpty()) {
                return t;
            }
        }
        return "";
    }

    /** 去掉开头的【xxx】/[xxx] 标记（【旁白】【场景】【镜墟】等），反复剥到非标记为止 */
    private static String stripMarkPrefix(String s) {
        String t = nz(s).trim();
        while (true) {
            if (t.startsWith("【")) {
                int close = t.indexOf('】');
                if (close > 0) {
                    t = t.substring(close + 1).trim();
                    continue;
                }
            } else if (t.startsWith("[")) {
                int close = t.indexOf(']');
                if (close > 0) {
                    t = t.substring(close + 1).trim();
                    continue;
                }
            }
            break;
        }
        return t;
    }

    /** [v139] 从对白/旁白/动作里提炼一个**语义化**短标题，替代「全景·固定」这类机位/序号拼接。
     *  优先级：旁白首句 → 对白首句（角色·台词）→ 动作描述 → 兜底。
     *  全程先 `stripMarkPrefix` 去掉【旁白】【场景】【角色名】等标记，再 `stripLeadAct` 剥动作括号。 */
    public static String semanticTitle(String dialogue, String narration, String action, String fallback) {
        String n = stripMarkPrefix(narration);
        if (!n.isEmpty()) {
            return slice(firstLine(n), 14);
        }
        String d = nz(dialogue).trim();
        if (!d.isEmpty()) {
            String ln = firstLine(d);
            int c = ln.indexOf('：');
            if (c < 0) {
                c = ln.indexOf(':');
            }
            if (c > 0) {
                String sp = stripMarkPrefix(ln.substring(0, c));
                String tx = stripLeadAct(ln.substring(c + 1).trim());
                return slice(sp + "·" + tx, 16);
            }
            /* 无冒号：可能是【角色】标记开头的内联格式，去标记后取前若干字 */
            String cleaned = stripMarkPrefix(ln);
            return slice(cleaned, 14);
        }
        String a = stripMarkPrefix(action);
        if (!a.isEmpty()) {
            return slice(firstLine(a), 14);
        }
        return fallback == null ? "" : fallback;
    }
}
