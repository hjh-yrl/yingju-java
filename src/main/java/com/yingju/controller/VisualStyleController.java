package com.yingju.controller;

import com.yingju.common.ApiException;
import com.yingju.dto.Dtos;
import com.yingju.security.LoginUser;
import com.yingju.security.UserContext;
import com.yingju.service.VisualStyleService;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** [v77] 视觉风格：/visual-styles*（系统预设 + 用户自建 + 项目级选择） */
@RestController
public class VisualStyleController {

    private final VisualStyleService visualStyleService;

    public VisualStyleController(VisualStyleService visualStyleService) {
        this.visualStyleService = visualStyleService;
    }

    /** 列表：scope=system（系统预设）| user（我的风格） */
    @GetMapping("/visual-styles")
    public Dtos.VisualStyleListResp list(@RequestParam(value = "scope", required = false) String scope) {
        return visualStyleService.list(user(), scope);
    }

    /** 新建用户风格：{ name, definition?, imageUrl? } */
    @PostMapping("/visual-styles")
    public Dtos.VisualStyleDto create(@RequestBody Dtos.VisualStyleCreateReq req) {
        return visualStyleService.create(user(), req);
    }

    /** 删除我的风格 */
    @DeleteMapping("/visual-styles/{id}")
    public Dtos.TnVoidResp delete(@PathVariable("id") String id) {
        return visualStyleService.delete(user(), id);
    }

    /** 查询某项目当前选中的风格（project_id 不传 = 个人资产库） */
    @GetMapping("/visual-styles/selection")
    public Dtos.VisualStyleSelectionResp selection(@RequestParam(value = "project_id", required = false) String projectId) {
        return visualStyleService.selection(user(), projectId);
    }

    /** 设置某项目选中的风格（style_id 传空 = 取消） */
    @PutMapping("/visual-styles/selection")
    public Dtos.VisualStyleSelectionResp setSelection(@RequestBody Dtos.VisualStyleSelectionReq req) {
        return visualStyleService.setSelection(user(), req);
    }

    private LoginUser user() {
        LoginUser u = UserContext.get();
        if (u == null) {
            throw ApiException.authExpired();
        }
        return u;
    }
}
