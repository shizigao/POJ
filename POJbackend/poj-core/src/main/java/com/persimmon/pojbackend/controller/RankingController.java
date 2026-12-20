package com.persimmon.pojbackend.controller;

import com.persimmon.pojbackend.service.RankingService;
import com.persimmon.pojbackend.vo.RankingVO;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.http.HttpStatus;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
public class RankingController {
    private final RankingService rankings;

    public RankingController(RankingService rankings) {
        this.rankings = rankings;
    }

    @GetMapping("/api/rankings")
    public RankingVO get(
            @RequestParam(name = "limit", defaultValue = "10") @Min(1) @Max(100) int limit,
            JwtAuthenticationToken authentication) {
        long uid;
        try {
            uid = Long.parseLong(authentication.getToken().getSubject());
        } catch (NumberFormatException ex) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "令牌用户无效");
        }
        return rankings.get(uid, limit);
    }
}
