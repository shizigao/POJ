package com.persimmon.pojbackend.controller;

import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Profile("cb-lab")
public class CircuitLabController {
    private static final Logger log = LoggerFactory.getLogger(CircuitLabController.class);

    @GetMapping("/api/lab/circuit/{mode}")
    public ResponseEntity<Map<String, String>> probe(@PathVariable("mode") String mode)
            throws InterruptedException {
        log.info("Core received circuit lab request: {}", mode);
        return switch (mode) {
            case "ok" -> ResponseEntity.ok(Map.of("result", "ok"));
            case "fail" -> ResponseEntity.status(500).body(Map.of("result", "failed"));
            case "slow" -> {
                // 本地实验专用。Core 是 Spring MVC，故意占用当前请求线程 5 秒。
                Thread.sleep(5000);
                yield ResponseEntity.ok(Map.of("result", "slow"));
            }
            default -> ResponseEntity.badRequest().body(Map.of("result", "unknown mode"));
        };
    }
}
