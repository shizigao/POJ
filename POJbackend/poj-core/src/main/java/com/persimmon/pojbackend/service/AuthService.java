package com.persimmon.pojbackend.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import java.nio.charset.StandardCharsets;
import java.time.Instant;

import com.persimmon.pojbackend.dto.AuthRequest;
import com.persimmon.pojbackend.entity.User;
import com.persimmon.pojbackend.mapper.UserMapper;
import com.persimmon.pojbackend.vo.LoginVO;
import com.persimmon.pojbackend.vo.UserVO;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import static com.persimmon.pojbackend.vo.UserVO.toUserVO;


/**
 * 用户认证服务类（Authentication Service）。
 *
 * 主要负责与用户身份认证相关的业务逻辑，包括：
 * 1. 用户注册：校验用户名和密码、对密码进行哈希处理、保存用户信息。
 * 2. 用户登录：验证用户身份并生成 JWT 访问令牌。
 * 3. 获取当前用户信息：根据令牌中的用户 ID 查询用户信息。
 * 4. 用户名格式校验及用户数据对象转换。
 *
 */
@Service
public class AuthService {

    // 设置JWT时限为30分钟
    private static final long TOKEN_TTL_SECONDS = 30 * 60;

    private final UserMapper users;
    private final PasswordEncoder passwords;
    private final JwtEncoder jwtEncoder;
    // JWT 的签发者标识，用于表明令牌由哪个应用或服务签发
    private final String issuer;

    public AuthService(
            UserMapper users,
            PasswordEncoder passwords,
            JwtEncoder jwtEncoder,
            @Value("${app.jwt.issuer}") String issuer) {
        this.users = users;
        this.passwords = passwords;
        this.jwtEncoder = jwtEncoder;
        this.issuer = issuer;
    }


    /**
     * 注册新用户。
     *
     * 对用户名和密码进行合法性校验，将密码转换为哈希值，
     * 为用户分配默认角色，并将用户信息保存到数据库中。
     *
     * @param request 注册请求对象，包含用户名和明文密码
     * @return 注册成功后的用户视图对象，不包含密码等敏感信息
     * @throws ResponseStatusException 用户名或密码不合法时返回 HTTP 400，
     *         用户名已存在时返回 HTTP 409
     *
     */
    public UserVO register(AuthRequest request) {
        String username = validateUsername(request.getUsername());
        String password = request.getPassword();

        if (password == null || password.isBlank() || password.length() < 4
                || password.getBytes(StandardCharsets.UTF_8).length > 72) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST, "密码至少 4 个字符且最多 72 个 UTF-8 字节");
        }

        User user = new User();
        user.setUsername(username);
        user.setPassword(passwords.encode(password));
        user.setRole("USER");

        try {
            users.insert(user);
        } catch (DuplicateKeyException ex) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "用户名已存在");
        }

        return toUserVO(user);
    }


    /**
     * 用户登录并获取 JWT 访问令牌。
     *
     * 根据用户名查询用户，通过密码编码器验证用户提交的密码，
     * 验证成功后生成具有指定有效期的 JWT 访问令牌。
     *
     * 客户端后续可以通过 HTTP 请求头携带该令牌进行身份认证：
     * Authorization: Bearer <accessToken>
     *
     * @param request 登录请求对象，包含用户名和明文密码
     * @return 登录响应对象，包含 JWT 访问令牌及其有效时长（秒）
     * @throws ResponseStatusException 用户名或密码格式不合法时返回 HTTP 400，
     *         用户不存在或密码错误时返回 HTTP 401
     *
     * 示例：
     * 输入：new Credentials("alice", "Alice123456")
     * 输出：LoginResponse[accessToken=eyJhbGciOiJIUzI1NiJ9...,
     *                    expiresIn=1800]
     * （假设用户名和密码正确，JWT 仅作简写展示）
     */
    public LoginVO login(AuthRequest request) {
        String username = validateUsername(request.getUsername());
        String password = request.getPassword();
        if (password == null || password.isEmpty()
                || password.getBytes(StandardCharsets.UTF_8).length > 72) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "密码格式不正确");
        }


        // 根据用户名查找用户
        User user = users.selectOne(Wrappers.<User>lambdaQuery()
                .eq(User::getUsername, username));
        if (user == null || !passwords.matches(password, user.getPassword())) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "用户名或密码错误");
        }

        // 获取当前时间，作为 JWT 的签发时间及过期时间的计算基准
        Instant now = Instant.now();
        /*
         * 构建 JWT 的声明集合（Claims），即 JWT 的 Payload（载荷）部分。
         *
         * JWT 通常由三部分组成：
         * Header（头部）. Payload（载荷）. Signature（签名）
         *
         * Claims 用于保存令牌签发者、用户身份、有效时间等信息。
         * JWT 的载荷通常仅进行 Base64URL 编码，而非加密，
         * 因此不应在其中存放明文密码等敏感信息。
         */
        JwtClaimsSet claims = JwtClaimsSet.builder()
                .issuer(issuer)
                // sub（Subject）：令牌主体，此处使用用户 ID 唯一标识用户
                .subject( String.valueOf(user.getId()))
                .issuedAt(now)
                .expiresAt(now.plusSeconds(TOKEN_TTL_SECONDS))
                .claim("role", user.getRole())
                .build();

        JwsHeader header = JwsHeader.with(MacAlgorithm.HS256).build();
        /*
         * 生成 JWT 访问令牌：
         */
        String token = jwtEncoder.encode(JwtEncoderParameters.from(header, claims))
                .getTokenValue();


        return new LoginVO(token, TOKEN_TTL_SECONDS);
    }

    public UserVO me(String subject) {
        long id;
        try {
            id = Long.parseLong(subject);
        } catch (NumberFormatException ex) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "令牌用户无效");
        }

        User user = users.selectById(id);
        if (user == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "用户已不存在");
        }

        return toUserVO(user);
    }

    private static String validateUsername(String value) {
        String username = value == null ? "" : value.strip();
        if (username.isEmpty() || username.codePointCount(0, username.length()) > 50) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "用户名长度须为 1 到 50 个字符");
        }
        return username;
    }


}