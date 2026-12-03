package com.yuzhuo.filehub.auth;

import com.yuzhuo.filehub.config.ShareProperties;
import com.yuzhuo.filehub.rag.RagInternalAuthFilter;
import jakarta.servlet.DispatcherType;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.firewall.HttpFirewall;
import org.springframework.security.web.firewall.StrictHttpFirewall;
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter;

import java.util.List;

@Configuration
@EnableWebSecurity
@RequiredArgsConstructor
public class SecurityConfig {

    private static final String DEFAULT_CSP = "default-src 'self'; "
            + "script-src 'self' 'unsafe-inline'; "
            + "style-src 'self' 'unsafe-inline'; "
            + "img-src 'self' data: blob:; "
            + "media-src 'self' blob:; "
            + "worker-src 'self' blob:; "
            + "frame-src 'self'; "
            + "object-src 'none'; "
            + "base-uri 'self'; "
            + "form-action 'self'; "
            + "frame-ancestors 'self'";

    private static final String DOWNLOAD_PAGE_CSP =
            DEFAULT_CSP + "; connect-src 'self' https://api.github.com";

    private final BearerTokenFilter bearerTokenFilter;

    private final SecurityJsonWriter jsonWriter;

    private final AuthProperties authProperties;

    private final ShareProperties shareProperties;

    private RagInternalAuthFilter ragInternalAuthFilter;

