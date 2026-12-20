package com.persimmon.pojbackend.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.persimmon.pojbackend.dto.JudgeResultRequest;
import com.persimmon.pojbackend.entity.Problem;
import com.persimmon.pojbackend.entity.ProblemTestCase;
import com.persimmon.pojbackend.entity.Submission;
import com.persimmon.pojbackend.judge.JudgeVerdict;
import com.persimmon.pojbackend.mapper.ProblemMapper;
import com.persimmon.pojbackend.mapper.ProblemTestCaseMapper;
import com.persimmon.pojbackend.mapper.SubmissionMapper;
import com.persimmon.pojbackend.vo.JudgeTaskVO;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.context.ApplicationEventPublisher;


@Service
public class InternalJudgeTaskService {
    private static final Logger log = LoggerFactory.getLogger(InternalJudgeTaskService.class);

    private final SubmissionMapper submissions;
    private final ProblemMapper problems;
    private final ProblemTestCaseMapper testCases;
    private final ApplicationEventPublisher events;

    public InternalJudgeTaskService(
            SubmissionMapper submissions,
            ProblemMapper problems,
            ProblemTestCaseMapper testCases,
            ApplicationEventPublisher events) {
        this.submissions = submissions;
        this.problems = problems;
        this.testCases = testCases;
        this.events = events;
    }


    public void recoverExpired() {
        submissions.recoverExpired();
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public JudgeTaskVO claim(Long submissionId) {
        // 有 ID 时直接尝试条件更新，无 ID 时复用原有的行锁选取逻辑。
        Long id = submissionId != null ? submissionId : submissions.nextPendingIdForUpdate();
        if (id == null) {
            return null;
        }

        UUID claimToken = UUID.randomUUID();
        if (submissions.claimForWorker(id, claimToken.toString()) != 1) {
            return null;
        }
        events.publishEvent(new SubmissionChanged(id));


        Submission submission = submissions.selectById(id);
        Problem problem = problems.selectById(submission.getProblemId());
        List<ProblemTestCase> cases = testCases.selectList(Wrappers.<ProblemTestCase>lambdaQuery()
                .eq(ProblemTestCase::getProblemId, submission.getProblemId())
                .orderByAsc(ProblemTestCase::getCaseNo));

        if (problem == null || cases.isEmpty()) {
            // 损坏的题目数据在 Core 收尾，让下次领取继续处理后续记录。
            submissions.finishWorkerClaim(id, claimToken.toString(), JudgeVerdict.SYSTEM_ERROR.name());
            log.warn("Judge task {} is missing its problem or test cases", id);
            return null;
        }

        return new JudgeTaskVO(
                submission.getId().toString(),
                claimToken,
                problem.getId().toString(),
                submission.getLanguage(),
                submission.getSourceCode(),
                problem.getTimeLimitMs(),
                problem.getMemoryLimitMb(),
                cases.stream()
                        .map(item -> new JudgeTaskVO.TestCase(
                                item.getCaseNo(), item.getInputData(), item.getExpectedOutput()))
                        .toList());
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void report(long id, JudgeResultRequest request) {
        String claimToken = request.claimToken().toString();
        String status = request.status().name();

        if (submissions.finishWorkerClaim(id, claimToken, status) == 1) {
            events.publishEvent(new SubmissionChanged(id));
            return;
        }

        // 条件更新没有命中。只读小字段，判断是否为一次成功回报的重试。
        Submission existing = submissions.selectOne(Wrappers.<Submission>lambdaQuery()
                .select(Submission::getStatus, Submission::getJudgeClaimToken)
                .eq(Submission::getId, id));

        if (existing == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "提交不存在");
        }

        if (claimToken.equals(existing.getJudgeClaimToken()) && status.equals(existing.getStatus())) {
            return;
        }

        throw new ResponseStatusException(HttpStatus.CONFLICT, "领取凭证、任务状态或判题结果冲突");
    }
}
