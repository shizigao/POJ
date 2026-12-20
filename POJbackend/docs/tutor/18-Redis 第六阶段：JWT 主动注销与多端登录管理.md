# Redis 第六阶段：JWT 主动注销与多端登录管理

打开两个浏览器窗口，用同一账号分别登录 A 和 B。在 A 点击退出后，把之前保存的 A 令牌交给另一个 Core，它应该返回 401，B 则仍能访问。再从 B 选择“退出全部登录”，同一账号其他仍有效的令牌也应失效。最后重新登录获得 C，只有新登录能继续用。

这就是本章的验收目标。建议按三个小目标学习。先看懂一次 JWT 请求经过哪些组件，再完成后端并用 PowerShell 模拟多个客户端，最后接上 Vue 的退出按钮。

本章沿用 30 分钟访问令牌、HS256、Spring Security、StringRedisTemplate 和已有 Redis，无需改 MySQL、Maven、Gateway 或 Judge。**两个 Core 必须一起升级，升级前签发的 JWT 缺少新字段，用户需要重新登录。** 先用本地测试账号。本章的“全部退出”会影响这个账号的所有登录。

## 一、追踪你现有项目的一次退出

先打开这几个文件，跟着真实代码读一遍。

| 文件 | 当前行为 | 本轮变化 |
| --- | --- | --- |
| POJfrontend/src/App.vue | 点击退出时调用 auth.signOut，跳转登录页 | 主动退出先请求服务端 |
| POJfrontend/src/stores/auth.ts | signOut 清空两个 ref，token 只存在内存中 | 保留同步清理，另加主动退出方法 |
| POJfrontend/src/main.ts | 401 时按请求使用的 token 清理当前状态 | 保留，不在这里发送退出请求 |
| poj-core 的 service/AuthService.java | 校验 BCrypt 密码后签发 JWT | 增加每次登录的编号和账号登录版本 |
| config/SecurityConfig.java | 用户链验证签名、签发者、时间，再按角色授权 | 插入 Redis 状态检查 |
| config/InternalJudgeSecurityConfig.java | 用单独的服务令牌校验 Judge | 不改 |

目前关掉网页或清空 Pinia 后，浏览器不再主动发出旧令牌。服务端没有收到任何通知，因此已经复制出去的那串 JWT 仍能被另一台 Core 接受，直到过期。用第八节的脚本可以验证这件事，不必把令牌粘贴到第三方网站。

### 1.1 签名和注销分别回答什么问题？

形如 `header.payload.signature` 的 JWT，头部说明算法，载荷保存声明，最后一段在本项目中是用共享密钥计算的 HS256 消息认证码。Core 通过它判断内容是否被篡改、是否由持有该密钥的一方生成。Base64URL 编码不能保密，载荷里不放密码或服务密钥。

用户点击退出后，旧令牌的内容没有改变，原来的签名自然也没有改变。现在需要额外回答“服务端此刻还接受这次登录吗”。如果每次请求都要立即得到最新答案，多个 Core 就需要一份共享状态。

| 方案 | 每次请求需要什么 | 主要取舍 |
| --- | --- | --- |
| 短期 JWT，等它过期 | 本地验证 | 撤销要等到期 |
| jti 黑名单 | 检查当前令牌有没有被撤销 | 单次退出直接，按账号全部退出还需要额外设计 |
| 每次登录都存一条有效会话 | 检查会话记录是否存在 | 适合列出设备、踢掉指定会话，活跃会话各占一条 |
| 本章的账号版本 + jti 黑名单 | 一次 MGET 取两个值 | 同时练习单次与全部撤销，不保存所有在线设备列表 |

