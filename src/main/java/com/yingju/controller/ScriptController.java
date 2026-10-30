package com.yingju.controller;

import com.yingju.common.ApiException;
import com.yingju.dto.Dtos;
import com.yingju.security.LoginUser;
import com.yingju.security.UserContext;
import com.yingju.service.ContentVersionService;
import com.yingju.service.ScriptExportService;
import com.yingju.service.ScriptGenService;
import com.yingju.service.ScriptImportService;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/** 剧本相关（/script/generate、/script/template、/script/import 全部需登录） */
@RestController
public class ScriptController {

    private final ScriptGenService scriptGenService;
    private final ScriptImportService scriptImportService;
    private final ScriptExportService scriptExportService;
    /* [v274b] 覆盖式写入口之前自动存版本快照（见 autoSnapshot 的三条自我保护） */
    private final ContentVersionService contentVersionService;

    public ScriptController(ScriptGenService scriptGenService, ScriptImportService scriptImportService,
                            ScriptExportService scriptExportService,
                            ContentVersionService contentVersionService) {
        this.scriptGenService = scriptGenService;
        this.scriptImportService = scriptImportService;
        this.scriptExportService = scriptExportService;
        this.contentVersionService = contentVersionService;
    }

    /** POST /script/generate：真实 LLM 生成（可续写），计费/快照/流水同事务语义对齐线上 */
    @PostMapping("/script/generate")
    public Dtos.ScriptGenResp generate(@RequestBody Dtos.ScriptGenReq req) {
        /* [v274b] 生成会覆盖已有集/幕 —— 先把当前剧本存一版，失败也不拦生成 */
        contentVersionService.autoSnapshot(req.projectId(), ContentVersionService.KIND_SCRIPT, user(), "generate");
        return scriptGenService.generate(user(), req);
    }

    /** POST /script/characters/expand：AI 通读剧本生成角色描述（可指定 chat 模型），计费不落库 */
    @PostMapping("/script/characters/expand")
    public Dtos.CharacterDescExpandResp expandCharacter(@RequestBody Dtos.CharacterDescExpandReq req,
                                                        @RequestParam("project_id") String projectId) {
        return scriptGenService.expandCharacterDescription(user(), projectId, req);
    }

    /**
     * [v187] POST /script/characters/expand-all：一键生成全部角色描述。
     *
     * <p>异步受理：立刻返回父任务 id（任务中心据此折叠出 N 个角色子任务），
     * 后端在 {@link ScriptGenService} 里并行跑并**逐条落库**。
     * 替代原先「前端串行 for 循环调 N 次同步接口、整批跑完才保存」的老链路
     * —— 那条链路有三个实测缺陷：不进任务列表、30 个角色要等 8.5 分钟、中途刷新全丢。
     */
    @PostMapping("/script/characters/expand-all")
    public Dtos.CharacterExpandAllResp expandAllCharacters(@RequestBody(required = false) Dtos.CharacterExpandAllReq req,
                                                           @RequestParam("project_id") String projectId) {
        return scriptGenService.expandAllCharacterDescriptions(user(), projectId, req);
    }

    /** [v173-需求5] POST /script/episodes/rewrite：真实 LLM 重写指定集并落库（此前是空实现，只扣费） */
    @PostMapping("/script/episodes/rewrite")
    public Dtos.ScriptRewriteResp rewriteEpisode(@RequestBody Dtos.ScriptRewriteReq req) {
        /* [v274b] 重写会把该集原有幕/对白整体覆盖 —— 先存档 */
        contentVersionService.autoSnapshot(req.projectId(), ContentVersionService.KIND_SCRIPT, user(), "rewrite");
        return scriptGenService.rewriteEpisode(user(), req);
    }

