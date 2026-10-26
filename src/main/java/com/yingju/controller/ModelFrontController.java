package com.yingju.controller;

import com.yingju.common.ApiException;
import com.yingju.dto.Dtos;
import com.yingju.security.LoginUser;
import com.yingju.security.UserContext;
import com.yingju.service.ModelFrontService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 模型前台（B1 批）：/models/available、/providers、/providers/{id}/test、/node-configs */
@RestController
public class ModelFrontController {

    private final ModelFrontService modelFrontService;

    public ModelFrontController(ModelFrontService modelFrontService) {
        this.modelFrontService = modelFrontService;
    }

    @GetMapping("/models/available")
    public Dtos.AvailableModelsResp available(@RequestParam(value = "model_type", required = false) String modelType,
                                              @RequestParam(value = "provider_id", required = false) String providerId) {
        return modelFrontService.availableModels(user(), modelType, providerId);
    }

    @GetMapping("/providers")
    public Dtos.ProvidersResp providers() {
        return modelFrontService.providers();
    }

    @PostMapping("/providers/{id}/test")
    public Dtos.ProviderTestResp test(@PathVariable("id") String id) {
        LoginUser u = user();
        if (!u.isAdmin()) {
            throw ApiException.forbidden("仅管理员可执行连通测试");
        }
        return modelFrontService.testProvider(id, u.id());
    }

    @GetMapping("/node-configs")
    public Dtos.NodeConfigsResp nodeConfigs() {
        return modelFrontService.nodeConfigs(user().id());
    }

    @PutMapping("/node-configs/{nodeId}")
    public Dtos.OkResp putNodeConfig(@PathVariable("nodeId") String nodeId,
                                     @RequestBody Dtos.NodeConfigPutReq req) {
        return modelFrontService.putNodeConfig(user(), nodeId, req);
    }

    private LoginUser user() {
        LoginUser u = UserContext.get();
        if (u == null) {
            throw ApiException.authExpired();
        }
        return u;
    }
}
