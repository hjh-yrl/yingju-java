package com.yingju.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yingju.entity.SysConfig;
import com.yingju.mapper.SysConfigMapper;
import com.yingju.util.KeyGate;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * [v162e-4] 系统配置中心（sys_configs）。
 *
 * <p>解决「并发度写死在代码里、调一次要发版」的问题。用户诉求原话：
 * 「后台系统管理有个配置可以配置线程池数量」。
 *
 * <p>设计取舍（务实优先）：
 *  - **本地缓存 + 写时刷新**：读配置在生图热路径上（每批都要读），不能每次都打 DB；
 *    进程内用 ConcurrentHashMap 缓存，后台改配置时由 {@link #update} 主动失效，
 *    所以是「改完立即生效」，不需要重启。
 *  - **默认值兜底**：表里没有那行也用默认值，不因缺配置而起不来（运维友好）。
 *  - **不引配置中心**：当前是单实例本地联调 + Docker 单容器，引入 Nacos/Apollo 属于过度设计。
 */
@Slf4j
@Service
public class SysConfigService {

    /** [v162e-4] 生图每轮并行张数。原硬编码 RESUME_BATCH_SIZE=3，用户要求「至少 20」。 */
    public static final String KEY_IMAGE_BATCH_SIZE = "asset.image.batchSize";
    /** [v162e-4] 单个请求最多同时续跑的生成任务数。原硬编码 MAX_CONCURRENT_RESUMES=2。 */
    public static final String KEY_IMAGE_TASK_CONCURRENCY = "asset.image.taskConcurrency";
    /** [v162e-4] 同一个上游 key 允许的并发请求数（KeyGate）。原硬编码 1 = 硬串行，这是串行真凶。 */
    public static final String KEY_PROVIDER_KEY_CONCURRENCY = "provider.key.concurrency";
    /** [v162e-4] 同一个上游 key 相邻请求最小间隔毫秒。原硬编码 200，现默认 0（不限速）。 */
    public static final String KEY_PROVIDER_KEY_MIN_GAP_MS = "provider.key.minGapMs";

    /* ================= [v236] 火山 AI MediaKit 语音转字幕（ASR）=================
     * 用户诉求（原话）：「用火山的这个 AI MediaKit 做转换……key 我已经配好了，
     * 1、要求这个 key 能管理员后台配置」。
     * 落点选在 sys_configs 而不是新开一张表：本表已具备「后台可改 + 热生效 + 默认值兜底」
     * 三件套，再建表属于重复造轮子。密钥用 valueType=secret 走脱敏回显。 */

    /** [v236] 火山 AI MediaKit 的 API Key（Bearer 鉴权，形如 AKLT...）。 */
    public static final String KEY_MEDIASET_ASR_API_KEY = "mediakit.asr.apiKey";
    /** [v236] ASR 总开关。关掉后接口直接报「未启用」，不再出网。 */
    public static final String KEY_MEDIASET_ASR_ENABLED = "mediakit.asr.enabled";
    /** [v236] 字幕识别语种，如 cmn-Hans-CN（中文普通话）。留空 = 由火山自动探测。 */
    public static final String KEY_MEDIASET_ASR_LANGUAGE = "mediakit.asr.language";
    /** [v236] 轮询查询任务结果的间隔毫秒。 */
    public static final String KEY_MEDIASET_ASR_POLL_INTERVAL_MS = "mediakit.asr.pollIntervalMs";
    /** [v236] 单个任务最长等待秒数，超过即判超时（避免线程被长任务钉死）。 */
    public static final String KEY_MEDIASET_ASR_TIMEOUT_SEC = "mediakit.asr.timeoutSec";

    /* [v247] AI 助手对话：默认免费，定价定了再把 enabled 打开（代码不用改）。
       为什么单独一组而不是复用 /points 的节点计费：聊天是流式、token 事后才知道，
       走「预扣 + 按实际结算退差」，与「调用完再扣」的既有链路语义不同（见 AssistantBilling）。 */
    public static final String KEY_ASSISTANT_MODEL = "assistant.model.code";
    public static final String KEY_ASSISTANT_CHARGE_ENABLED = "assistant.charge.enabled";
    public static final String KEY_ASSISTANT_PRICE = "assistant.charge.pricePer1kTokens";
    public static final String KEY_ASSISTANT_RESERVE = "assistant.charge.reserveCredits";

    private final SysConfigMapper mapper;
    private final Map<String, String> cache = new ConcurrentHashMap<>();

    public SysConfigService(SysConfigMapper mapper) {
        this.mapper = mapper;
    }

    /** 配置项声明：key -> {默认值, 分组, 类型, 中文名, 说明}。后台列表与默认值都取自这里。 */
    public static final Map<String, String[]> DEFAULTS = new LinkedHashMap<>();

    static {
        DEFAULTS.put(KEY_IMAGE_BATCH_SIZE, new String[]{"20", "asset", "int",
                "生图每轮并行张数",
                "一次批量生成时，同一轮同时向上游提交多少张图。调大能明显加快出图，"
                        + "但如果上游开始返回 429/503，说明渠道扛不住，要调小或增加渠道密钥。"});
        DEFAULTS.put(KEY_IMAGE_TASK_CONCURRENCY, new String[]{"3", "asset", "int",
                "同时续跑的生成任务数",
                "同一时间允许多少个「资产生成任务」并行推进。只在同时开了多个任务时才有影响。"});
        DEFAULTS.put(KEY_PROVIDER_KEY_CONCURRENCY, new String[]{"10", "provider", "int",
                "单个渠道密钥并发数",
                "同一个上游密钥允许同时发多少请求。默认 10。设为 1 会退化成「一张一张串行出图」"
                        + "（改前就是这个值，是出图慢的主因）。上游已支持并发时不要调回 1。"});
        DEFAULTS.put(KEY_PROVIDER_KEY_MIN_GAP_MS, new String[]{"0", "provider", "long",
                "同密钥最小请求间隔(毫秒)",
                "同一个上游密钥两次请求之间的最小间隔。默认 0（不限速）。"
                        + "若上游出现频繁限流，可调成 200~500 来降速。"});

        /* [v236] 火山 AI MediaKit 语音转字幕（ASR）—— 用于「视频复刻」把参考视频
           原声转成带时间戳的台词，回填到视频提示词框。 */
        DEFAULTS.put(KEY_MEDIASET_ASR_API_KEY, new String[]{"", "media", "secret",
                "MediaKit API Key",
                "火山 AI MediaKit 控制台的 API Key（AKLT 开头）。用于把参考视频的原声转成"
                        + "带时间戳的台词。获取路径：火山引擎控制台 → AI MediaKit → API Key 管理。"});
        DEFAULTS.put(KEY_MEDIASET_ASR_ENABLED, new String[]{"1", "media", "bool",
                "启用语音转字幕",
                "开启后，「视频复刻」模式的「提示词提取」会调用火山把参考视频原声转成台词。"
                        + "填 1 开启，0 关闭。"});
        DEFAULTS.put(KEY_MEDIASET_ASR_LANGUAGE, new String[]{"cmn-Hans-CN", "media", "string",
                "识别语种",
                "语音识别语种，中文普通话填 cmn-Hans-CN。留空则由火山自动探测——"
                        + "自动探测对短音频容易误判，建议显式填写。"});
        DEFAULTS.put(KEY_MEDIASET_ASR_POLL_INTERVAL_MS, new String[]{"3000", "media", "long",
                "结果轮询间隔(毫秒)",
                "提交任务后每隔多久查一次结果。默认 3000（3 秒，与官方示例一致）。调小会更早拿到结果，"
                        + "但请求次数变多。"});
        DEFAULTS.put(KEY_MEDIASET_ASR_TIMEOUT_SEC, new String[]{"180", "media", "int",
                "单任务最长等待(秒)",
                "一个转字幕任务最多等多久，超时即判失败。默认 180。视频越长需要的时间越久。"});

        /* [v247] AI 助手 */
        DEFAULTS.put(KEY_ASSISTANT_MODEL, new String[]{"deepseek-v4.1-flash", "assistant", "string",
                "助手使用的模型",
                "助手对话走哪个模型（填模型目录里的 model_code）。必须是支持 tools + stream 的模型，"
                        + "且该模型的供应商 key 在当前分组下有渠道。默认 deepseek-v4.1-flash。"});
        DEFAULTS.put(KEY_ASSISTANT_CHARGE_ENABLED, new String[]{"false", "assistant", "bool",
                "助手对话是否收费",
                "填 true 开启按 token 计费。关闭时只记录 token 用量、不扣积分（面板上标的是「免费」）。"
                        + "开启前务必先配好价格与预扣上限。"});
        DEFAULTS.put(KEY_ASSISTANT_PRICE, new String[]{"0", "assistant", "int",
                "每千 token 折合积分",
                "助手对话的计价系数：实际消耗 (输入+输出) token / 1000 × 本值 = 应扣积分。"
                        + "默认 0 表示不收费。"});
        DEFAULTS.put(KEY_ASSISTANT_RESERVE, new String[]{"0", "assistant", "int",
                "每次对话预扣上限(积分)",
                "发起对话前先预扣这么多积分，流结束后按实际 token 多退少不补。"
                        + "这是防并发透支的闸门：设 0 则完全不预扣（仅收费模式生效）。"});
    }

    @PostConstruct
    public void init() {
        try {
            /* [v247] 只补 assistant 组的缺失项：后台配置页读的是库里的行，DEFAULTS 里新加的 key
               不落库就看不到、也就改不了。限定分组是为了不碰其它既有配置（零影响）。 */
            ensureAssistantDefaults();
            reload();
        } catch (Exception e) {
            log.warn("[sys-config] 启动加载失败（将使用默认值）err={}", e.toString());
        }
    }

    private void ensureAssistantDefaults() {
        try {
            java.util.Set<String> existing = new java.util.HashSet<>();
            for (SysConfig r : mapper.selectList(new LambdaQueryWrapper<SysConfig>()
                    .select(SysConfig::getConfigKey))) {
                if (r.getConfigKey() != null) {
                    existing.add(r.getConfigKey());
                }
            }
            int n = 0;
            for (java.util.Map.Entry<String, String[]> e : DEFAULTS.entrySet()) {
                String[] d = e.getValue();
                if (!"assistant".equals(d[1]) || existing.contains(e.getKey())) {
                    continue;
                }
                SysConfig c = new SysConfig();
                c.setConfigKey(e.getKey());
                c.setConfigValue(d[0]);
                c.setConfigGroup(d[1]);
                c.setValueType(d[2]);
                c.setName(d[3]);
                c.setRemark(d[4]);
                c.setUpdatedAt(new java.util.Date());
                c.setUpdatedBy("system");
                mapper.insert(c);
                n++;
            }
            if (n > 0) {
                log.info("[sys-config] 补齐助手默认配置 {} 项", n);
            }
        } catch (Exception e) {
            log.warn("[sys-config] 补齐助手配置失败（不影响启动）: {}", e.toString());
        }
    }

    /** 全量刷缓存。 */
    public synchronized void reload() {
        cache.clear();
        List<SysConfig> rows = mapper.selectList(new LambdaQueryWrapper<SysConfig>()
                .select(SysConfig::getConfigKey, SysConfig::getConfigValue));
        for (SysConfig r : rows) {
            if (r.getConfigKey() != null && r.getConfigValue() != null) {
                cache.put(r.getConfigKey(), r.getConfigValue());
            }
        }
        applyKeyGate();
        log.info("[sys-config] 已加载 {} 条配置；生图每轮={} 张，任务并发={}，密钥并发={}，密钥间隔={}ms",
                cache.size(), imageBatchSize(), imageTaskConcurrency(),
                KeyGate.currentMaxConcurrent(), KeyGate.currentMinGapMs());
    }

    /** 把 key 并发相关配置推给 KeyGate（改完立即生效）。 */
    private void applyKeyGate() {
        KeyGate.configure(intOf(KEY_PROVIDER_KEY_CONCURRENCY, 10), longOf(KEY_PROVIDER_KEY_MIN_GAP_MS, 0));
    }

    // ---------------- 读 ----------------

    public String get(String key) {
        String v = cache.get(key);
        if (v != null && !v.isBlank()) {
            return v;
        }
        String[] d = DEFAULTS.get(key);
        return d == null ? "" : d[0];
    }

    public int intOf(String key, int fallback) {
        String v = get(key);
        try {
            return Integer.parseInt(v.trim());
        } catch (Exception e) {
            return fallback;
        }
    }

    public long longOf(String key, long fallback) {
        String v = get(key);
        try {
            return Long.parseLong(v.trim());
        } catch (Exception e) {
            return fallback;
        }
    }

    /** [v162e-4] 生图每轮并行张数（下限 1，上限 64 —— 防管理员手滑填 10000 把上游打挂）。 */
    public int imageBatchSize() {
        return clamp(intOf(KEY_IMAGE_BATCH_SIZE, 20), 1, 64);
    }

    /** [v162e-4] 同时续跑的生成任务数（下限 1，上限 16）。 */
    public int imageTaskConcurrency() {
        return clamp(intOf(KEY_IMAGE_TASK_CONCURRENCY, 3), 1, 16);
    }

    /* ---------------- [v236] 火山 AI MediaKit ASR 读取 ----------------
     * 说明：这里返回的是「真值」，只允许服务端出网时使用；
     * 后台列表接口会把密钥替换成掩码，见 AdminController#sysConfigs。 */

    /** [v236] MediaKit API Key 真值；未配置返回空串。 */
    public String mediaKitAsrApiKey() {
        return get(KEY_MEDIASET_ASR_API_KEY).trim();
    }

    /** [v236] ASR 开关。「1/true/on」为开，其余为关。 */
    public boolean mediaKitAsrEnabled() {
        String v = get(KEY_MEDIASET_ASR_ENABLED).trim().toLowerCase(Locale.ROOT);
        return "1".equals(v) || "true".equals(v) || "on".equals(v);
    }

    /** [v236] 识别语种；空串表示交给火山自动探测。 */
    public String mediaKitAsrLanguage() {
        return get(KEY_MEDIASET_ASR_LANGUAGE).trim();
    }

    /** [v236] 轮询间隔毫秒（下限 500，上限 15000 —— 防管理员填 0 打爆上游）。 */
    public long mediaKitAsrPollIntervalMs() {
        return clampLong(longOf(KEY_MEDIASET_ASR_POLL_INTERVAL_MS, 3000), 500, 15000);
    }

    /** [v236] 单任务最长等待秒（下限 10，上限 1800）。 */
    public int mediaKitAsrTimeoutSec() {
        return clamp(intOf(KEY_MEDIASET_ASR_TIMEOUT_SEC, 180), 10, 1800);
    }

    // ---------------- 写 ----------------

    /**
     * 更新配置（后台）。改完立刻刷缓存 + 推 KeyGate，**无需重启**。
     * 白名单校验：只允许 DEFAULTS 里声明过的 key，避免后台塞进垃圾键。
     *
     * <p>[v236] 密钥类配置（{@link #SECRET_KEYS}）额外两条规则：
     *  <ol>
     *    <li><b>留空 = 不修改</b>：后台列表回显的是掩码，管理员不动它直接保存时，
     *        前端可能提交空串或掩码；这两种情况都必须跳过，否则会把真 key 抹掉。</li>
     *    <li>掩码判定：值里含 {@code ******} 即视为「未改动」。</li>
     *  </ol>
     */
    public synchronized void update(Map<String, String> values, String operator) {
        if (values == null || values.isEmpty()) {
            return;
        }
        java.util.Date now = new java.util.Date();
        for (Map.Entry<String, String> e : values.entrySet()) {
            String key = e.getKey();
            if (!DEFAULTS.containsKey(key)) {
                continue;
            }
            String val = e.getValue() == null ? "" : e.getValue().trim();
            /* [v236] 密钥项：空值或掩码一律视为「不修改」，防止误覆盖 */
            if (SECRET_KEYS.contains(key) && (val.isEmpty() || val.contains("******"))) {
                continue;
            }
            if (val.length() > 128) {
                continue;
            }
            SysConfig exist = mapper.selectById(key);
            if (exist == null) {
                String[] d = DEFAULTS.get(key);
                SysConfig row = new SysConfig();
                row.setConfigKey(key);
                row.setConfigValue(val);
                row.setConfigGroup(d[1]);
                row.setValueType(d[2]);
                row.setName(d[3]);
                row.setRemark(d[4]);
                row.setUpdatedAt(now);
                row.setUpdatedBy(operator);
                mapper.insert(row);
            } else {
                mapper.update(null, new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<SysConfig>()
                        .set(SysConfig::getConfigValue, val)
                        .set(SysConfig::getUpdatedAt, now)
                        .set(SysConfig::getUpdatedBy, operator)
                        .eq(SysConfig::getConfigKey, key));
            }
        }
        reload();
    }

    /** 后台配置列表：DEFAULTS 声明项 + 库中当前值（含是否被改过）。 */
    public List<SysConfig> listAll() {
        Map<String, SysConfig> byKey = new LinkedHashMap<>();
        for (Map.Entry<String, String[]> e : DEFAULTS.entrySet()) {
            String[] d = e.getValue();
            SysConfig c = new SysConfig();
            c.setConfigKey(e.getKey());
            c.setConfigValue(d[0]);
            c.setConfigGroup(d[1]);
            c.setValueType(d[2]);
            c.setName(d[3]);
            c.setRemark(d[4]);
            byKey.put(e.getKey(), c);
        }
        for (SysConfig r : mapper.selectList(new LambdaQueryWrapper<SysConfig>())) {
            SysConfig target = byKey.get(r.getConfigKey());
            if (target != null) {
                target.setConfigValue(r.getConfigValue());
                target.setUpdatedAt(r.getUpdatedAt());
                target.setUpdatedBy(r.getUpdatedBy());
            } else {
                byKey.put(r.getConfigKey(), r);
            }
        }
        return new java.util.ArrayList<>(byKey.values());
    }

    private static int clamp(int v, int lo, int hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    private static long clampLong(long v, long lo, long hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    /** [v236] 密钥类配置项：后台列表要打码回显，保存时要能识别「原样回传的掩码」。 */
    public static final java.util.Set<String> SECRET_KEYS = java.util.Set.of(KEY_MEDIASET_ASR_API_KEY);

    /** [v236] 掩码常量：与前端约定，回传该值即表示「不修改」。 */
    public static final String SECRET_MASK = "******";

    /**
     * [v236] 生成用于回显的掩码：保留首尾各 4 位便于管理员核对，中间打码。
     * 为空则返回空串（未配置，前端可直接填）。
     */
    public static String maskSecret(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String v = raw.trim();
        if (v.length() <= 8) {
            return SECRET_MASK;
        }
        return v.substring(0, 4) + "******" + v.substring(v.length() - 4);
    }
}
