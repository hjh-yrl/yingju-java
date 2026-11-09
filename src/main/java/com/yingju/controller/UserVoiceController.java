package com.yingju.controller;

import com.yingju.common.ApiException;
import com.yingju.dto.Dtos;
import com.yingju.entity.UserVoice;
import com.yingju.security.LoginUser;
import com.yingju.security.UserContext;
import com.yingju.service.UserVoiceService;
import com.yingju.service.VolcTtsService;
import com.yingju.service.VolcVoiceCloneService;
import com.yingju.util.Secure;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.util.ArrayList;
import java.util.List;

/**
 * [v301] 我的音色：/my-voices*。
 *
 * <p>三条来源对应三个入口，别混：
 * <ul>
 *   <li>{@code GET /my-voices}：我的列表 + 系统池（池里只显示「我还没有的」）</li>
 *   <li>{@code POST /my-voices/from-pool}：从系统池添加一个（零成本）</li>
 *   <li>{@code POST /my-voices/bind}：绑定已有音色 ID（零成本，不训练）</li>
 *   <li>{@code POST /my-voices/clone}：上传录音真复刻（**按音色计费**，异步训练）</li>
 * </ul>
 *
 * <p>🔴 复刻是花钱的动作：接口本身不做「二次确认」，但前端必须先让用户勾选确认才提交 ——
 * 后端这一点只能靠日志（userId + speakerId）事后追溯。
 */
@RestController
public class UserVoiceController {

    private final UserVoiceService service;
    private final VolcVoiceCloneService clone;
    private final VolcTtsService tts;

    public UserVoiceController(UserVoiceService service, VolcVoiceCloneService clone, VolcTtsService tts) {
        this.service = service;
        this.clone = clone;
        this.tts = tts;
    }

    private LoginUser user() {
        LoginUser u = UserContext.get();
        if (u == null) {
            throw ApiException.authExpired();
        }
        return u;
    }

    /** 我的音色 + 系统池（池里过滤掉「我已经有的」） */
    @GetMapping("/my-voices")
    public Dtos.MyVoiceListResp list(@RequestParam(value = "include_disabled", required = false) Boolean includeDisabled) {
        LoginUser u = user();
        List<UserVoice> mine = service.myList(u.id(), includeDisabled != null && includeDisabled);
        List<UserVoice> pool = service.poolNotOwned(u.id());
        String ttsNotReady = tts.notReadyReason();
        String cloneNotReady = clone.cloneBlockedReason();
        return new Dtos.MyVoiceListResp(toDtos(mine), toDtos(pool),
                cloneNotReady == null, cloneNotReady,
                ttsNotReady == null, ttsNotReady,
                service.freeSlotCount());
    }

    /** 从系统池添加（复制一份到我名下，之后改名不影响别人） */
    @PostMapping("/my-voices/from-pool")
    public Dtos.MyVoiceDto addFromPool(@RequestBody Dtos.MyVoiceAddPoolReq req) {
        LoginUser u = user();
        if (req == null || req.poolId() == null || req.poolId().isBlank()) {
            throw ApiException.badRequest("缺少系统音色 ID");
        }
        return toDto(service.addFromPool(u.id(), req.poolId().trim()));
    }

    /** 绑定一个已有音色 ID（控制台里复刻好的 S_xxx / ICL_xxx，或官方 *_bigtts） */
    @PostMapping("/my-voices/bind")
    public Dtos.MyVoiceDto bind(@RequestBody Dtos.MyVoiceBindReq req) {
        LoginUser u = user();
        if (req == null) {
            throw ApiException.badRequest("缺少参数");
        }
        return toDto(service.bind(u.id(), req.name(), req.voiceType(), req.resourceId()));
    }

