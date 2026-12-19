package com.persimmon.pojbackend.service;

import java.util.concurrent.TimeUnit;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

@Configuration(proxyBeanMethods = false)
@Profile("lock-lab")
public class LockLab {
    @Bean
    ApplicationRunner observeLease(RedissonClient client) {
        return args -> {
            // 使用不同的实验 Key，不影响题目详情请求。
            observe(client.getLock("poj:lab:lease:fixed"), false);
            observe(client.getLock("poj:lab:lease:auto"), true);
        };
    }

    private void observe(RLock lock, boolean auto) throws InterruptedException {
        boolean acquired = auto
                ? lock.tryLock(1, TimeUnit.SECONDS)
                : lock.tryLock(1, 4, TimeUnit.SECONDS);
        if (!acquired) {
            throw new IllegalStateException("实验锁被占用，请只启动一个 lock-lab");
        }
        try {
            // 自动续期组持有 36 秒，超过配置的 30 秒。
            int rounds = auto ? 12 : 2;
            for (int i = 0; i <= rounds; i++) {
                System.out.printf("%s t=%ds ttl=%dms owner=%s%n",
                        lock.getName(), i * 3, lock.remainTimeToLive(),
                        lock.isHeldByCurrentThread());
                if (i < rounds) {
                    Thread.sleep(3000);
                }
            }
        } finally {
            try {
                lock.unlock();
            } catch (IllegalMonitorStateException ex) {
                System.out.println(lock.getName() + " 已失去所有权，不能再解锁");
            }
        }
    }
}
