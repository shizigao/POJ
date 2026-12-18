package com.persimmon.pojjudge.judge;

import com.persimmon.pojjudge.client.InternalJudgeClient;
import com.persimmon.pojjudge.config.JudgeQueueConfig;
import com.persimmon.pojjudge.dto.JudgeResultRequest;
import com.persimmon.pojjudge.dto.JudgeTask;
import com.rabbitmq.client.Channel;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;

@Component
public class JudgeWorker {
    private static final Logger log = LoggerFactory.getLogger(JudgeWorker.class);
    private static final int MAX_RETRIES = 3;
    private static final int MAX_REPORT_ATTEMPTS = 3;

    private enum Outcome { ACK, RETRY, DEAD }

    private final InternalJudgeClient core;
    private final DockerJavaJudge judge;
    private final ConfirmedJudgeSender sender;
    private final boolean fake;

    private final Semaphore slots;
    private final String workerId;
    private final AtomicInteger evaluating = new AtomicInteger();

    public JudgeWorker(InternalJudgeClient core, DockerJavaJudge judge,
                       ConfirmedJudgeSender sender,
                       @Value("${poj.judge.fake:false}") boolean fake,
                       @Value("${poj.judge.parallelism}") int parallelism,
                       @Value("${poj.judge.worker-id}") String workerId) {
        if (parallelism < 1) {
            throw new IllegalArgumentException("poj.judge.parallelism must be positive");
        }
        this.core = core;
        this.judge = judge;
        this.sender = sender;
        this.fake = fake;
        this.workerId = workerId;
        // 公平模式让已经等待的补领线程也能在有名额时继续执行。
        this.slots = new Semaphore(parallelism, true);
        log.info("Judge worker={} parallelism={} fake={}", workerId, parallelism, fake);
        if (fake) {
            log.warn("Fake judge enabled: claimed submissions will be reported as AC");
        }
    }


    @RabbitListener(queues = JudgeQueueConfig.QUEUE)
    public void onSubmission(Message message, Channel channel) throws IOException {
        long tag = message.getMessageProperties().getDeliveryTag();
        Outcome outcome;
        try {
            outcome = handleNotification(message);
        } catch (InterruptedException ex) {
            // 关闭期间若已领取，重投也只能依靠 Core 的状态判断能否再领。
            Thread.currentThread().interrupt();
            channel.basicNack(tag, false, true);
            return;
        } catch (RuntimeException ex) {
            log.warn("Unexpected notification failure ({})", ex.getClass().getSimpleName());
            outcome = Outcome.DEAD;
        }

        // ACK/Reject 放在业务异常捕获范围外，避免 ACK 失败后再次确认同一 tag。
        if (outcome == Outcome.ACK) {
            channel.basicAck(tag, false);
        } else {
            channel.basicReject(tag, false);
        }
    }

    private Outcome handleNotification(Message message) throws InterruptedException {
        long id;
        int retries;
        try {
            id = Long.parseLong(new String(message.getBody(), StandardCharsets.UTF_8).strip());
            Object header = message.getMessageProperties().getHeaders().get("poj-retry");
            // 第一阶段已经存在的通知没有这个头，按首次投递处理。
            retries = header == null ? 0 : Integer.parseInt(header.toString());
        } catch (NumberFormatException ex) {
            log.warn("Invalid judge notification format");
            return Outcome.DEAD;
        }
        if (id <= 0 || retries < 0 || retries > MAX_RETRIES) {
            log.warn("Invalid submission ID or retry count");
            return Outcome.DEAD;
        }

        log.info("Received submission {} retry={}", id, retries);
        Outcome result = processOne(id);
        if (result != Outcome.RETRY) {
            return result;
        }
        if (retries >= MAX_RETRIES) {
            log.warn("Claim retries exhausted for {}", id);
            return Outcome.DEAD;
        }

        try {
            // 等待副本的 Confirm，并检查 Return，然后才允许外层 ACK 原消息。
            sender.send(JudgeQueueConfig.RETRY, id, retries + 1);
            log.info("Scheduled retry {} for submission {}", retries + 1, id);
            return Outcome.ACK;
        } catch (RuntimeException ex) {
            log.warn("Retry publish unconfirmed for {} ({})", id, ex.getClass().getSimpleName());
            return Outcome.DEAD;
        }
    }

