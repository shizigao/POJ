package com.persimmon.pojjudge.dto;

import java.util.List;
import java.util.UUID;

public record JudgeTask(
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