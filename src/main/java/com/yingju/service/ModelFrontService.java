package com.yingju.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.yingju.common.ApiException;
import com.yingju.dto.Dtos;
import com.yingju.entity.ModelCatalog;
import com.yingju.entity.ModelChannel;
import com.yingju.entity.ModelProvider;
import com.yingju.entity.NodeModelConfig;
import com.yingju.entity.TenantModel;
import com.yingju.mapper.ModelCatalogMapper;
import com.yingju.mapper.ModelChannelMapper;
import com.yingju.mapper.ModelProviderMapper;
import com.yingju.mapper.NodeModelConfigMapper;
import com.yingju.mapper.TenantModelMapper;
import com.yingju.security.LoginUser;
import com.yingju.util.Secure;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 模型前台（B1 批，语义对齐线上 /models/available、/providers、/providers/{id}/test、/node-configs）：
 *  - GET /models/available：enabled 目录 × active 供应商 + model_type/provider_id 过滤 + 租户模型池收敛 +
 *    演示判定（有渠道看渠道 key、无渠道看直连供应商 key，掩码 key 视为未配置）；
 *  - GET /providers：登录用户只读（不回显 api_key，仅 hasKey）；
 *  - POST /providers/{id}/test：仅 admin；真实 GET /v1/models 连通测试并回写 latency/test_status；
 *  - GET/PUT /node-configs[/{nodeId}]：每用户每节点模型绑定（modelId 存 model_code），
 *    普通用户仅可在启用且对租户开放的模型中选择。
 */
@Service
public class ModelFrontService {

    private final ModelCatalogMapper catalogMapper;
    private final ModelProviderMapper providerMapper;
    private final ModelChannelMapper channelMapper;
    private final TenantModelMapper tenantModelMapper;
    private final NodeModelConfigMapper nodeCfgMapper;
    private final ModelGatewayService gateway;

    public ModelFrontService(ModelCatalogMapper catalogMapper, ModelProviderMapper providerMapper,
                             ModelChannelMapper channelMapper, TenantModelMapper tenantModelMapper,
                             NodeModelConfigMapper nodeCfgMapper, ModelGatewayService gateway) {
        this.catalogMapper = catalogMapper;
        this.providerMapper = providerMapper;
        this.channelMapper = channelMapper;
        this.tenantModelMapper = tenantModelMapper;
        this.nodeCfgMapper = nodeCfgMapper;
        this.gateway = gateway;
    }

    /* ---------------- GET /models/available ---------------- */

    public Dtos.AvailableModelsResp availableModels(LoginUser user, String modelType, String providerId) {
        List<ModelCatalog> catalog = catalogMapper.selectList(new LambdaQueryWrapper<ModelCatalog>()
                .eq(ModelCatalog::getStatus, "enabled"));
        List<ModelProvider> providers = providerMapper.selectList(new LambdaQueryWrapper<ModelProvider>()
                .eq(ModelProvider::getStatus, "active"));
        Map<String, ModelProvider> provMap = new HashMap<>();
        for (ModelProvider p : providers) {
            provMap.put(p.getId(), p);
        }
        List<ModelCatalog> models = new ArrayList<>();
        for (ModelCatalog c : catalog) {
            if (c.getProviderId() == null || !provMap.containsKey(c.getProviderId())) {
                continue;
            }
            models.add(c);
        }
        // 模型类型过滤（默认 chat，与线上一致）
        String mt = modelType == null || modelType.isBlank() ? "chat" : modelType;
        if (modelType != null && !modelType.isBlank()) {
            models.removeIf(c -> !mt.equals(c.getModelType()));
        }
        if (providerId != null && !providerId.isBlank()) {
            models.removeIf(c -> !providerId.equals(c.getProviderId()));
        }
        // 租户模型池收敛（租户未配置池则全量开放）
        if (user.tenantId() != null) {
            List<TenantModel> tms = tenantModelMapper.selectList(new LambdaQueryWrapper<TenantModel>()
                    .eq(TenantModel::getTenantId, user.tenantId()));
            Set<String> pool = new HashSet<>();
            for (TenantModel tm : tms) {
                pool.add(tm.getModelId());
            }
            if (!pool.isEmpty()) {
                models.removeIf(c -> !pool.contains(c.getId()));
            }
        }
        // 渠道 key 判定：modelId -> 是否存在真实可用渠道（掩码 key 视为未配置）
        List<ModelChannel> chs = channelMapper.selectList(new LambdaQueryWrapper<ModelChannel>()
                .eq(ModelChannel::getEnabled, 1));
        Set<String> chMap = new HashSet<>();
        for (ModelChannel c : chs) {
            if (c.getProviderId() == null) {
                continue;
            }
            ModelProvider p = provMap.get(c.getProviderId());
            if (p != null && hasRealKey(p.getApiKey())) {
                chMap.add(c.getModelCatalogId());
            }
        }
        List<Dtos.ModelAvailDto> out = new ArrayList<>();
        for (ModelCatalog m : models) {
            ModelProvider prov = provMap.get(m.getProviderId());
            boolean hasAnyChannel = false;
            boolean hasKeyChannel = false;
            for (ModelChannel c : chs) {
                if (m.getId().equals(c.getModelCatalogId())) {
                    hasAnyChannel = true;
                    if (chMap.contains(m.getId())) {
                        hasKeyChannel = true;
                    }
                    break;
                }
            }
            boolean simulated = hasAnyChannel ? !hasKeyChannel : (prov == null || !hasRealKey(prov.getApiKey()));
            String providerName = prov == null || prov.getName() == null ? "" : prov.getName();
            out.add(new Dtos.ModelAvailDto(m.getId(), m.getProviderId(), providerName, m.getModelCode(),
                    m.getModelName(), m.getModelType(), nz(m.getUpstreamModel()),
                    m.getIsDefault() == null ? 0 : m.getIsDefault(),
                    nz(m.getStatus(), "enabled"), m.getPriceRate() == null ? BigDecimal.ONE : m.getPriceRate(),
                    simulated,
                    nz(m.getVideoSubType()),   /* [v133] */
                    m.getMaxDuration()));      /* [v145] 视频最大时长上限，null=按模型族回退 */
        }
        return new Dtos.AvailableModelsResp(out);
    }

