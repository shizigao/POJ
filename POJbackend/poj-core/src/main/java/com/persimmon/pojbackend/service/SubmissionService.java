package com.persimmon.pojbackend.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.persimmon.pojbackend.dto.CreateSubmissionRequest;
import com.persimmon.pojbackend.entity.Submission;
import com.persimmon.pojbackend.mapper.SubmissionMapper;
import com.persimmon.pojbackend.vo.PageVO;
import com.persimmon.pojbackend.vo.SubmissionCreatedVO;
import com.persimmon.pojbackend.vo.SubmissionDetailVO;
import com.persimmon.pojbackend.vo.SubmissionSummaryVO;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import com.persimmon.pojbackend.mapper.JudgeOutboxMapper;
import org.springframework.transaction.annotation.Transactional;


@Service
public class SubmissionService {
    /** Worker 用这个初始状态筛选等待领取的提交。 */
    private static final String PENDING = "PENDING";

    private final SubmissionMapper submissions;
    private final ProblemService problems;
    private final JudgeOutboxMapper outbox;

    public SubmissionService(SubmissionMapper submissions, ProblemService problems,
                             JudgeOutboxMapper outbox) {
        this.submissions = submissions;
        this.problems = problems;
        this.outbox = outbox;
    }

    @Transactional
    public SubmissionCreatedVO create(long userId, long problemId, CreateSubmissionRequest request) {
        problems.requirePublished(problemId);

        Submission row = new Submission();
        row.setProblemId(problemId);
        row.setUserId(userId);
        row.setLanguage(request.language());
        row.setSourceCode(request.sourceCode());
        row.setStatus(PENDING);
        submissions.insert(row);

        // 使用同一数据源和同一个 Spring 事务，第二次 INSERT 失败也必须回滚提交。
        if (outbox.enqueue(row.getId()) != 1) {
            throw new IllegalStateException("Could not enqueue judge notification");
        }
        return new SubmissionCreatedVO(row.getId().toString(), row.getStatus());
    }

    public PageVO<SubmissionSummaryVO> listMine(long userId, int page, int size) {
        var result = submissions.selectPage(new Page<Submission>(page, size),
                Wrappers.<Submission>lambdaQuery()
                        .select(Submission::getId, Submission::getProblemId, Submission::getLanguage,
                                Submission::getStatus, Submission::getCreatedAt)
                        .eq(Submission::getUserId, userId)
                        .orderByDesc(Submission::getId));
        return PageVO.from(result, SubmissionSummaryVO::from);
    }

    // 只取状态。提交 ID 和当前用户 ID 必须同时匹配。
    public String statusOfMine(long userId, long submissionId) {
        Submission row = submissions.selectOne(Wrappers.<Submission>lambdaQuery()
                .select(Submission::getStatus)
                .eq(Submission::getId, submissionId)
                .eq(Submission::getUserId, userId));
        if (row == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "提交记录不存在");
        }
        return row.getStatus();
    }

    public SubmissionDetailVO getMine(long userId, long submissionId) {
        Submission row = submissions.selectOne(Wrappers.<Submission>lambdaQuery()
                .eq(Submission::getId, submissionId)
                .eq(Submission::getUserId, userId));
        if (row == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "提交记录不存在");
        }
        return new SubmissionDetailVO(SubmissionSummaryVO.from(row), row.getSourceCode());
    }
}
