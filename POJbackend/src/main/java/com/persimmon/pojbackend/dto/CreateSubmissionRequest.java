package com.persimmon.pojbackend.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

public record CreateSubmissionRequest(
        @NotBlank @Pattern(regexp = "JAVA", message = "目前只支持 JAVA") String language,
        @NotBlank @Size(max = 20000) String sourceCode) {}