    @Autowired(required = false)
    public void setRagInternalAuthFilter(RagInternalAuthFilter ragInternalAuthFilter) {
        this.ragInternalAuthFilter = ragInternalAuthFilter;
    }

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder(10);
    }

    /** 放行 WebDAV（RFC 4918）扩展 HTTP 方法，避免被 StrictHttpFirewall 直接拦截返回 400 */
    @Bean
    public HttpFirewall allowWebDavHttpFirewall() {
        StrictHttpFirewall firewall = new StrictHttpFirewall();
        firewall.setAllowedHttpMethods(List.of(
                "GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS",
                "PROPFIND", "PROPPATCH", "MKCOL", "COPY", "MOVE", "LOCK", "UNLOCK"));
        return firewall;
    }

    /**
     * Filter Bean 默认会被 Spring Boot 注册成普通 Servlet Filter；这里禁用自动注册，
     * 只让 SecurityFilterChain 中的那一份执行，避免同一请求鉴权两次。
     */
    @Bean
    public FilterRegistrationBean<BearerTokenFilter> bearerTokenFilterRegistration(
            BearerTokenFilter filter) {
        FilterRegistrationBean<BearerTokenFilter> registration = new FilterRegistrationBean<>(filter);
        registration.setEnabled(false);
        return registration;
    }

    @Bean
    @ConditionalOnBean(RagInternalAuthFilter.class)
    public FilterRegistrationBean<RagInternalAuthFilter> ragInternalAuthFilterRegistration(
            RagInternalAuthFilter filter) {
        FilterRegistrationBean<RagInternalAuthFilter> registration = new FilterRegistrationBean<>(filter);
        registration.setEnabled(false);
        return registration;
    }

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        http
                .csrf(csrf -> csrf.disable())
                .cors(Customizer.withDefaults())
                .formLogin(form -> form.disable())
                .httpBasic(basic -> basic.disable())
                .logout(logout -> logout.disable())
                .requestCache(cache -> cache.disable())
                .sessionManagement(session ->
                        session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .exceptionHandling(handling -> handling
                        .authenticationEntryPoint((request, response, ex) ->
                                jsonWriter.unauthorized(response, "请先登录"))
                        .accessDeniedHandler((request, response, ex) ->
                                jsonWriter.forbidden(response, "没有权限执行该操作")))
                .headers(headers -> headers
                        .contentTypeOptions(Customizer.withDefaults())
                        .frameOptions(frame -> frame.sameOrigin())
                        .referrerPolicy(ref -> ref.policy(
                                ReferrerPolicyHeaderWriter.ReferrerPolicy.NO_REFERRER))
                        .addHeaderWriter((request, response) -> {
                            if (!response.containsHeader("Content-Security-Policy")) {
                                String uri = request.getRequestURI();
                                String ctx = request.getContextPath();
                                String path = ctx != null && !ctx.isEmpty() && uri.startsWith(ctx)
                                        ? uri.substring(ctx.length())
                                        : uri;
                                response.setHeader("Content-Security-Policy",
                                        "/download.html".equals(path) ? DOWNLOAD_PAGE_CSP : DEFAULT_CSP);
                            }
                        }))
                .authorizeHttpRequests(auth -> {
                    auth.dispatcherTypeMatchers(DispatcherType.ASYNC).permitAll();
                    auth.requestMatchers("/", "/index.html", "/assets/**", "/favicon.svg",
                            "/app-icon.png", "/classic.html", "/download.html", "/downloads/**",
                            "/error").permitAll();
                    if (authProperties.isDocsPublic()) {
                        auth.requestMatchers("/swagger-ui.html", "/swagger-ui/**",
                                "/v3/api-docs/**").permitAll();
                    } else {
                        auth.requestMatchers("/swagger-ui.html", "/swagger-ui/**",
                                "/v3/api-docs/**").hasRole("ADMIN");
                    }
                    // 开启分享登录后，这两个端点由下方 /api/** 的 authenticated() 保护。
                    if (!shareProperties.isRequireAuth()) {
                        auth.requestMatchers(HttpMethod.GET, "/api/public/share/*").permitAll()
                                .requestMatchers(HttpMethod.POST, "/api/public/share/*/verify").permitAll();
                    }
                    // health 给容器探针用，不要求 Token；metrics/prometheus 仍要 ADMIN
                    auth.requestMatchers("/actuator/health", "/actuator/health/**",
                            "/actuator/info").permitAll()
                            .requestMatchers("/api/auth/login", "/api/auth/register").permitAll()
                            .requestMatchers("/api/file/config").permitAll()
                            // 桌面外壳用独立随机凭据 + 回环校验签发本地目录授权，不走用户 Bearer 登录
                            .requestMatchers(HttpMethod.POST, "/api/desktop/sync/shell-grant").permitAll()
                            // 下载与打包下载接口由 Controller 内部校验 Bearer 或短期票据
                            .requestMatchers(HttpMethod.GET, "/api/file/*/download").permitAll()
                            .requestMatchers(HttpMethod.GET, "/api/file/zip").permitAll()
                            // 知识库文件只读预览由 KbController 内部校验 Bearer 或 KB 专用短期票据
                            .requestMatchers(HttpMethod.GET, "/api/kb/*/files/*/content").permitAll();
                    // RAG 服务间内部接口由 RagInternalAuthFilter 校验 X-Rag-Internal-Secret；
                    // 若 Filter 未注册（如切片测试），必须 Fail-Closed 拒绝访问。
                    if (ragInternalAuthFilter != null) {
                        auth.requestMatchers("/api/internal/rag", "/api/internal/rag/**").permitAll();
                    } else {
                        auth.requestMatchers("/api/internal/rag", "/api/internal/rag/**").denyAll();
                    }
                    // WebDAV 由独立 Filter 走 HTTP Basic / Bearer 鉴权与限流
                    auth.requestMatchers("/dav", "/dav/**").permitAll()
                            .requestMatchers("/api/admin/**").hasRole("ADMIN")
                            .requestMatchers("/actuator/**").hasRole("ADMIN")
                            .requestMatchers("/api/**").authenticated()
                            .anyRequest().permitAll();
                });
        if (ragInternalAuthFilter != null) {
            http.addFilterBefore(ragInternalAuthFilter, UsernamePasswordAuthenticationFilter.class);
        }
        http.addFilterBefore(bearerTokenFilter, UsernamePasswordAuthenticationFilter.class);
        return http.build();
    }
}
