package com.yingju.controller;

import com.yingju.common.ApiException;
import com.yingju.dto.Dtos;
import com.yingju.entity.PortraitLibrary;
import com.yingju.security.LoginUser;
import com.yingju.security.UserContext;
import com.yingju.service.PortraitLibraryService;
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

import java.util.List;

/**
 * [v292] 本地虚拟人像库：/portraits*。
 *
 * <p>用途：把火山方舟「预置人像库」的标准人脸特写搬进自有库，
 * 供「口播 / 数字人」挑选使用。<b>不参与剧本资产体系</b>（不进 assets 表）。
 *
 * <p>⚠️ 预置库无法批量枚举（实测 ListAssets 按账号隔离，传平台 GroupId 返回 0 条），
 * 所以导入只能由用户从方舟体验中心复制 asset ID 后粘贴进来。
 */
@RestController
public class PortraitController {

    private final PortraitLibraryService service;

    public PortraitController(PortraitLibraryService service) {
        this.service = service;
    }

    private LoginUser user() {
        LoginUser u = UserContext.get();
        if (u == null) {
            throw ApiException.authExpired();
        }
        return u;
    }

    /**
     * 列表：默认只返回「公共 + 自己」且已启用的；管理员看全部。
     *
     * <p>🔴 踩过：原先把第二个参数写成常量 true（那是旧的 userScoped 语义），
     * 管理员反而查不到自己导入的形象 —— 详见 service.list() 的注释。
     */
    @GetMapping("/portraits")
    public Dtos.PortraitListResp list(@RequestParam(value = "include_disabled", required = false) Boolean includeDisabled) {
        LoginUser u = user();
        List<PortraitLibrary> rows = service.list(u.id(), isAdmin(u),
                includeDisabled != null && includeDisabled);
        /* [v303] 绑定关系一次性取出（portraitId -> voiceType），避免每条一次查询 */
        java.util.Map<String, String> binds = service.voiceBinds(u.id());
        List<Dtos.PortraitDto> out = rows.stream()
                .map(p -> toDto(p, binds.get(p.getId()))).toList();
        return new Dtos.PortraitListResp(out);
    }

    /**
     * 从火山预置人像库导入（粘贴 asset ID）。逐条返回结果，一条失败不影响其余。
     *
     * <p>管理员导入的落成<b>公共形象</b>（user_id=NULL），普通用户导入的只归自己。
     * 🔴 否则管理员在后台导入的形象，普通用户在口播选形象时一条都看不到。
     */
    @PostMapping("/portraits/import")
    public Dtos.PortraitImportResp importFromVolc(@RequestBody Dtos.PortraitImportReq req) {
        if (req == null) {
            throw ApiException.badRequest("缺少参数");
        }
        LoginUser u = user();
        String ownerId = isAdmin(u) ? null : u.id();
        List<PortraitLibraryService.ImportResult> results =
                service.importFromVolc(ownerId, req.assetIds(), req.tags());
        List<Dtos.PortraitImportItem> items = results.stream()
                .map(r -> new Dtos.PortraitImportItem(r.assetId(), r.ok(), r.name(), r.imageUrl(), r.error()))
                .toList();
        int ok = (int) results.stream().filter(PortraitLibraryService.ImportResult::ok).count();
        return new Dtos.PortraitImportResp(results.size(), ok, results.size() - ok, items);
    }

    /**
     * [v300] 上传自己的形象图（multipart）。
     *
     * <p>普通用户拿不到火山 asset ID，v292 的「粘贴 ID 导入」对他们是死路 ——
     * 这里让他们直接传自己手里的人像照。落库是<b>私有形象</b>（user_id=当前用户），
     * 只有本人能改名/下架/删除，其他人看不到。
     *
     * <p>合规前置在<b>前端</b>（上传前必须勾选「拥有该肖像使用权」），
     * 后端不再重复判 —— 但日志里记了 userId + 文件名，出问题可追。
     */
    @PostMapping("/portraits/upload")
    public Dtos.PortraitDto upload(@RequestParam("file") MultipartFile file,
                                  @RequestParam(value = "name", required = false) String name) {
        LoginUser u = user();
        return toDto(service.upload(u.id(), file, name));
    }

    /** 改名 / 改标签 */
    @PutMapping("/portraits/{id}")
    public Dtos.PortraitDto update(@PathVariable("id") String id, @RequestBody Dtos.PortraitUpdateReq req) {
        LoginUser u = user();
        PortraitLibrary p = service.rename(id, u.id(), isAdmin(u), req.name(), req.tags());
        return toDto(p);
    }

    /** 上架 / 下架（不删行，避免已引用它的任务取不到图） */
    @PatchMapping("/portraits/{id}/enabled")
    public Dtos.OkResp setEnabled(@PathVariable("id") String id, @RequestBody Dtos.PortraitEnabledReq req) {
        LoginUser u = user();
        service.setEnabled(id, u.id(), isAdmin(u), req == null || req.enabled() == null || req.enabled());
        return new Dtos.OkResp(true);
    }

    @DeleteMapping("/portraits/{id}")
    public Dtos.OkResp delete(@PathVariable("id") String id) {
        LoginUser u = user();
        service.delete(id, u.id(), isAdmin(u));
        return new Dtos.OkResp(true);
    }

    /** 角色判定统一走 LoginUser.isAdmin()，避免各处自己比字符串口径不一 */
    private boolean isAdmin(LoginUser u) {
        return u.isAdmin();
    }

    /**
     * [v303] 给形象绑定/解绑一个音色（{@code voiceType} 传空即解绑）。
     *
     * <p>绑完下次选这个形象，口播弹窗会自动带出这个音色 —— 不用每次都重选。
     */
    @PutMapping("/portraits/{id}/voice")
    public Dtos.PortraitDto bindVoice(@PathVariable("id") String id,
                                      @RequestBody(required = false) Dtos.PortraitVoiceReq req) {
        LoginUser u = user();
        service.bindVoice(u.id(), id, req == null ? null : req.voiceType());
        PortraitLibrary p = service.get(id);
        return toDto(p, req == null ? null : req.voiceType());
    }

    private Dtos.PortraitDto toDto(PortraitLibrary p) {
        return toDto(p, p == null ? null : service.voiceBindOf(currentUserId(), p.getId()));
    }

    private Dtos.PortraitDto toDto(PortraitLibrary p, String voiceType) {
        return new Dtos.PortraitDto(
                p.getId(),
                p.getName() == null ? "" : p.getName(),
                p.getSource(),
                p.getVolcAssetId(),
                p.getImageUrl(),
                p.getWidth(),
                p.getHeight(),
                p.getTags() == null || p.getTags().isBlank() ? "[]" : p.getTags(),
                p.getEnabled() != null && p.getEnabled() == 1,
                p.getSortNo() == null ? 0 : p.getSortNo(),
                p.getUserId() == null || p.getUserId().isBlank(),
                com.yingju.util.Secure.fmtCn(p.getCreatedAt()),
                voiceType == null || voiceType.isBlank() ? null : voiceType);
    }

    /** 列表要批量取绑定，单条接口才走 voiceBindOf（否则一次列表 22 次查询） */
    private String currentUserId() {
        LoginUser u = UserContext.get();
        return u == null ? null : u.id();
    }
}