    /** GET /script/template：下载导入模板 .docx */
    @GetMapping("/script/template")
    public ResponseEntity<byte[]> template() {
        byte[] bytes = scriptImportService.templateBytes();
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.wordprocessingml.document"))
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename=\"yingju-script-template.docx\"; filename*=UTF-8''"
                                + java.net.URLEncoder.encode("映剧AI剧本导入模板.docx", java.nio.charset.StandardCharsets.UTF_8))
                .body(bytes);
    }

    /**
     * [v274] GET /projects/{id}/script/export[?episodeIds=a,b,c]：导出剧本为 Word（.docx）。
     *
     * <p>导出的文本能**被 /script/import 原样吃回去**（集/场景/人物/道具/对白/旁白全部落在
     * 导入侧的行首正则上）—— 实测 3 集 12 幕 64 条对白导出后重新导入，条数完全一致，
     * 所以这是一条闭环，不是一份只能看的成品。
     *
     * <p>权限：走 ProjectService.requireOwned（缺失 404 / 越权 403），与剧本其它接口同一口径。
     */
    @GetMapping("/projects/{id}/script/export")
    public ResponseEntity<byte[]> exportScript(@PathVariable("id") String projectId,
                                               @RequestParam(value = "episodeIds", required = false)
                                               String episodeIds) {
        LoginUser u = user();
        List<String> ids = new ArrayList<>();
        if (episodeIds != null && !episodeIds.isBlank()) {
            for (String s : episodeIds.split(",")) {
                if (!s.isBlank()) {
                    ids.add(s.trim());
                }
            }
        }
        byte[] bytes = scriptExportService.exportDocx(projectId, u, ids);
        String fileName = scriptExportService.safeFileName(projectId, u) + ".docx";
        String encoded = java.net.URLEncoder.encode(fileName, java.nio.charset.StandardCharsets.UTF_8)
                /* URLEncoder 把空格编成 '+'，浏览器存盘会变成加号，必须换回 %20 */
                .replace("+", "%20");
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(
                        "application/vnd.openxmlformats-officedocument.wordprocessingml.document"))
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename=\"script.docx\"; filename*=UTF-8''" + encoded)
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .body(bytes);
    }

    /** POST /script/import（multipart: project_id + file；.docx/.md/.txt ≤5MB） */
    @PostMapping("/script/import")
    public Dtos.ScriptImportResp importScript(@RequestParam("project_id") String projectId,
                                              @RequestParam("file") MultipartFile file,
                                              /* [v255] 可选：导入后是否自动潜发资产生成。
                                                 缺省 true —— 剧本页不传，行为与历史一致（零回归）；
                                                 AI 助手按用户在确认卡上的勾选显式传 true/false。 */
                                              @RequestParam(value = "auto_assets", required = false,
                                                      defaultValue = "true") boolean autoAssets) {
        if (file == null || file.isEmpty()) {
            throw ApiException.badRequest("缺少上传文件");
        }
        /* [v274b] 导入会按集号覆盖现有剧本 —— 先把导入前的样子存一版 */
        contentVersionService.autoSnapshot(projectId, ContentVersionService.KIND_SCRIPT, user(), "import");
        try {
            return scriptImportService.importFile(user(), projectId,
                    file.getOriginalFilename() == null ? "" : file.getOriginalFilename(), file.getBytes(),
                    autoAssets);
        } catch (IOException e) {
            throw ApiException.badRequest("文件解析失败：" + e.getMessage());
        }
    }

    /**
     * [v275] POST /script/import/preview —— **只识别、不落库**。
     *
     * <p>为什么单开一个接口而不是给 /script/import 加个 preview 开关：
     * 预览这一步可能真的会调大模型（自由格式剧本兜底），耗时 10~60 秒。
     * 如果和落库合在一个接口里，用户看到「识别出 3 集」觉得不对时，
     * 库其实已经被覆盖了 —— 预览的价值就在于**一个字节都不写**。
     *
     * <p>返回体里带完整结构（body），前端确认时原样交回 /script/import/commit。
     */
    @PostMapping("/script/import/preview")
    public Dtos.ScriptPreviewResp previewImport(@RequestParam("project_id") String projectId,
                                                @RequestParam("file") MultipartFile file) {
        if (file == null || file.isEmpty()) {
            throw ApiException.badRequest("缺少上传文件");
        }
        try {
            return scriptImportService.preview(user(), projectId,
                    file.getOriginalFilename() == null ? "" : file.getOriginalFilename(), file.getBytes());
        } catch (IOException e) {
            throw ApiException.badRequest("文件解析失败：" + e.getMessage());
        }
    }

    /**
     * [v275] POST /script/import/commit —— 用户确认预览后落库。
     *
     * <p>覆盖式写入，所以和 /script/import 一样先自动存一版版本快照（V38 的 content_versions），
     * 导错了还能从剧本页的「历史版本」一键回滚。
     */
    /**
     * [v279] POST /script/import/preview-text —— 粘贴文字导入的识别预览。
     *
     * <p>与 /script/import/preview 走**同一条**识别链（正则优先、认不全才用大模型、同样计费与缓存），
     * 唯一区别是原文从请求体来、不经过文件上传。
     * 确认落库仍然复用 /script/import/commit（前端把返回的 body 原样交回）。
     */
    @PostMapping("/script/import/preview-text")
    public Dtos.ScriptPreviewResp previewImportText(@RequestBody Dtos.ScriptPreviewTextReq req) {
        if (req == null || req.projectId() == null || req.projectId().isBlank()) {
            throw ApiException.badRequest("缺少 projectId");
        }
        return scriptImportService.previewText(user(), req.projectId(), req.text());
    }

    @PostMapping("/script/import/commit")
    public Dtos.ScriptImportResp commitImport(@RequestBody Dtos.ScriptCommitReq req) {
        if (req == null || req.projectId() == null || req.projectId().isBlank()) {
            throw ApiException.badRequest("缺少 projectId");
        }
        contentVersionService.autoSnapshot(req.projectId(), ContentVersionService.KIND_SCRIPT, user(),
                "import");
        return scriptImportService.commit(user(), req);
    }

    private LoginUser user() {
        LoginUser u = UserContext.get();
        if (u == null) {
            throw ApiException.authExpired();
        }
        return u;
    }
}