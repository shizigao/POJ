package com.persimmon.pojbackend.service;

import com.persimmon.pojbackend.vo.ProblemVO;
import java.time.Duration;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

@Component
public class ProblemDetailCache {
    private static final Logger log = LoggerFactory.getLogger(ProblemDetailCache.class);
    private static final String ABSENT = "!MISS";
    private static final String PUBLISHED = "!PUBLISHED";

    private final Semaphore permits = new Semaphore(4);
    private final StringRedisTemplate redis;
    private final JsonMapper json;
    private final ProblemRebuildLock rebuildLock;

    public ProblemDetailCache(StringRedisTemplate redis, JsonMapper json,
                              ProblemRebuildLock rebuildLock) {
        this.redis = redis;
        this.json = json;
        this.rebuildLock = rebuildLock;
    }


    private static String key(long id) {
        return "poj:problem:detail:v2:" + id;
    }

    private static ResponseStatusException notFound() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "题目不存在");
    }

    private static ResponseStatusException busy() {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "题目查询繁忙，请稍后重试");
    }

    public ProblemVO getOrLoad(long id, Supplier<ProblemVO> loader) {
        if (id <= 0) {
            throw notFound();
        }
        ProblemVO hit;
        try {
            hit = read(id);
        } catch (DataAccessException ex) {
            // Redis 已不可用，沿用第二阶段受 Semaphore 保护的回源。
            warn("GET", id, ex);
            return load(id, loader);
        }
        if (hit != null) {
            return hit;
        }

        Runnable release;
        try {
            release = rebuildLock.tryAcquire(id);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw busy();
        }

        if (release == null) {
            // 可能刚过等待期限，别人已经写好。再看一次，仍然没有就拒绝。
            try {
                hit = read(id);
            } catch (DataAccessException ex) {
                warn("LAST_GET", id, ex);
                throw busy();
            }
            if (hit != null) {
                return hit;
            }
            log.warn("LOCK_UNAVAILABLE problemId={}", id);
            throw busy();
        }

        try {
            log.debug("LOCKED problemId={}", id);
            try {
                hit = read(id); // 等待过程中，另一个实例可能已经重建完毕。
            } catch (DataAccessException ex) {
                warn("RECHECK", id, ex);
                return load(id, loader);
            }
            if (hit != null) {
                return hit;
            }
            return rebuild(id, loader);
        } finally {
            release.run(); // 404、503、数据库异常和正常返回都会经过这里。
        }
    }

    private ProblemVO read(long id) {
        String raw = redis.opsForValue().get(key(id));
        if (raw == null || PUBLISHED.equals(raw)) {
            return null;
        }
        if (ABSENT.equals(raw)) {
            log.debug("NEG_HIT problemId={}", id);
            throw notFound();
        }
        try {
            ProblemVO value = json.readValue(raw, ProblemVO.class);
            if (value != null && Long.toString(id).equals(value.id())
                    && value.title() != null && value.statement() != null
                    && value.examples() != null) {
                log.debug("HIT problemId={}", id);
                return value;
            }
            log.warn("Invalid cached detail problemId={}", id);
        } catch (JacksonException ex) {
            warn("DECODE", id, ex);
        }
        return null;
    }

    // 所有回源分支共用一个并发上限。命中缓存不占用许可。
    private ProblemVO load(long id, Supplier<ProblemVO> loader) {
        if (!permits.tryAcquire()) {
            log.warn("LIMIT problemId={}", id);
            throw busy();
        }
        try {
            log.debug("LOAD problemId={}", id);
            return loader.get();
        } finally {
            permits.release();
        }
    }

    private ProblemVO rebuild(long id, Supplier<ProblemVO> loader) {
        ProblemVO result;
        try {
            result = load(id, loader);
        } catch (ResponseStatusException ex) {
            if (ex.getStatusCode().value() == 404) {
                rememberMissing(id);
            }
            throw ex; // 第一次 404 仍然返回给前端，503 等异常原样传播。
        }

        try {
            int seconds = ThreadLocalRandom.current().nextInt(1500, 2101);
            redis.opsForValue().set(key(id), json.writeValueAsString(result),
                    Duration.ofSeconds(seconds));
            log.debug("SET problemId={} ttl={}", id, seconds);
        } catch (DataAccessException | JacksonException ex) {
            warn("SET", id, ex);
        }
        return result;
    }

    private void rememberMissing(long id) {
        try {
            int seconds = ThreadLocalRandom.current().nextInt(15, 31);
            // 条件检查和带过期时间的写入由 Redis 一起执行。
            Boolean saved = redis.opsForValue().setIfAbsent(
                    key(id), ABSENT, Duration.ofSeconds(seconds));
            log.debug("NEG_SET problemId={} saved={}", id, saved);
        } catch (DataAccessException ex) {
            warn("NEG_SET", id, ex);
        }
    }

    // 事务已经提交。覆盖任何旧的负缓存，阻止迟到的 NX 写入。
    public void markPublished(long id) {
        try {
            redis.opsForValue().set(key(id), PUBLISHED, Duration.ofSeconds(60));
            log.debug("MARK problemId={}", id);
        } catch (DataAccessException ex) {
            warn("MARK", id, ex);
        }
    }

    private static void warn(String operation, long id, RuntimeException ex) {
        log.warn("Problem cache {} failed problemId={} error={}",
                operation, id, ex.getClass().getSimpleName());
    }
}
