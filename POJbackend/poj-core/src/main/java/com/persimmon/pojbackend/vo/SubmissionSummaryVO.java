package com.persimmon.pojbackend.vo;

import com.persimmon.pojbackend.entity.Submission;
import java.time.LocalDateTime;

public record SubmissionSummaryVO(
        String id, String problemId, String language, String status, LocalDateTime createdAt) {

    public static SubmissionSummaryVO from(Submission row) {
        return new SubmissionSummaryVO(row.getId().toString(), row.getProblemId().toString(),
                row.getLanguage(), row.getStatus(), row.getCreatedAt());
    }
}
