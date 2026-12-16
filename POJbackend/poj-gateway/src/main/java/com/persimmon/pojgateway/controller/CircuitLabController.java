package com.persimmon.pojgateway.controller;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import java.util.Map;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Profile("cb-lab")
public class CircuitLabController {
    private final CircuitBreakerRegistry registry;

    public CircuitLabController(CircuitBreakerRegistry registry) {
        this.registry = registry;
    }

    @GetMapping("/lab/core-circuit")
    public Map<String, Object> state() {
        // find 只查现有实例，避免观察接口提前创建一个使用默认参数的熔断器。
        CircuitBreaker breaker = registry.find("coreApi").orElse(null);
        if (breaker == null) {
            return Map.of("state", "NOT_CREATED");
        }

        CircuitBreaker.Metrics metrics = breaker.getMetrics();
        return Map.of(
                "state", breaker.getState().name(),
                "buffered", metrics.getNumberOfBufferedCalls(),
                "failed", metrics.getNumberOfFailedCalls(),
                "failureRate", metrics.getFailureRate(),
                "rejected", metrics.getNumberOfNotPermittedCalls());
    }
}
