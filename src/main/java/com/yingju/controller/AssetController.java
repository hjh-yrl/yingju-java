package com.yingju.controller;

import com.yingju.common.ApiException;
import com.yingju.dto.Dtos;
import com.yingju.security.LoginUser;
import com.yingju.security.UserContext;
import com.yingju.service.AssetGenService;
import com.yingju.service.AssetService;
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

/** 资产模块（B2 批）：/assets*（列表/新建/编辑/删除/公开/引用/候选/生成任务） */
@RestController
public class AssetController {

    private final AssetService assetService;
    private final AssetGenService assetGenService;

    public AssetController(AssetService assetService, AssetGenService assetGenService) {
        this.assetService = assetService;
        this.assetGenService = assetGenService;
    }

    @GetMapping("/assets")
    public Dtos.AssetsResp list(@RequestParam(value = "scope", required = false) String scope,
                                @RequestParam(value = "kind", required = false) String kind,
                                @RequestParam(value = "project_id", required = false) String projectId,
                                @RequestParam(value = "role_id", required = false) String roleId) {
        return assetService.list(user(), scope, kind, projectId, roleId);
    }

    /* [v153b] 轻量索引：项目内「资产图 url → 名称/类型」。供视频制作面板回显参考图时精确分组。
       注意路径要在 /assets/{id} 之前声明，避免 "ref-index" 被当成 {id}。 */
    @GetMapping("/assets/ref-index")
    public Dtos.AssetRefIndexResp refIndex(@RequestParam(value = "project_id", required = false) String projectId) {
        return assetService.refIndex(user(), projectId);
    }

    /* [v219] 视频制作「添加人物造型」全屏选择：角色 → 年龄段 → 造型 三级树（每个造型只带批准的那张图）。
       路径同样要在 /assets/{id} 之前声明。 */
    @GetMapping("/assets/person-tree")
    public Dtos.PersonTreeResp personTree(@RequestParam(value = "project_id", required = false) String projectId) {
        return assetService.personTree(user(), projectId);
    }

    @PostMapping("/assets")
    public Dtos.AssetCreateResp create(@RequestBody Dtos.AssetCreateReq req) {
        return assetService.create(user(), req);
    }

    /** [v68] 单资产重生成（弹窗选模型/比例/可编辑描述），body { model, description, aspectRatio, imageUrls }
     *  [v73d] 支持 imageUrls 参考图（人物 / 服饰 / 发型 / 鞋子等）
     *  [v74] 支持 resolution 图片分辨率（1K/2K/4K，默认 1K） */
    @PostMapping("/assets/{id}/regenerate")
    public Dtos.AssetRegenResp regenerate(@PathVariable("id") String id,
                                          @RequestBody(required = false) Dtos.AssetRegenReq req) {
        return assetService.regenerate(user(), id,
                req == null ? null : req.model(),
                req == null ? null : req.description(),
                req == null ? null : req.aspectRatio(),
                req == null ? null : req.imageUrls(),
                req == null ? null : req.resolution());
    }

    /** [v73d] 上传参考图（人物 / 服饰 / 发型 / 鞋子等）：只存文件返回地址，不改资产主图 */
    @PostMapping("/assets/{id}/reference-image")
    public Dtos.UrlResp uploadReferenceImage(@PathVariable("id") String id,
                                             @RequestParam("file") MultipartFile file) {
        return assetService.uploadRefImage(user(), id, file);
    }

    /** [v73m] 把某张图设为资产封面（「候选」按钮） */
    @PostMapping("/assets/{id}/images/{imageId}/set-cover")
    public Dtos.AssetDto setCover(@PathVariable("id") String id,
                                  @PathVariable("imageId") String imageId) {
        return assetService.setCover(user(), id, imageId);
    }

    /** [v73m] 删除某张图片记录（「拒绝」按钮 = 直接删除） */
    @DeleteMapping("/assets/{id}/images/{imageId}")
    public Dtos.AssetImagesResp deleteImage(@PathVariable("id") String id,
                                            @PathVariable("imageId") String imageId) {
        return assetService.deleteImage(user(), id, imageId);
    }

    /** [v68] 资产描述（AI 提示词）LLM 扩写：返回扩写结果，不落库，由前端确认后随 regenerate 提交 */
    @PostMapping("/assets/{id}/expand-description")
    public Dtos.PromptExpandResp expandDescription(@PathVariable("id") String id,
                                                   @RequestBody(required = false) Dtos.PromptExpandReq req) {
        return assetGenService.expandDescription(user(), id, req);
    }

