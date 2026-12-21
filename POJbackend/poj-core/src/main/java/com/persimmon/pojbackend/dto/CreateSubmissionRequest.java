package com.persimmon.pojbackend.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

public record CreateSubmissionRequest(
        @NotBlank
        @Pattern(regexp = "JAVA|CPP|PYTHON", message = "仅支持 JAVA、CPP、PYTHON")
        String language,

        @NotBlank @Size(max = 20000)
        String sourceCode) {}
