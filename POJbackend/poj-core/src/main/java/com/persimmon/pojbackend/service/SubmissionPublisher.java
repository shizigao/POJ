package com.persimmon.pojbackend.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

@Component
public class SubmissionPublisher {
    public static final String CHANNEL = "poj:dev:submission:changed:v1";
    private static final Logger log = LoggerFactory.getLogger(SubmissionPublisher.class);
    private final StringRedisTemplate redis;

    public SubmissionPublisher(StringRedisTemplate redis) {
        this.redis = redis;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void publish(SubmissionChanged event) {
        try {
            Long receivers = redis.convertAndSend(CHANNEL, Long.toString(event.id()));
            log.info("SSE_PUBLISH id={} receivers={}", event.id(), receivers);
        } catch (RuntimeException ex) {
            // 判题结果已经提交。通知失败只影响实时性，等待补查。
            log.warn("SSE_PUBLISH_FAILED id={} error={}", event.id(), ex.getClass().getSimpleName());
        }
    }
}