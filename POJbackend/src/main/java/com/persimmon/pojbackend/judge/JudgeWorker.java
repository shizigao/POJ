package com.persimmon.pojbackend.judge;

import com.persimmon.pojbackend.entity.Submission;
import com.persimmon.pojbackend.mapper.SubmissionMapper;
import java.io.IOException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 判题后台任务。启用 judge 配置时，它定时从数据库领取一份提交，判题后写回终态。
 * 数据库里的提交状态同时充当任务队列和前端查询判题进度的依据。
 */
@Component
@Profile("judge")
public class JudgeWorker {
    private static final Logger log = LoggerFactory.getLogger(JudgeWorker.class);
    /** 查询、领取和更新判题任务的数据库接口。 */
    private final SubmissionMapper submissions;
    /** 负责真实编译和执行的 Java 判题器。 */
    private final DockerJavaJudge judge;
    /** 固定返回 AC 的本地联调开关，开启时跳过 Docker 清理和真实判题。 */
    private final boolean fake;
    /** 当前 Worker 是否完成初始化。真实判题抛异常后会在下次轮询时重新初始化。 */
    private boolean ready;

    /**
     * 保存判题所需的组件和运行模式。
     * 例如传入提交 Mapper、Docker 判题器和 {@code fake = true}，
     * 构造出的 Worker 会把成功领取并读取到的提交直接判为 AC。
     *
     * @param submissions 操作提交表的 Mapper
     * @param judge Java 判题器
     * @param fake 是否启用固定 AC 的联调模式
     */
    public JudgeWorker(SubmissionMapper submissions, DockerJavaJudge judge,
                       @Value("${poj.judge.fake:false}") boolean fake) {
        this.submissions = submissions;
        this.judge = judge;
        this.fake = fake;
    }

    /**
     * 执行一轮轮询，先初始化和处理滞留任务，再尝试领取并评测一条提交。
     * Spring 在本轮结束后等待 1 秒再调用。方法无参数、无返回值，结果写回数据库。
     * 例如 ID 为 15 的 PENDING 提交被成功领取且真实判题返回 WA，表中状态依次变为 RUNNING、WA。
     */
    @Scheduled(fixedDelay = 1000)
    public void poll() {
        if (!ready) {
            try {
                if (!fake) {
                    judge.removeOrphanContainers();
                }
                ready = true;
            } catch (IOException ex) {
                log.warn("Could not initialize local judge: {}", ex.getMessage());
                return;
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return;
            }
        }

        // 先收尾长时间停在 RUNNING 的记录，再从 PENDING 队列中挑候选任务。
        submissions.recoverExpired();
        Long id = submissions.nextPendingId();
        // 读到候选 ID 后，还要靠带状态条件的更新确认本轮实际领到了任务。
        if (id == null || submissions.claim(id) != 1) {
            return;
        }

        JudgeVerdict verdict;
        try {
            Submission submission = submissions.selectById(id);
            if (submission == null) {
                throw new IllegalStateException("Claimed submission missing");
            }
            // judge.evaluate为核心评测方法
            verdict = fake ? JudgeVerdict.AC : judge.evaluate(submission);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            // 保留 RUNNING，后续由 recoverExpired 将超出恢复阈值的记录标为 SYSTEM_ERROR。
            return;
        } catch (IOException | RuntimeException ex) {
            ready = false;
            log.warn("Judging submission {} failed ({})", id, ex.getClass().getSimpleName());
            verdict = JudgeVerdict.SYSTEM_ERROR;
        }

        // 写回仅作用于仍为 RUNNING 的任务，避免覆盖已经被恢复逻辑标记的结果。
        if (submissions.finish(id, verdict.name()) != 1) {
            log.warn("Submission {} was no longer RUNNING when finishing", id);
        }
    }
}
