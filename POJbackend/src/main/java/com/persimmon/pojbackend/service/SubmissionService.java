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

@Service
public class SubmissionService {
    /** Worker 用这个初始状态筛选等待领取的提交。 */
    private static final String PENDING = "PENDING";

    private final SubmissionMapper submissions;
    private final ProblemService problems;

    public SubmissionService(SubmissionMapper submissions, ProblemService problems) {
        this.submissions = submissions;
        this.problems = problems;
    }

    /**
     * 保存已发布题目的源码提交，并将其加入待判题队列。
     * 例如用户 42 为已发布题目 7 提交 Java 源码，若数据库分配 ID 15，
     * 则返回 {@code {"id":"15","status":"PENDING"}}。
     *
     * @param userId 当前用户 ID
     * @param problemId 已发布题目的 ID
     * @param request 提交的语言和源代码
     * @return 新提交的 ID 和初始状态
     */
    public SubmissionCreatedVO create(long userId, long problemId, CreateSubmissionRequest request) {
        problems.requirePublished(problemId);

        Submission row = new Submission();
        row.setProblemId(problemId);
        row.setUserId(userId);
        row.setLanguage(request.language());
        row.setSourceCode(request.sourceCode());
        row.setStatus(PENDING);
        submissions.insert(row);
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
