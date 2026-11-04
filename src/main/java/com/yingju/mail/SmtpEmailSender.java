package com.yingju.mail;

import com.yingju.common.ApiException;
import com.yingju.entity.MailConfig;
import jakarta.mail.Authenticator;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.PasswordAuthentication;
import jakarta.mail.Session;
import jakarta.mail.Transport;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.Properties;

/**
 * [v292] SMTP 邮件发送器（唯一实现，支持后台热切换）。
 *
 * <p>为什么不用 Spring 自动配置的 {@code JavaMailSender}：那套在启动时就把 host/账号定死了，
 * 而本项目的邮局参数存在 sys_mail_config 表里、管理员在后台改完要**立即**生效。
 * 所以每次发信前从 {@link MailConfigService} 取当前配置，临时建 Session。
 *
 * <p>provider=log（或配置不齐）时只把内容打进日志，注册链路照常跑通 ——
 * 这是「还没配邮局但想先上线/本地联调」的兜底，绝不能让缺配置把注册卡死。
 *
 * <p>QQ 邮箱三个坑（实测口径）：
 * <ul>
 *   <li>密码填的是 **16 位授权码**，不是 QQ 登录密码，填错报 {@code 535 Authentication failed}；</li>
 *   <li>发件人必须等于登录账号，否则报 {@code 501 mail from address must be same as authorization user}；</li>
 *   <li>465 走 SSL、587 走 STARTTLS，端口和加密方式对不上会直接连接超时。</li>
 * </ul>
 */
@Slf4j
@Component
public class SmtpEmailSender implements EmailSender {

    /** 连接/读/写各阶段超时：不设的话对端不响应会把 Tomcat 工作线程吊死 */
    private static final int TIMEOUT_MS = 10_000;

    private final MailConfigService configService;

    public SmtpEmailSender(MailConfigService configService) {
        this.configService = configService;
    }

    @Override
    public void sendCode(String to, String code, String scene) {
        String action = switch (scene == null ? "" : scene) {
            case "reset" -> "重置密码";
            case "bind" -> "绑定邮箱";
            default -> "注册账号";
        };
        send(to, "【映剧AI】邮箱验证码", codeHtml(action, code));
    }

    @Override
    public void sendTest(String to) {
        String html = """
                <div style="font-family:-apple-system,'PingFang SC','Microsoft YaHei',sans-serif;max-width:480px;margin:0 auto;padding:28px 24px">
                  <div style="font-size:18px;font-weight:600;color:#111">映剧AI · 邮件服务自检</div>
                  <p style="color:#444;font-size:14px;line-height:1.7;margin-top:16px">
                    如果你收到这封信，说明后台配置的 SMTP 账号、授权码与端口都是通的，注册验证码可以正常下发。
                  </p>
                  <p style="color:#999;font-size:12px;margin-top:20px">本邮件由系统自检发出，无需回复。</p>
                </div>
                """;
        send(to, "【映剧AI】邮件服务配置自检", html);
    }

    @Override
    public boolean realChannel() {
        return configService.realChannel(configService.current());
    }

    /* ---------------- 内部 ---------------- */

