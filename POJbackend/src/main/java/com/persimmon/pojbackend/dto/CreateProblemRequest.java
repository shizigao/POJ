package com.persimmon.pojbackend.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;

public record CreateProblemRequest(
        @NotBlank @Size(max = 120) String title,
        @NotBlank @Size(max = 12000) String statement,
        @NotBlank @Size(max = 12000) String inputDescription,
        @NotBlank @Size(max = 12000) String outputDescription,
        @NotNull @Min(100) @Max(10000) Integer timeLimitMs,
        @NotNull @Min(16) @Max(1024) Integer memoryLimitMb,
        @NotNull @Size(min = 2, max = 20) List<@NotNull @Valid TestCaseInput> testCases) {

    public record TestCaseInput(
            @NotNull Boolean sample,
            @NotNull @Size(max = 20000) String input,
            @NotNull @Size(max = 20000) String expectedOutput) {}
}
