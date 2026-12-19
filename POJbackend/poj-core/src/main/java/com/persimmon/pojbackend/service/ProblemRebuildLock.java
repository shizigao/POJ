package com.persimmon.pojbackend.service;

import java.util.concurrent.TimeUnit;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.redisson.client.RedisException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

@Component
public class ProblemRebuildLock {
    private static final Logger log = LoggerFactory.getLogger(ProblemRebuildLock.class);
    private final RedissonClient client;

    public ProblemRebuildLock(RedissonClient client) {
        this.client = client;
    }

    public Runnable tryAcquire(long id) throws InterruptedException {
        RLock lock = client.getLock("poj:lock:problem:redisson:" + id);
        try {
            // 两参数重载只指定等待时间。获得锁后由看门狗续期。
            if (!lock.tryLock(800, TimeUnit.MILLISECONDS)) {
                return null;
            }
            return () -> release(lock, id);
        } catch (RedisException ex) {
            log.warn("LOCK_ERROR problemId={} error={}", id, ex.getClass().getSimpleName());
            return null;
        }
    }

    private void release(RLock lock, long id) {
        try {
            lock.unlock();
        } catch (IllegalMonitorStateException ex) {
            // 可能已失去所有权。绝不能强行删除当前持有者的锁。
            log.warn("LOCK_LOST problemId={}", id);
        } catch (RedisException ex) {
            log.warn("UNLOCK_ERROR problemId={} error={}", id, ex.getClass().getSimpleName());
        }
    }
}
