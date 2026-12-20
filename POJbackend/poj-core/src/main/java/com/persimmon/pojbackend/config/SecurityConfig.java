package com.persimmon.pojbackend.config;

import jakarta.servlet.DispatcherType;
import java.util.Base64;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;

import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.oauth2.server.resource.authentication.JwtGrantedAuthoritiesConverter;
import org.springframework.core.annotation.Order;
import com.persimmon.pojbackend.service.JwtSessionService;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;



/**
 * Spring Security 安全配置类。
 *
 * 负责配置整个后端应用的身份认证、访问权限控制、密码加密以及 JWT 令牌的签发与验证。
 *
 * 主要功能：
 * 1. 配置 HTTP 请求的安全过滤规则，指定哪些接口允许匿名访问。
 * 2. 禁用基于 Session 的身份认证，采用基于 JWT 的无状态认证机制。
 * 3. 提供 BCrypt 密码编码器，用于用户密码的哈希存储与校验。
 * 4. 从应用配置中读取 JWT 密钥，并构建用于签名和验证的密钥对象。
 * 5. 配置 JWT 编码器，用于生成并签发 JWT。
 * 6. 配置 JWT 解码器，用于验证 JWT 的签名、签发者及有效时间等信息。
 *
 */
@Configuration
public class SecurityConfig {


    /**
     * 配置 Spring Security 的安全过滤器链。
     *
     * 安全过滤器链负责对进入后端的 HTTP 请求进行安全检查，
     * 根据预先配置的规则决定是否允许请求访问目标接口。
     *
     * @param http Spring Security 提供的 HttpSecurity 配置构建器，
     *             用于配置 CSRF 防护、Session 管理、请求授权以及认证机制等。
     * @return 配置完成的 SecurityFilterChain 对象，
     *         Spring Security 将使用该对象对匹配的 HTTP 请求进行安全过滤。
     * @throws Exception 当安全过滤器链配置或构建失败时抛出异常。
     *
     * 示例：
     * 输入：Spring 注入的 HttpSecurity 对象。
     * 输出：配置完成的 SecurityFilterChain 对象。
     *
     * 该过滤器链处理请求时的具体效果：
     * GET /health                  -> 无须登录，允许访问。
     * POST /api/auth/register      -> 无须登录，允许访问。
     * POST /api/auth/login         -> 无须登录，允许访问。
     * GET /api/problems（无 JWT）   -> 认证失败，通常返回 HTTP 401。
     * GET /api/problems（有效 JWT） -> 通过身份认证，继续执行后续处理逻辑。
     */
    @Bean
    @Order(2)
    SecurityFilterChain securityFilterChain(
            HttpSecurity http,
            JwtAuthenticationConverter jwtAuthenticationConverter,
            JwtSessionService sessions) throws Exception {
        return http
                .csrf(csrf -> csrf.disable())
                .sessionManagement(session ->
                        session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        .dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
                        .requestMatchers(HttpMethod.GET, "/health").permitAll()
                        .requestMatchers(HttpMethod.POST,
                                "/api/auth/register", "/api/auth/login").permitAll()
                        .requestMatchers("/api/admin/**").hasRole("ADMIN")
                        .anyRequest().authenticated())
                .oauth2ResourceServer(oauth2 -> oauth2.jwt(jwt ->
                        jwt.jwtAuthenticationConverter(jwtAuthenticationConverter)))
                .addFilterAfter(new JwtSessionFilter(sessions), BearerTokenAuthenticationFilter.class)
                .build();
    }


    @Bean
    PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    SecretKey jwtSecretKey(@Value("${app.jwt.secret}") String secret) {
        byte[] key = Base64.getDecoder().decode(secret);
        if (key.length < 32) {
            throw new IllegalArgumentException("app.jwt.secret 必须至少包含 32 字节随机数据");
        }
        return new SecretKeySpec(key, "HmacSHA256");
    }


    @Bean
    JwtAuthenticationConverter jwtAuthenticationConverter() {
        JwtGrantedAuthoritiesConverter roles = new JwtGrantedAuthoritiesConverter();
        roles.setAuthoritiesClaimName("role");
        roles.setAuthorityPrefix("ROLE_");

        JwtAuthenticationConverter converter = new JwtAuthenticationConverter();
        converter.setJwtGrantedAuthoritiesConverter(roles);
        return converter;
    }


    @Bean
    JwtEncoder jwtEncoder(SecretKey jwtSecretKey) {
        return NimbusJwtEncoder.withSecretKey(jwtSecretKey)
                .algorithm(MacAlgorithm.HS256)
                .build();
    }

    @Bean
    JwtDecoder jwtDecoder(SecretKey jwtSecretKey, @Value("${app.jwt.issuer}") String issuer) {
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withSecretKey(jwtSecretKey)
                .macAlgorithm(MacAlgorithm.HS256)
                .build();
        decoder.setJwtValidator(JwtValidators.createDefaultWithIssuer(issuer));
        return decoder;
    }
}