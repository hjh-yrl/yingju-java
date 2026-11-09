package com.yingju.controller;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yingju.common.ApiException;
import com.yingju.dto.Dtos;
import com.yingju.entity.DigitalHumanTask;
import com.yingju.entity.UserVoice;
import com.yingju.mapper.DigitalHumanTaskMapper;
import com.yingju.security.LoginUser;
import com.yingju.security.UserContext;
import com.yingju.service.DigitalHumanFlowService;
import com.yingju.service.UserVoiceService;
import com.yingju.service.VolcTtsService;
import com.yingju.util.Secure;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.List;

/**
 * [v293] 数字人口播：{@code /digital-human/*}。
 *
 * <h3>这个功能在做什么（一句话）</h3>
 * 用户给一张正脸照 + 一句台词 → 服务端把台词合成语音 → 火山「单图音频驱动」出说话视频。
 *
 * <p><b>🔴 最容易误解的一点：台词不是“提示词”。</b>
 * 火山 s2v 接口里没有文本字段，{@code prompt} 只控制动作表情（微笑、点头），
 * **说什么话完全由音频决定**。所以这里的 dialogue 必须先在服务端过一遍 TTS。
 * 产品上表现为「一个台词框」，但底层是两段调用。
 *
 * <h3>接口分组</h3>
 * <ul>
 *   <li>{@code GET  /digital-human/voices} —— 音色列表 + TTS 是否就绪（前端开弹窗先查这个）</li>
 *   <li>{@code POST /digital-human/tts} —— 只合成音频（试听，不扣视频钱）</li>
 *   <li>{@code POST /digital-human/generate} —— 建任务并异步跑全流程</li>
 *   <li>{@code GET  /digital-human/task/{id}} —— 轮询单任务</li>
 *   <li>{@code GET  /digital-human/tasks} —— 我的最近任务</li>
 *   <li>{@code POST /digital-human/task/{id}/cancel} —— 取消（仅未开始视频生成时）</li>
 * </ul>
 */
@RestController
public class DigitalHumanController {

    /**
     * 单次生成预扣积分。
     *
     * <p>口径：视频按秒计费（火山官方 0.3 元/秒），15 秒 ≈ 4.5 元。
     * 这里按站内积分定价 —— 与「视频 300 / 单图 200」的既有尺度对齐，
     * 取 300（一次数字人短片 ≈ 一次视频生成的成本量级）。
     * 失败全额退（见 {@link DigitalHumanFlowService#fail}）。
     */
    private static final int COST = 300;

    /**
     * 可选音色。
     *
     * <p>🔴 [v301] 这份常量表**已经不用了**，音色改成用户级可维护（表 {@code user_voice}）：
     * 系统池由迁移 V55 播种（6 个实测可用的 2.0 音色），用户第一次打开时复制一份到自己名下，
     * 之后改名 / 上架 / 删除都只影响自己；再加上「绑定已有 ID」和「本站上传复刻」两条来源。
     *
     * <p>保留这段注释是为了记住一个坑：原先是 6 个 1.0 音色，而该账号**只开通了 TTS 2.0**，
     * 1.0 会返回 {@code 45000030 requested resource not granted} —— 列表里每一个都点不通。
     * 现在池里的 6 个都是 2026-11-04 实测出过音频的 2.0 音色（14/22 可用，挑了差异明显的 6 个）。
     */
    private final DigitalHumanFlowService flow;
    private final DigitalHumanTaskMapper taskMapper;
    private final VolcTtsService tts;
    /* [v301] 音色改成用户级可维护：这里要查「我的音色」，并校验请求里的 voiceType */
    private final UserVoiceService voiceService;

    public DigitalHumanController(DigitalHumanFlowService flow, DigitalHumanTaskMapper taskMapper,
                                  VolcTtsService tts, UserVoiceService voiceService) {
        this.flow = flow;
        this.taskMapper = taskMapper;
        this.tts = tts;
        this.voiceService = voiceService;
    }

    private LoginUser user() {
        LoginUser u = UserContext.get();
        if (u == null) {
            throw ApiException.authExpired();
        }
        return u;
    }

    /**
     * 音色列表 + TTS 就绪状态。
     *
     * <p>为什么把 ttsReady 一起返回：MiniMax 那条配音渠道没有 key 时会静默降级成
     * 「1 秒静音」，数字人场景下就是「张嘴不出声」，用户会以为功能坏了。
     * 前端拿到 {@code ttsReady=false} 就直接在弹窗里写明「未配置语音合成」，
     * 而不是让用户点了才发现。
     */
    @GetMapping("/digital-human/voices")
    public Dtos.DigitalHumanVoiceResp voices() {
        LoginUser u = user();
        /* [v301] 音色改成用户级可维护后，这里返回「我的音色」而不是常量表。
           🔴 训练中 / 训练失败的要**照样列出来并带状态**，不能隐藏 ——
              用户刚传完录音，列表里要是找不到自己那条，会以为上传失败了。 */
        /* [v303] 口径收到 UserVoiceService.selectable 一处：
           我的（启用）→ 一条都没有时回落系统池。形象绑定校验用的是同一个方法 */
        List<UserVoice> mine = voiceService.selectable(u.id());
        List<Dtos.DigitalHumanVoiceDto> list = new ArrayList<>();
        for (UserVoice v : mine) {
            list.add(new Dtos.DigitalHumanVoiceDto(v.getVoiceType(), v.getName(), v.getId(),
                    v.getDemoAudioUrl(), v.getSource(), v.getStatus()));
        }
        /* [v294b] 原因文案由 service 给，不在这里另写一份 ——
           拆开「开关没开」和「凭据没填」，用户才知道下一步点哪里 */
        String notReady = tts.notReadyReason();
        return new Dtos.DigitalHumanVoiceResp(list, notReady == null, notReady);
    }

