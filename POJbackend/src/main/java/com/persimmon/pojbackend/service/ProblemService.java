package com.persimmon.pojbackend.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.persimmon.pojbackend.dto.CreateProblemRequest;
import com.persimmon.pojbackend.entity.Problem;
import com.persimmon.pojbackend.entity.ProblemTestCase;
import com.persimmon.pojbackend.mapper.ProblemMapper;
import com.persimmon.pojbackend.mapper.ProblemTestCaseMapper;
import com.persimmon.pojbackend.vo.AdminProblemVO;
import com.persimmon.pojbackend.vo.ProblemVO;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.persimmon.pojbackend.vo.AdminProblemSummaryVO;
import com.persimmon.pojbackend.vo.PageVO;
import com.persimmon.pojbackend.vo.ProblemSummaryVO;


import static com.persimmon.pojbackend.vo.ProblemVO.toProblemVO;

@Service
public class ProblemService {
    private static final String DRAFT = "DRAFT";
    private static final String PUBLISHED = "PUBLISHED";

    private final ProblemMapper problems;
    private final ProblemTestCaseMapper testCases;

    public ProblemService(ProblemMapper problems, ProblemTestCaseMapper testCases) {
        this.problems = problems;
        this.testCases = testCases;
    }

    @Transactional
    public long create(CreateProblemRequest request, long creatorId) {
        boolean hasExample = request.testCases().stream().anyMatch(item -> item.sample());
        boolean hasHidden = request.testCases().stream().anyMatch(item -> !item.sample());
        if (!hasExample || !hasHidden) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "至少需要一个样例和一个隐藏用例");
        }

        Problem problem = new Problem();
        problem.setTitle(request.title().strip());
        problem.setStatement(request.statement());
        problem.setInputDescription(request.inputDescription());
        problem.setOutputDescription(request.outputDescription());
        problem.setTimeLimitMs(request.timeLimitMs());
        problem.setMemoryLimitMb(request.memoryLimitMb());
        problem.setStatus(DRAFT);
        problem.setCreatedBy(creatorId);
        problems.insert(problem);

        int caseNo = 1;
        for (CreateProblemRequest.TestCaseInput input : request.testCases()) {
            ProblemTestCase item = new ProblemTestCase();
            item.setProblemId(problem.getId());
            item.setCaseNo(caseNo++);
            item.setIsSample(input.sample());
            item.setInputData(input.input());
            item.setExpectedOutput(input.expectedOutput());
            testCases.insert(item);
        }
        return problem.getId();
    }

    public AdminProblemVO getAdminDetail(long id) {
        Problem problem = requireProblem(problems.selectById(id));
        List<ProblemTestCase> items = testCases.selectList(Wrappers.<ProblemTestCase>lambdaQuery()
                .eq(ProblemTestCase::getProblemId, id)
                .orderByAsc(ProblemTestCase::getCaseNo));

        List<ProblemTestCase> samples = items.stream()
                .filter(ProblemTestCase::getIsSample)
                .toList();
        List<AdminProblemVO.TestCase> cases = items.stream()
                .map(item -> new AdminProblemVO.TestCase(item.getCaseNo(), item.getIsSample(),
                        item.getInputData(), item.getExpectedOutput()))
                .toList();
        return new AdminProblemVO(toProblemVO(problem, samples), problem.getStatus(),
                problem.getCreatedBy().toString(), problem.getCreatedAt(), problem.getUpdatedAt(), cases);
    }

    public ProblemVO getPublicDetail(long id) {
        Problem problem = requireProblem(problems.selectOne(Wrappers.<Problem>lambdaQuery()
                .eq(Problem::getId, id)
                .eq(Problem::getStatus, PUBLISHED)));

        List<ProblemTestCase> samples = testCases.selectList(Wrappers.<ProblemTestCase>lambdaQuery()
                .eq(ProblemTestCase::getProblemId, id)
                .eq(ProblemTestCase::getIsSample, true)
                .orderByAsc(ProblemTestCase::getCaseNo));
        return toProblemVO(problem, samples);
    }

    public void publish(long id) {
        int changed = problems.update(null, Wrappers.<Problem>lambdaUpdate()
                .eq(Problem::getId, id)
                .eq(Problem::getStatus, DRAFT)
                .set(Problem::getStatus, PUBLISHED));

        if (changed == 0) {
            requireProblem(problems.selectById(id));
        }
    }

    private static Problem requireProblem(Problem problem) {
        if (problem == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "题目不存在");
        }
        return problem;
    }


    public PageVO<ProblemSummaryVO> listPublic(int page, int size) {
        var result = problems.selectPage(new Page<Problem>(page, size), Wrappers.<Problem>lambdaQuery()
                .select(Problem::getId, Problem::getTitle)
                .eq(Problem::getStatus, PUBLISHED)
                .orderByDesc(Problem::getId));
        return PageVO.from(result, row -> new ProblemSummaryVO(row.getId().toString(), row.getTitle()));
    }

    public PageVO<AdminProblemSummaryVO> listAdmin(int page, int size, String status) {
        if (status != null && !DRAFT.equals(status) && !PUBLISHED.equals(status)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "status 须为 DRAFT 或 PUBLISHED");
        }

        var result = problems.selectPage(new Page<Problem>(page, size), Wrappers.<Problem>lambdaQuery()
                .select(Problem::getId, Problem::getTitle, Problem::getStatus, Problem::getUpdatedAt)
                .eq(status != null, Problem::getStatus, status)
                .orderByDesc(Problem::getId));
        return PageVO.from(result, row -> new AdminProblemSummaryVO(
                row.getId().toString(), row.getTitle(), row.getStatus(), row.getUpdatedAt()));
    }

    public void requirePublished(long id) {
        boolean published = problems.exists(Wrappers.<Problem>lambdaQuery()
                .eq(Problem::getId, id)
                .eq(Problem::getStatus, PUBLISHED));
        if (!published) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "题目不存在");
        }
    }
}
