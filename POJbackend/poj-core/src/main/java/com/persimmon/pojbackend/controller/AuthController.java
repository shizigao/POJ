package com.persimmon.pojbackend.controller;

import com.persimmon.pojbackend.dto.AuthRequest;
import com.persimmon.pojbackend.service.AuthService;
import com.persimmon.pojbackend.vo.LoginVO;
import com.persimmon.pojbackend.vo.UserVO;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import com.persimmon.pojbackend.service.JwtSessionService;


/**
 * 处理 {@code /api/auth} 下的注册、登录和当前用户查询请求。
 * 负责接收 HTTP 请求、设置响应状态和响应头，并调用认证服务执行业务逻辑。
 */
@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private final AuthService authService;
    private final JwtSessionService sessions;

    public AuthController(AuthService auth, JwtSessionService sessions) {
        this.authService = auth;
        this.sessions = sessions;
    }

    @PostMapping("/logout")
    public ResponseEntity<Void> logout(JwtAuthenticationToken authentication) {
        sessions.logout(authentication.getToken());
        return ResponseEntity.noContent().header("Cache-Control", "no-store").build();
    }

    @PostMapping("/logout-all")
    public ResponseEntity<Void> logoutAll(JwtAuthenticationToken authentication) {
        sessions.logoutAll(authentication.getToken());
        return ResponseEntity.noContent().header("Cache-Control", "no-store").build();
    }


    @PostMapping("/register")
    @ResponseStatus(HttpStatus.CREATED)
    public UserVO register(@RequestBody AuthRequest request) {
        return authService.register(request);
    }


    @PostMapping("/login")
    public ResponseEntity<LoginVO> login(
            @RequestBody AuthRequest request) {
        return ResponseEntity.ok()
                // 防止浏览器或中间缓存存储含访问令牌的响应。
                .header("Cache-Control", "no-store")
                .body(authService.login(request));
    }


    @GetMapping("/me")
    public UserVO me(JwtAuthenticationToken authentication) {
        // 签发时将用户 ID 写入 JWT 的 sub 字段，查询时从已验证的令牌中取回该 ID。
        return authService.me(authentication.getToken().getSubject());
    }
}
