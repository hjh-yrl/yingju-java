package com.yingju.mail;

import com.yingju.common.ApiException;
import com.yingju.dto.Dtos;
import com.yingju.entity.MailConfig;
import com.yingju.mapper.MailConfigMapper;
import com.yingju.util.Secure;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.Date;

/**
 * [v292] 后台「系统设置 → 邮件服务」的读写与自检。
 *
 * <p>单独成一个 Service 而不是塞进 AdminOpsService：那个类已经 1000+ 行，
 * 邮件配置的边界很清晰（一张单行表 + 一个测试发送），没有理由再混进去。
 *
 * <p>三条约定（与对象存储配置保持一致，前端不用记两套规则）：
 * <ol>
 *   <li>密码类字段（这里是 SMTP 授权码）回传一律 {@code ******}；</li>
 *   <li>保存时该字段留空 = 不修改，不是「清空」；</li>
 *   <li>保存后立即 {@link MailConfigService#refresh()}，下一次发信就用新配置，无需重启。</li>
 * </ol>
 */
@Slf4j
@Service
public class MailAdminService {

    private static final String MASK = "******";

    private final MailConfigMapper mapper;
    private final MailConfigService configService;
    private final EmailSender emailSender;

    public MailAdminService(MailConfigMapper mapper, MailConfigService configService, EmailSender emailSender) {
        this.mapper = mapper;
        this.configService = configService;
        this.emailSender = emailSender;
    }

    public Dtos.MailConfigGetResp get() {
        return new Dtos.MailConfigGetResp(toDto(configService.current()));
    }

    /** 保存配置 → 立即刷新缓存 → 返回当前是否真正具备发信条件 */
    public Dtos.MailConfigSaveResp save(String adminUserId, Dtos.MailConfigSaveReq req) {
        String provider = req.provider() == null || req.provider().isBlank()
                ? "log"
                : req.provider().trim().toLowerCase();
        if (!"log".equals(provider) && !"smtp".equals(provider)) {
            throw ApiException.badRequest("发送方式仅支持 log / smtp");
        }

        MailConfig existing = configService.current();
        String oldPwd = existing == null ? "" : nz(existing.getPassword());

        MailConfig cfg = new MailConfig();
        cfg.setId(1L);
        cfg.setProvider(provider);
        cfg.setHost(nz(req.host()).trim());
        int port = req.port() == null ? 465 : req.port();
        if (port < 1 || port > 65535) {
            throw ApiException.badRequest("端口不合法（应为 1~65535，SSL 用 465，STARTTLS 用 587）");
        }
        cfg.setPort(port);
        cfg.setUsername(nz(req.username()).trim());
        // 授权码留空 = 不修改；只有显式给了新值才覆盖
        String pwd = req.password() == null || req.password().isBlank() || MASK.equals(req.password())
                ? oldPwd
                : req.password().trim();
        cfg.setPassword(pwd);
        cfg.setFromName(req.fromName() == null || req.fromName().isBlank() ? "映剧AI" : req.fromName().trim());
        cfg.setSslEnabled(req.sslEnabled() == null || req.sslEnabled() ? 1 : 0);
        cfg.setEnabled(req.enabled() == null || req.enabled() ? 1 : 0);
        cfg.setUpdatedAt(new Date());
        cfg.setUpdatedBy(adminUserId);

        if ("smtp".equals(provider)) {
            if (cfg.getHost().isEmpty()) {
                throw ApiException.badRequest("请填写 SMTP 服务器地址（QQ 邮箱是 smtp.qq.com）");
            }
            if (cfg.getUsername().isEmpty()) {
                throw ApiException.badRequest("请填写 SMTP 登录账号（通常就是发件邮箱）");
            }
            if (pwd.isEmpty()) {
                throw ApiException.badRequest("请填写 SMTP 授权码（QQ/163 邮箱是 16 位授权码，不是登录密码）");
            }
        }

        try {
            if (mapper.selectById(1L) == null) {
                mapper.insert(cfg);
            } else {
                mapper.updateById(cfg);
            }
        } catch (Exception e) {
            throw new ApiException(500, "邮件配置保存失败：" + e.getMessage());
        }
        configService.refresh();

        boolean real = configService.realChannel(configService.current());
        String msg = !real
                ? ("smtp".equals(provider)
                    ? "已保存，但配置不完整或总开关关闭，当前仍只把验证码写入日志"
                    : "已保存：当前为「只写日志」模式，验证码不会真的发出")
                : "已保存并生效，验证码将通过 " + cfg.getHost() + ":" + cfg.getPort() + " 真实发信";
        log.info("[MAIL] 管理员更新邮件配置 by={} provider={} host={} real={}", adminUserId, provider,
                cfg.getHost(), real);
        return new Dtos.MailConfigSaveResp(true, msg, real);
    }

    /**
     * 发送一封自检邮件。
     *
     * <p>这是唯一能验证「服务器地址 / 端口 / 加密方式 / 授权码」四项是否真的对得上的手段 ——
     * 光看表单保存成功没有意义，配置错一个字符在保存阶段完全看不出来。
     */
    public Dtos.OkResp test(String to) {
        MailConfig cfg = configService.current();
        if (!configService.realChannel(cfg)) {
            throw ApiException.badRequest("当前是「只写日志」模式或配置不完整，无法发送测试邮件。"
                    + "请先把发送方式改为 smtp 并填全服务器、账号、授权码。");
        }
        String target = to == null || to.isBlank() ? nz(cfg.getUsername()) : to.trim();
        if (!target.contains("@")) {
            throw ApiException.badRequest("收件邮箱格式不正确");
        }
        emailSender.sendTest(target);
        return new Dtos.OkResp(true);
    }

    private Dtos.MailConfigDto toDto(MailConfig cfg) {
        if (cfg == null) {
            return new Dtos.MailConfigDto("log", "", 465, "", "", "映剧AI", true, true, false, "");
        }
        boolean hasPwd = cfg.getPassword() != null && !cfg.getPassword().isBlank();
        return new Dtos.MailConfigDto(
                nz(cfg.getProvider(), "log"),
                nz(cfg.getHost()),
                cfg.getPort() == null ? 465 : cfg.getPort(),
                nz(cfg.getUsername()),
                hasPwd ? MASK : "",
                cfg.getFromName() == null || cfg.getFromName().isBlank() ? "映剧AI" : cfg.getFromName(),
                cfg.getSslEnabled() == null || cfg.getSslEnabled() == 1,
                cfg.getEnabled() == null || cfg.getEnabled() == 1,
                configService.realChannel(cfg),
                cfg.getUpdatedAt() == null ? "" : Secure.fmtCn(cfg.getUpdatedAt()));
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    private static String nz(String s, String def) {
        return s == null || s.isBlank() ? def : s;
    }
}