    private void send(String to, String subject, String html) {
        MailConfig cfg = configService.current();
        if (!configService.realChannel(cfg)) {
            /* provider=log 或配置不齐：把正文打进日志，本地能直接看到验证码完成自测 */
            log.info("[MAIL-DEV] 未接真实邮局，仅写日志：to={} subject={} body={}", to, subject,
                    html.replaceAll("\\s+", " ").trim());
            return;
        }
        String from = cfg.getUsername().trim();
        String fromName = cfg.getFromName() == null || cfg.getFromName().isBlank() ? "映剧AI" : cfg.getFromName().trim();
        int port = cfg.getPort() == null ? 465 : cfg.getPort();
        boolean ssl = cfg.getSslEnabled() == null || cfg.getSslEnabled() == 1;

        Properties p = new Properties();
        p.put("mail.smtp.auth", "true");
        p.put("mail.smtp.host", cfg.getHost().trim());
        p.put("mail.smtp.port", String.valueOf(port));
        p.put("mail.smtp.connectiontimeout", String.valueOf(TIMEOUT_MS));
        p.put("mail.smtp.timeout", String.valueOf(TIMEOUT_MS));
        p.put("mail.smtp.writetimeout", String.valueOf(TIMEOUT_MS));
        if (ssl) {
            p.put("mail.smtp.ssl.enable", "true");
        } else {
            p.put("mail.smtp.starttls.enable", "true");
        }

        Session session = Session.getInstance(p, new Authenticator() {
            @Override
            protected PasswordAuthentication getPasswordAuthentication() {
                return new PasswordAuthentication(from, cfg.getPassword().trim());
            }
        });

        try {
            MimeMessage msg = new MimeMessage(session);
            /* 发件人地址必须等于登录账号：QQ/163 会校验，用别的会被拒（501） */
            msg.setFrom(new InternetAddress(from, fromName, StandardCharsets.UTF_8.name()));
            msg.setRecipients(Message.RecipientType.TO, InternetAddress.parse(to, false));
            msg.setSubject(subject, StandardCharsets.UTF_8.name());
            msg.setContent(html, "text/html;charset=UTF-8");
            msg.setSentDate(new Date());
            Transport.send(msg);
            log.info("[MAIL] 已发送 to={} subject={} via={}:{} ssl={}", to, subject, cfg.getHost().trim(), port, ssl);
        } catch (MessagingException e) {
            log.error("[MAIL] 发送失败 to={} host={} port={} ssl={} err={}",
                    to, cfg.getHost().trim(), port, ssl, e.toString());
            throw ApiException.serverError(friendly(e));
        } catch (Exception e) {
            log.error("[MAIL] 发送异常 to={} err={}", to, e.toString());
            throw ApiException.serverError("邮件发送失败：" + e.getMessage());
        }
    }

    /**
     * 把 JavaMail 的原生报错翻成人能看懂的提示。
     *
     * <p>后台点「发送测试邮件」时这条文案会直接显示给管理员，含糊其辞等于让人瞎试。
     */
    private static String friendly(MessagingException e) {
        String s = (e.getMessage() == null ? "" : e.getMessage()).toLowerCase();
        if (s.contains("535") || s.contains("authentication failed") || s.contains("username and password not accepted")) {
            return "邮件发送失败：账号或授权码不正确（QQ/163 邮箱要填 16 位授权码，不是登录密码）";
        }
        if (s.contains("501") || s.contains("must be same as authorization user")) {
            return "邮件发送失败：发件人与登录账号不一致，请把「SMTP 账号」填成你要用的发件邮箱";
        }
        if (s.contains("timed out") || s.contains("connect") || s.contains("unknownhost")
                || s.contains("couldn't connect")) {
            return "邮件发送失败：连不上 SMTP 服务器，请检查服务器地址、端口与加密方式（465 配 SSL，587 配 STARTTLS）";
        }
        if (s.contains("550") || s.contains("spam") || s.contains("rejected")) {
            return "邮件发送失败：被邮件服务商拒收，通常是收件地址无效或发送频率超限";
        }
        return "邮件发送失败：" + e.getMessage();
    }

    private static String codeHtml(String action, String code) {
        return """
                <div style="font-family:-apple-system,'PingFang SC','Microsoft YaHei',sans-serif;max-width:480px;margin:0 auto;padding:28px 24px">
                  <div style="font-size:18px;font-weight:600;color:#111;letter-spacing:0.5px">映剧AI</div>
                  <p style="color:#444;font-size:14px;margin:22px 0 12px">你正在%s，验证码是：</p>
                  <div style="font-family:ui-monospace,Menlo,Consolas,monospace;font-size:30px;font-weight:700;
                              letter-spacing:8px;color:#6366F1;background:#F3F3FF;border-radius:10px;
                              padding:16px 8px;text-align:center">%s</div>
                  <p style="color:#888;font-size:12px;line-height:1.7;margin-top:20px">
                    验证码 5 分钟内有效，请勿泄露给他人。<br/>如非本人操作，请忽略此邮件。
                  </p>
                </div>
                """.formatted(action, code);
    }
}