    @PutMapping("/assets/{id}")
    public Dtos.AssetDto update(@PathVariable("id") String id, @RequestBody Dtos.AssetPatchReq req) {
        return assetService.update(user(), id, req);
    }

    @PatchMapping("/assets/{id}")
    public Dtos.AssetDto patch(@PathVariable("id") String id, @RequestBody Dtos.AssetPatchReq req) {
        return assetService.update(user(), id, req);
    }

    @DeleteMapping("/assets/{id}")
    public Dtos.OkResp delete(@PathVariable("id") String id) {
        return assetService.delete(user(), id);
    }

    @PostMapping("/assets/{id}/apply-public")
    public Dtos.AssetDto applyPublic(@PathVariable("id") String id) {
        return assetService.applyPublic(user(), id);
    }

    @PostMapping("/assets/{id}/cancel-public")
    public Dtos.AssetDto cancelPublic(@PathVariable("id") String id) {
        return assetService.cancelPublic(user(), id);
    }

    @GetMapping("/assets/{id}/references")
    public Dtos.AssetRefsResp references(@PathVariable("id") String id) {
        return assetService.references(user(), id);
    }

    /* [v73] 资产图片历史（多图查看）+ 逐张审核（批准/拒绝） */

    @GetMapping("/assets/{id}/images")
    public Dtos.AssetImagesResp images(@PathVariable("id") String id) {
        return assetService.listImages(user(), id);
    }

    /** [v76r] 角色树内「已批准」的图片（= 各年龄段主造型），供资产卡片「全屏查看」用 */
    @GetMapping("/assets/{id}/approved-images")
    public Dtos.AssetImagesResp approvedImages(@PathVariable("id") String id) {
        return assetService.approvedImagesInTree(user(), id);
    }

    /** [v76s] 资产树内全部图片（含子级年龄/造型），供工作台左侧「生成记录」用 */
    @GetMapping("/assets/{id}/images-tree")
    public Dtos.AssetImagesResp imagesTree(@PathVariable("id") String id) {
        return assetService.imagesInTree(user(), id);
    }

    @PostMapping("/assets/{id}/images/{imageId}/review")
    public Dtos.AssetImageDto reviewImage(@PathVariable("id") String id,
                                          @PathVariable("imageId") String imageId,
                                          @RequestBody Dtos.AssetImageReviewReq req) {
        return assetService.reviewImage(user(), id, imageId, req == null ? null : req.status());
    }

    /** [v73b] 上传图片替换资产主图（资产卡片左下角「上传」） */
    @PostMapping("/assets/{id}/image")
    public Dtos.AssetDto uploadImage(@PathVariable("id") String id,
                                     @RequestParam("file") MultipartFile file) {
        return assetService.uploadImage(user(), id, file);
    }

    /* ===== [v217] 年龄段音色 ===== */

    /** 上传音色参考音频（工作台年龄 chip →「音色」弹窗）：至少 2 秒，超 5 秒自动截断 */
    @PostMapping("/assets/{id}/voice")
    public Dtos.AssetDto uploadVoice(@PathVariable("id") String id,
                                     @RequestParam("file") MultipartFile file) {
        return assetService.uploadVoice(user(), id, file);
    }

    /** 删除音色（清空 voice_url） */
    @DeleteMapping("/assets/{id}/voice")
    public Dtos.AssetDto clearVoice(@PathVariable("id") String id) {
        return assetService.clearVoice(user(), id);
    }

    /**
     * [v236c] 套用系统音色库里的某个音色到这个年龄段资产：把该音色的参考音频写进 voice_url。
     *
     * <p>与「上传自己的音色」并列的第二种方式：不想自己录的用户直接从后台维护好的系统音色里挑。
     * body：{@code {"presetId":"..."}}。
     */
    @PostMapping("/assets/{id}/voice-preset")
    public Dtos.AssetDto applyVoicePreset(@PathVariable("id") String id,
                                          @RequestBody Dtos.VoicePresetPickReq req) {
        return assetService.applyVoicePreset(user(), id, req == null ? null : req.presetId());
    }

    @PostMapping("/assets/reference")
    public Dtos.AssetRefResp addReference(@RequestBody Dtos.AssetRefReq req) {
        return assetService.addReference(user(), req);
    }

    @GetMapping("/assets/auto-candidates")
    public Dtos.AutoCandidatesResp autoCandidates(@RequestParam("project_id") String projectId,
                                                  @RequestParam(value = "types", required = false) String types) {
        return assetService.autoCandidates(user(), projectId, types);
    }

