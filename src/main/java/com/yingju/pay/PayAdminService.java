package com.yingju.pay;

import com.fasterxml.jackson.databind.JsonNode;
import com.yingju.common.ApiException;
import com.yingju.dto.Dtos;
import com.yingju.entity.PayConfig;
import com.yingju.mapper.PayConfigMapper;
import com.yingju.util.Secure;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.Date;

/**
 * [v293] 后台「系统设置 → 支付服务」的读写与自检。
 *
 * <p>三条约定与邮件配置（[v292]）保持一致，前端不用记两套规则：
 * <ol>
 *   <li>密钥类字段（商户私钥）回传一律 {@code ******}；</li>
 *   <li>保存时该字段留空或传掩码 = 不修改，不是「清空」；</li>
 *   <li>保存后立即 {@link PayConfigService#refresh()}，下一次下单就用新配置，无需重启。</li>
 * </ol>
 */
@Slf4j
@Service
public class PayAdminService {

    private static final String MASK = "******";

    /** [v299] 最低可收金额（元）：再小会被 setScale(2) 归零，等于免费送积分 */
    private static final BigDecimal MIN_CHARGE = new BigDecimal("0.01");

    private final PayConfigMapper mapper;
    private final PayConfigService configService;
    private final EpayClient client;
    private final EpayV1Client v1Client;

    public PayAdminService(PayConfigMapper mapper, PayConfigService configService,
                           EpayClient client, EpayV1Client v1Client) {
        this.mapper = mapper;
        this.configService = configService;
        this.client = client;
        this.v1Client = v1Client;
    }

    public Dtos.PayConfigGetResp get() {
        PayConfig cfg = configService.current();
        boolean ready = configService.ready(cfg);
        boolean hasKey = cfg.getPrivateKey() != null && !cfg.getPrivateKey().isBlank();
        boolean hasPub = cfg.getPlatformPublicKey() != null && !cfg.getPlatformPublicKey().isBlank();
        // [v296] V1 的商户密钥单独一项，回传同样掩码
        boolean hasMerchantKey = cfg.getMerchantKey() != null && !cfg.getMerchantKey().isBlank();

        Dtos.PayConfigDto dto = new Dtos.PayConfigDto(
                nz(cfg.getProvider(), "off"),
                cfg.getEnabled() != null && cfg.getEnabled() == 1,
                nz(cfg.getGateway()),
                nz(cfg.getPid()),
                hasMerchantKey ? MASK : "",
                hasKey ? MASK : "",
                hasPub ? MASK : "",
                nz(cfg.getNotifyBase()),
                nz(cfg.getFrontBase()),
                cfg.getCreditRate() == null ? BigDecimal.valueOf(50) : cfg.getCreditRate(),
                cfg.getMinAmount() == null ? BigDecimal.ONE : cfg.getMinAmount(),
                ready,
                buildNotifyUrl(cfg),
                buildReturnUrl(cfg),
                cfg.getUpdatedAt() == null ? "" : Secure.fmtCn(cfg.getUpdatedAt()));
        return new Dtos.PayConfigGetResp(dto);
    }

