package com.yingju.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yingju.common.ApiException;
import com.yingju.dto.Dtos;
import com.yingju.entity.ApiCallLog;
import com.yingju.entity.ModelCatalog;
import com.yingju.entity.ModelChannel;
import com.yingju.entity.ModelProvider;
import com.yingju.entity.ModelTypeOption;
import com.yingju.mapper.ApiCallLogMapper;
import com.yingju.mapper.ModelCatalogMapper;
import com.yingju.mapper.ModelChannelMapper;
import com.yingju.mapper.ModelProviderMapper;
import com.yingju.mapper.ModelTypeOptionMapper;
import com.yingju.util.Secure;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * admin 目录/渠道侧（B6 批，对齐线上 /admin/providers、/admin/models、/admin/model-type-options、/admin/channels）：
 * 供应商 CRUD/连通测试/一键拉模型(5min 缓存)/批量保存；模型目录 CRUD + 渠道列表/添加(排尾)；
 * 渠道 编辑/上移下移/启停/批量启停/删除(重排)/24h 统计；类型选项 CRUD（被模型使用禁删）。
 */
@Service
public class AdminCatalogService {

    /** 供应商拉取模型 5 分钟缓存 */
    private final Map<String, FetchCache> fetchCache = new HashMap<>();

    private record FetchCache(long at, Object models, Object typeOptions) {
    }

    private static final List<String[]> MODEL_TYPE_RULES = List.of(
            new String[]{"embedding", "embedding|\\bembed\\b|bge-|text-embedding"},
            new String[]{"asr", "whisper|\\basr\\b|speech.?to.?text|paraformer"},
            new String[]{"tts", "(^|[_\\-])tts([_\\-]|$)|tts-1|text.?to.?speech|voice.?clone|cosyvoice|f5-tts"},
            new String[]{"audio", "audio.?gen|music|suno|udio|stable.?audio"},
            new String[]{"3d", "(^|[_\\-])3d([_\\-]|$)|text.?to.?3d|meshy|tripo|instant3d"},
            new String[]{"video", "video|sora|runway|kling|pika|luma|seedance|cogvideo|wan2|hunyuan.?video|animate.?diff|vidu"},
            new String[]{"image", "image|dall.?e|stable.?diffusion|(^|[_\\-])sd([_\\-]|$)|sdxl|flux|midjourney|img.?gen|kolors|cogview|irag|t2i|seedream"},
            new String[]{"vision", "vision|(^|[_\\-])vl([_\\-]|$)|qwen.?vl|internvl|gpt-4o.?mini"},
            new String[]{"reasoning", "\\bo1\\b|\\bo3\\b|o4.?mini|deepseek.?r\\d|qwq|grok.?\\d"},
            new String[]{"completion", "davinci|curie|babbage|ada|completion|gpt-3"},
            new String[]{"chat", "gpt|chat|deepseek|qwen|glm|llama|claude|gemini|mistral|baichuan|moonshot|kimi|ernie|hunyuan|doubao|minimax|abab"});

    private final ModelProviderMapper providerMapper;
    private final ModelCatalogMapper catalogMapper;
    private final ModelChannelMapper channelMapper;
    private final ModelTypeOptionMapper typeOptionMapper;
    private final ApiCallLogMapper apiCallLogMapper;
    private final ObjectMapper om;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    public AdminCatalogService(ModelProviderMapper providerMapper, ModelCatalogMapper catalogMapper,
                               ModelChannelMapper channelMapper, ModelTypeOptionMapper typeOptionMapper,
                               ApiCallLogMapper apiCallLogMapper, ObjectMapper om) {
        this.providerMapper = providerMapper;
        this.catalogMapper = catalogMapper;
        this.channelMapper = channelMapper;
        this.typeOptionMapper = typeOptionMapper;
        this.apiCallLogMapper = apiCallLogMapper;
        this.om = om;
    }

    /* ================= providers ================= */

    public List<Dtos.ProviderDto> listProviders() {
        List<ModelProvider> rows = providerMapper.selectList(new LambdaQueryWrapper<ModelProvider>()
                .orderByAsc(ModelProvider::getCreatedAt));
        List<Dtos.ProviderDto> out = new ArrayList<>();
        for (ModelProvider p : rows) {
            out.add(toProviderDto(p));
        }
        return out;
    }

