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

@RestController
@RequestMapping("/internal/judge/tasks")
public class InternalJudgeTaskController {

    private final InternalJudgeTaskService tasks;

    public InternalJudgeTaskController(InternalJudgeTaskService tasks) {
        this.tasks = tasks;
    }

    @PostMapping("/claim")
    public ResponseEntity<JudgeTaskVO> claim() {
        // 先单独完成过期收尾，再进入新任务的领取事务。
        tasks.recoverExpired();
        JudgeTaskVO task = tasks.claim();
        if (task == null) {
            return ResponseEntity.noContent().build();
        }

        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(task);
    }

    @PutMapping("/{id}/result")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void report(@PathVariable("id") @Positive long id,
                       @Valid @RequestBody JudgeResultRequest request) {
        tasks.report(id, request);
    }
}
