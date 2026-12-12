package com.persimmon.pojbackend.vo;

import java.util.List;
import java.util.UUID;

public record JudgeTaskVO(
        String submissionId,
        UUID claimToken,
        String problemId,
        String language,
        String sourceCode,
        int timeLimitMs,
        int memoryLimitMb,
        List<TestCase> testCases) {

    public record TestCase(int caseNo, String input, String expectedOutput) {}
}