    /* ---------------- GET /providers ---------------- */

    public Dtos.ProvidersResp providers() {
        List<ModelProvider> rows = providerMapper.selectList(new LambdaQueryWrapper<ModelProvider>()
                .orderByAsc(ModelProvider::getCreatedAt));
        List<Dtos.ProviderDto> list = new ArrayList<>();
        for (ModelProvider p : rows) {
            Object models = parseArrayOrEmpty(p.getModels());
            Object headers = parseObjectOrEmpty(p.getCustomHeaders());
            list.add(new Dtos.ProviderDto(p.getId(), nz(p.getName()), nz(p.getType()), nz(p.getApiUrl()),
                    models, nz(p.getStatus(), "active"), p.getLatency() == null ? 0 : p.getLatency(),
                    nz(p.getAuthType(), "bearer"), nz(p.getProtocol(), "openai"), headers,
                    nz(p.getRemark()), nz(p.getTestStatus(), "untested"),
                    p.getApiKey() != null && !p.getApiKey().isBlank()));
        }
        return new Dtos.ProvidersResp(list);
    }

    /* ---------------- POST /providers/{id}/test（admin） ---------------- */

    public Dtos.ProviderTestResp testProvider(String providerId, String adminUserId) {
        ModelProvider p = providerMapper.selectById(providerId);
        if (p == null) {
            throw ApiException.notFound("供应商不存在");
        }
        ModelGatewayService.ProviderTestResult r = gateway.testProvider(p, adminUserId);
        ModelProvider upd = new ModelProvider();
        upd.setId(p.getId());
        upd.setLatency(r.latency() == null ? 0 : r.latency());
        upd.setTestStatus(r.ok() ? "passed" : "failed");
        providerMapper.updateById(upd);
        if (!r.ok()) {
            throw ApiException.badRequest(r.reason() == null ? "连通失败" : r.reason());
        }
        return new Dtos.ProviderTestResp(true, r.latency(), r.modelCount());
    }

    /* ---------------- GET /node-configs ---------------- */

    public Dtos.NodeConfigsResp nodeConfigs(String userId) {
        List<NodeModelConfig> rows = nodeCfgMapper.selectList(new LambdaQueryWrapper<NodeModelConfig>()
                .eq(NodeModelConfig::getUserId, userId));
        Map<String, Object> map = new LinkedHashMap<>();
        for (NodeModelConfig c : rows) {
            map.put(c.getNodeId(), new Dtos.NodeConfigItem(c.getProviderId(), nz(c.getModelId()),
                    c.getTimeout() == null ? 60 : c.getTimeout(), c.getRetries() == null ? 2 : c.getRetries()));
        }
        return new Dtos.NodeConfigsResp(map);
    }

    /* ---------------- PUT /node-configs/{nodeId} ---------------- */

