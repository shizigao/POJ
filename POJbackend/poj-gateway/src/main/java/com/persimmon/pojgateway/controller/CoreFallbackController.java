package com.persimmon.pojgateway.controller;

import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import java.util.Map;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;

@RestController
public class CoreFallbackController {

    // 内部转发保留原始 HTTP 方法，GET、POST、PUT 都要能进入这里。
    @RequestMapping("/fallback/core")
    public ResponseEntity<Map<String, String>> fallback(ServerWebExchange exchange) {
        Throwable failure = exchange.getAttribute(
                ServerWebExchangeUtils.CIRCUITBREAKER_EXECUTION_EXCEPTION_ATTR);

        // 已被拒绝的请求和真正尝试过的失败调用，便于在实验中区分。
        String reason = failure instanceof CallNotPermittedException
                ? "NOT_PERMITTED" : "CALL_FAILED";

        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .contentType(MediaType.APPLICATION_JSON)
                .cacheControl(CacheControl.noStore())
                .header("X-POJ-Fallback", reason)
                .body(Map.of(
                        "code", "CORE_UNAVAILABLE",
                        "message", "服务暂时不可用。如刚刚提交了代码，请稍后查看我的提交。"));
    }
}
