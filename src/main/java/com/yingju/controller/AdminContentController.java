package com.yingju.controller;

import com.yingju.common.ApiException;
import com.yingju.dto.Dtos;
import com.yingju.entity.VoicePreset;
import com.yingju.security.LoginUser;
import com.yingju.security.UserContext;
import com.yingju.service.AdminVisualStyleService;
import com.yingju.service.PromptTemplateService;
import com.yingju.service.VoicePresetService;
import com.yingju.storage.StorageService;
import com.yingju.util.Secure;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.util.Locale;

/** [v78] admin 内容运营：系统风格库（/admin/visual-styles）+ 任务提示词模板（/admin/prompt-templates）
 *  + 平台图片上传（/admin/upload-image，无项目归属校验）。仅 role=admin。 */
@RestController
public class AdminContentController {

    private final AdminVisualStyleService styleService;
    private final PromptTemplateService templateService;
    private final StorageService storageService;
    /** [v184] 剧本五阶段工作流配置（顺序/开关/模型/步骤名） */
    private final com.yingju.service.ScriptWorkflowAdminService workflowAdminService;
    /** [v236b] 系统音色库维护 */
    private final VoicePresetService voicePresetService;

    public AdminContentController(AdminVisualStyleService styleService,
                                  PromptTemplateService templateService,
                                  StorageService storageService,
                                  com.yingju.service.ScriptWorkflowAdminService workflowAdminService,
                                  VoicePresetService voicePresetService) {
        this.styleService = styleService;
        this.templateService = templateService;
        this.storageService = storageService;
        this.workflowAdminService = workflowAdminService;
        this.voicePresetService = voicePresetService;
    }

    /* ---------------- [v184] 剧本生成五阶段工作流 ---------------- */

    /** 阶段清单（含停用项，后台要看到并开关）。提示词正文不在这里返回 —— 由前端按 promptNode
     *  去 /admin/prompt-templates 取，保证「同一份提示词只有一处真相」。 */
    @GetMapping("/admin/script-workflow/stages")
    public Dtos.WorkflowStageListResp listWorkflowStages() {
        guard();
        return workflowAdminService.list();
    }

    /** 更新某阶段（步骤名/说明/顺序/开关/模型/是否按集循环）。null 字段保持原值。 */
    @PutMapping("/admin/script-workflow/stages/{id}")
    public Dtos.WorkflowStageDto updateWorkflowStage(@PathVariable("id") String id,
                                                     @RequestBody Dtos.WorkflowStageSaveReq req) {
        guard();
        return workflowAdminService.update(id, req);
    }

    /* ---------------- 系统风格库 ---------------- */

    @GetMapping("/admin/visual-styles")
    public Dtos.VisualStyleListResp listStyles() {
        guard();
        return styleService.list();
    }

    @PostMapping("/admin/visual-styles")
    public Dtos.VisualStyleDto createStyle(@RequestBody Dtos.AdminVisualStyleSaveReq req) {
        guard();
        return styleService.create(req);
    }

    @PutMapping("/admin/visual-styles/{id}")
    public Dtos.VisualStyleDto updateStyle(@PathVariable("id") String id,
                                           @RequestBody Dtos.AdminVisualStyleSaveReq req) {
        guard();
        return styleService.update(id, req);
    }

    @DeleteMapping("/admin/visual-styles/{id}")
    public Dtos.TnVoidResp deleteStyle(@PathVariable("id") String id) {
        guard();
        return styleService.delete(id);
    }

    /** AI 生成系统风格封面图（model_code 可选，默认 image 默认模型），成功回填 image_url */
    @PostMapping("/admin/visual-styles/{id}/generate-image")
    public Dtos.GenImageResp generateStyleImage(@PathVariable("id") String id,
                                                @RequestBody(required = false) com.fasterxml.jackson.databind.JsonNode body) {
        guard();
        String mc = body == null || body.get("model_code") == null ? null : body.get("model_code").asText();
        return styleService.generateImage(id, mc);
    }

    /* ---------------- 任务提示词模板 ---------------- */

    @GetMapping("/admin/prompt-templates")
    public Dtos.PromptTemplateListResp listTemplates(@RequestParam(value = "node", required = false) String node,
                                                     @RequestParam(value = "purpose", required = false) String purpose) {
        guard();
        return templateService.list(node, purpose);
    }