    public Map<String, Object> createProvider(JsonNode body) {
        String name = nz(text(body, "name")).trim();
        String apiUrl = nz(text(body, "apiUrl")).trim();
        if (name.isEmpty()) {
            throw ApiException.badRequest("供应商名称不能为空");
        }
        if (!apiUrl.matches("^https?://.*")) {
            throw ApiException.badRequest("Base URL 需以 http:// 或 https:// 开头");
        }
        List<String> models = stringList(body.get("models"));
        ModelProvider p = new ModelProvider();
        p.setId(Secure.uuid());
        p.setName(name);
        p.setType(nz(text(body, "type"), "llm"));
        p.setApiUrl(apiUrl);
        p.setModels(listJson(models));
        p.setStatus(nz(text(body, "status"), "active"));
        p.setLatency(0);
        p.setApiKey(nz(text(body, "apiKey")));
        p.setAuthType(nz(text(body, "authType"), "bearer"));
        JsonNode ch = body == null ? null : body.get("customHeaders");
        p.setCustomHeaders(ch != null && ch.isObject() ? ch.toString() : null);
        p.setProtocol(nz(text(body, "protocol"), "openai"));
        p.setRemark(nz(text(body, "remark")));
        p.setTestStatus("untested");
        p.setTimeout(60);
        p.setRetries(2);
        p.setCreatedAt(new Date());
        providerMapper.insert(p);
        // 同步模型目录（按名称推断类型）
        for (String code : models) {
            upsertCatalog(p.getId(), code, code, inferModelType(code, sanitizeType(nz(p.getType()))), false, "enabled", 1, "", null, null);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("provider", toProviderDto(providerMapper.selectById(p.getId())));
        return out;
    }

    public Map<String, Object> updateProvider(String prid, JsonNode body) {
        ModelProvider p = providerMapper.selectById(prid);
        if (p == null) {
            throw ApiException.notFound("供应商不存在");
        }
        LambdaUpdateWrapper<ModelProvider> uw = new LambdaUpdateWrapper<ModelProvider>().eq(ModelProvider::getId, prid);
        if (has(body, "name")) {
            uw.set(ModelProvider::getName, text(body, "name"));
        }
        if (has(body, "type")) {
            uw.set(ModelProvider::getType, text(body, "type"));
        }
        if (has(body, "apiUrl")) {
            uw.set(ModelProvider::getApiUrl, text(body, "apiUrl"));
        }
        if (has(body, "models")) {
            List<String> models = stringList(body.get("models"));
            uw.set(ModelProvider::getModels, listJson(models));
        }
        if (has(body, "status")) {
            uw.set(ModelProvider::getStatus, text(body, "status"));
        }
        if (has(body, "authType")) {
            uw.set(ModelProvider::getAuthType, text(body, "authType"));
        }
        if (has(body, "protocol")) {
            uw.set(ModelProvider::getProtocol, text(body, "protocol"));
        }
        if (has(body, "remark")) {
            uw.set(ModelProvider::getRemark, text(body, "remark"));
        }
        if (body.get("customHeaders") != null && body.get("customHeaders").isObject()) {
            uw.set(ModelProvider::getCustomHeaders, body.get("customHeaders").toString());
        }
        // apiKey 传入非空才更新（不回显）
        if (has(body, "apiKey") && !nz(text(body, "apiKey")).isEmpty()) {
            uw.set(ModelProvider::getApiKey, text(body, "apiKey"));
        }
        providerMapper.update(null, uw);
        if (body.get("models") != null && body.get("models").isArray()) {
            for (String code : stringList(body.get("models"))) {
                upsertCatalog(prid, code, code, null, false, "enabled", 1, "", null, null);
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("provider", toProviderDto(providerMapper.selectById(prid)));
        return out;
    }

    public Dtos.OkResp deleteProvider(String prid) {
        providerMapper.deleteById(prid);
        return new Dtos.OkResp(true);
    }

    /* ================= fetch-models / batch-save ================= */

    public Map<String, Object> fetchModels(String prid, JsonNode body) {
        ModelProvider p = providerMapper.selectById(prid);
        if (p == null) {
            throw ApiException.notFound("供应商不存在");
        }
        FetchCache cached = fetchCache.get(prid);
        if (cached != null && System.currentTimeMillis() - cached.at < 5 * 60 * 1000) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            out.put("models", cached.models);
            out.put("typeOptions", cached.typeOptions);
            out.put("count", ((List<?>) cached.models).size());
            out.put("cached", true);
            return out;
        }
        String base = nz(p.getApiUrl()).replaceAll("/+$", "");
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", "application/json");
        String key = nz(p.getApiKey());
        if (!key.isBlank()) {
            if ("api-key".equalsIgnoreCase(nz(p.getAuthType()))) {
                headers.put("X-API-Key", key);
                headers.put("api-key", key);
            } else {
                headers.put("Authorization", "Bearer " + key);
            }
        }
        List<JsonNode> list = new ArrayList<>();
        for (int pass = 0; pass < 2 && list.isEmpty(); pass++) {
            if (pass > 0) {
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            for (String ep : modelListPaths(base)) {
                try {
                    /* [移植 bug 修复] 必须把鉴权 headers（Authorization/api-key 等）附加到请求，
                     * 否则对 8api 等网关发出的 /models 是裸请求 → 401 → 被当"不支持模型列表"
                     * 线上 JS 版 (buildProviderHeaders) 一直正确携带；Java 移植时漏挂 headers */
                    HttpRequest.Builder rb = HttpRequest.newBuilder(URI.create(ep))
                            .timeout(Duration.ofSeconds(10)).GET();
                    for (Map.Entry<String, String> h : headers.entrySet()) {
                        rb.header(h.getKey(), h.getValue());
                    }
                    HttpResponse<String> res = http.send(rb.build(), HttpResponse.BodyHandlers.ofString());
                    if (res.statusCode() < 200 || res.statusCode() >= 300) {
                        continue;
                    }
                    JsonNode data = om.readTree(res.body());
                    JsonNode arr = data != null && data.get("data") != null && data.get("data").isArray()
                            ? data.get("data") : (data != null && data.isArray() ? data : null);
                    if (arr != null) {
                        for (JsonNode n : arr) {
                            list.add(n);
                        }
                    }
                    if (!list.isEmpty()) {
                        break;
                    }
                } catch (Exception ignored) {
                    // 尝试下一路径
                }
            }
        }
        if (list.isEmpty()) {
            // 不少 OpenAI 聚合/自建网关（如智数云/8api）不提供 /models 接口 —— 这种情况不是错误，
            // 返回空列表 + 提示，让管理员在「模型目录」手动添加
            Map<String, Object> empty = new LinkedHashMap<>();
            empty.put("ok", true);
            empty.put("models", List.of());
            empty.put("typeOptions", typeOptionList());
            empty.put("count", 0);
            empty.put("empty", true);
            empty.put("message", "该供应商未提供 /models 接口（OpenAI 聚合/自建网关常见），请到「模型目录」手动添加");
            // 写入缓存（短窗口避免反复打网关）
            fetchCache.put(prid, new FetchCache(System.currentTimeMillis(), List.of(), List.of()));
            return empty;
        }
        List<String> existing = new ArrayList<>();
        for (ModelCatalog c : catalogMapper.selectList(new LambdaQueryWrapper<ModelCatalog>()
                .eq(ModelCatalog::getProviderId, prid))) {
            existing.add(c.getModelCode());
        }
        List<Map<String, Object>> typeOptions = typeOptionList();
        String providerType = sanitizeType(nz(p.getType()));
        String filterType = body == null || body.get("type") == null ? "" : text(body, "type").trim();
        List<Map<String, Object>> models = new ArrayList<>();
        for (JsonNode item : list) {
            String code = nz(item.path("id").asText("") , item.path("model").asText("")).trim();
            if (code.isEmpty()) {
                continue;
            }
            String name = item.path("name").asText(code);
            String type = inferModelType(code, providerType);
            if (!filterType.isEmpty() && !filterType.equals(type)) {
                continue;
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("code", code);
            m.put("name", name);
            m.put("type", type);
            m.put("existing", existing.contains(code));
            models.add(m);
        }
        fetchCache.put(prid, new FetchCache(System.currentTimeMillis(), models, typeOptions));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("models", models);
        out.put("typeOptions", typeOptions);
        out.put("count", models.size());
        out.put("cached", false);
        return out;
    }

    public Map<String, Object> batchSaveModels(String prid, JsonNode body) {
        JsonNode itemsNode = body == null ? null : body.get("models");
        if (itemsNode == null || !itemsNode.isArray() || itemsNode.isEmpty()) {
            throw ApiException.badRequest("模型列表不能为空");
        }
        int saved = 0;
        int updated = 0;
        int total = 0;
        for (JsonNode it : itemsNode) {
            String code = nz(it.path("code").asText("")).trim();
            if (code.isEmpty()) {
                continue;
            }
            total++;
            String type = sanitizeType(it.path("type").asText("chat"));
            ModelCatalog found = catalogMapper.selectOne(new LambdaQueryWrapper<ModelCatalog>()
                    .eq(ModelCatalog::getProviderId, prid)
                    .eq(ModelCatalog::getModelCode, code)
                    .last("limit 1"));
            if (found != null) {
                catalogMapper.update(null, new LambdaUpdateWrapper<ModelCatalog>()
                        .set(ModelCatalog::getModelName, it.path("name").asText(code))
                        .set(ModelCatalog::getModelType, type)
                        .eq(ModelCatalog::getId, found.getId()));
                updated++;
            } else {
                upsertCatalog(prid, code, it.path("name").asText(code), type, false, "enabled", 1, "", null, null);
                saved++;
            }
        }
        List<String> all = new ArrayList<>();
        for (ModelCatalog c : catalogMapper.selectList(new LambdaQueryWrapper<ModelCatalog>()
                .eq(ModelCatalog::getProviderId, prid))) {
            all.add(c.getModelCode());
        }
        providerMapper.update(null, new LambdaUpdateWrapper<ModelProvider>()
                .set(ModelProvider::getModels, listJson(all))
                .eq(ModelProvider::getId, prid));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("saved", saved);
        out.put("updated", updated);
        out.put("total", total);
        return out;
    }

    /* ================= 类型选项 ================= */

    public List<Map<String, Object>> typeOptionList() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (ModelTypeOption o : typeOptionMapper.selectList(new LambdaQueryWrapper<ModelTypeOption>()
                .eq(ModelTypeOption::getStatus, "enabled")
                .orderByAsc(ModelTypeOption::getSortOrder))) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", o.getId());
            m.put("code", o.getTypeCode());
            m.put("name", o.getTypeName());
            m.put("icon", o.getIcon() == null ? "" : o.getIcon());
            m.put("sortOrder", o.getSortOrder() == null ? 0 : o.getSortOrder());
            m.put("status", o.getStatus());
            out.add(m);
        }
        return out;
    }

    public List<Map<String, Object>> listTypeOptionsAll() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (ModelTypeOption o : typeOptionMapper.selectList(new LambdaQueryWrapper<ModelTypeOption>()
                .orderByAsc(ModelTypeOption::getSortOrder))) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", o.getId());
            m.put("code", o.getTypeCode());
            m.put("name", o.getTypeName());
            m.put("icon", o.getIcon() == null ? "" : o.getIcon());
            m.put("sortOrder", o.getSortOrder() == null ? 0 : o.getSortOrder());
            m.put("status", o.getStatus());
            out.add(m);
        }
        return out;
    }