    @Scheduled(initialDelay = 30000, fixedDelay = 30000)
    public void recoverPending() throws InterruptedException {
        // 补领来自数据库，没有 RabbitMQ 的 delivery tag。失败时留给下一轮恢复。
        Outcome result = processOne(null);
        if (result != Outcome.ACK) {
            log.warn("Recovery attempt finished with {}", result);
        }
    }

    private Outcome processOne(Long requestedId) throws InterruptedException {
        // 在领取之前排队。没有名额时，数据库中的提交仍可以保持 PENDING。
        slots.acquire();
        try {
            return claimAndJudge(requestedId);
        } finally {
            // 204、HTTP 错误、正常完成和中断都经此归还许可。
            slots.release();
        }
    }

    private Outcome claimAndJudge(Long requestedId) throws InterruptedException {
        JudgeTask task;
        try {
            if (!fake) {
                // Docker 运行中不可用时先走原有的领取前重试，避免先占住 RUNNING。
                judge.checkImage();
            }
            task = core.claim(requestedId);
        } catch (IOException | ResourceAccessException | IllegalStateException ex) {
            log.warn("Claim unavailable for {} ({})", requestedId, ex.getClass().getSimpleName());
            return Outcome.RETRY;
        } catch (RestClientResponseException ex) {
            log.warn("Claim failed for {} (HTTP {})", requestedId, ex.getStatusCode().value());
            return isTransient(ex) ? Outcome.RETRY : Outcome.DEAD;
        } catch (RestClientException ex) {
            log.warn("Invalid claim response for {}", requestedId);
            return Outcome.DEAD;
        }

        if (task == null) {
            if (requestedId != null) {
                log.info("Submission {} is no longer claimable", requestedId);
            }
            return Outcome.ACK;
        }

        String source = requestedId == null ? "recovery" : "rabbit";
        JudgeVerdict verdict = evaluateWithLog(task, source);
        JudgeResultRequest result = new JudgeResultRequest(task.claimToken(), verdict);
        return reportWithRetry(task.submissionId(), result) ? Outcome.ACK : Outcome.DEAD;
    }

    private JudgeVerdict evaluateWithLog(JudgeTask task, String source) throws InterruptedException {
        long started = System.nanoTime();
        int active = evaluating.incrementAndGet();
        try {
            log.info("START worker={} thread={} id={} via={} active={}",
                    workerId, Thread.currentThread().getName(), task.submissionId(), source, active);
            return evaluate(task);
        } finally {
            int remaining = evaluating.decrementAndGet();
            long elapsedMs = (System.nanoTime() - started) / 1_000_000;
            log.info("END worker={} id={} elapsedMs={} active={}",
                    workerId, task.submissionId(), elapsedMs, remaining);
        }
    }

    private boolean isTransient(RestClientResponseException ex) {
        int code = ex.getStatusCode().value();
        return code == 408 || code == 429 || ex.getStatusCode().is5xxServerError();
    }

    private JudgeVerdict evaluate(JudgeTask task) throws InterruptedException {
        if (fake) {
            return JudgeVerdict.AC;
        }
        try {
            return judge.evaluate(task);
        } catch (IOException | RuntimeException ex) {
            log.warn("Judging {} failed ({})", task.submissionId(), ex.getClass().getSimpleName());
            return JudgeVerdict.SYSTEM_ERROR;
        }
    }

    private boolean reportWithRetry(String id, JudgeResultRequest result)
            throws InterruptedException {
        for (int attempt = 1; attempt <= MAX_REPORT_ATTEMPTS; attempt++) {
            try {
                core.report(id, result);
                log.info("Reported submission {} as {}", id, result.status());
                return true;
            } catch (IllegalStateException | ResourceAccessException ex) {
                log.warn("Report attempt {} unavailable for {}", attempt, id);
            } catch (RestClientResponseException ex) {
                log.warn("Report attempt {} for {} (HTTP {})",
                        attempt, id, ex.getStatusCode().value());
                if (!isTransient(ex)) {
                    return false;
                }
            } catch (RestClientException ex) {
                log.warn("Invalid report response for {}", id);
                return false;
            }
            if (attempt < MAX_REPORT_ATTEMPTS) {
                Thread.sleep(1000L * attempt);
            }
        }
        log.warn("Result still unconfirmed for submission {}", id);
        return false;
    }
}