    public Dtos.PayConfigSaveResp save(String adminUserId, Dtos.PayConfigSaveReq req) {
        String provider = req.provider() == null || req.provider().isBlank()
                ? "off"
                : req.provider().trim().toLowerCase();
        // [v296] 三种通道：off / epay（V2 RSA）/ epay_v1（V1 MD5）
        if (!"off".equals(provider) && !"epay".equals(provider) && !"epay_v1".equals(provider)) {
            throw ApiException.badRequest("支付通道仅支持 off / epay / epay_v1");
        }

        PayConfig old = configService.current();

        PayConfig cfg = new PayConfig();
        cfg.setId(1L);
        cfg.setProvider(provider);
        cfg.setEnabled(req.enabled() == null || req.enabled() ? 1 : 0);
        cfg.setGateway(trimTrailingSlash(nz(req.gateway())));

        String pid = nz(req.pid()).trim();
        if (pid.isEmpty()) {
            pid = nz(old.getPid());
        }
        cfg.setPid(pid);

        // 密钥留空 / 传掩码 = 不修改
        // [v296] V1 的商户密钥：单行、无换行、长度一般 32~64，不做格式校验（各家平台长度不一）
        String merchantKey = isMaskedOrBlank(req.merchantKey())
                ? nz(old.getMerchantKey())
                : req.merchantKey().trim();
        cfg.setMerchantKey(merchantKey);

        String key = isMaskedOrBlank(req.privateKey()) ? nz(old.getPrivateKey()) : req.privateKey().trim();
        cfg.setPrivateKey(key);

        String pub = isMaskedOrBlank(req.platformPublicKey())
                ? nz(old.getPlatformPublicKey())
                : req.platformPublicKey().trim();
        cfg.setPlatformPublicKey(pub);

        cfg.setNotifyBase(trimTrailingSlash(nz(req.notifyBase())));
        cfg.setFrontBase(trimTrailingSlash(nz(req.frontBase())));
        cfg.setCreditRate(req.creditRate() == null || req.creditRate().compareTo(BigDecimal.ZERO) <= 0
                ? BigDecimal.valueOf(50) : req.creditRate());
        // [v299] 最低支付金额：以前只能改库，管理员想用 0.1 元试一笔真实支付都做不到。
        // 下限挡住 0.001 这种会被 setScale(2) 四舍五入成 0.00 的输入。
        BigDecimal minAmt = req.minAmount();
        if (minAmt == null || minAmt.compareTo(BigDecimal.ZERO) <= 0) {
            minAmt = BigDecimal.ONE;
        } else if (minAmt.compareTo(MIN_CHARGE) < 0) {
            minAmt = MIN_CHARGE;
        }
        cfg.setMinAmount(minAmt);
        cfg.setUpdatedAt(new Date());
        cfg.setUpdatedBy(adminUserId);

        // [v296] 两条通道的必填项不同，分开校验：
        //   epay（V2）= pid + RSA 私钥；epay_v1（V1）= pid + 商户密钥（MD5 盐）
        if ("epay".equals(provider) || "epay_v1".equals(provider)) {
            if (cfg.getGateway().isEmpty()) {
                throw ApiException.badRequest("请填写网关地址（本平台为 https://pay.powcloud.cn）");
            }
            if (cfg.getPid().isEmpty()) {
                throw ApiException.badRequest("请填写商户 ID（pid）");
            }
        }
        if ("epay".equals(provider)) {
            if (nz(cfg.getPrivateKey()).isEmpty()) {
                // [v294] 文案修正：API信息 → API 信息、商户RSA密钥对 → 商户 RSA 密钥对（中英文间加空格）
                throw ApiException.badRequest("请填写商户私钥（商户后台 → 个人资料 → API 信息 → 生成商户 RSA 密钥对）");
            }
            // 保存前先解析一次：密钥格式错在这里报，比等用户点支付时才发现好
            try {
                RsaSign.parsePrivateKey(cfg.getPrivateKey());
            } catch (Exception e) {
                throw ApiException.badRequest("商户私钥格式有问题：" + e.getMessage());
            }
            if (!nz(cfg.getPlatformPublicKey()).isEmpty()) {
                try {
                    RsaSign.parsePublicKey(cfg.getPlatformPublicKey());
                } catch (Exception e) {
                    throw ApiException.badRequest("平台公钥格式有问题：" + e.getMessage());
                }
            }
        } else if ("epay_v1".equals(provider)) {
            // [v296] V1 只要商户密钥（MD5 盐），不需要也不能用 RSA 私钥
            String mk = nz(cfg.getMerchantKey());
            if (mk.isEmpty()) {
                throw ApiException.badRequest("请填写商户密钥（商户后台 → 个人资料 → API信息 里的「商户密钥」，一串字符，不是 RSA 私钥）");
            }
            // [v297] 贴错通道的拦截：把 RSA 私钥/公钥贴进「商户密钥」时动辄 1600+ 字符，
            // 以前直接撞数据库长度限制，用户只看到一坨 JDBC 堆栈（Data too long for column）。
            // 现在提前判断形态并说清楚该改哪——比让 MySQL 报错有用得多。
            // 上限取 512 而不是 256：列已改成 TEXT，留足余量，避免把某些平台的长 token 误杀。
            boolean looksLikePem = mk.contains("BEGIN") || mk.startsWith("MII");
            if (looksLikePem || mk.length() > 512) {
                throw ApiException.badRequest("这不像商户密钥（" + mk.length() + " 字符"
                        + (looksLikePem ? "，而且看着像 PEM/Base64 密钥" : "")
                        + "）。商户密钥是商户后台「API 信息」里的一串字符，通常 32~64 位。"
                        + "如果你手上的是 RSA 私钥，请把通道改成「易支付 V2（RSA 私钥）」。");
            }
            // 密钥里混进换行/空格是最常见的粘贴事故：MD5 会算错，平台只回「签名错误」，很难查
            if (mk.matches(".*\\s.*")) {
                throw ApiException.badRequest("商户密钥里不能有空格或换行，请重新复制");
            }
        }

        try {
            if (mapper.selectById(1L) == null) {
                mapper.insert(cfg);
            } else {
                mapper.updateById(cfg);
            }
        } catch (Exception e) {
            throw new ApiException(500, "支付配置保存失败：" + e.getMessage());
        }
        configService.refresh();

        boolean ready = configService.ready(configService.current());
        String msg;
        if (!ready) {
            boolean epayLike = "epay".equals(provider) || "epay_v1".equals(provider);
            msg = epayLike
                    ? "已保存，但配置不完整或总开关关闭，当前无法收款"
                    : "已保存：支付通道关闭，前端充值页会提示「暂未开通」";
        } else if (nz(cfg.getNotifyBase()).isEmpty()) {
            msg = "已保存。⚠️ 但未填写 notify_base（后端公网地址），仍无法发起支付";
        } else {
            msg = "已保存并生效，回调地址：" + buildNotifyUrl(cfg);
        }
        log.info("[PAY] 管理员更新支付配置 by={} provider={} pid={} ready={}",
                adminUserId, provider, cfg.getPid(), ready);
        return new Dtos.PayConfigSaveResp(true, msg, ready);
    }