    public Dtos.OkResp createTypeOption(JsonNode body) {
        String code = nz(text(body, "code")).trim().toLowerCase(Locale.ROOT);
        String name = nz(text(body, "name")).trim();
        if (!code.matches("^[a-z0-9-]{1,20}$")) {
            throw ApiException.badRequest("类型代码仅限小写字母/数字/连字符，≤20字符");
        }
        if (name.isEmpty()) {
            throw ApiException.badRequest("请填写类型名称");
        }
        ModelTypeOption dup = typeOptionMapper.selectOne(new LambdaQueryWrapper<ModelTypeOption>()
                .eq(ModelTypeOption::getTypeCode, code).last("limit 1"));
        if (dup != null) {
            throw ApiException.badRequest("类型代码已存在，请更换");
        }
        Long count = typeOptionMapper.selectCount(null);
        ModelTypeOption o = new ModelTypeOption();
        o.setId(Secure.uuid());
        o.setTypeCode(code);
        o.setTypeName(name);
        o.setIcon(nz(text(body, "icon")));
        int sort = body.get("sortOrder") != null && body.get("sortOrder").canConvertToInt()
                ? body.get("sortOrder").asInt() : (count == null ? 0 : count.intValue()) + 1;
        o.setSortOrder(sort);
        o.setStatus(nz(text(body, "status"), "enabled"));
        Date now = new Date();
        o.setCreatedAt(now);
        o.setUpdatedAt(now);
        typeOptionMapper.insert(o);
        return new Dtos.OkResp(true);
    }

