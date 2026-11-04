package com.yingju.controller;

import com.yingju.common.ApiException;
import com.yingju.dto.Dtos;
import com.yingju.pay.PayAdminService;
import com.yingju.pay.PayService;
import com.yingju.security.LoginUser;
import com.yingju.security.UserContext;
import com.yingju.sms.SmsProperties;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * [v293] 真实支付接口：/pay*（用户侧）+ /admin/pay-config（后台配置）。
 *
 * <p>{@code /pay/notify} 是支付平台回调，必须匿名可达（见 {@code WebConfig} 白名单），
 * 且<b>必须返回纯文本 {@code success}</b> —— 返回 JSON、返回 200 空体、返回 OK 都会被平台
 * 判定为「没收到」，然后按 5 秒 / 15 秒 / 30 分 / 60 分 / 5 小时重试，5 次后彻底放弃。
 */
@RestController
public class PayController {

    private final PayService payService;
    private final PayAdminService payAdminService;
    private final SmsProperties smsProps;

    public PayController(PayService payService, PayAdminService payAdminService, SmsProperties smsProps) {
        this.payService = payService;
        this.payAdminService = payAdminService;
        this.smsProps = smsProps;
    }

    /* ---------------- 用户侧 ---------------- */

    /**
     * [v299] 充值页配置：是否可收款、最低/最高金额、汇率。
     *
     * <p>显式给前端一个来源，避免前端再把「最低 1 元」写死 —— 那样后台改了 min_amount
     * 也不生效，用户输 0.1 元点支付会静默无反应（v299 修的就是这个）。
     */
    @GetMapping("/pay/config")
    public Dtos.PayPublicConfigResp publicConfig() {
        user();
        return payService.publicConfig();
    }

    @PostMapping("/pay/create")
    public Dtos.PayCreateResp create(@RequestBody Dtos.PayCreateReq req, HttpServletRequest request) {
        return payService.create(user(), req, clientIp(request));
    }

    /** 前端轮询订单状态；pending 且已过 3 秒会顺带主动查一次平台 */
    @GetMapping("/pay/status")
    public Dtos.PayStatusResp status(@RequestParam("outTradeNo") String outTradeNo) {
        return payService.status(user().id(), outTradeNo);
    }

    /**
     * 支付平台异步通知（GET，匿名）。
     *
     * <p>回调只作通知用 —— 内部会立刻主动查单，以查单结果决定是否加积分（见 PayService 注释）。
     * 所以这里即使收到伪造请求，也最多触发一次无效查单。
     */
    @GetMapping("/pay/notify")
    public String notify(HttpServletRequest request) {
        Map<String, String> params = new LinkedHashMap<>();
        // 平台的参数名不是固定的（文档明确说「可能会增加回调字段」），所以整张 parameterMap 全收
        request.getParameterMap().forEach((k, v) -> {
            if (v != null && v.length > 0) {
                params.put(k, v[0]);
            }
        });
        try {
            return payService.notify(params);
        } catch (Exception e) {
            // 任何异常都返回 fail 让平台重试，绝不返回 500（500 时平台可能直接放弃）
            return "fail";
        }
    }

    /* ---------------- 后台配置 ---------------- */

    @GetMapping("/admin/pay-config")
    public Dtos.PayConfigGetResp config() {
        admin();
        return payAdminService.get();
    }

    @PutMapping("/admin/pay-config")
    public Dtos.PayConfigSaveResp saveConfig(@RequestBody Dtos.PayConfigSaveReq req) {
        LoginUser u = admin();
        return payAdminService.save(u.id(), req);
    }

    /** 测试连接：零成本验证 pid + 私钥是否配对 */
    @PostMapping("/admin/pay-config/test")
    public Dtos.PayTestResp testConfig() {
        admin();
        return payAdminService.test();
    }

    /* ---------------- 内部 ---------------- */

    private LoginUser user() {
        LoginUser u = UserContext.get();
        if (u == null) {
            throw ApiException.authExpired();
        }
        return u;
    }

    private LoginUser admin() {
        LoginUser u = user();
        if (!u.isAdmin()) {
            throw ApiException.forbidden("需要管理员权限");
        }
        return u;
    }

    /** 与 AuthController 同一口径：只有显式开启 trust-proxy 才信 XFF，否则用 remoteAddr */
    private String clientIp(HttpServletRequest request) {
        if (smsProps.isTrustProxy()) {
            String xff = request.getHeader("X-Forwarded-For");
            if (xff != null && !xff.isBlank()) {
                int comma = xff.indexOf(',');
                return (comma > 0 ? xff.substring(0, comma) : xff).trim();
            }
            String realIp = request.getHeader("X-Real-IP");
            if (realIp != null && !realIp.isBlank()) {
                return realIp.trim();
            }
        }
        return request.getRemoteAddr();
    }
}