    /**
     * 测试连接：两条通道各有各的零成本自检接口，都不下单、不花钱。
     *
     * <ul>
     *   <li><b>V2</b> → {@code POST /api/merchant/info}，验 pid + RSA 私钥是否配对；</li>
     *   <li><b>V1</b> → {@code GET /api.php?act=query&pid=&key=}，验 pid + 商户密钥是否正确，
     *       顺带返回商户状态、余额、订单数（文档 [API]查询商户信息）。</li>
     * </ul>
     */
    public Dtos.PayTestResp test() {
        PayConfig cfg = configService.current();
        if (!configService.ready(cfg)) {
            // [v294] 错别字修正：「请先填全网关」→「请先填好网关」；[v296] 按通道说清楚缺哪个凭据
            throw ApiException.badRequest(PayConfigService.isV1(cfg)
                    ? "支付通道未启用或配置不完整，请先填好网关、pid、商户密钥，并打开总开关"
                    : "支付通道未启用或配置不完整，请先填好网关、pid、私钥，并打开总开关");
        }
        if (PayConfigService.isV1(cfg)) {
            return testV1(cfg);
        }
        try {
            JsonNode r = client.merchantInfo(cfg);
            String raw = r.toString();
            if (r.path("code").asInt(-1) != 0) {
                int code = r.path("code").asInt(-1);
                String msg = nz(r.path("msg").asText(""));
                // [v295] 官方文档 doc/index.html 写明：RSA 密钥对由商户后台【生成商户RSA密钥对】产生，
                // 公钥平台自动保存，商户侧只用【平台公钥】+【商户私钥】—— 所以「去后台填公钥」是错误指引。
                // -3 只可能是本侧私钥/pid 不对。code=-1 商户不存在、code=-3 验签失败（实测互不混淆）。
                String hint;
                if (code == -3) {
                    hint = "商户私钥错误 —— 这把私钥与商户号 " + cfg.getPid() + " 登记的公钥不配对，平台验签没通过"
                            + (msg.isEmpty() ? "" : "（平台原文：" + msg + "）")
                            + "。三种可能：① 商户 ID（pid）填错，1000 是文档示例值，不是你的商户号；"
                            + "② 私钥没复制完整（漏了中间的换行或末尾字符）；"
                            + "③ 这把私钥不是在当前商户后台【生成商户RSA密钥对】时生成的那一把。"
                            + "请到 商户后台→个人资料→API信息 核对 pid，并重新生成密钥对后把新私钥贴到这里。";
                } else if (code == -1) {
                    hint = (msg.isEmpty() ? "商户不存在" : msg) + "。请核对商户 ID（pid），1000 是文档示例值。";
                } else {
                    hint = msg.isEmpty() ? "平台返回业务错误（多半是私钥与 pid 不配对）" : msg;
                }
                return new Dtos.PayTestResp(false, "连接失败：" + hint, raw);
            }
            int status = r.path("status").asInt(-1);
            int payStatus = r.path("pay_status").asInt(-1);
            String money = r.path("money").asText("0");
            String tip = "连接成功。商户状态=" + (status == 1 ? "正常" : status == 0 ? "已封禁" : "待审核")
                    + "，支付功能=" + (payStatus == 1 ? "已开启" : "未开启")
                    + "，账户余额=" + money + " 元";
            if (status == 0) {
                tip += "。⚠️ 商户被封禁，无法收款";
            } else if (payStatus != 1) {
                tip += "。⚠️ 支付功能未开启，请到商户后台开启";
            }
            return new Dtos.PayTestResp(true, tip, raw);
        } catch (Exception e) {
            return new Dtos.PayTestResp(false, "连接失败：" + e.getMessage(), "");
        }
    }

