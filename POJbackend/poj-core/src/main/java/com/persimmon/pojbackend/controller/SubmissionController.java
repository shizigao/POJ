package com.persimmon.pojbackend.controller;

import com.persimmon.pojbackend.dto.CreateSubmissionRequest;
import com.persimmon.pojbackend.service.SubmissionRateLimiter;
import com.persimmon.pojbackend.service.SubmissionService;
import com.persimmon.pojbackend.vo.PageVO;
import com.persimmon.pojbackend.vo.SubmissionCreatedVO;
import com.persimmon.pojbackend.vo.SubmissionDetailVO;
import com.persimmon.pojbackend.vo.SubmissionSummaryVO;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Positive;
import java.net.URI;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
public class SubmissionController {
    private final SubmissionService submissions;
    private final SubmissionRateLimiter limiter;

    public SubmissionController(SubmissionService submissions, SubmissionRateLimiter limiter) {
        this.submissions = submissions;
        this.limiter = limiter;
    }

    @PostMapping("/api/problems/{id}/submissions")
    public ResponseEntity<SubmissionCreatedVO> create(
            @PathVariable("id") @Positive long problemId,
            @Valid @RequestBody CreateSubmissionRequest request,
            JwtAuthenticationToken authentication) {
        long uid = userId(authentication);
        long wait = limiter.retryAfterSeconds(uid);
        if (wait > 0) {
            // 空响应体保留原有成功返回类型，重试时间放在标准响应头中。
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .header("Retry-After", Long.toString(wait))
                    .build();
        }
        SubmissionCreatedVO result = submissions.create(uid, problemId, request);
        return ResponseEntity.created(URI.create("/api/submissions/" + result.id())).body(result);
    }

    @GetMapping("/api/submissions")
    public PageVO<SubmissionSummaryVO> listMine(
            @RequestParam(name = "page", defaultValue = "1") @Min(1) int page,
            @RequestParam(name = "size", defaultValue = "20") @Min(1) @Max(100) int size,
            JwtAuthenticationToken authentication) {
        return submissions.listMine(userId(authentication), page, size);
    }

    @GetMapping("/api/submissions/{id}")
    public SubmissionDetailVO getMine(
            @PathVariable("id") @Positive long id, JwtAuthenticationToken authentication) {
        return submissions.getMine(userId(authentication), id);
    }

    private static long userId(JwtAuthenticationToken authentication) {
        try {
            return Long.parseLong(authentication.getToken().getSubject());
        } catch (NumberFormatException ex) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "令牌用户无效");
        }
    }
}
