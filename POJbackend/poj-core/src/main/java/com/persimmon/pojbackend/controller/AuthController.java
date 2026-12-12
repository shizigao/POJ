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

/**
 * 处理 {@code /api/auth} 下的注册、登录和当前用户查询请求。
 * 负责接收 HTTP 请求、设置响应状态和响应头，并调用认证服务执行业务逻辑。
 */
@RestController
@RequestMapping("/api/auth")
public class AuthController {

    /** 负责创建账号、校验密码、签发 JWT 和查询用户资料的认证服务。 */
    private final AuthService authService;

    public AuthController(AuthService auth) {
        this.authService = auth;
    }

    /**
     * 注册新账号，并以 HTTP 201 返回用户资料。
     * 例如，提交 {@code {"username":"alice","password":"Alice123456"}}，
     * 若用户名可用且数据库分配了 ID 42，则返回
     * {@code {"id":"42","username":"alice","nickname":null,"role":"USER"}}。
     *
     * @param request 从 JSON 请求体读取的注册用户名和明文密码
     * @return 新用户的公开资料，包含 ID、用户名、昵称和角色
     */
    @PostMapping("/register")
    @ResponseStatus(HttpStatus.CREATED)
    public UserVO register(@RequestBody AuthRequest request) {
        return authService.register(request);
    }

    /**
     * 校验登录凭据，并在校验通过后以 HTTP 200 返回访问令牌。
     * 例如，已注册的 Alice 提交 {@code {"username":"alice","password":"Alice123456"}}，
     * 凭据正确时会收到 {@code {"accessToken":"<签发的 JWT>","expiresIn":1800}}，有效期以秒计。
     *
     * @param request 从 JSON 请求体读取的登录用户名和明文密码
     * @return 带有 {@code Cache-Control: no-store} 响应头的登录响应
     */
    @PostMapping("/login")
    public ResponseEntity<LoginVO> login(
            @RequestBody AuthRequest request) {
        return ResponseEntity.ok()
                // 防止浏览器或中间缓存存储含访问令牌的响应。
                .header("Cache-Control", "no-store")
                .body(authService.login(request));
    }

    /**
     * 根据已认证的用户身份查询当前用户资料。
     * 例如，请求携带有效令牌且其中的 {@code sub} 为 {@code "42"}，
     * 若该用户是 Alice，则返回 {@code {"id":"42","username":"alice","nickname":null,"role":"USER"}}。
     *
     * @param authentication Spring Security 验证 Bearer Token 后提供的认证对象
     * @return 当前用户的公开资料，包含 ID、用户名、昵称和角色
     */
    @GetMapping("/me")
    public UserVO me(JwtAuthenticationToken authentication) {
        // 签发时将用户 ID 写入 JWT 的 sub 字段，查询时从已验证的令牌中取回该 ID。
        return authService.me(authentication.getToken().getSubject());
    }
}
