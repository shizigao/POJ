package com.persimmon.pojjudge.judge;

import com.persimmon.pojjudge.client.InternalJudgeClient;
import com.persimmon.pojjudge.dto.JudgeResultRequest;
import com.persimmon.pojjudge.dto.JudgeTask;
import java.io.IOException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

@Component
public class JudgeWorker {
    private static final Logger log = LoggerFactory.getLogger(JudgeWorker.class);
    private static final int MAX_REPORT_ATTEMPTS = 3;

    private final InternalJudgeClient core;
    private final DockerJavaJudge judge;
    private final boolean fake;
    private boolean ready;

    public JudgeWorker(InternalJudgeClient core, DockerJavaJudge judge,
                       @Value("${poj.judge.fake:false}") boolean fake) {
        this.core = core;
        this.judge = judge;
        this.fake = fake;
        if (fake) {
            log.warn("Fake judge enabled: claimed submissions will be reported as AC");
        }
    }

    @Scheduled(fixedDelay = 1000)
    public void poll() {
        try {
            if (!ready) {
                if (!fake) {
                    judge.removeOrphanContainers();
                }
                ready = true;
            }

            JudgeTask task;
            try {
                task = core.claim();
            } catch (IllegalStateException ex) {
                // 选实例失败时，结束本轮，让下一轮重新查询当前可用的实例。
                log.warn("Claim could not proceed: {}", ex.getMessage());
                return;
            }

            if (task == null) {
                return;
            }

            log.info("Claimed submission {}", task.submissionId());
            JudgeVerdict verdict = evaluate(task);
            // 每次重试都用这一个对象，领取凭证和结果保持一致。
            reportWithRetry(task.submissionId(), new JudgeResultRequest(task.claimToken(), verdict));
        } catch (InterruptedException ex) {
            // 让 Spring 的关闭中断继续生效，遗留的 RUNNING 由 Core 处理。
            Thread.currentThread().interrupt();
        } catch (IOException ex) {
            log.warn("Could not initialize local Docker runner ({})", ex.getClass().getSimpleName());
        } catch (RestClientResponseException ex) {
            log.warn("Claim failed (HTTP {})", ex.getStatusCode().value());
        } catch (RestClientException ex) {
            log.warn("Claim failed ({})", ex.getClass().getSimpleName());
        }
    }

    private JudgeVerdict evaluate(JudgeTask task) throws InterruptedException {
        if (fake) {
            return JudgeVerdict.AC;
        }
        try {
            return judge.evaluate(task);
        } catch (IOException | RuntimeException ex) {
            ready = false;
            log.warn("Judging submission {} failed ({})",
                    task.submissionId(), ex.getClass().getSimpleName());
            return JudgeVerdict.SYSTEM_ERROR;
        }
    }

    private void reportWithRetry(String submissionId, JudgeResultRequest result)
            throws InterruptedException {
        for (int attempt = 1; attempt <= MAX_REPORT_ATTEMPTS; attempt++) {
            try {
                core.report(submissionId, result);
                log.info("Reported submission {} as {}", submissionId, result.status());
                return;
            } catch (IllegalStateException ex) {
                // 这次可能还没选到可用实例，复用已有的次数限制和等待逻辑。
                log.warn("Report attempt {} for submission {} could not proceed: {}",
                        attempt, submissionId, ex.getMessage());
            } catch (ResourceAccessException ex) {
                log.warn("Report attempt {} for submission {} failed due to a network error",
                        attempt, submissionId);
            } catch (RestClientResponseException ex) {
                if (!ex.getStatusCode().is5xxServerError()) {
                    log.warn("Report rejected for submission {} (HTTP {})",
                            submissionId, ex.getStatusCode().value());
                    return;
                }
                log.warn("Report attempt {} for submission {} failed (HTTP {})",
                        attempt, submissionId, ex.getStatusCode().value());
            } catch (RestClientException ex) {
                log.warn("Unexpected report response for submission {} ({})",
                        submissionId, ex.getClass().getSimpleName());
                return;
            }

            if (attempt < MAX_REPORT_ATTEMPTS) {
                Thread.sleep(1000L * attempt);
            }
        }

        log.warn("Core did not acknowledge the report for submission {}", submissionId);
    }
}