    /**
     * [v296] V1 通道自检：{@code api.php?act=query}。
     *
     * <p>V1 的返回码是 <b>code=1 成功</b>（跟 V2 的 0 相反），字段也不一样：
     * {@code active=1} 正常、{@code money} 余额、{@code type} 结算方式。
     */
    private Dtos.PayTestResp testV1(PayConfig cfg) {
        try {
            JsonNode r = v1Client.merchantInfo(cfg);
            String raw = r.toString();
            if (r.path("code").asInt(-1) != 1) {
                String msg = nz(r.path("msg").asText(""));
                String hint;
                if (msg.contains("密钥") || msg.contains("签名") || msg.contains("key")) {
                    hint = "商户密钥错误 —— 商户号 " + cfg.getPid() + " 的密钥对不上"
                            + (msg.isEmpty() ? "" : "（平台原文：" + msg + "）")
                            + "。请到 商户后台→个人资料→API信息 复制「商户密钥」原文（区分大小写、不要带空格换行）。";
                } else if (msg.contains("商户") || msg.contains("不存在")) {
                    hint = "商户不存在 —— 请核对商户 ID（pid），1000 是文档示例值。"
                            + (msg.isEmpty() ? "" : "（平台原文：" + msg + "）");
                } else {
                    hint = msg.isEmpty() ? "平台返回业务错误（多半是 pid 与商户密钥不配对）" : msg;
                }
                return new Dtos.PayTestResp(false, "连接失败：" + hint, raw);
            }
            // code=1 才算成功。active=1 正常、0 封禁
            int active = r.path("active").asInt(-1);
            String money = r.path("money").asText("0");
            int settleType = r.path("type").asInt(-1);
            String settleName = settleType == 1 ? "支付宝" : settleType == 2 ? "微信"
                    : settleType == 3 ? "QQ钱包" : settleType == 4 ? "银行卡" : "未知";
            String tip = "连接成功（V1 / MD5）。商户状态=" + (active == 1 ? "正常" : active == 0 ? "已封禁" : "待审核")
                    + "，账户余额=" + money + " 元，结算方式=" + settleName;
            if (active == 0) {
                tip += "。⚠️ 商户被封禁，无法收款";
            }
            return new Dtos.PayTestResp(true, tip, raw);
        } catch (Exception e) {
            return new Dtos.PayTestResp(false, "连接失败：" + e.getMessage(), "");
        }
    }

    private String buildNotifyUrl(PayConfig cfg) {
        String b = nz(cfg.getNotifyBase());
        if (b.isEmpty()) {
            return "";
        }
        return trimTrailingSlash(b) + "/pay/notify";
    }

    private String buildReturnUrl(PayConfig cfg) {
        String b = nz(cfg.getFrontBase());
        if (b.isEmpty()) {
            b = nz(cfg.getNotifyBase());
            if (b.isEmpty()) {
                return "";
            }
            try {
                java.net.URI u = java.net.URI.create(b);
                b = u.getScheme() + "://" + u.getAuthority();
            } catch (Exception e) {
                return "";
            }
        }
        return trimTrailingSlash(b) + "/credits";
    }

    private static boolean isMaskedOrBlank(String s) {
        return s == null || s.isBlank() || MASK.equals(s);
    }

    private static String trimTrailingSlash(String s) {
        String t = nz(s).trim();
        while (t.endsWith("/")) {
            t = t.substring(0, t.length() - 1);
        }
        return t;
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    private static String nz(String s, String def) {
        return s == null || s.isBlank() ? def : s;
    }
}
