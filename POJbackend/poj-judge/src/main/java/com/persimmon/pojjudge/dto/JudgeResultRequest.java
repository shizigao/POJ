package com.persimmon.pojjudge.dto;

import com.persimmon.pojjudge.judge.JudgeVerdict;
import java.util.UUID;

public record JudgeResultRequest(UUID claimToken, JudgeVerdict status) {}