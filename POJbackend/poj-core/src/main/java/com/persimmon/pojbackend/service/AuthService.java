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
import java.util.UUID;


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

    private static final long TOKEN_TTL_SECONDS = JwtSessionService.TOKEN_TTL_SECONDS;

    private final UserMapper users;
    private final PasswordEncoder passwords;
    private final JwtEncoder jwtEncoder;
    private final String issuer;
    private final JwtSessionService sessions;

    public AuthService(UserMapper users, PasswordEncoder passwords, JwtEncoder jwtEncoder,
                       @Value("${app.jwt.issuer}") String issuer, JwtSessionService sessions) {
        this.users = users;
        this.passwords = passwords;
        this.jwtEncoder = jwtEncoder;
        this.issuer = issuer;
        this.sessions = sessions;
    }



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

        Instant now = Instant.now();
        String version = sessions.open(user.getId());
        JwtClaimsSet claims = JwtClaimsSet.builder()
                .issuer(issuer)
                .subject(Long.toString(user.getId()))
                .id(UUID.randomUUID().toString())
                .issuedAt(now)
                .expiresAt(now.plusSeconds(TOKEN_TTL_SECONDS))
                .claim("sv", version)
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