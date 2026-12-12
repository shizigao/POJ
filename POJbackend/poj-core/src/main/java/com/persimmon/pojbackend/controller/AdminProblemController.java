package com.persimmon.pojbackend.controller;

import com.persimmon.pojbackend.dto.CreateProblemRequest;
import com.persimmon.pojbackend.service.ProblemService;
import com.persimmon.pojbackend.vo.AdminProblemSummaryVO;
import com.persimmon.pojbackend.vo.AdminProblemVO;
import com.persimmon.pojbackend.vo.PageVO;
import com.persimmon.pojbackend.vo.ProblemCreatedVO;
import jakarta.validation.Valid;
import java.net.URI;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/admin/problems")
public class AdminProblemController {
    private final ProblemService problems;

    public AdminProblemController(ProblemService problems) {
        this.problems = problems;
    }

    @PostMapping
    public ResponseEntity<ProblemCreatedVO> create(
            @Valid @RequestBody CreateProblemRequest request, JwtAuthenticationToken authentication) {
        long creatorId;
        try {
            creatorId = Long.parseLong(authentication.getToken().getSubject());
        } catch (NumberFormatException ex) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "令牌用户无效");
        }

        long id = problems.create(request, creatorId);
        return ResponseEntity.created(URI.create("/api/admin/problems/" + id))
                .body(new ProblemCreatedVO(Long.toString(id)));
    }

    @GetMapping("/{id}")
    public AdminProblemVO get(@PathVariable("id") long id) {
        return problems.getAdminDetail(id);
    }

    @PostMapping("/{id}/publish")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void publish(@PathVariable("id") long id) {
        problems.publish(id);
    }

    @GetMapping
    public PageVO<AdminProblemSummaryVO> list(
            @RequestParam(name = "page", defaultValue = "1") @Min(1) int page,
            @RequestParam(name = "size", defaultValue = "20") @Min(1) @Max(100) int size,
            @RequestParam(name = "status", required = false) String status) {
        return problems.listAdmin(page, size, status);
    }

    @PutMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void updateDraft(@PathVariable("id") long id,
                            @Valid @RequestBody CreateProblemRequest request) {
        problems.updateDraft(id, request);
    }

}
