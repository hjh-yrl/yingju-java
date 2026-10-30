package com.yingju.controller;

import com.yingju.common.ApiException;
import com.yingju.dto.Dtos;
import com.yingju.security.LoginUser;
import com.yingju.security.UserContext;
import com.yingju.service.AssetReuseService;
import com.yingju.service.SeriesService;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * [v274] 系列剧分组 + 资产跨项目复用。
 *
 * <p>两个能力是配套的：系列把「同一部剧的第 1/2/3 季」归到一起，
 * 复用接口再把上一季的角色造型（根角色 + 年龄段 + 造型 + 全部图片）整棵拷到新一季。
 * 系列本身不参与权限判定，见 {@link SeriesService} 的注释。
 */
@RestController
public class AssetReuseController {

    private final SeriesService seriesService;
    private final AssetReuseService reuseService;

    public AssetReuseController(SeriesService seriesService, AssetReuseService reuseService) {
        this.seriesService = seriesService;
        this.reuseService = reuseService;
    }

    private LoginUser user() {
        LoginUser u = UserContext.get();
        if (u == null) {
            throw ApiException.authExpired();
        }
        return u;
    }

    /* ---------------- 系列 ---------------- */

    /** GET /series：我的（及本租户的）系列列表，带「我有权限的项目数」 */
    @GetMapping("/series")
    public Dtos.SeriesResp listSeries() {
        return seriesService.list(user());
    }

    /** POST /series：新建系列，body={name, description} */
    @PostMapping("/series")
    public Dtos.SeriesDto createSeries(@RequestBody Dtos.SeriesSaveReq req) {
        return seriesService.create(user(), req);
    }

    @PutMapping("/series/{id}")
    public Dtos.SeriesDto updateSeries(@PathVariable("id") String id, @RequestBody Dtos.SeriesSaveReq req) {
        return seriesService.update(id, user(), req);
    }

    /** DELETE /series/{id}：只解绑项目，不删项目 */
    @DeleteMapping("/series/{id}")
    public Dtos.OkResp deleteSeries(@PathVariable("id") String id) {
        return seriesService.delete(id, user());
    }

    /* ---------------- 项目 ↔ 系列 ---------------- */

    @GetMapping("/projects/{id}/series")
    public Dtos.ProjectSeriesDto projectSeries(@PathVariable("id") String projectId) {
        return seriesService.projectSeries(projectId, user());
    }

    /** PUT /projects/{id}/series：seriesId 传 null/空串 = 移出系列 */
    @PutMapping("/projects/{id}/series")
    public Dtos.ProjectSeriesDto setProjectSeries(@PathVariable("id") String projectId,
                                                  @RequestBody Dtos.ProjectSeriesReq req) {
        return seriesService.setProjectSeries(projectId, user(), req);
    }

    /** GET /projects/{id}/series-siblings：同系列的其它项目 id（复用对话框用来默认选中上一季） */
    @GetMapping("/projects/{id}/series-siblings")
    public Dtos.ProjectIdsResp seriesSiblings(@PathVariable("id") String projectId) {
        /* 只是给下拉排序用，鉴权交给后面的 reuse-candidates（那里会按源项目校验 VIEW） */
        return new Dtos.ProjectIdsResp(seriesService.siblingProjectIds(projectId));
    }

    /* ---------------- 资产复用 ---------------- */

    /** GET /assets/reuse-candidates?source_project_id=xxx：源项目的根资产（含子树计数） */
    @GetMapping("/assets/reuse-candidates")
    public Dtos.ReusableAssetsResp reuseCandidates(@RequestParam("source_project_id") String sourceProjectId) {
        return reuseService.listReusable(sourceProjectId, user());
    }

    /** POST /assets/reuse：把源项目的资产整棵拷到目标项目 */
    @PostMapping("/assets/reuse")
    public Dtos.AssetReuseResp reuse(@RequestBody Dtos.AssetReuseReq req) {
        return reuseService.reuse(user(), req);
    }
}
