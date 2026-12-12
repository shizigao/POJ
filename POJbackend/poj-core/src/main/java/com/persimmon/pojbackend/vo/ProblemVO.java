package com.persimmon.pojbackend.vo;

import com.persimmon.pojbackend.entity.Problem;
import com.persimmon.pojbackend.entity.ProblemTestCase;

import java.util.List;

public record ProblemVO(
        String id, String title, String statement, String inputDescription,
        String outputDescription, int timeLimitMs, int memoryLimitMb, List<Example> examples) {

    public record Example(String input, String output) {}


    public static ProblemVO toProblemVO(Problem problem, List<ProblemTestCase> samples) {
        List<ProblemVO.Example> examples = samples.stream()
                .map(item -> new ProblemVO.Example(item.getInputData(), item.getExpectedOutput()))
                .toList();
        return new ProblemVO(problem.getId().toString(), problem.getTitle(), problem.getStatement(),
                problem.getInputDescription(), problem.getOutputDescription(),
                problem.getTimeLimitMs(), problem.getMemoryLimitMb(), examples);
    }
}