    /**
     * 上传录音做声音复刻（真训练，按音色位计费）。
     *
     * <p>🔴 {@code speakerId} 默认**不传**：槽位是平台的资源，由系统从池子里自动分配。
     * 让普通用户去控制台找「声音ID」再粘进来是不成立的 —— 那是给开发者看的字段。
     * 保留这个参数只为运维手工指定（排障时用）。
     *
     * @param file      录音文件 ≤10MB
     * @param text      录音里念的原文（必须逐字一致，否则 45001109 WERError）
     * @param speakerId 可选，运维手工指定音色槽位；不传即自动分配
     * @param name      显示名（可空，默认「我的音色」）
     */
    @PostMapping("/my-voices/clone")
    public Dtos.MyVoiceDto cloneVoice(@RequestParam("file") MultipartFile file,
                                      @RequestParam("text") String text,
                                      @RequestParam(value = "speakerId", required = false) String speakerId,
                                      @RequestParam(value = "name", required = false) String name) {
        LoginUser u = user();
        return toDto(service.cloneFromUpload(u.id(), file, text, name, speakerId));
    }

    /**
     * [v301] 只读预检槽位：这个 ID 能不能查到、还剩几次训练。
     *
     * <p>不训练、不计费。前端在用户填完槽位 ID 时就能给出结论，
     * 避免「传完录音、勾完计费确认，点提交才发现 ID 抄错」。
     */
    @PostMapping("/my-voices/probe-slot")
    public Dtos.MyVoiceProbeResp probeSlot(@RequestBody Dtos.MyVoiceProbeReq req) {
        user();
        return service.probeSlot(req == null ? null : req.voiceType());
    }

    /** 刷新训练状态（复刻是异步的，页面上要能手动刷） */
    @PostMapping("/my-voices/{id}/status")
    public Dtos.MyVoiceDto refreshStatus(@PathVariable("id") String id) {
        LoginUser u = user();
        return toDto(service.refreshStatus(u.id(), id));
    }

    /** 试听：合成一句话，不生成视频（所以只花 TTS 的钱） */
    @PostMapping("/my-voices/{id}/preview")
    public Dtos.MyVoicePreviewResp preview(@PathVariable("id") String id,
                                           @RequestBody(required = false) Dtos.MyVoicePreviewReq req) {
        LoginUser u = user();
        VolcTtsService.Result r = service.preview(u.id(), id, req == null ? null : req.text());
        return new Dtos.MyVoicePreviewResp(r.ok(), r.audioUrl(), r.reason());
    }

    @PutMapping("/my-voices/{id}")
    public Dtos.MyVoiceDto rename(@PathVariable("id") String id, @RequestBody Dtos.MyVoiceRenameReq req) {
        LoginUser u = user();
        if (req == null || req.name() == null || req.name().isBlank()) {
            throw ApiException.badRequest("名称不能为空");
        }
        return toDto(service.rename(u.id(), id, req.name()));
    }

    @PatchMapping("/my-voices/{id}/enabled")
    public Dtos.OkResp setEnabled(@PathVariable("id") String id, @RequestBody Dtos.MyVoiceEnabledReq req) {
        LoginUser u = user();
        service.setEnabled(u.id(), id, req == null || req.enabled() == null || req.enabled());
        return new Dtos.OkResp(true);
    }

    @DeleteMapping("/my-voices/{id}")
    public Dtos.OkResp delete(@PathVariable("id") String id) {
        LoginUser u = user();
        service.delete(u.id(), id);
        return new Dtos.OkResp(true);
    }

    private List<Dtos.MyVoiceDto> toDtos(List<UserVoice> rows) {
        List<Dtos.MyVoiceDto> out = new ArrayList<>();
        for (UserVoice v : rows) {
            out.add(toDto(v));
        }
        return out;
    }

    private Dtos.MyVoiceDto toDto(UserVoice v) {
        return new Dtos.MyVoiceDto(
                v.getId(),
                v.getName() == null ? "" : v.getName(),
                v.getVoiceType(),
                v.getResourceId(),
                v.getSource(),
                UserVoiceService.sourceLabel(v.getSource()),
                v.getStatus() == null ? "ready" : v.getStatus(),
                UserVoiceService.statusLabel(v.getStatus()),
                v.getFailReason(),
                v.getDemoAudioUrl(),
                v.getSampleAudioUrl(),
                v.getSampleText(),
                v.getEnabled() != null && v.getEnabled() == 1,
                v.getSortNo() == null ? 0 : v.getSortNo(),
                Secure.fmtCn(v.getCreatedAt()));
    }
}