    public Dtos.OkResp updateTypeOption(String oid, JsonNode body) {
        ModelTypeOption o = typeOptionMapper.selectById(oid);
        if (o == null) {
            ModelTypeOption byCode = typeOptionMapper.selectOne(new LambdaQueryWrapper<ModelTypeOption>()
                    .eq(ModelTypeOption::getTypeCode, oid).last("limit 1"));
            if (byCode == null) {
                throw ApiException.notFound("类型选项不存在");
            }
            o = byCode;
        }
        LambdaUpdateWrapper<ModelTypeOption> uw = new LambdaUpdateWrapper<ModelTypeOption>().eq(ModelTypeOption::getId, o.getId());
        if (has(body, "name")) {
            uw.set(ModelTypeOption::getTypeName, text(body, "name"));
        }
        if (has(body, "icon")) {
            uw.set(ModelTypeOption::getIcon, text(body, "icon"));
        }
        if (has(body, "sortOrder")) {
            uw.set(ModelTypeOption::getSortOrder, body.get("sortOrder").asInt());
        }
        if (has(body, "status")) {
            uw.set(ModelTypeOption::getStatus, text(body, "status"));
        }
        uw.set(ModelTypeOption::getUpdatedAt, new Date());
        typeOptionMapper.update(null, uw);
        return new Dtos.OkResp(true);
    }

    public Dtos.OkResp setTypeOptionStatus(String oid, JsonNode body) {
        String status = "disabled".equals(text(body, "status")) ? "disabled" : "enabled";
        ModelTypeOption o = typeOptionMapper.selectById(oid);
        if (o == null) {
            throw ApiException.notFound("类型选项不存在");
        }
        typeOptionMapper.update(null, new LambdaUpdateWrapper<ModelTypeOption>()
                .set(ModelTypeOption::getStatus, status)
                .set(ModelTypeOption::getUpdatedAt, new Date())
                .eq(ModelTypeOption::getId, o.getId()));
        return new Dtos.OkResp(true);
    }

    public Dtos.OkResp deleteTypeOption(String oid) {
        ModelTypeOption o = typeOptionMapper.selectById(oid);
        if (o == null) {
            throw ApiException.notFound("类型选项不存在");
        }
        Long used = catalogMapper.selectCount(new LambdaQueryWrapper<ModelCatalog>()
                .eq(ModelCatalog::getModelType, o.getTypeCode()));
        if (used != null && used > 0) {
            throw ApiException.badRequest("该类型已被 " + used + " 个模型使用，无法删除");
        }
        typeOptionMapper.deleteById(o.getId());
        return new Dtos.OkResp(true);
    }

    /* ================= 模型目录 + 渠道 ================= */

