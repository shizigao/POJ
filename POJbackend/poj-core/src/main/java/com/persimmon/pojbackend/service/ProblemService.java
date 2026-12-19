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
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;


import static com.persimmon.pojbackend.vo.ProblemVO.toProblemVO;

@Service
public class ProblemService {
    private static final String DRAFT = "DRAFT";
    private static final String PUBLISHED = "PUBLISHED";

    private final ProblemMapper problems;
    private final ProblemTestCaseMapper testCases;

    private final ProblemDetailCache detailCache;

    public ProblemService(ProblemMapper problems, ProblemTestCaseMapper testCases, ProblemDetailCache detailCache) {
        this.problems = problems;
        this.testCases = testCases;
        this.detailCache = detailCache;
    }

    @Transactional
    public long create(CreateProblemRequest request, long creatorId) {
        validateTestCases(request);

        Problem problem = new Problem();
        applyDraftFields(problem, request);
        problem.setStatus(DRAFT);
        problem.setCreatedBy(creatorId);
        problems.insert(problem);

        insertTestCases(problem.getId(), request.testCases());
        return problem.getId();
    }


    @Transactional
    public void updateDraft(long id, CreateProblemRequest request) {
        validateTestCases(request);

        // 编辑和发布通过同一条 problem 记录串行化。
        String status = problems.selectStatusForUpdate(id);
        if (status == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "题目不存在");
        }
        if (!DRAFT.equals(status)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "只能编辑草稿");
        }

        Problem fields = new Problem();
        applyDraftFields(fields, request);
        problems.update(fields, Wrappers.<Problem>lambdaUpdate()
                .eq(Problem::getId, id)
                // 只改用例时，也显式更新题目的更新时间。
                .setSql("updated_at = CURRENT_TIMESTAMP"));

        testCases.delete(Wrappers.<ProblemTestCase>lambdaQuery()
                .eq(ProblemTestCase::getProblemId, id));
        insertTestCases(id, request.testCases());

    }

    private static void validateTestCases(CreateProblemRequest request) {
        boolean hasExample = request.testCases().stream().anyMatch(item -> item.sample());
        boolean hasHidden = request.testCases().stream().anyMatch(item -> !item.sample());
        if (!hasExample || !hasHidden) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "至少需要一个样例和一个隐藏用例");
        }
    }

    private static void applyDraftFields(Problem problem, CreateProblemRequest request) {
        problem.setTitle(request.title().strip());
        problem.setStatement(request.statement());
        problem.setInputDescription(request.inputDescription());
        problem.setOutputDescription(request.outputDescription());
        problem.setTimeLimitMs(request.timeLimitMs());
        problem.setMemoryLimitMb(request.memoryLimitMb());
    }

    private void insertTestCases(long problemId, List<CreateProblemRequest.TestCaseInput> inputs) {
        int caseNo = 1;
        for (CreateProblemRequest.TestCaseInput input : inputs) {
            ProblemTestCase item = new ProblemTestCase();
            item.setProblemId(problemId);
            item.setCaseNo(caseNo++);
            item.setIsSample(input.sample());
            item.setInputData(input.input());
            item.setExpectedOutput(input.expectedOutput());
            testCases.insert(item);
        }
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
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

    // 先尝试从Redis中找题目的详细信息，找不到自动从数据库中获取数据
    public ProblemVO getPublicDetail(long id) {
        return detailCache.getOrLoad(id, () -> loadPublicDetail(id));
    }

    // 直接从数据库中获取题目的详细数据
    private ProblemVO loadPublicDetail(long id) {
        Problem problem = requireProblem(problems.selectOne(Wrappers.<Problem>lambdaQuery()
                .eq(Problem::getId, id)
                .eq(Problem::getStatus, PUBLISHED)));

        List<ProblemTestCase> samples = testCases.selectList(Wrappers.<ProblemTestCase>lambdaQuery()
                .eq(ProblemTestCase::getProblemId, id)
                .eq(ProblemTestCase::getIsSample, true)
                .orderByAsc(ProblemTestCase::getCaseNo));
        return toProblemVO(problem, samples);
    }


    @Transactional
    public void publish(long id) {
        int changed = problems.update(null, Wrappers.<Problem>lambdaUpdate()
                .eq(Problem::getId, id)
                .eq(Problem::getStatus, DRAFT)
                .set(Problem::getStatus, PUBLISHED));

        if (changed == 0) {
            requireProblem(problems.selectById(id));
            return;
        }

        TransactionSynchronizationManager.registerSynchronization(
                new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        detailCache.markPublished(id);
                    }
                });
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