Spring 的 STATELESS 仍然表示不通过 HttpSession 保存用户认证。加入 Redis 后，认证过程依赖共享状态。它会多一次网络访问，也改变了 Redis 故障时的行为。这是主动撤销的成本。参考 [OWASP 对 JWT 提前失效的说明](https://cheatsheetseries.owasp.org/cheatsheets/REST_Security_Cheat_Sheet.html#jwt)。

## 二、设计两种不同的身份编号

假设用户 7 在同一秒登录两次。以前两份载荷的用户、角色和整秒时间可能相同。现在增加 jti 和 sv。下表用短名字代表真实代码里的随机 UUID。

| 声明 | 登录 A | 登录 B | 含义 |
| --- | --- | --- | --- |
| iss | poj-backend | poj-backend | 签发者 |
| sub | "7" | "7" | 用户 ID，沿用字符串 |
| role | USER | USER | 原有角色映射继续使用 |
| iat、exp | 签发时间和到期时间 | 各自的时间 | 每份令牌独立计算 |
| jti | A | B | 标准的 JWT 唯一编号，每次签发重新生成 |
| sv | V1 | V1 | 本项目自定义的登录版本，同一轮有效登录共享 |

jti 表示一份令牌，不代表一台物理设备。两台电脑如果复制使用同一份 A，退出 A 时两份副本都会失效。sv 表示这一批登录所属的版本。即使两台 Core 同时处理登录，也应拿到同一版本。详见 [RFC 7519 的 JWT ID 定义](https://www.rfc-editor.org/rfc/rfc7519.html#section-4.1.7)。

### 2.1 Redis 究竟存什么？

```text
登录 A、B 后
poj:auth:v1:{7}:version      → V1     TTL 约 32 分钟

退出 A 后
poj:auth:v1:{7}:version      → V1
poj:auth:v1:{7}:revoked:A    → 1      TTL 为 A 剩余寿命加 120 秒

从 B 退出全部登录后
版本 Key 消失，旧 V1 无法通过检查。A 的撤销记录继续自然过期。

再次登录 C 后
poj:auth:v1:{7}:version      → V2     新随机版本
```

Key 中 v1 是存储格式版本，与每次全部退出后变化的 V1、V2 不是同一个概念。花括号是实际 Key 的一部分，让相同用户的两个 Key 带相同 Redis Cluster 哈希标签。当前仍用单节点。Redis 不保存完整 Bearer Token，也不需要按前缀扫描用户的所有 Key。

一次受保护请求必须同时满足下面四个条件。

1. Spring Security 已验证签名、签发者与时间，获得可信的 Jwt。
2. 令牌有 sub、jti、sv、exp，并且当前时间严格早于 exp。
3. Redis 的账号版本存在，且等于 JWT 中的 sv。
4. 当前 jti 不在黑名单中。

这里的版本缺失必须拒绝。假设缺失时一律当作版本 1，用户刚执行过全部退出，旧的版本 1 就又能用了。只有密码验证成功的登录路径有权初始化新随机版本。

### 2.2 为什么是 30 分钟加 120 秒？

JWT 仍然只签发 1800 秒。版本 Key 在每次成功登录时刷新为 1920 秒，以覆盖最后签发的那份 JWT。普通请求不会续期。撤销记录只保存到该令牌过期再加 120 秒。如果在第 20 分钟退出，撤销记录大约再保留 12 分钟。

Spring Security 的默认时间校验允许一定时钟偏差，官方文档说明默认值是 60 秒。本章保留原校验，额外明确要求 now < exp，避免令牌在标注的到期点之后继续使用。多保留两分钟仅给 Redis 记录留余量，不会把访问期限延长到 32 分钟。多实例机器仍应保持时钟同步。参考 [Spring Security JWT 时间校验](https://docs.spring.io/spring-security/reference/servlet/oauth2/resource-server/jwt.html#oauth2resourceserver-jwt-validation-clockskew)。

### 2.3 先用命令行推演一次

PowerShell 执行 `docker exec -it poj-redis redis-cli`，以下内容在 redis-cli 逐行输入。只使用实验 Key。

```redis
SET poj:lab:18:{7}:version V1 EX 120
MGET poj:lab:18:{7}:version poj:lab:18:{7}:revoked:A
SET poj:lab:18:{7}:revoked:A 1 EX 120
MGET poj:lab:18:{7}:version poj:lab:18:{7}:revoked:A
MGET poj:lab:18:{7}:version poj:lab:18:{7}:revoked:B
DEL poj:lab:18:{7}:version
MGET poj:lab:18:{7}:version poj:lab:18:{7}:revoked:B
SET poj:lab:18:{7}:version V2 EX 120
MGET poj:lab:18:{7}:version poj:lab:18:{7}:revoked:B
DEL poj:lab:18:{7}:version poj:lab:18:{7}:revoked:A
QUIT
```

按顺序应该看到五组 MGET 结果。V1 和空值允许 A，V1 和 1 拒绝 A，V1 和空值允许 B，两个空值拒绝 B，V2 和空值仍拒绝携带 V1 的 B。[MGET](https://redis.io/docs/latest/commands/mget/) 在一条命令里按 Key 顺序取值，Java 对应 multiGet，避免先后两次 GET 中间插入一次注销。

## 三、新增负责 Redis 登录状态的服务

以下 Java 路径均相对于 `POJbackend/poj-core/src/main/java/com/persimmon/pojbackend/`。按顺序修改后统一编译。

新建 `service/JwtSessionService.java`。先看四个公开方法，再回头看两个脚本。

```java
package com.persimmon.pojbackend.service;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
public class JwtSessionService {
    public static final long TOKEN_TTL_SECONDS = 30 * 60;
    // 给同机实验留出时钟误差余量。它不会延长 JWT 的 exp。
    private static final long BUFFER_SECONDS = 120;

    // 同一账号并发登录时，两次调用都应得到同一个当前版本。
    private static final DefaultRedisScript<String> OPEN = new DefaultRedisScript<>("""
            local version = redis.call('GET', KEYS[1])
            if not version then
                version = ARGV[1]
            end
            redis.call('SET', KEYS[1], version, 'EX', ARGV[2])
            return version
            """, String.class);

    // 老请求晚到时，不能误删用户重新登录后获得的新版本。
    private static final DefaultRedisScript<Long> CLOSE_ALL = new DefaultRedisScript<>("""
            if redis.call('GET', KEYS[1]) == ARGV[1] then
                return redis.call('DEL', KEYS[1])
            end
            return 0
            """, Long.class);

    private final StringRedisTemplate redis;

    public JwtSessionService(StringRedisTemplate redis) {
        this.redis = redis;
    }

    private static String versionKey(String uid) {
        return "poj:auth:v1:{" + uid + "}:version";
    }

    private static String revokedKey(String uid, String jti) {
        return "poj:auth:v1:{" + uid + "}:revoked:" + jti;
    }

    private static ResponseStatusException unavailable() {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "登录状态服务暂不可用");
    }

    // 仅在用户名、密码验证通过后调用。
    public String open(long userId) {
        try {
            String version = redis.execute(OPEN, List.of(versionKey(Long.toString(userId))),
                    UUID.randomUUID().toString(), Long.toString(TOKEN_TTL_SECONDS + BUFFER_SECONDS));
            if (version == null || version.isBlank()) {
                throw unavailable();
            }
            return version;
        } catch (DataAccessException ex) {
            throw unavailable();
        }
    }

    // 只接收 Spring Security 已验证的 Jwt。Redis 故障交给过滤器返回 503。
    public boolean active(Jwt jwt) {
        String uid = jwt.getSubject();
        String jti = jwt.getId();
        Object version = jwt.getClaims().get("sv");
        Instant exp = jwt.getExpiresAt();
        if (uid == null || !uid.matches("[1-9][0-9]{0,18}")
                || jti == null || jti.isBlank()
                || !(version instanceof String sv) || sv.isBlank()
                || exp == null || !Instant.now().isBefore(exp)) {
            return false;
        }
        List<String> values = redis.opsForValue().multiGet(
                List.of(versionKey(uid), revokedKey(uid, jti)));
        if (values == null || values.size() != 2) {
            throw unavailable();
        }
        // 缺失版本时拒绝。绝不能在校验旧 JWT 时自动创建版本。
        return sv.equals(values.get(0)) && values.get(1) == null;
    }

    public void logout(Jwt jwt) {
        // 当前请求可能在通过认证后刚好到期，此时无需再写黑名单。
        Instant now = Instant.now();
        Instant exp = jwt.getExpiresAt();
        if (exp == null || !now.isBefore(exp)) {
            return;
        }
        Duration ttl = Duration.between(now, exp).plusSeconds(BUFFER_SECONDS);
        try {
            redis.opsForValue().set(revokedKey(jwt.getSubject(), jwt.getId()), "1", ttl);
        } catch (DataAccessException ex) {
            throw unavailable();
        }
    }

    public void logoutAll(Jwt jwt) {
        try {
            Long deleted = redis.execute(CLOSE_ALL, List.of(versionKey(jwt.getSubject())),
                    jwt.getClaimAsString("sv"));
            if (deleted == null) {
                throw unavailable();
            }
            // 0 表示该版本已经消失或被替换，旧版本本来就已失效。
        } catch (DataAccessException ex) {
            throw unavailable();
        }
    }
}
```

### 为什么这里用两段 Lua？

**登录时的 OPEN。** 假设两个 Core 都先查到没有版本，再分别 SET V1、SET V2。先登录的人刚拿到 V1 就被后一个人的 V2 挤下线。OPEN 用一段短脚本完成取值、首次生成、刷新 TTL 和返回。Java 在每次调用前生成候选 UUID，只有 Redis 里不存在版本时才采用它。正常的再次登录只刷新 TTL，不会踢掉其他设备。

**全部退出时的 CLOSE_ALL。** 试着模拟下面这组顺序。

```text
请求 A 通过过滤器，携带 V1，随后暂时停顿
请求 B 退出全部登录，删除 V1
用户重新登录 C，Redis 中已经是 V2
请求 A 恢复运行，尝试删除旧 V1
```

直接 DEL 会误伤 C。脚本先比较版本再删除，A 发现 Redis 已经是 V2 就返回 0。这和第 16 篇分布式锁的所有权检查是同一个思路。这里按 Redis 执行脚本的顺序决定并发登录属于哪一批。

**当前退出只用 SET。** 每份令牌的 jti 已经不同，互不覆盖。重复写 1 的效果相同。设置值和 TTL 放在一条命令内，避免进程中断留下永久记录。后面会看到，顺序发送两次同一令牌的退出请求，第二次通常已经到不了 Controller。

## 四、让登录签发新格式 JWT

打开 `service/AuthService.java`。新增一个 import，JwtSessionService 与它同包。

```java
import java.util.UUID;
```

从原有 `private static final long TOKEN_TTL_SECONDS` 开始，到原构造器结束为止，整体替换如下。保留后面的 register、login、me 和 validateUsername 方法。

```java
    private static final long TOKEN_TTL_SECONDS = JwtSessionService.TOKEN_TTL_SECONDS;

    private final UserMapper users;
    private final PasswordEncoder passwords;
    private final JwtEncoder jwtEncoder;
    private final String issuer;
    private final JwtSessionService sessions;

    public AuthService(UserMapper users, PasswordEncoder passwords, JwtEncoder jwtEncoder,
                       @Value("${app.jwt.issuer}") String issuer, JwtSessionService sessions) {
        this.users = users;
        this.passwords = passwords;
        this.jwtEncoder = jwtEncoder;
        this.issuer = issuer;
        this.sessions = sessions;
    }
```

进入 login，保留参数校验、查询用户和 passwords.matches。把 `Instant now = Instant.now();` 开始到原 JWT 声明的 `.build();` 结束这段替换为下面的代码。

```java
        Instant now = Instant.now();
        String version = sessions.open(user.getId());
        JwtClaimsSet claims = JwtClaimsSet.builder()
                .issuer(issuer)
                .subject(Long.toString(user.getId()))
                .id(UUID.randomUUID().toString())
                .issuedAt(now)
                .expiresAt(now.plusSeconds(TOKEN_TTL_SECONDS))
                .claim("sv", version)
                .claim("role", user.getRole())
                .build();
```

后面的 JwsHeader、jwtEncoder.encode 和 return new LoginVO 保持原样。`.id(...)` 会写入标准 jti，读取时使用 jwt.getId()。自定义 sv 使用 claim 写入。仍返回 accessToken 和 expiresIn，前端原有登录流程可以继续使用。

**确认 open 在密码验证成功之后。** 密码错误应直接返回 401，不能因为一次错误登录就创建或刷新登录状态。JWT 签名密钥仍由 JWT_SECRET 提供，随机生成的 sv 不是签名密钥。每次请求仍必须验签。

## 五、把 Redis 检查放在用户安全链上

只在 /api/auth/me 里判断黑名单会漏掉题库、提交、排行榜和管理员接口。要找到它们经过的公共位置。

```text
请求到达 Core
  ├─ /internal/judge/** → @Order(1) → 现有服务令牌校验
  └─ 其他路径 → @Order(2)
        BearerTokenAuthenticationFilter 提取令牌
        JwtDecoder 验签、校验 issuer 和时间
        JwtAuthenticationConverter 映射角色，把认证结果放入 SecurityContext
        JwtSessionFilter 检查当前登录状态
        授权规则检查 authenticated / hasRole
        Controller 执行业务
```

Spring 只选第一条匹配的 SecurityFilterChain。新过滤器只装在用户链里，不会把 Judge 服务令牌误当成用户 JWT。把它放在 Bearer 认证之后，业务代码不需要自行解码未验证的载荷。普通匿名请求没有 JwtAuthenticationToken，继续交给原来的授权规则。详见 [Spring Security 过滤器链和 addFilterAfter](https://docs.spring.io/spring-security/reference/servlet/architecture.html#adding-custom-filter)。

### 5.1 新建 config/JwtSessionFilter.java

```java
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
```

过滤器位于 MVC Controller 之前，不能指望 Controller 的异常处理器替它统一生成响应。令牌已经失效时，先清除当前请求的认证，再通过 BearerTokenAuthenticationEntryPoint 返回 401 和适当的 WWW-Authenticate 响应头。Redis 暂时不可用就直接返回 503。两条失败分支都要 return，不能再放行业务。catch 只包住 sessions.active，避免把下游 SQL 异常误报成登录状态服务故障。参考 [RFC 6750 的 invalid_token 响应](https://www.rfc-editor.org/rfc/rfc6750.html#section-3.1)。

### 5.2 修改 config/SecurityConfig.java

增加两个 import。

```java
import com.persimmon.pojbackend.service.JwtSessionService;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
```

只替换原来的 `@Bean @Order(2)` 安全链方法，其他 Bean 全部保留，尤其是 jwtDecoder 的 JwtValidators.createDefaultWithIssuer(issuer) 和原有角色转换器。

```java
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
```

不要给 JwtSessionFilter 额外加 @Component 或再声明一个 Servlet Filter Bean。这里已经手动指定执行位置，再交给容器自动注册会产生重复注册或顺序问题。

登录和注册继续允许匿名，退出接口需要认证。permitAll 决定授权阶段是否要求登录，客户端如果主动给登录请求携带失效的 Bearer，认证过滤器仍可能提前拒绝。你现有 signIn 的第一步没有传 token，保持原样。

## 六、提供两个退出接口

打开 `controller/AuthController.java`，增加 import。

```java
import com.persimmon.pojbackend.service.JwtSessionService;
```

把原有 authService 字段及构造器一起替换成下面整段。现有类级别的 @RequestMapping("/api/auth")、register、login、me 全部保留。

```java
    private final AuthService authService;
    private final JwtSessionService sessions;

    public AuthController(AuthService auth, JwtSessionService sessions) {
        this.authService = auth;
        this.sessions = sessions;
    }

    @PostMapping("/logout")
    public ResponseEntity<Void> logout(JwtAuthenticationToken authentication) {
        sessions.logout(authentication.getToken());
        return ResponseEntity.noContent().header("Cache-Control", "no-store").build();
    }

    @PostMapping("/logout-all")
    public ResponseEntity<Void> logoutAll(JwtAuthenticationToken authentication) {
        sessions.logoutAll(authentication.getToken());
        return ResponseEntity.noContent().header("Cache-Control", "no-store").build();
    }
```

| 接口 | 请求 | 结果 |
| --- | --- | --- |
| POST /api/auth/login | 原有账号和密码，无 Bearer | 200，accessToken 和 expiresIn |
| GET /api/auth/me | 当前 Bearer | 200，原有用户资料 |
| POST /api/auth/logout | 当前 Bearer，空请求体 | 204，撤销这一份 jti |
| POST /api/auth/logout-all | 当前 Bearer，空请求体 | 204，撤销这一版本的全部登录 |

不接受前端传入的目标用户 ID 或待撤销 jti。服务端从当前认证对象取出它们。成功返回 204 没有 JSON 正文。重复用已注销令牌访问，包括再次 POST 退出，正常结果为 401。若两个退出请求同时通过过滤器，两个都返回 204 也是合理的。最终旧令牌都不能继续通过检查。

### 6.1 先编译，再启动

先停止所有旧 Core。新版本不能与仍然只验签的旧 Core 混跑，否则同一个已撤销令牌可能在 8080 被拒绝，在 8081 又被放行。保持本地 MySQL、RabbitMQ、Redis、Eureka 运行，Judge 不参与下面的用户认证测试。

```powershell
Set-Location E:\Projects\POJ\POJbackend
docker exec poj-redis redis-cli PING
mvn -pl poj-core -DskipTests package
```

看到 PONG 和 BUILD SUCCESS 后，在两个独立的 PowerShell 窗口分别执行。模块目录是当前项目读取 .env 和上一级共享配置的工作目录。

```powershell
Set-Location E:\Projects\POJ\POJbackend\poj-core
java -jar .\target\poj-core-0.0.1-SNAPSHOT.jar --server.port=8080
```

```powershell
Set-Location E:\Projects\POJ\POJbackend\poj-core
java -jar .\target\poj-core-0.0.1-SNAPSHOT.jar --server.port=8081
```

## 七、可选但推荐，把原来的 Vue 退出按钮接上

如果只想先学后端，可以跳到第八节，所有实验均不依赖前端。完成本节需要修改两个前端文件。当前前端只在 Pinia 内存保存 JWT，刷新页面会丢失本地登录状态，本章继续保持这个行为。刷新和关闭标签页都不会自动撤销服务器上的令牌。

### 7.1 修改 POJfrontend/src/stores/auth.ts

原来只导入 requestJson 的那一行换成下面这行。

```ts
import { ApiError, request, requestJson } from "../api/http";
```

保留原有 signOut，它只负责清理内存。把 store 末尾的 `return { token, user, isAuthenticated, signIn, signOut };` 换成以下代码，保留 defineStore 最后的闭合括号。

```ts
// 主动退出才发网络请求。main.ts 中处理 401 的代码仍调用 signOut()。
async function logout(all = false): Promise<boolean> {
  const current = token.value;
  if (!current) return true;

  const controller = new AbortController();
  const timer = window.setTimeout(() => controller.abort(), 5000);
  try {
    await request(all ? "/api/auth/logout-all" : "/api/auth/logout", {
      method: "POST",
      token: current,
      signal: controller.signal,
    });
    return true;
  } catch (err) {
    // 401 只说明这份令牌已经不可用，不能确认其他设备是否已退出。
    return !all && err instanceof ApiError && err.status === 401;
  } finally {
    window.clearTimeout(timer);
    // 请求返回前如果状态已切换到另一个登录，不能清掉新令牌。
    if (token.value === current) signOut();
  }
}

return { token, user, isAuthenticated, signIn, signOut, logout };
```

原来的 api/http.ts 已经导出 request。它会给请求加 Bearer，非 2xx 时抛 ApiError。这里用 request 接收 204，若使用 requestJson，它还会对空正文执行 response.json()，导致后端退出成功，页面却显示失败。

### 7.2 修改 POJfrontend/src/App.vue

在 script setup 中新增 `import { ref } from 'vue'`。保留已有 auth 和 router 定义，用以下内容替换旧 logout 函数。

```ts
const leaving = ref(false)

async function logout(all: boolean) {
  if (leaving.value) return
  if (all && !window.confirm('确定退出该账号的全部登录吗？')) return
  leaving.value = true
  try {
    const confirmed = await auth.logout(all)
    if (!confirmed) {
      window.alert('本页已退出，但未能确认服务端撤销结果。其他设备或旧令牌可能仍可使用。')
    }
    if (!auth.token) await router.replace({ name: 'login' })
  } finally {
    leaving.value = false
  }
}
```

把原来唯一的退出按钮换成两个明确传入布尔值的按钮。

```vue
<button type="button" class="secondary" :disabled="leaving" @click="logout(false)">
  退出登录
</button>
<button type="button" class="secondary" :disabled="leaving" @click="logout(true)">
  退出全部登录
</button>
```

不要继续写 @click="logout"，那样 Vue 会把点击事件对象传给函数，事件对象在条件判断中为真。main.ts 的 unauthorizedHandler 仍调用同步 signOut，并继续检查 requestToken 是否等于当前令牌。否则一旦让 401 回调再调用 logout，就可能开始一轮新的 401 请求。

登录已被另一个设备撤销时，这个页面不会凭空收到通知。它在下一次带令牌请求收到 401 后清除状态并跳转。若服务故障导致 503，普通业务请求不会触发已有的 401 清理。只有用户主动点击退出时，即使请求失败也清理本地状态，并提示无法确认服务端结果。

前端验证可以在单独窗口执行，沿用原有 Gateway 和 Vite 代理。

```powershell
Set-Location E:\Projects\POJ\POJfrontend
npm run build
npm run dev
```

## 八、实战验证，故意保留旧令牌再请求另一个实例

### 8.1 准备测试客户端

使用一个专门的本地账号。在第三个 PowerShell 窗口连续执行，兼容 Windows PowerShell 5.1 和 7。用 HttpClient 读取状态码，不需要 -SkipHttpErrorCheck。不要把完整令牌、密码、Authorization 请求头贴进日志或截图。

```powershell
Add-Type -AssemblyName System.Net.Http
$handler = [System.Net.Http.HttpClientHandler]::new()
$handler.UseProxy = $false
$client = [System.Net.Http.HttpClient]::new($handler)
$client.Timeout = [TimeSpan]::FromSeconds(10)
$cred = Get-Credential -Message '输入 POJ 专用测试账号和密码'

function New-PojLogin {
    param([int]$Port = 8080)
    $body = @{ username = $cred.UserName; password = $cred.GetNetworkCredential().Password } | ConvertTo-Json -Compress
    $login = Invoke-RestMethod -Method Post -Uri "http://127.0.0.1:$Port/api/auth/login" -ContentType 'application/json; charset=utf-8' -Body ([Text.Encoding]::UTF8.GetBytes($body)) -ErrorAction Stop
    if (-not $login.accessToken) { throw '未获得访问令牌' }
    return $login.accessToken
}

function Invoke-PojAuthProbe {
    param(
        [string]$Token,
        [int]$Port = 8080,
        [ValidateSet('me','logout','logout-all')][string]$Action = 'me'
    )
    $method = if ($Action -eq 'me') { [Net.Http.HttpMethod]::Get } else { [Net.Http.HttpMethod]::Post }
    $uri = "http://127.0.0.1:$Port/api/auth/$Action"
    $req = [Net.Http.HttpRequestMessage]::new($method, $uri)
    $reply = $null
    try {
        if ($Token) {
            $req.Headers.Authorization = [Net.Http.Headers.AuthenticationHeaderValue]::new('Bearer', $Token)
        }
        $reply = $client.SendAsync($req).GetAwaiter().GetResult()
        [pscustomobject]@{ Port = $Port; Action = $Action; HTTP = [int]$reply.StatusCode }
    } finally {
        if ($null -ne $reply) { $reply.Dispose() }
        $req.Dispose()
    }
}
```

### 8.2 同一用户登录两次

```powershell
$tokenA = New-PojLogin -Port 8080
$tokenB = New-PojLogin -Port 8081
$tokenA -ne $tokenB
Invoke-PojAuthProbe -Port 8080
Invoke-PojAuthProbe -Token $tokenA -Port 8081
Invoke-PojAuthProbe -Token $tokenB -Port 8080
```

预期 True、401、200、200。两边互认说明签发者、签名密钥和 Redis 状态一致。想复现旧前端的行为，可以先把 A 赋值给另一个变量，清空原来的引用，再用复制出来的值请求，结果仍是 200。只改变本地变量不会向服务器发任何命令。

下面只在本机解析测试令牌的载荷，提取观察 Redis TTL 所需的字段。这个函数没有验签，绝不能把它的返回值用于服务端授权。不要把完整 token 发给在线解析网站。

```powershell
function Get-PojLabClaims {
    param([string]$Token)
    $part = $Token.Split('.')[1].Replace('-', '+').Replace('_', '/')
    $part = $part.PadRight($part.Length + ((4 - $part.Length % 4) % 4), '=')
    $json = [Text.Encoding]::UTF8.GetString([Convert]::FromBase64String($part))
    return ($json | ConvertFrom-Json)
}
$claimsA = Get-PojLabClaims $tokenA
$claimsB = Get-PojLabClaims $tokenB
[pscustomobject]@{
    SameUser = ($claimsA.sub -eq $claimsB.sub)
    SameVersion = ($claimsA.sv -eq $claimsB.sv)
    DifferentTokenId = ($claimsA.jti -ne $claimsB.jti)
    Lifetime = ([long]$claimsA.exp - [long]$claimsA.iat)
}
$versionKey = 'poj:auth:v1:{' + $claimsA.sub + '}:version'
$revokedA = 'poj:auth:v1:{' + $claimsA.sub + '}:revoked:' + $claimsA.jti
docker exec poj-redis redis-cli TTL $versionKey
docker exec poj-redis redis-cli TTL $revokedA
```

前三项应当都为 True，Lifetime 为 1800。版本 TTL 接近 1920，当前 A 没有被撤销，黑名单 TTL 是 -2。

### 8.3 在 8080 注销 A，去 8081 重放 A

```powershell
Invoke-PojAuthProbe -Token $tokenA -Port 8080 -Action logout
docker exec poj-redis redis-cli TTL $revokedA
Invoke-PojAuthProbe -Token $tokenA -Port 8081
Invoke-PojAuthProbe -Token $tokenA -Port 8080 -Action logout
Invoke-PojAuthProbe -Token $tokenB -Port 8080
```

预期依次是 **204、正数 TTL、401、401、200**。第二个 401 说明重复退出已经在认证阶段停止。B 正常说明没有误伤同一用户的其他登录。再观察一次版本 TTL，访问 /me 不会把它重置成 1920。

### 8.4 从 B 退出全部登录，再重新登录验证

先多登录一次 D，确保实验开始时至少有两份仍有效的令牌，避免只证明 B 本身失效。

```powershell
$tokenD = New-PojLogin -Port 8080
Invoke-PojAuthProbe -Token $tokenD -Port 8081
Invoke-PojAuthProbe -Token $tokenB -Port 8081 -Action logout-all
docker exec poj-redis redis-cli EXISTS $versionKey
Invoke-PojAuthProbe -Token $tokenB -Port 8080
Invoke-PojAuthProbe -Token $tokenD -Port 8081
$tokenC = New-PojLogin -Port 8080
$claimsC = Get-PojLabClaims $tokenC
$claimsC.sv -ne $claimsB.sv
Invoke-PojAuthProbe -Token $tokenC -Port 8081
Invoke-PojAuthProbe -Token $tokenD -Port 8080
```

预期 **200、204、0、401、401、True、200、401**。最后一次 D 仍然返回 401 是最关键的检查。它不在单独的黑名单中，但携带的 V1 已经与新 V2 不相等。若同时有其他客户端用该账号重新登录，EXISTS 可能已经是 1，这时应比较版本和旧令牌行为。

### 8.5 可选，在不停止共享 Redis 的情况下模拟故障

用一个额外的 8082 进程，只让它连接本机确认没有 Redis 服务的端口，例如 16379。关闭这个进程的 Eureka 注册，避免 Gateway 把其他业务请求转给故障实例。先检查端口，若返回 True，请换一个空闲端口。8080 和 8081 保持正常。

```powershell
Set-Location E:\Projects\POJ\POJbackend\poj-core
Test-NetConnection 127.0.0.1 -Port 16379 -InformationLevel Quiet
```

上面应返回 False，再执行。

```powershell
java -jar .\target\poj-core-0.0.1-SNAPSHOT.jar --server.port=8082 --spring.data.redis.port=16379 --eureka.client.register-with-eureka=false
```

等启动完毕，回到持有 tokenC 的测试窗口。

```powershell
Invoke-PojAuthProbe -Token $tokenC -Port 8082
Invoke-PojAuthProbe -Token $tokenC -Port 8080
```

预期 503、200。8082 能验证签名，却不知道它有没有被撤销，因此拒绝放行，同时不把服务故障误报为凭证无效。若测试账号的 C 已过期，先在 8080 重新登录。完成后用 Ctrl+C 关闭 8082。这个实验只验证用户认证，额外的 Core 仍共享现有 MySQL 和 RabbitMQ，请在空闲的本地环境运行。

### 8.6 清理测试登录

```powershell
Invoke-PojAuthProbe -Token $tokenC -Port 8080 -Action logout
$client.Dispose()
Remove-Variable tokenA, tokenB, tokenC, tokenD, claimsA, claimsB, claimsC, cred, client, handler -ErrorAction SilentlyContinue
```

只让授权记录自然过期，不要手动删除黑名单、执行 FLUSHALL 或把完整凭据打印出来。若还想测试前端，重新登录一次即可。

## 九、出现问题时按现象排查

| 现象 | 优先检查 |
| --- | --- |
| 登录成功但紧接着 /me 返回 401 | 确认两个实例都使用新包、相同的密钥和 issuer、相同 Redis 数据库，签发代码有 .id 和 sv |
| 退出后旧令牌在另一实例仍返回 200 | 检查是否仍运行第 17 篇旧实例，过滤器是否加在 @Order(2) 的用户链，两个实例是否共用 Redis |
| B 登录就让 A 失效 | 检查 OPEN 是否错误地每次覆盖版本，是否把 jti 当成了 sv |
| 退出成功，页面却报 JSON 解析失败 | 204 没有正文，使用 request 而非 requestJson |
| 401 后浏览器不断发送 logout | main.ts 的 401 回调只清理本地状态，不再调用网络退出 |
| 有效用户访问管理接口返回 403 | 身份有效但权限不足，确认 USER 与 ADMIN 的角色，不要把 403 当成令牌过期 |
| 直连 Core 返回 503，Gateway 一段时间内也拒绝请求 | 检查 Redis 连接，再看第 10 篇的熔断状态。故障实验优先直连 |
| Redis 停机后之前的题目详情回源实验无法执行 | 用户请求会先被认证过滤器拦截，无法到达 ProblemDetailCache。这是引入共享认证状态后新增的可用性代价 |

## 十、理解方案边界，以及下一步适合学什么

**已经通过检查的请求有可能完成。** 假设提交请求在 t1 通过 MGET，t2 用户在另一个设备退出，t3 那份提交事务仍可能成功。注销阻止之后的认证，不会取消已执行的 SQL、已领取的判题任务或已经送出的响应。若有极敏感操作，需要在相应业务边界再次确认授权。

**认证数据不能按普通缓存随意淘汰。** 版本 Key 消失会让一批用户提前退出。更值得留意的是，若只丢失某个撤销 Key 而版本还在，未过期的旧 JWT 可能重新有效。Redis 回滚到较旧的持久化副本也有相同风险。第 14 篇开启的 AOF 能减少损失，不能保证每次写都已经安全落盘。真实部署应考虑认证状态与普通缓存隔离、禁止随意淘汰、监控内存和写失败，严格撤销需求可以使用可靠的持久会话存储。参考 [Redis 持久化与 fsync 的取舍](https://redis.io/docs/latest/operate/oss_and_stack/management/persistence/)。

**修改角色或密码不会自动触发注销。** 当前项目尚无这些写入口。以后添加时，应该在账号变更成功后使旧版本失效，处理数据库已提交而 Redis 操作失败的补偿问题。管理员改权限时不能等待旧 JWT 自行更新 role。要求更高时可让账号安全版本存入数据库并和账号更新处于同一个事务，配合权威状态检查。

**Refresh Token 解决的是另一个问题。** 本章让有效期内的旧令牌提前失效。30 分钟到期仍需重新登录。若希望用户长时间保持登录，再单独设计短期 Access Token、长期 Refresh Token、每次刷新轮换、旧刷新令牌重用检测和注销整组凭证。单纯让 Redis 的版本 TTL 续期无法修改已签名的 exp。若以后使用浏览器自动发送的 Cookie 保存刷新凭证，需要同时设计 Secure、HttpOnly、SameSite 和 CSRF 防护，不能照搬当前 Bearer 链的 CSRF 配置。可继续阅读 [RFC 9700 的刷新令牌保护](https://www.rfc-editor.org/rfc/rfc9700.html#section-4.14) 和 [Spring Security CSRF 防护](https://docs.spring.io/spring-security/reference/servlet/exploits/csrf.html)。

合上教程后，用 A、B、C 三张令牌给自己讲一遍。为什么 A 退出不会影响 B？为什么 B 退出全部登录后，C 的重新登录无法让 B 复活？为什么 Redis 断连不该把每个人都当成未登录？如果能用 jti、sv、exp 和 MGET 的返回值解释这三个问题，就掌握了这一阶段的关键。
