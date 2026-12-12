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
    SecurityFilterChain securityFilterChain(HttpSecurity http, JwtAuthenticationConverter jwtAuthenticationConverter) throws Exception {
        return http
                // 禁用CSRF防护
                .csrf(csrf -> csrf.disable())
                        // 禁用Session相关功能
                .sessionManagement(session ->
                        session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        .dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
                        // 允许所有用户通过 GET 方法访问 /health 健康检查接口。
                        .requestMatchers(HttpMethod.GET, "/health").permitAll()
                        // 允许所有用户通过 POST 方法访问注册和登录接口。
                        // 因为用户在注册或登录之前通常还没有获得 JWT，
                        // 所以这两个接口不能要求用户提前完成身份认证。
                        .requestMatchers(HttpMethod.POST,
                                "/api/auth/register", "/api/auth/login").permitAll()
                        // 限制管理员接口的访问权限。
                        //
                        // /api/admin/** 表示匹配 /api/admin 下的所有层级的接口路径，
                        // 且此处没有限制 HTTP 请求方法。
                        //
                        // hasRole("ADMIN") 会检查当前认证对象是否具有 ROLE_ADMIN 权限。
                        // Spring Security 默认会为 hasRole() 中的角色名称添加 ROLE_ 前缀，
                        // 因此这里传入的是 ADMIN，而不是 ROLE_ADMIN。
                        //
                        // 该规则与 jwtAuthenticationConverter() 方法中的
                        // 角色转换规则配合使用：
                        //
                        // JWT 中的 role 为 ADMIN
                        //     -> 转换为 ROLE_ADMIN
                        //     -> 通过管理员权限检查。
                        //
                        // JWT 中的 role 为 USER
                        //     -> 转换为 ROLE_USER
                        //     -> 无法通过管理员权限检查。
                        .requestMatchers("/api/admin/**").hasRole("ADMIN")
                        // 除上述明确放行的请求之外，其余所有请求都必须通过身份认证。
                        // authenticated() 仅要求请求具有已认证的用户身份，
                        .anyRequest().authenticated())
                        // 将当前应用配置为 OAuth2 Resource Server（OAuth2 资源服务器），
                        // 并启用基于 JWT 的 Bearer Token 身份认证机制。
                        //
                        // 客户端访问受保护接口时，通常需要在 HTTP 请求头中携带：
                        // Authorization: Bearer <JWT令牌>
                        //
                        // Spring Security 会自动执行以下操作：
                        // 1. 从请求头中提取 Bearer Token。
                        // 2. 使用 Spring 容器中的 JwtDecoder 对 JWT 进行解析和验证。
                        // 3. 检查 JWT 的签名、签发者、有效时间等信息。
                        // 4. 验证成功后构建认证对象，并将其保存到当前请求的 SecurityContext 中。
                        // 5. 根据前面配置的访问权限规则决定是否允许请求继续执行。
                .oauth2ResourceServer(oauth2 -> oauth2.jwt(jwt ->
                jwt.jwtAuthenticationConverter(jwtAuthenticationConverter))).build();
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

    /**
     * 创建并注册 JWT 编码器。
     *
     * JWT 编码器负责根据业务代码提供的声明信息（Claims）和 JWT 头部信息，
     * 使用指定的密钥及签名算法生成带有数字签名的 JWT。
     *
     * 通常在用户登录成功后，由认证服务调用该编码器生成 JWT，
     * 并将生成的令牌返回给客户端，供后续访问受保护接口时使用。
     *
     * @param jwtSecretKey 用于签发 JWT 的对称密钥，
     *                     由 Spring 自动注入 jwtSecretKey() 方法创建的 Bean。
     * @return 使用 HS256 签名算法的 JwtEncoder 对象。
     *
     * 示例：
     * 输入：jwtSecretKey() 方法生成的合法 SecretKey 对象。
     * 输出：配置完成的 NimbusJwtEncoder 对象。
     *
     * 返回对象的使用示例（假设已导入相关 JWT 类）：
     *
     * JwsHeader header = JwsHeader.with(MacAlgorithm.HS256).build();
     *
     * JwtClaimsSet claims = JwtClaimsSet.builder()
     *         .issuer("poj-backend")
     *         .subject("1001")
     *         .issuedAt(Instant.now())
     *         .expiresAt(Instant.now().plusSeconds(3600))
     *         .build();
     *
     * String token = jwtEncoder.encode(
     *         JwtEncoderParameters.from(header, claims)
     * ).getTokenValue();
     *
     * 最终输出：一个使用 HS256 算法签名的 JWT 字符串，
     *           其中用户标识为 "1001"，签发者为 "poj-backend"，
     *           有效期为 3600 秒。
     */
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