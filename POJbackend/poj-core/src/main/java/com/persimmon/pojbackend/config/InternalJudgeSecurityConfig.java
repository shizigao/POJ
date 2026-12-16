package com.persimmon.pojbackend.config;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.core.DefaultOAuth2AuthenticatedPrincipal;
import org.springframework.security.oauth2.server.resource.introspection.BadOpaqueTokenException;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.web.bind.annotation.RequestParam;


@Configuration
public class InternalJudgeSecurityConfig {

    @Bean
    @Order(1)
    SecurityFilterChain internalJudgeSecurityFilterChain(
            HttpSecurity http,
            @Value("${POJ_JUDGE_SERVICE_TOKEN:}") String configuredToken) throws Exception {
        byte[] expected = configuredToken.getBytes(StandardCharsets.UTF_8);

        return http
                .securityMatcher("/internal/judge/**")
                .csrf(csrf -> csrf.disable())
                .sessionManagement(session ->
                        session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(HttpMethod.POST, "/internal/judge/tasks/claim")
                        .hasAuthority("JUDGE_WORKER")
                        .requestMatchers(HttpMethod.PUT, "/internal/judge/tasks/*/result")
                        .hasAuthority("JUDGE_WORKER")
                        .anyRequest().denyAll())
                .oauth2ResourceServer(oauth -> oauth.opaqueToken(opaque ->
                        opaque.introspector(presentedToken -> {
                            byte[] provided = presentedToken.getBytes(StandardCharsets.UTF_8);
                            if (expected.length < 32 || !MessageDigest.isEqual(expected, provided)) {
                                throw new BadOpaqueTokenException("Invalid judge service credential");
                            }
                            return new DefaultOAuth2AuthenticatedPrincipal(
                                    "poj-judge",
                                    Map.of("sub", "poj-judge"),
                                    List.of(new SimpleGrantedAuthority("JUDGE_WORKER")));
                        })))
                .build();
    }
}
