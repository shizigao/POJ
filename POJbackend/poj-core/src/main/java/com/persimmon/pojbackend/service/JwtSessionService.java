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
