package com.axonlink.security;

import com.axonlink.common.R;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/** 轮次分析机器接口使用单独的无会话授权链，登录开关不影响 Agent 口令校验。 */
@Configuration
public class SlowSqlAgentSecurityConfig {

    @Bean
    @Order(1)
    public SecurityFilterChain slowSqlAgentChain(HttpSecurity http, ObjectMapper mapper,
            // 由部署环境提供。空值关闭 Agent 访问，管理页面仍走原有登录策略。
            @Value("${dao-index-analysis.slow-sql-agent.token:}") String token) throws Exception {
        byte[] expected = token.getBytes(StandardCharsets.UTF_8);
        http.securityMatcher("/api/ai/dao-index/slow-sql/ai/agent/**")
                .csrf(csrf -> csrf.disable())
                .requestCache(cache -> cache.disable())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth.anyRequest().access((authentication, context) -> {
                    String supplied = context.getRequest().getHeader("X-Slow-Sql-Agent-Token");
                    boolean valid = !token.isBlank() && supplied != null
                            && MessageDigest.isEqual(expected, supplied.getBytes(StandardCharsets.UTF_8));
                    return new AuthorizationDecision(valid);
                }))
                .exceptionHandling(errors -> errors
                        .authenticationEntryPoint((req, res, ex) -> unauthorized(res, mapper))
                        .accessDeniedHandler((req, res, ex) -> unauthorized(res, mapper)));
        return http.build();
    }

    private static void unauthorized(HttpServletResponse response, ObjectMapper mapper) throws IOException {
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setContentType("application/json;charset=UTF-8");
        mapper.writeValue(response.getOutputStream(), R.fail(401, "慢 SQL Agent 凭据无效或未配置", null));
    }
}