    public Map<String, Object> listModels() {
        List<ModelCatalog> catalog = catalogMapper.selectList(new LambdaQueryWrapper<ModelCatalog>()
                .orderByAsc(ModelCatalog::getCreatedAt));
        List<ModelChannel> chs = channelMapper.selectList(null);
        Map<String, int[]> chMap = new HashMap<>();
        for (ModelChannel c : chs) {
            int[] cur = chMap.computeIfAbsent(c.getModelCatalogId(), k -> new int[]{0, 0});
            cur[0]++;
            if (c.getEnabled() != null && c.getEnabled() == 1) {
                cur[1]++;
            }
        }
        List<Map<String, Object>> models = new ArrayList<>();
        for (ModelCatalog m : catalog) {
            String pn = "";
            if (m.getProviderId() != null) {
                ModelProvider p = providerMapper.selectById(m.getProviderId());
                if (p != null) {
                    pn = nz(p.getName());
                }
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", m.getId());
            item.put("providerId", m.getProviderId());
            item.put("providerName", pn);
            item.put("code", m.getModelCode());
            item.put("name", m.getModelName());
            item.put("type", m.getModelType());
            item.put("videoSubType", nz(m.getVideoSubType()));
            item.put("maxDuration", m.getMaxDuration());   /* [v145] 视频最大时长上限（秒），null=按模型族回退 */
            item.put("upstreamModel", nz(m.getUpstreamModel()));
            item.put("isDefault", m.getIsDefault() == null ? 0 : m.getIsDefault());
            item.put("status", nz(m.getStatus(), "enabled"));
            item.put("priceRate", m.getPriceRate() == null ? 1 : m.getPriceRate());
            item.put("simulated", false);
            int[] stats = chMap.getOrDefault(m.getId(), new int[]{0, 0});
            item.put("channels", Map.of("total", stats[0], "enabled", stats[1]));
            models.add(item);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("models", models);
        out.put("typeOptions", listTypeOptionsAll());
        return out;
    }

    public Dtos.OkResp createModel(JsonNode body) {
        String providerId = nz(text(body, "providerId"));
        String code = nz(text(body, "code")).trim();
        if (providerId.isEmpty() || code.isEmpty()) {
            throw ApiException.badRequest("供应商与模型编码不能为空");
        }
        if (nz(text(body, "type")).trim().isEmpty()) {
            throw ApiException.badRequest("请选择模型类型");
        }
        String type = sanitizeType(text(body, "type"));
        String videoSubType = nz(text(body, "videoSubType")).trim();
        if (videoSubType.isEmpty()) videoSubType = null;
        /* [v145] 视频最大时长上限（秒）：数字>0 才生效，空/非法=null（按模型族回退） */
        Integer maxDuration = intOrNull(body.get("maxDuration"));
        upsertCatalog(providerId, code, nz(text(body, "name"), code), type,
                body.get("isDefault") != null && body.get("isDefault").asBoolean(false),
                nz(text(body, "status"), "enabled"),
                body.get("priceRate") == null ? 1 : body.get("priceRate").asDouble(),
                nz(text(body, "upstreamModel")), videoSubType, maxDuration);
        return new Dtos.OkResp(true);
    }

    public Dtos.OkResp updateModel(String mid, JsonNode body) {
        ModelCatalog m = catalogMapper.selectById(mid);
        if (m == null) {
            throw ApiException.notFound("模型不存在");
        }
        LambdaUpdateWrapper<ModelCatalog> uw = new LambdaUpdateWrapper<ModelCatalog>().eq(ModelCatalog::getId, mid);
        if (has(body, "name")) {
            uw.set(ModelCatalog::getModelName, text(body, "name"));
        }
        if (has(body, "type")) {
            uw.set(ModelCatalog::getModelType, sanitizeType(text(body, "type")));
        }
        if (body.get("videoSubType") != null) {
            String vst = nz(text(body, "videoSubType")).trim();
            uw.set(ModelCatalog::getVideoSubType, vst.isEmpty() ? null : vst);
        }
        /* [v145] 视频最大时长上限：null 保持原值，数字>0 更新，<=0 清空回退 */
        if (body.get("maxDuration") != null) {
            Integer md = intOrNull(body.get("maxDuration"));
            if (md != null) {
                uw.set(ModelCatalog::getMaxDuration, md);
            } else {
                uw.set(ModelCatalog::getMaxDuration, null);
            }
        }
        if (has(body, "upstreamModel")) {
            uw.set(ModelCatalog::getUpstreamModel, text(body, "upstreamModel").trim());
        }
        if (body.get("isDefault") != null) {
            uw.set(ModelCatalog::getIsDefault, body.get("isDefault").asBoolean(false) ? 1 : 0);
        }
        if (has(body, "status")) {
            uw.set(ModelCatalog::getStatus, text(body, "status"));
        }
        if (body.get("priceRate") != null) {
            uw.set(ModelCatalog::getPriceRate, BigDecimal.valueOf(body.get("priceRate").asDouble()));
        }
        uw.set(ModelCatalog::getUpdatedAt, new Date());
        catalogMapper.update(null, uw);
        return new Dtos.OkResp(true);
    }

    public Dtos.OkResp setModelStatus(String mid, JsonNode body) {
        String status = "disabled".equals(text(body, "status")) ? "disabled" : "enabled";
        catalogMapper.update(null, new LambdaUpdateWrapper<ModelCatalog>()
                .set(ModelCatalog::getStatus, status)
                .set(ModelCatalog::getUpdatedAt, new Date())
                .eq(ModelCatalog::getId, mid));
        return new Dtos.OkResp(true);
    }

    public Dtos.OkResp deleteModel(String mid) {
        ModelCatalog m = catalogMapper.selectById(mid);
        if (m == null) {
            throw ApiException.notFound("模型不存在");
        }
        channelMapper.delete(new LambdaQueryWrapper<ModelChannel>().eq(ModelChannel::getModelCatalogId, mid));
        catalogMapper.deleteById(mid);
        return new Dtos.OkResp(true);
    }

    /** GET /admin/models/{id}/channels */
    public Map<String, Object> modelChannels(String mid) {
        ModelCatalog mc = catalogMapper.selectById(mid);
        if (mc == null) {
            throw ApiException.notFound("模型不存在");
        }
        List<ModelChannel> chs = channelMapper.selectList(new LambdaQueryWrapper<ModelChannel>()
                .eq(ModelChannel::getModelCatalogId, mid)
                .orderByAsc(ModelChannel::getPriority)
                .orderByAsc(ModelChannel::getCreatedAt));
        Map<String, int[]> stats = channelStats24h(chs);
        List<Map<String, Object>> channels = new ArrayList<>();
        for (ModelChannel c : chs) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", c.getId());
            m.put("modelCatalogId", c.getModelCatalogId());
            m.put("providerId", c.getProviderId());
            String pName = "";
            String pType = "";
            String keyTail = "";
            if (c.getProviderId() != null) {
                ModelProvider p = providerMapper.selectById(c.getProviderId());
                if (p != null) {
                    pName = nz(p.getName());
                    pType = nz(p.getType());
                    String k = nz(p.getApiKey());
                    keyTail = k.isEmpty() ? "" : "****" + k.substring(Math.max(0, k.length() - 4));
                }
            }
            m.put("providerName", pName);
            m.put("providerType", pType);
            m.put("apiKeyTail", keyTail);
            m.put("priority", c.getPriority() == null ? 1 : c.getPriority());
            m.put("weight", c.getWeight() == null ? 1 : c.getWeight());
            m.put("enabled", c.getEnabled() == null || c.getEnabled() == 1);
            m.put("lastStatus", nz(c.getLastStatus(), "unknown"));
            m.put("lastError", nz(c.getLastError()));
            m.put("timeout", c.getTimeout());
            m.put("retries", c.getRetries());
            m.put("remark", nz(c.getRemark()));
            int[] s = stats.getOrDefault(c.getId(), new int[]{0, 0});
            m.put("stats", Map.of("success", s[0], "fail", s[1]));
            channels.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        Map<String, Object> model = new LinkedHashMap<>();
        model.put("id", mc.getId());
        model.put("name", mc.getModelName());
        model.put("type", mc.getModelType());
        out.put("model", model);
        out.put("channels", channels);
        return out;
    }

    public Dtos.OkResp addChannel(String mid, JsonNode body) {
        String providerId = nz(text(body, "providerId"));
        if (providerId.isEmpty()) {
            throw ApiException.badRequest("请选择供应商");
        }
        ModelProvider pv = providerMapper.selectById(providerId);
        if (pv == null) {
            throw ApiException.notFound("供应商不存在");
        }
        if (!"active".equals(pv.getStatus())) {
            throw ApiException.badRequest("该供应商已停用，无法添加渠道");
        }
        Long count = channelMapper.selectCount(new LambdaQueryWrapper<ModelChannel>()
                .eq(ModelChannel::getModelCatalogId, mid));
        ModelChannel c = new ModelChannel();
        c.setId(Secure.uuid());
        c.setModelCatalogId(mid);
        c.setProviderId(providerId);
        c.setPriority((count == null ? 0 : count.intValue()) + 1);
        c.setWeight(Math.max(1, body.get("weight") == null ? 1 : body.get("weight").asInt()));
        c.setEnabled(body.get("enabled") != null && !body.get("enabled").asBoolean(false) ? 0 : 1);
        c.setTimeout(body.get("timeout") == null ? null : body.get("timeout").asInt());
        c.setRetries(body.get("retries") == null || !body.get("retries").canConvertToInt() ? null : body.get("retries").asInt());
        c.setRemark(nz(text(body, "remark")));
        Date now = new Date();
        c.setCreatedAt(now);
        c.setUpdatedAt(now);
        channelMapper.insert(c);
        reorder(mid);
        return new Dtos.OkResp(true);
    }

    public Map<String, Object> channelStatistics(String chid) {
        ModelChannel c = channelMapper.selectById(chid);
        if (c == null) {
            throw ApiException.notFound("渠道不存在");
        }
        Map<String, int[]> stats = channelStats24hForId(chid);
        int[] s = stats.getOrDefault(chid, new int[]{0, 0});
        int total = s[0] + s[1];
        Map<String, Object> stat = new LinkedHashMap<>();
        stat.put("success", s[0]);
        stat.put("fail", s[1]);
        stat.put("total", total);
        stat.put("successRate", total == 0 ? 0 : Math.round(s[0] * 100f / total));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("statistics", stat);
        return out;
    }

    public Dtos.OkResp moveChannel(String chid, JsonNode body) {
        String dir = nz(text(body, "direction"));
        if (!"up".equals(dir) && !"down".equals(dir)) {
            throw ApiException.badRequest("direction 需为 up/down");
        }
        ModelChannel cur = channelMapper.selectById(chid);
        if (cur == null) {
            throw ApiException.notFound("渠道不存在");
        }
        List<ModelChannel> all = channelMapper.selectList(new LambdaQueryWrapper<ModelChannel>()
                .eq(ModelChannel::getModelCatalogId, cur.getModelCatalogId())
                .orderByAsc(ModelChannel::getPriority)
                .orderByAsc(ModelChannel::getCreatedAt));
        int idx = -1;
        for (int i = 0; i < all.size(); i++) {
            if (all.get(i).getId().equals(chid)) {
                idx = i;
                break;
            }
        }
        int swapIdx = "up".equals(dir) ? idx - 1 : idx + 1;
        if (idx < 0 || swapIdx < 0 || swapIdx >= all.size()) {
            return new Dtos.OkResp(true);
        }
        ModelChannel tmp = all.get(idx);
        all.set(idx, all.get(swapIdx));
        all.set(swapIdx, tmp);
        reorderFrom(all);
        return new Dtos.OkResp(true);
    }

    public Dtos.OkResp setChannelStatus(String chid, JsonNode body) {
        ModelChannel cur = channelMapper.selectById(chid);
        if (cur == null) {
            throw ApiException.notFound("渠道不存在");
        }
        int enabled = body.get("enabled") != null && !body.get("enabled").asBoolean(false) ? 0 : 1;
        channelMapper.update(null, new LambdaUpdateWrapper<ModelChannel>()
                .set(ModelChannel::getEnabled, enabled)
                .set(ModelChannel::getUpdatedAt, new Date())
                .eq(ModelChannel::getId, chid));
        return new Dtos.OkResp(true);
    }

    public Dtos.OkCountResp batchChannelStatus(JsonNode body) {
        JsonNode idsNode = body == null ? null : body.get("ids");
        List<String> ids = stringList(idsNode);
        if (ids.isEmpty()) {
            throw ApiException.badRequest("请选择渠道");
        }
        int enabled = body.get("enabled") != null && !body.get("enabled").asBoolean(false) ? 0 : 1;
        channelMapper.update(null, new LambdaUpdateWrapper<ModelChannel>()
                .set(ModelChannel::getEnabled, enabled)
                .set(ModelChannel::getUpdatedAt, new Date())
                .in(ModelChannel::getId, ids));
        return new Dtos.OkCountResp(true, ids.size());
    }

    public Dtos.OkResp updateChannel(String chid, JsonNode body) {
        ModelChannel cur = channelMapper.selectById(chid);
        if (cur == null) {
            throw ApiException.notFound("渠道不存在");
        }
        LambdaUpdateWrapper<ModelChannel> uw = new LambdaUpdateWrapper<ModelChannel>().eq(ModelChannel::getId, chid);
        if (has(body, "providerId")) {
            uw.set(ModelChannel::getProviderId, text(body, "providerId"));
        }
        if (has(body, "weight")) {
            uw.set(ModelChannel::getWeight, Math.max(1, body.get("weight").asInt()));
        }
        if (body.get("timeout") != null) {
            if (body.get("timeout").isNull() || body.get("timeout").asText("").isEmpty()) {
                uw.set(ModelChannel::getTimeout, null);
            } else {
                uw.set(ModelChannel::getTimeout, body.get("timeout").asInt());
            }
        }
        if (body.get("retries") != null) {
            if (body.get("retries").isNull() || body.get("retries").asText("").isEmpty()) {
                uw.set(ModelChannel::getRetries, null);
            } else {
                uw.set(ModelChannel::getRetries, body.get("retries").asInt());
            }
        }
        if (has(body, "remark")) {
            uw.set(ModelChannel::getRemark, text(body, "remark"));
        }
        if (body.get("enabled") != null) {
            uw.set(ModelChannel::getEnabled, body.get("enabled").asBoolean(false) ? 0 : 1);
        }
        uw.set(ModelChannel::getUpdatedAt, new Date());
        channelMapper.update(null, uw);
        return new Dtos.OkResp(true);
    }

    public Dtos.OkResp deleteChannel(String chid) {
        ModelChannel cur = channelMapper.selectById(chid);
        if (cur == null) {
            throw ApiException.notFound("渠道不存在");
        }
        channelMapper.deleteById(chid);
        reorder(cur.getModelCatalogId());
        return new Dtos.OkResp(true);
    }

    /* ================= 内部 ================= */

    private void reorder(String modelCatalogId) {
        List<ModelChannel> all = channelMapper.selectList(new LambdaQueryWrapper<ModelChannel>()
                .eq(ModelChannel::getModelCatalogId, modelCatalogId)
                .orderByAsc(ModelChannel::getPriority)
                .orderByAsc(ModelChannel::getCreatedAt));
        reorderFrom(all);
    }

    private void reorderFrom(List<ModelChannel> all) {
        int i = 1;
        for (ModelChannel c : all) {
            channelMapper.update(null, new LambdaUpdateWrapper<ModelChannel>()
                    .set(ModelChannel::getPriority, i)
                    .set(ModelChannel::getUpdatedAt, new Date())
                    .eq(ModelChannel::getId, c.getId()));
            i++;
        }
    }

    private void upsertCatalog(String providerId, String code, String name, String type, boolean isDefault,
                               String status, double priceRate, String upstream, String videoSubType,
                               Integer maxDuration) {
        ModelCatalog found = catalogMapper.selectOne(new LambdaQueryWrapper<ModelCatalog>()
                .eq(ModelCatalog::getProviderId, providerId)
                .eq(ModelCatalog::getModelCode, code)
                .last("limit 1"));
        Date now = new Date();
        if (found != null) {
            LambdaUpdateWrapper<ModelCatalog> uw = new LambdaUpdateWrapper<ModelCatalog>()
                    .eq(ModelCatalog::getId, found.getId())
                    .set(ModelCatalog::getStatus, "enabled")
                    .set(ModelCatalog::getVideoSubType, videoSubType)  /* [v133] */
                    .set(ModelCatalog::getMaxDuration, maxDuration)    /* [v145] */
                    .set(ModelCatalog::getUpdatedAt, now);
            if (type != null) {
                uw.set(ModelCatalog::getModelType, type);
            }
            if (name != null && !name.isBlank()) {
                uw.set(ModelCatalog::getModelName, name);
            }
            catalogMapper.update(null, uw);
        } else {
            ModelCatalog m = new ModelCatalog();
            m.setId(Secure.uuid());
            m.setProviderId(providerId);
            m.setModelCode(code);
            m.setModelName(name == null || name.isBlank() ? code : name);
            m.setModelType(type == null ? "chat" : type);
            m.setIsDefault(isDefault ? 1 : 0);
            m.setStatus(status);
            m.setPriceRate(BigDecimal.valueOf(priceRate));
            m.setUpstreamModel(upstream);
            m.setVideoSubType(videoSubType);        /* [v133] */
            m.setMaxDuration(maxDuration);          /* [v145] */
            m.setCreatedAt(now);
            m.setUpdatedAt(now);
            catalogMapper.insert(m);
        }
    }

    private Map<String, int[]> channelStats24hForId(String chid) {
        Map<String, int[]> out = new HashMap<>();
        Date since = new Date(System.currentTimeMillis() - 86400_000L);
        List<ApiCallLog> logs = apiCallLogMapper.selectList(new LambdaQueryWrapper<ApiCallLog>()
                .eq(ApiCallLog::getChannelId, chid)
                .ge(ApiCallLog::getCreatedAt, since));
        int[] cur = new int[]{0, 0};
        for (ApiCallLog l : logs) {
            if ("success".equals(l.getStatus())) {
                cur[0]++;
            } else {
                cur[1]++;
            }
        }
        out.put(chid, cur);
        return out;
    }

    private Dtos.ProviderDto toProviderDto(ModelProvider p) {
        return new Dtos.ProviderDto(p.getId(), nz(p.getName()), nz(p.getType()), nz(p.getApiUrl()),
                parseArr(p.getModels()), nz(p.getStatus(), "active"),
                p.getLatency() == null ? 0 : p.getLatency(),
                nz(p.getAuthType(), "bearer"), nz(p.getProtocol(), "openai"),
                parseObj(p.getCustomHeaders()), nz(p.getRemark()), nz(p.getTestStatus(), "untested"),
                p.getApiKey() != null && !p.getApiKey().isBlank());
    }

    private Map<String, int[]> channelStats24h(List<ModelChannel> chs) {
        Map<String, int[]> out = new HashMap<>();
        if (chs.isEmpty()) {
            return out;
        }
        List<String> ids = new ArrayList<>();
        for (ModelChannel c : chs) {
            ids.add(c.getId());
        }
        Date since = new Date(System.currentTimeMillis() - 86400_000L);
        List<ApiCallLog> logs = apiCallLogMapper.selectList(new LambdaQueryWrapper<ApiCallLog>()
                .in(ApiCallLog::getChannelId, ids)
                .isNotNull(ApiCallLog::getChannelId)
                .ge(ApiCallLog::getCreatedAt, since));
        for (ApiCallLog l : logs) {
            int[] cur = out.computeIfAbsent(l.getChannelId(), k -> new int[]{0, 0});
            if ("success".equals(l.getStatus())) {
                cur[0]++;
            } else {
                cur[1]++;
            }
        }
        return out;
    }

    private static List<String> modelListPaths(String base) {
        String b = base.replaceAll("/+$", "");
        if (b.matches("(?i).*/v\\d+$")) {
            return List.of(b + "/models");
        }
        return List.of(b + "/v1/models", b + "/models");
    }

    static String sanitizeType(String raw) {
        String t = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        if (t.isEmpty()) {
            return "chat";
        }
        for (String[] rule : MODEL_TYPE_RULES) {
            if (rule[0].equals(t)) {
                return t;
            }
        }
        return t.length() <= 20 && t.matches("^[a-z0-9-]+$") ? t : "chat";
    }

    /** 名称智能推断类型（规则顺序具体优先，未命中默认 chat；供应商类型优先给 video/image） */
    static String inferModelType(String modelCode, String providerType) {
        String n = modelCode == null ? "" : modelCode.toLowerCase(Locale.ROOT);
        for (String[] rule : MODEL_TYPE_RULES) {
            if (Pattern.compile(rule[1]).matcher(n).find()) {
                return rule[0];
            }
        }
        String pt = providerType == null ? "" : providerType.toLowerCase(Locale.ROOT);
        if ("video".equals(pt) || "image".equals(pt)) {
            return pt;
        }
        return "chat";
    }

    private static boolean has(JsonNode node, String field) {
        return node != null && node.has(field) && !node.get(field).isNull();
    }

    private static String text(JsonNode node, String field) {
        JsonNode v = node.get(field);
        return v == null ? null : (v.isTextual() ? v.asText() : v.toString());
    }

    private static String nz(String v) {
        return v == null ? "" : v;
    }

    private static String nz(String v, String def) {
        return v == null || v.isBlank() ? def : v;
    }

    /** [v145] 读取整数字段：null/非数字/<=0 → null（语义=未配置按模型族回退） */
    private static Integer intOrNull(JsonNode node) {
        if (node == null || node.isNull() || !node.canConvertToInt()) {
            return null;
        }
        int v = node.asInt();
        return v > 0 ? v : null;
    }

    private static List<String> stringList(JsonNode node) {
        List<String> out = new ArrayList<>();
        if (node == null || !node.isArray()) {
            return out;
        }
        for (JsonNode n : node) {
            String v = n.isTextual() ? n.asText() : n.toString();
            if (!v.isEmpty()) {
                out.add(v);
            }
        }
        return out;
    }

    private static String listJson(List<String> list) {
        if (list == null || list.isEmpty()) {
            return "[]";
        }
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append('"').append(list.get(i).replace("\\", "\\\\").replace("\"", "\\\"")).append('"');
        }
        return sb.append(']').toString();
    }

    private static List<String> parseArr(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        try {
            JsonNode node = new ObjectMapper().readTree(raw);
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

    private static Object parseObj(String raw) {
        if (raw == null || raw.isBlank()) {
            return Map.of();
        }
        try {
            JsonNode node = new ObjectMapper().readTree(raw);
            if (node.isObject()) {
                return node;
            }
        } catch (Exception ignored) {
            // fallthrough
        }
        return Map.of();
    }
}
