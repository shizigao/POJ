package com.persimmon.pojbackend.service;

import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import com.persimmon.pojbackend.service.SubmissionRateLimiter;


@Component
public class SubmissionRateLimiter {
    private static final Logger log = LoggerFactory.getLogger(SubmissionRateLimiter.class);

    // 返回 0 表示放行，正数表示至少还要等待多少毫秒。
    private static final DefaultRedisScript<Long> CHECK = new DefaultRedisScript<>("""
            local key = KEYS[1]
            local t = redis.call('TIME')
            local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
            redis.call('ZREMRANGEBYSCORE', key, '-inf', now - 60000)

            local function waitFor(window, limit)
                local count = redis.call('ZCOUNT', key, '(' .. (now - window), '+inf')
                if count < limit then
                    return 0
                end
                -- 从最新一条向前数，找到第 limit 条记录的时间。
                local entry = redis.call('ZRANGE', key, limit - 1, limit - 1, 'REV', 'WITHSCORES')
                return tonumber(entry[2]) + window - now
            end

            local wait = math.max(waitFor(10000, 3), waitFor(60000, 15))
            if wait > 0 then
                return wait
            end
            redis.call('ZADD', key, now, ARGV[1])
            redis.call('PEXPIRE', key, 60000)
            return 0
            """, Long.class);

    private final StringRedisTemplate redis;

    public SubmissionRateLimiter(StringRedisTemplate redis) {
        this.redis = redis;
    }

    public long retryAfterSeconds(long userId) {
        String key = "poj:rate:submission:v1:" + userId;
        try {
            Long ms = redis.execute(CHECK, List.of(key), UUID.randomUUID().toString());
            if (ms != null) {
                return (ms + 999) / 1000;
            }
        } catch (DataAccessException ex) {
            log.warn("Submission limit unavailable userId={} error={}",
                    userId, ex.getClass().getSimpleName());
        }
        // 无法判断额度时保护判题资源，明确告知调用方服务暂时不可用。
        throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "暂时无法校验提交频率");
    }
}
