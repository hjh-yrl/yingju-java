package com.yingju.controller;

import com.yingju.common.ApiException;
import com.yingju.dto.Dtos;
import com.yingju.entity.VoicePreset;
import com.yingju.security.LoginUser;
import com.yingju.security.UserContext;
import com.yingju.service.VoicePresetService;
import com.yingju.service.VoiceService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 配音生成控制器（v54）：
 *  - POST /shots/voice-generate  批量配音（body: projectId / shotIds? / model? / voice?）
 *  - GET  /shots/voice-status    项目配音进度（?project_id=）
 *  - [v236b] GET /voices/presets 系统音色库（用户端只读，替代前端硬编码列表）
 */
@RestController
public class VoiceController {

    private final VoiceService voiceService;
    private final VoicePresetService voicePresetService;

    public VoiceController(VoiceService voiceService, VoicePresetService voicePresetService) {
        this.voiceService = voiceService;
        this.voicePresetService = voicePresetService;
    }

    /**
     * [v236b] 系统音色库（只返回启用项，按 sortNo 升序）。
     *
     * <p>前端三处音色下拉（配音节点 / 成片工作台 / 分镜管理）统一读这个接口 ——
     * 改造前它们各自硬编码了一份列表且内容互不相同，用户选到后端没有映射的名字
     * 会静默回落默认音色。只读、无需分页（音色库是运营维护的小集合）。
     */
    /**
     * [v236c] 系统音色库（只返回启用且已上传音频的项，按 sortNo 升序）。
     *
     * <p>消费端：资产管理 → 角色 → 年龄段 → 音色弹窗里的「系统音色」。
     * 选中后前端调 {@code POST /assets/{id}/voice-preset} 把音频挂到该年龄段资产上。
     */
    @GetMapping("/voices/presets")
    public Dtos.VoicePresetListResp presets() {
        user();   /* 必须登录：音色库属产品内数据，不对匿名开放 */
        return new Dtos.VoicePresetListResp(voicePresetService.toDtoList(voicePresetService.listEnabled()));
    }

    /** 批量配音生成（逐镜同步，单镜失败不阻塞整体） */
    @PostMapping("/shots/voice-generate")
    public Dtos.VoiceGenResp generate(@RequestBody Dtos.VoiceGenReq req) {
        return voiceService.generate(user(), req);
    }

    /** 查询项目配音进度 */
    @GetMapping("/shots/voice-status")
    public Dtos.VoiceStatusResp status(@RequestParam(value = "project_id", required = false) String projectId) {
        return voiceService.status(user(), projectId);
    }

    private LoginUser user() {
        LoginUser u = UserContext.get();
        if (u == null) {
            throw ApiException.authExpired();
        }
        return u;
    }
}
