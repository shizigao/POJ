package com.persimmon.pojbackend.vo;

import java.time.LocalDateTime;

public record AdminProblemSummaryVO(String id, String title, String status, LocalDateTime updatedAt) {}
