package com.dataark.server.auth;

import com.dataark.server.auth.dto.ChangePasswordRequest;
import com.dataark.server.auth.dto.CreateUserRequest;
import com.dataark.server.auth.dto.LoginRequest;
import com.dataark.server.auth.dto.LoginResponse;
import com.dataark.server.common.api.ApiException;
import com.dataark.server.common.api.ApiResponse;
import com.dataark.server.common.web.TraceIdFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * 登录鉴权 API（B12）。
 *
 * <p>接口语义：
 * <ul>
 *   <li>{@code POST /auth/login}：公开，返回一次性 token 与过期时间；</li>
 *   <li>{@code POST /auth/logout}：撤销当前 token（服务端删除，立即生效）；</li>
 *   <li>{@code GET /auth/me}：当前用户（前端用于判断登录态）；</li>
 *   <li>{@code POST /auth/password}：改自己的密码，成功后会踢掉全部会话；</li>
 *   <li>{@code GET /auth/users}、{@code POST /auth/users}：仅 ADMIN。</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/v1/auth")
public class AuthController {

    private final AuthService authService;

    public AuthController(AuthService authService) {
        this.authService = authService;
    }

    @PostMapping("/login")
    @ResponseStatus(HttpStatus.OK)
    public ApiResponse<LoginResponse> login(@Valid @RequestBody LoginRequest request) {
        AuthService.LoginResult result = authService.login(request.username(), request.password());
        return ApiResponse.ok(new LoginResponse(
                result.token(), result.expiresAt(), result.user()), traceId());
    }

    @PostMapping("/logout")
    public ApiResponse<Void> logout(HttpServletRequest request) {
        authService.logout(AuthFilter.bearerToken(request));
        return ApiResponse.ok(null, traceId());
    }

    @GetMapping("/me")
    public ApiResponse<AuthUser.UserView> me(@RequestAttribute(name = SessionStore.REQUEST_ATTRIBUTE) SessionStore.Session session) {
        return ApiResponse.ok(authService.me(session), traceId());
    }

    @PostMapping("/password")
    public ApiResponse<Void> changePassword(
            @RequestAttribute(name = SessionStore.REQUEST_ATTRIBUTE) SessionStore.Session session,
            @Valid @RequestBody ChangePasswordRequest request) {
        authService.changePassword(session, request.oldPassword(), request.newPassword());
        return ApiResponse.ok(null, traceId());
    }

    @GetMapping("/users")
    public ApiResponse<List<AuthUser.UserView>> users(
            @RequestAttribute(name = SessionStore.REQUEST_ATTRIBUTE) SessionStore.Session session) {
        requireAdmin(session);
        return ApiResponse.ok(authService.listUsers(), traceId());
    }

    @PostMapping("/users")
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<AuthUser.UserView> createUser(
            @RequestAttribute(name = SessionStore.REQUEST_ATTRIBUTE) SessionStore.Session session,
            @Valid @RequestBody CreateUserRequest request) {
        requireAdmin(session);
        Role role;
        try {
            role = Role.valueOf(request.role().trim().toUpperCase());
        } catch (RuntimeException e) {
            throw ApiException.badRequest("角色只支持 ADMIN / OPERATOR / VIEWER");
        }
        return ApiResponse.ok(
                authService.createUser(request.username(), request.displayName(), request.password(), role),
                traceId());
    }

    private static void requireAdmin(SessionStore.Session session) {
        if (!session.role().canManageUsers()) {
            throw ApiException.forbidden("只有 ADMIN 可以管理用户");
        }
    }

    private String traceId() {
        return TraceIdFilter.currentTraceId();
    }
}
