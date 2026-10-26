package com.yingju.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.yingju.common.ApiException;
import com.yingju.dto.Dtos;
import com.yingju.security.LoginUser;
import com.yingju.security.UserContext;
import com.yingju.service.ShotLensService;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * [v89] 分镜镜头控制器：一个分镜（SB01）下的镜头（SH01/SH02...）。
 * 列表/生成都是针对**某个分镜**：/shots/{shotId}/lenses[/generate]。
 */
@RestController
public class ShotLensController {

    private final ShotLensService lensService;

    public ShotLensController(ShotLensService lensService) {
        this.lensService = lensService;
    }

    @GetMapping("/shots/{id}/lenses")
    public Dtos.ShotLensListResp list(@PathVariable("id") String shotId) {
        return lensService.list(user(), shotId);
    }

    /** 手动新增一个镜头 */
    @PostMapping("/shots/{id}/lenses")
    public Dtos.ShotLensDto create(@PathVariable("id") String shotId) {
        return lensService.create(user(), shotId);
    }

    /** 镜头生成（替换该分镜现有镜头） */
    @PostMapping("/shots/{id}/lenses/generate")
    public Dtos.ShotLensListResp generate(@PathVariable("id") String shotId,
                                          @RequestBody(required = false) Dtos.ShotLensGenReq req) {
        return lensService.generate(user(), shotId, req);
    }

    /** 编辑某个镜头（只改传入字段） */
    @PatchMapping("/shot-lenses/{id}")
    public Dtos.ShotLensDto update(@PathVariable("id") String lensId, @RequestBody JsonNode body) {
        return lensService.update(user(), lensId, body);
    }

    /** 删除某个镜头（并重排序号） */
    @DeleteMapping("/shot-lenses/{id}")
    public Dtos.OkResp delete(@PathVariable("id") String lensId) {
        return lensService.delete(user(), lensId);
    }

    private LoginUser user() {
        LoginUser u = UserContext.get();
        if (u == null) {
            throw ApiException.authExpired();
        }
        return u;
    }
}