    @PostMapping("/admin/prompt-templates")
    public Dtos.PromptTemplateDto createTemplate(@RequestBody Dtos.PromptTemplateSaveReq req) {
        guard();
        return templateService.create(req);
    }

    @PutMapping("/admin/prompt-templates/{id}")
    public Dtos.PromptTemplateDto updateTemplate(@PathVariable("id") String id,
                                                 @RequestBody Dtos.PromptTemplateSaveReq req) {
        guard();
        return templateService.update(id, req);
    }

    @DeleteMapping("/admin/prompt-templates/{id}")
    public Dtos.TnVoidResp deleteTemplate(@PathVariable("id") String id) {
        guard();
        return templateService.delete(id);
    }

    /* ---------------- [v236c] 系统音色库 ----------------
       一个音色 = 名字 + 参考音频，消费端是「资产管理 → 角色 → 年龄段 → 音色」。
       用户端只读 /voices/presets（VoiceController），这里是后台维护入口。 */

    @GetMapping("/admin/voice-presets")
    public Dtos.VoicePresetListResp listVoicePresets() {
        guard();
        return new Dtos.VoicePresetListResp(voicePresetService.toDtoList(voicePresetService.listAll()));
    }

    @PostMapping("/admin/voice-presets")
    public Dtos.VoicePresetDto createVoicePreset(@RequestBody Dtos.VoicePresetSaveReq req) {
        guard();
        return toDto(voicePresetService.create(req));
    }

    @PutMapping("/admin/voice-presets/{id}")
    public Dtos.VoicePresetDto updateVoicePreset(@PathVariable("id") String id,
                                                 @RequestBody Dtos.VoicePresetSaveReq req) {
        guard();
        return toDto(voicePresetService.update(id, req));
    }

    @DeleteMapping("/admin/voice-presets/{id}")
    public Dtos.TnVoidResp deleteVoicePreset(@PathVariable("id") String id) {
        guard();
        voicePresetService.delete(id);
        return new Dtos.TnVoidResp(true, 1);
    }

    /**
     * 上传音色参考音频（音色库用）。返回的地址直接填进音色的 audioUrl。
     *
     * <p>时长口径与「资产年龄段上传音色」完全一致（≥2 秒、>5 秒截前 5 秒并转 mp3），
     * 由 {@link com.yingju.util.AudioNormalizer} 统一实现 —— 两条入口不能各有一套标准。
     */
    @PostMapping("/admin/upload-audio")
    public Dtos.UrlResp adminUploadAudio(@RequestParam("file") MultipartFile file) {
        guard();
        return voicePresetService.uploadAudio(file);
    }

    private static Dtos.VoicePresetDto toDto(VoicePreset p) {
        return new Dtos.VoicePresetDto(p.getId(), p.getName(), p.getAudioUrl(),
                p.getDescription(), p.getSortNo(), p.getStatus());
    }

    /* ---------------- 平台图片上传（admin 风格封面等，无项目归属校验） ---------------- */

    @PostMapping("/admin/upload-image")
    public Dtos.UrlResp adminUpload(@RequestParam("file") MultipartFile file) {
        guard();
        String fname = (file.getOriginalFilename() == null ? "" : file.getOriginalFilename()).toLowerCase(Locale.ROOT);
        if (!fname.matches(".*\\.(jpe?g|png|webp)$")) {
            throw ApiException.badRequest("仅支持 jpg / png / webp 格式");
        }
        if (file.getSize() > 10 * 1024 * 1024) {
            throw ApiException.badRequest("文件大小超过 10MB 限制");
        }
        try {
            String path = "assets/" + Secure.uuid() + "_ref.png";
            String url = storageService.put(path, file.getBytes(), file.getContentType());
            return new Dtos.UrlResp(url);
        } catch (java.io.IOException e) {
            throw new ApiException(500, "上传失败");
        }
    }

    private LoginUser guard() {
        LoginUser u = UserContext.get();
        if (u == null) {
            throw ApiException.authExpired();
        }
        if (!u.isAdmin()) {
            throw ApiException.forbidden("需要管理员权限");
        }
        return u;
    }
}