    /** [v58] 图生视频「自动匹配资产」：按分镜内容从资产库挑参考图 */
    @GetMapping("/shots/{id}/suggest-assets")
    public Dtos.SuggestAssetsResp suggestAssets(@PathVariable("id") String shotId,
                                                @RequestParam(value = "limit", required = false) Integer limit) {
        return assetService.suggestForShot(user(), shotId, limit);
    }

    @GetMapping("/assets/generation-task/{id}")
    public Dtos.GenTaskDetailResp generationTaskDetail(@PathVariable("id") String id) {
        return assetService.generationTaskDetail(user(), id);
    }

    @GetMapping("/assets/generation-tasks")
    public Dtos.GenTaskListResp generationTasks(@RequestParam(value = "project_id", required = false) String projectId) {
        return assetService.generationTasks(user(), projectId);
    }

    @PostMapping("/assets/generation-tasks/{id}/cancel")
    public Dtos.GenTaskCancelResp cancelTask(@PathVariable("id") String id) {
        return assetService.cancelTask(user(), id);
    }

    /** [v227] POST /assets/{id}/compose 资产组合「任务提交」：把选中的资产图片拼成一张网格图，
     *  落成该资产的一条新图片历史。纯拼接（不调模型、不扣积分）。 */
    @PostMapping("/assets/{id}/compose")
    public Dtos.AssetComposeResp compose(@PathVariable("id") String id,
                                         @RequestBody(required = false) Dtos.AssetComposeReq req) {
        return assetService.compose(user(), id, req);
    }

    /** [v228][v230] POST /assets/{id}/reverse-look 造型反推：拿选中的造型图喂图像模型，反推出
     *  服饰 / 发型 / 鞋子三张**透明底单品图**，写回本资产的参考图配置。
     *  ⚠️ 真生成：每个类目扣一次单张图积分。
     *  [v230] 改为**异步任务**：本接口只建任务并**毫秒级返回 taskId**，三类在后台**并行**出图，
     *  进度/结果由任务中心（GET /assets/generation-tasks 的 children）展示 —— 原先是同步串行，
     *  跑完 3 类才返回（3~5 分钟），任务列表里看不到。 */
    @PostMapping("/assets/{id}/reverse-look")
    public Dtos.ReverseLookTaskResp reverseLook(@PathVariable("id") String id,
                                                @RequestBody(required = false) Dtos.ReverseLookReq req) {
        return assetService.reverseLook(user(), id, req);
    }

    /** [v162] POST /assets/generation-tasks/{id}/retry 重试失败的资产生成任务：
     *  只把失败项重置为 pending 重跑，已成功的图不重复生成、不重复扣费。 */
    @PostMapping("/assets/generation-tasks/{id}/retry")
    public Dtos.GenTaskCancelResp retryTask(@PathVariable("id") String id) {
        return assetService.retryTask(user(), id);
    }

    /** [v162e-6] POST /assets/generation-tasks/{id}/items/{itemId}/retry
     *  重试**单个**失败子项（任务树里每张图右侧的「重试」）。
     *  ⚠️ 与任务级重试的区别：任务还在 running（别的图在跑）时也能用，
     *  不必等整批结束；同样只补跑这一张、已成功的不重复扣费。 */
    @PostMapping("/assets/generation-tasks/{id}/items/{itemId}/retry")
    public Dtos.GenTaskCancelResp retryItem(@PathVariable("id") String id,
                                           @PathVariable("itemId") String itemId) {
        return assetService.retryItem(user(), id, itemId);
    }

    /** B3：POST /assets/generate-batch 项目资产批量自动生成（异步任务，轮询 generation-task/{id}） */
    @PostMapping("/assets/generate-batch")
    public Dtos.BatchGenResp generateBatch(@RequestBody Dtos.BatchGenReq req) {
        return assetService.scheduleBatch(user(), req);
    }

    /** [v118] POST /assets/extract-batch 资产抽取：从剧本提取 人物/场地/道具 只建记录（不生成图片、不扣积分） */
    @PostMapping("/assets/extract-batch")
    public Dtos.ExtractBatchResp extractBatch(@RequestBody Dtos.ExtractBatchReq req) {
        return assetService.extractBatch(user(), req);
    }

    /** [v162] POST /assets/review-batch 资产「一键审核」：一次批准/拒绝多个资产的草稿图。
     *  items 传 [{assetId, imageId?}]，imageId 省略时由后端挑该资产当前应审的那张。 */
    @PostMapping("/assets/review-batch")
    public Dtos.ReviewBatchResp reviewBatch(@RequestBody Dtos.ReviewBatchReq req) {
        return assetService.reviewBatch(user(), req);
    }

    private LoginUser user() {
        LoginUser u = UserContext.get();
        if (u == null) {
            throw ApiException.authExpired();
        }
        return u;
    }
}