    public Dtos.OkResp putNodeConfig(LoginUser user, String nodeId, Dtos.NodeConfigPutReq req) {
        if (nodeId == null || nodeId.isBlank()) {
            throw ApiException.badRequest("缺少 nodeId");
        }
        String providerId = req.providerId() == null || req.providerId().isBlank() ? null : req.providerId();
        String modelId = req.modelId() == null ? "" : req.modelId().trim();
        if (providerId != null) {
            /* 权限收敛：供应商须 active，模型须在供应商 enabled 目录中且对本租户开放 */
            ModelProvider pv = providerMapper.selectById(providerId);
            if (pv == null || pv.getStatus() == null || !"active".equals(pv.getStatus())) {
                throw ApiException.forbidden("该模型供应商未启用，不可选择");
            }
            List<ModelCatalog> cats = catalogMapper.selectList(new LambdaQueryWrapper<ModelCatalog>()
                    .eq(ModelCatalog::getProviderId, providerId)
                    .eq(ModelCatalog::getStatus, "enabled"));
            ModelCatalog chosen = null;
            if (!cats.isEmpty() && !modelId.isEmpty()) {
                for (ModelCatalog c : cats) {
                    if (modelId.equals(c.getModelCode())) {
                        chosen = c;
                        break;
                    }
                }
                if (chosen == null) {
                    throw ApiException.forbidden("该模型未启用，不可选择");
                }
            }
            if (!"admin".equals(user.role()) && user.tenantId() != null) {
                List<TenantModel> tms = tenantModelMapper.selectList(new LambdaQueryWrapper<TenantModel>()
                        .eq(TenantModel::getTenantId, user.tenantId()));
                Set<String> pool = new HashSet<>();
                for (TenantModel tm : tms) {
                    pool.add(tm.getModelId());
                }
                if (!pool.isEmpty() && chosen != null && !pool.contains(chosen.getId())) {
                    throw ApiException.forbidden("该模型未对本租户开放，不可选择");
                }
            }
        }
        int timeout = req.timeout() == null || req.timeout() <= 0 ? 60 : req.timeout();
        int retries = req.retries() == null ? 2 : req.retries();
        NodeModelConfig existing = nodeCfgMapper.selectOne(new LambdaQueryWrapper<NodeModelConfig>()
                .eq(NodeModelConfig::getUserId, user.id())
                .eq(NodeModelConfig::getNodeId, nodeId)
                .last("limit 1"));
        if (existing != null) {
            nodeCfgMapper.update(null, new LambdaUpdateWrapper<NodeModelConfig>()
                    .set(NodeModelConfig::getProviderId, providerId)
                    .set(NodeModelConfig::getModelId, modelId)
                    .set(NodeModelConfig::getTimeout, timeout)
                    .set(NodeModelConfig::getRetries, retries)
                    .eq(NodeModelConfig::getId, existing.getId()));
        } else {
            NodeModelConfig cfg = new NodeModelConfig();
            cfg.setId(Secure.uuid());
            cfg.setUserId(user.id());
            cfg.setNodeId(nodeId);
            cfg.setProviderId(providerId);
            cfg.setModelId(modelId);
            cfg.setTimeout(timeout);
            cfg.setRetries(retries);
            nodeCfgMapper.insert(cfg);
        }
        return new Dtos.OkResp(true);
    }

    /* ---------------- 工具 ---------------- */

    private static boolean hasRealKey(String key) {
        if (key == null) {
            return false;
        }
        String s = key.trim();
        return !s.isEmpty() && !s.contains("*");
    }

    private static List<String> parseArrayOrEmpty(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        try {
            com.fasterxml.jackson.databind.JsonNode node = new com.fasterxml.jackson.databind.ObjectMapper().readTree(raw);
            if (node.isArray()) {
                List<String> out = new ArrayList<>();
                node.forEach(n -> out.add(n.asText()));
                return out;
            }
        } catch (Exception ignored) {
            // fallthrough
        }
        return List.of();
    }

    private static Object parseObjectOrEmpty(String raw) {
        if (raw == null || raw.isBlank()) {
            return Map.of();
        }
        try {
            com.fasterxml.jackson.databind.JsonNode node = new com.fasterxml.jackson.databind.ObjectMapper().readTree(raw);
            if (node.isObject()) {
                return node;
            }
        } catch (Exception ignored) {
            // fallthrough
        }
        return Map.of();
    }

    private static String nz(String v) {
        return v == null ? "" : v;
    }

    private static String nz(String v, String def) {
        return v == null || v.isBlank() ? def : v;
    }
}
