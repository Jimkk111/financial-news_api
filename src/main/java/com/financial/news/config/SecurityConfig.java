package com.financial.news.config;

import com.financial.news.security.JwtAuthenticationFilter;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

import java.nio.charset.StandardCharsets;

/**
 * Spring Security 安全配置
 *
 * @author financial-news
 * @since 1.0.0
 */
@Configuration
@EnableWebSecurity
@RequiredArgsConstructor
public class SecurityConfig {

    private final JwtAuthenticationFilter jwtAuthenticationFilter;

    /**
     * 安全过滤链配置
     */
    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        http
            .csrf(AbstractHttpConfigurer::disable)
            .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .authorizeHttpRequests(auth -> auth
                // ASYNC/ERROR 派发放行：SseEmitter 完成/出错后容器会派发回过滤链，
                // 派发线程无 SecurityContext，若照常鉴权会 Access Denied 且响应已提交无法渲染，
                // 每次流式请求结束都刷两条 ERROR 噪音（真实请求已在 REQUEST 派发上鉴权过）
                .dispatcherTypeMatchers(DispatcherType.ASYNC, DispatcherType.ERROR).permitAll()
                // 错误页放行：Boot 默认在 ERROR 转发上也跑安全过滤器，
                // 不放行会让 sendError 触发的 /error 再次被拒，异常逃逸到 Tomcat
                .requestMatchers("/error").permitAll()
                // Swagger / Knife4j 放行
                .requestMatchers("/swagger-ui.html", "/swagger-ui/**", "/v3/api-docs/**", "/doc.html", "/webjars/**", "/swagger-resources/**", "/favicon.ico").permitAll()
                // 公开接口
                .requestMatchers("/health", "/api").permitAll()
                .requestMatchers("/api/auth/**").permitAll()
                .requestMatchers(HttpMethod.GET, "/api/news/**").permitAll()
                // 新闻媒体允许匿名续签；草稿和未保存上传由业务层校验所有权。
                .requestMatchers(HttpMethod.GET, "/api/media/access").permitAll()
                .requestMatchers(HttpMethod.POST, "/api/news/*/views").permitAll()
                // 行情公开只读接口（限流由 QuoteRateLimitInterceptor 承担）
                .requestMatchers(HttpMethod.GET, "/api/quotes/**").permitAll()
                // 静态文件
                .requestMatchers("/uploads/**").permitAll()
                // 其他接口需要认证
                .anyRequest().authenticated()
            )
            .addFilterBefore(jwtAuthenticationFilter, UsernamePasswordAuthenticationFilter.class)
            .exceptionHandling(handling -> handling
                // 未认证访问受保护接口时返回 401 JSON（而非默认 403）
                .authenticationEntryPoint((request, response, ex) -> {
                    response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
                    response.setContentType(MediaType.APPLICATION_JSON_VALUE);
                    response.setCharacterEncoding(StandardCharsets.UTF_8.name());
                    response.getWriter().write(
                            "{\"code\":\"UNAUTHORIZED\",\"msg\":\"未认证或 Token 无效\",\"data\":null}");
                })
                // 已认证但授权被拒时返回 403 JSON（而非默认 Whitelabel 页）
                .accessDeniedHandler((request, response, ex) -> {
                    response.setStatus(HttpServletResponse.SC_FORBIDDEN);
                    response.setContentType(MediaType.APPLICATION_JSON_VALUE);
                    response.setCharacterEncoding(StandardCharsets.UTF_8.name());
                    response.getWriter().write(
                            "{\"code\":\"FORBIDDEN\",\"msg\":\"权限不足\",\"data\":null}");
                }))
            ;

        return http.build();
    }

    /**
     * 密码编码器（BCrypt，12轮）
     */
    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder(12);
    }
}