    /**
     * 只做语音合成（试听）。
     *
     * <p>单独开这个接口是为了**不让试听烧视频的钱**：视频 0.3 元/秒，
     * 用户改语气往往要试好几次，每次都跑一遍视频成本会被放大几十倍。
     */
    @PostMapping("/digital-human/tts")
    public Dtos.DigitalHumanTtsResp previewTts(@RequestBody Dtos.DigitalHumanTtsReq req) {
        LoginUser u = user();
        if (req == null || req.dialogue() == null || req.dialogue().isBlank()) {
            throw ApiException.badRequest("请先输入台词");
        }
        /* [v301] 资源版本要跟着音色走：复刻音色必须 seed-icl-2.0，系统音色是 seed-tts-2.0。
           用配置里那个全局值会让「复刻音色试听」直接 55000000（mismatched with speaker）。 */
        String resourceId = null;
        if (req.voiceType() != null && !req.voiceType().isBlank()) {
            resourceId = voiceService.resolveForUser(u.id(), req.voiceType()).getResourceId();
        }
        VolcTtsService.Result r = tts.synthesize(req.dialogue(), req.voiceType(), resourceId,
                java.util.UUID.randomUUID().toString());
        return new Dtos.DigitalHumanTtsResp(r.ok(), r.audioUrl(), r.reason());
    }

    /**
     * 建任务并开跑。
     *
     * <p>同步只做「校验 + 扣费 + 落库 + 丢后台」，立刻返回任务 id；
     * 前端靠 {@code /task/{id}} 轮询。**不能同步等**：一次 15 秒视频要几十秒到几分钟。
     */
    @PostMapping("/digital-human/generate")
    public Dtos.DigitalHumanTaskResp generate(@RequestBody Dtos.DigitalHumanGenReq req) {
        LoginUser u = user();
        if (req == null || req.imageUrl() == null || req.imageUrl().isBlank()) {
            throw ApiException.badRequest("请先选择形象");
        }
        if (req.dialogue() == null || req.dialogue().isBlank()) {
            throw ApiException.badRequest("请先输入台词");
        }
        /* 台词长度上限：火山单次合成有字数限制，且太长的台词出来的视频没有意义 */
        if (req.dialogue().length() > 2000) {
            throw ApiException.badRequest("台词过长（最多 2000 字）");
        }
        /* 先查 TTS 是否可用 —— 不可用就别扣钱建任务了，说清楚原因（[v294b] 原因由 service 给） */
        String notReady = tts.notReadyReason();
        if (notReady != null) {
            throw ApiException.badRequest(notReady);
        }

        /* [v301] 音色必须校验并解析资源版本：
           ① 不校验就能拿任意 ID 去打上游（可能撞别人的私有复刻音色）；
           ② 复刻音色要用 seed-icl-2.0 合成，系统音色要用 seed-tts-2.0 —— 猜错直接报错。 */
        UserVoice voice = voiceService.resolveForUser(u.id(), req.voiceType());

        DigitalHumanFlowService.CreateResult r = flow.create(u.id(), req.imageUrl().trim(),
                req.dialogue().trim(), voice.getVoiceType(), voice.getResourceId(),
                req.prompt(), req.resolution(), COST);
        return new Dtos.DigitalHumanTaskResp(toDto(r.task()), r.reused());
    }

    /** 轮询单任务 */
    @GetMapping("/digital-human/task/{id}")
    public Dtos.DigitalHumanTaskDto task(@PathVariable("id") String id) {
        LoginUser u = user();
        DigitalHumanTask t = taskMapper.selectById(id);
        if (t == null || !u.id().equals(t.getUserId())) {
            throw ApiException.notFound("任务不存在");
        }
        return toDto(t);
    }

    /** 我的最近任务（默认 20 条） */
    @GetMapping("/digital-human/tasks")
    public Dtos.DigitalHumanListResp tasks(@RequestParam(value = "limit", required = false) Integer limit) {
        LoginUser u = user();
        int n = (limit == null || limit <= 0 || limit > 100) ? 20 : limit;
        List<DigitalHumanTask> rows = taskMapper.selectList(new LambdaQueryWrapper<DigitalHumanTask>()
                .eq(DigitalHumanTask::getUserId, u.id())
                .orderByDesc(DigitalHumanTask::getCreatedAt)
                .last("limit " + n));
        List<Dtos.DigitalHumanTaskDto> out = new ArrayList<>();
        for (DigitalHumanTask t : rows) {
            out.add(toDto(t));
        }
        return new Dtos.DigitalHumanListResp(out);
    }

    /** 取消：仅未进入视频生成阶段可取消（已花掉的火山费用退不回来） */
    @PostMapping("/digital-human/task/{id}/cancel")
    public Dtos.OkResp cancel(@PathVariable("id") String id) {
        LoginUser u = user();
        boolean ok = flow.cancel(id, u.id());
        if (!ok) {
            throw ApiException.badRequest("该任务已在生成视频，无法取消");
        }
        return new Dtos.OkResp(true);
    }

    private Dtos.DigitalHumanTaskDto toDto(DigitalHumanTask t) {
        return new Dtos.DigitalHumanTaskDto(
                t.getId(),
                t.getStatus(),
                t.getCurrentStep() == null ? "" : t.getCurrentStep(),
                t.getImageUrl(),
                t.getDialogue(),
                t.getAudioUrl(),
                t.getVideoUrl(),
                t.getError(),
                t.getCreditsCost(),
                t.getCreditsRefunded(),
                Secure.fmtCn(t.getCreatedAt()),
                /* [v296] 任务栏卡片要用它算「总耗时」，缺了会恒显示 0s */
                Secure.fmtCn(t.getUpdatedAt()));
    }
}
