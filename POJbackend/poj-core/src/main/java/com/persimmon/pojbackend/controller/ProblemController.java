package com.persimmon.pojbackend.controller;

import com.persimmon.pojbackend.service.ProblemService;
import com.persimmon.pojbackend.vo.PageVO;
import com.persimmon.pojbackend.vo.ProblemSummaryVO;
import com.persimmon.pojbackend.vo.ProblemVO;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/problems")
public class ProblemController {
    private final ProblemService problems;

    public ProblemController(ProblemService problems) {
        this.problems = problems;
    }

    @GetMapping("/{id}")
    public ProblemVO get(@PathVariable("id") long id) {
        return problems.getPublicDetail(id);
    }

    @GetMapping
    public PageVO<ProblemSummaryVO> list(
            @RequestParam(name = "page", defaultValue = "1") @Min(1) int page,
            @RequestParam(name = "size", defaultValue = "20") @Min(1) @Max(100) int size) {
        return problems.listPublic(page, size);
    }
}
