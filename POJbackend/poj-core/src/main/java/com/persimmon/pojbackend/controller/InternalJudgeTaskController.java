package com.persimmon.pojbackend.controller;

import com.persimmon.pojbackend.dto.JudgeResultRequest;
import com.persimmon.pojbackend.service.InternalJudgeTaskService;
import com.persimmon.pojbackend.vo.JudgeTaskVO;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Positive;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.RequestParam;

@RestController
@RequestMapping("/internal/judge/tasks")
public class InternalJudgeTaskController {

    private final InternalJudgeTaskService tasks;

    public InternalJudgeTaskController(InternalJudgeTaskService tasks) {
        this.tasks = tasks;
    }

    @PostMapping("/claim")
    public ResponseEntity<JudgeTaskVO> claim(
            @RequestParam(name = "submissionId", required = false) @Positive Long submissionId) {
        // 每轮补领检查一次过期任务，避免每条 MQ 通知都执行全局过期检查。
        if (submissionId == null) {
            tasks.recoverExpired();
        }

        JudgeTaskVO task = tasks.claim(submissionId);
        if (task == null) {
            return ResponseEntity.noContent().build();
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(task);
    }


    @PutMapping("/{id}/result")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void report(@PathVariable("id") @Positive long id,
                       @Valid @RequestBody JudgeResultRequest request) {
        tasks.report(id, request);
    }
}
