package com.persimmon.pojbackend.vo;

import java.time.LocalDateTime;
import java.util.List;

public record AdminProblemVO(
        ProblemVO problem, String status, String createdBy,
        LocalDateTime createdAt, LocalDateTime updatedAt, List<TestCase> testCases) {

    public record TestCase(int caseNo, boolean sample, String input, String expectedOutput) {}
}
