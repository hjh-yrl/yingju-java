package com.yingju.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.nio.file.Path;

/**
 * Web 配置：全开 CORS（对应线上 Access-Control-Allow-Origin:*）+
 * /files/** 本地静态文件映射（storage 本地实现，OSS 后置替换）+ 会话拦截器注册。
 */
@Configuration
public class WebConfig implements WebMvcConfigurer {

    private final AuthInterceptor authInterceptor;

    public WebConfig(AuthInterceptor authInterceptor) {
        this.authInterceptor = authInterceptor;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(authInterceptor)
                .addPathPatterns("/**")
                // 仅公开以下认证端点；logout / change-password 仍需登录态（与线上 requireUser 一致）
                // /packages、/member-levels 列表基线未鉴权（下单/详情等仍需登录，控制器内二次校验）
                .excludePathPatterns(
                        "/auth/send-sms-code", "/auth/register-by-phone", "/auth/reset-password-by-phone",
                        "/auth/login-by-phone", "/auth/register", "/auth/login",
                        "/packages", "/member-levels",
                        /* [v274] 成片分享页：凭随机码公开访问（链接本身就是凭证，见 ShareService 注释） */
                        "/s/**",
                        "/files/**", "/error");
    }

    @Override
    public void addCorsMappings(CorsRegistry registry) {
        registry.addMapping("/**")
                .allowedOriginPatterns("*")
                .allowedMethods("*")
                .allowedHeaders("*")
                /* [v274] 必须显式暴露该头：跨域下浏览器只放行 6 个「简单响应头」，
                   Content-Disposition 不在其中 —— 前端读不到它就只能用兜底文件名，
                   实测所有剧本导出都存成「剧本.docx」，下第二份直接覆盖第一份。 */
                .exposedHeaders("Content-Disposition")
                .allowCredentials(false)
                .maxAge(3600);
    }

    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        // 本地文件存储静态映射：/files/** -> ./uploads/**
        String dir = Path.of("./uploads").toAbsolutePath().normalize().toUri().toString();
        registry.addResourceHandler("/files/**").addResourceLocations(dir);
    }
}
