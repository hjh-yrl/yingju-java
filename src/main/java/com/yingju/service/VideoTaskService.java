package com.yingju.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.yingju.common.ApiException;
import com.yingju.dto.Dtos;
import com.yingju.dto.Mappers;
import com.yingju.entity.ModelCatalog;
import com.yingju.entity.ModelProvider;
import com.yingju.entity.Shot;
import com.yingju.mapper.ModelCatalogMapper;
import com.yingju.mapper.ModelProviderMapper;
import com.yingju.mapper.ShotMapper;
import com.yingju.security.LoginUser;
import org.springframework.stereotype.Service;

/**
 * 视频任务状态查询代理（B1 批，对齐线上 GET /videos/{taskId}）：
 * 反查视频模型目录的供应商凭证（优先用 shots 里该 taskId 所属 shot 的模型供应商），
 * 调 8api/new-api 轮询端点原样返回 status/progress/url/error，凭证不落明文、不外泄。
 */
@Service
public class VideoTaskService {

    private final ModelCatalogMapper catalogMapper;
    private final ModelProviderMapper providerMapper;
    private final ShotMapper shotMapper;
    private final ModelGatewayService gateway;

    public VideoTaskService(ModelCatalogMapper catalogMapper, ModelProviderMapper providerMapper,
                            ShotMapper shotMapper, ModelGatewayService gateway) {
        this.catalogMapper = catalogMapper;
        this.providerMapper = providerMapper;
        this.shotMapper = shotMapper;
        this.gateway = gateway;
    }

    public Dtos.VideoPollResp poll(String taskId, LoginUser user) {
        if (taskId == null || taskId.isBlank()) {
            throw ApiException.badRequest("缺少任务 ID");
        }
        // 默认视频模型（最近一次视频生成记录反查供应商凭证）
        /* [v219d] video 类型存在两条 is_default=1（seedance-mini 与 sd-2.0-480p）→
           只按 is_default 排序无法区分，会随返回顺序漂移。补 model_code 次级排序保证确定
           （与 ShotGenService.regenerate 的默认取法同口径；下方仍优先用该 shot 记录的模型）。 */
        ModelCatalog modelRow = catalogMapper.selectOne(new LambdaQueryWrapper<ModelCatalog>()
                .eq(ModelCatalog::getModelType, "video")
                .eq(ModelCatalog::getStatus, "enabled")
                .orderByDesc(ModelCatalog::getIsDefault)
                .orderByAsc(ModelCatalog::getModelCode)
                .last("limit 1"));
        ModelProvider prov = modelRow == null || modelRow.getProviderId() == null
                ? null : providerMapper.selectById(modelRow.getProviderId());
        String modelCode = modelRow == null ? "" : nz(modelRow.getModelCode());
        // 优先用 shots 里该 taskId 所属 shot 的模型对应供应商（多供应商时更准）
        Shot shot = shotMapper.selectOne(new LambdaQueryWrapper<Shot>()
                .eq(Shot::getVideoTaskId, taskId)
                .last("limit 1"));
        if (shot != null && shot.getGenerationParams() != null && !shot.getGenerationParams().isBlank()) {
            JsonNode gp = Mappers.parseNode(shot.getGenerationParams());
            String shotModelCode = gp == null ? "" : gp.path("model").asText("");
            if (!shotModelCode.isEmpty()) {
                ModelCatalog sm = catalogMapper.selectOne(new LambdaQueryWrapper<ModelCatalog>()
                        .eq(ModelCatalog::getModelCode, shotModelCode)
                        .last("limit 1"));
                if (sm != null && sm.getProviderId() != null) {
                    ModelProvider sp = providerMapper.selectById(sm.getProviderId());
                    if (sp != null) {
                        prov = sp;
                        modelCode = shotModelCode;
                    }
                }
            }
        }
        if (prov == null || prov.getApiKey() == null || prov.getApiKey().isBlank()) {
            throw ApiException.badRequest("未找到可用的 8api 凭证，请先在模型供应商中配置 API Key");
        }
        ModelGatewayService.VideoPollResult pr = gateway.pollVideoTask(prov, taskId, 30,
                user.id(), "视频轮询", modelCode, nz(prov.getName()), false);
        String status = switch (pr.status()) {
            case "success" -> "completed";
            case "failed" -> "failed";
            case "queued" -> "queued";
            default -> "processing";
        };
        int progress = pr.progress() == null ? 0 : pr.progress();
        String url = pr.videoUrl() == null || pr.videoUrl().isEmpty() ? null : pr.videoUrl();
        String error = "failed".equals(status) && pr.reason() != null && !pr.reason().isEmpty()
                ? pr.reason() : null;
        return new Dtos.VideoPollResp(taskId, status, progress, url, error, pr.rawCompletedAt());
    }

    private static String nz(String v) {
        return v == null ? "" : v;
    }
}
