package com.persimmon.pojbackend.config;

import com.persimmon.pojbackend.service.JwtSessionService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.InvalidBearerTokenException;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.security.oauth2.server.resource.web.BearerTokenAuthenticationEntryPoint;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.server.ResponseStatusException;

// 只在 SecurityConfig 的用户链中手动加入，不要再标 @Component。
public final class JwtSessionFilter extends OncePerRequestFilter {
    private static final Logger log = LoggerFactory.getLogger(JwtSessionFilter.class);
    private final JwtSessionService sessions;
    private final BearerTokenAuthenticationEntryPoint entryPoint =
            new BearerTokenAuthenticationEntryPoint();

    public JwtSessionFilter(JwtSessionService sessions) {
        this.sessions = sessions;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth instanceof JwtAuthenticationToken jwtAuth) {
            boolean active;
            try {
                active = sessions.active(jwtAuth.getToken());
            } catch (DataAccessException | ResponseStatusException ex) {
                SecurityContextHolder.clearContext();
                log.warn("JWT session check unavailable error={}", ex.getClass().getSimpleName());
                response.setHeader("Cache-Control", "no-store");
                response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
                return;
            }
            if (!active) {
                SecurityContextHolder.clearContext();
                response.setHeader("Cache-Control", "no-store");
                entryPoint.commence(request, response,
                        new InvalidBearerTokenException("Token is no longer active"));
                return;
            }
        }
        // 无 JWT 时，继续由原来的 permitAll / authenticated / hasRole 决定。
        chain.doFilter(request, response);
    }
}
