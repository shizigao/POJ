package com.persimmon.pojbackend.service;

import com.persimmon.pojbackend.config.JudgeQueueConfig;
import com.persimmon.pojbackend.mapper.JudgeOutboxMapper;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class JudgeNotificationPublisher {
    private static final Logger log = LoggerFactory.getLogger(JudgeNotificationPublisher.class);
    private final JudgeOutboxMapper outbox;
    private final ConfirmedJudgeSender sender;
    private final String targetQueue;

    public JudgeNotificationPublisher(JudgeOutboxMapper outbox, ConfirmedJudgeSender sender,
                                      @Value("${poj.outbox.target-queue:" + JudgeQueueConfig.QUEUE + "}") String targetQueue) {
        this.outbox = outbox;
        this.sender = sender;
        this.targetQueue = targetQueue;
    }

    // 一轮最多处理 10 条。不要在这个方法上加覆盖网络等待的大事务。
    @Scheduled(fixedDelay = 1000)
    public void publishDue() {
        for (int i = 0; i < 10; i++) {
            Long id = outbox.nextDueId();
            if (id == null) {
                return;
            }

            String token = UUID.randomUUID().toString();
            if (outbox.acquire(id, token) != 1) {
                continue;
            }

            try {
                sender.send(targetQueue, id, 0);
            } catch (InterruptedException ex) {
                // 保留 SENDING，租约到期后由任一 Core 接管。
                Thread.currentThread().interrupt();
                return;
            } catch (RuntimeException ex) {
                String reason = ex instanceof IllegalStateException && ex.getMessage() != null
                        ? ex.getMessage() : ex.getClass().getSimpleName();
                reason = reason.substring(0, Math.min(reason.length(), 120));
                int changed = outbox.retryLater(id, token, reason);
                log.warn("Outbox {} failed: {}, retry rows={}", id, reason, changed);
                return;
            }

            // 若确认后数据库更新失败，保留租约超时恢复机制。
            if (outbox.markSent(id, token) == 1) {
                log.info("Outbox {} confirmed and routed", id);
            } else {
                log.warn("Outbox {} lease changed before completion", id);
            }
        }
    }
}
