package com.persimmon.pojbackend.dto;

import com.persimmon.pojbackend.judge.JudgeVerdict;
import jakarta.validation.constraints.NotNull;
import java.util.UUID;

public record JudgeResultRequest(
        @NotNull UUID claimToken,
        @NotNull JudgeVerdict status) {}
