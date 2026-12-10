package com.dataark.server.auth;

import com.dataark.server.auth.dto.ChangePasswordRequest;
import com.dataark.server.auth.dto.CreateUserRequest;
import com.dataark.server.auth.dto.LoginRequest;
import com.dataark.server.auth.dto.LoginResponse;
import com.dataark.server.auth.dto.ResetPasswordRequest;
import com.dataark.server.auth.dto.SaveSsoSettingRequest;
import com.dataark.server.auth.dto.SsoExchangeRequest;
import com.dataark.server.auth.dto.SsoLoginResult;
import com.dataark.server.auth.dto.SsoSettingView;
import com.dataark.server.auth.dto.UpdateUserRequest;
import com.dataark.server.auth.sso.SsoLoginService;
import com.dataark.server.auth.sso.SsoSettingService;
import com.dataark.server.common.api.ApiException;
import com.dataark.server.common.api.ApiResponse;
import com.dataark.server.common.web.TraceIdFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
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
    private final SsoLoginService ssoLoginService;
    private final SsoSettingService ssoSettingService;

    public AuthController(AuthService authService, SsoLoginService ssoLoginService,
                          SsoSettingService ssoSettingService) {
        this.authService = authService;
        this.ssoLoginService = ssoLoginService;
        this.ssoSettingService = ssoSettingService;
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

    /**
     * 统一登录换票（公开接口，见 {@code AuthFilter.PUBLIC_PATHS}）。
     *
     * <p>为什么是 POST + JSON body 而不是 GET 查询参数：票据是一次性凭据，放进 URL 会被
     * 浏览器历史、代理日志、Referer 顺带记录；走请求体可以把暴露面压到最小。
     */
    @PostMapping("/sso/exchange")
    @ResponseStatus(HttpStatus.OK)
    public ApiResponse<SsoLoginResult> exchangeSso(@RequestBody(required = false) SsoExchangeRequest request) {
        String ticket = request == null ? null : request.ticket();
        return ApiResponse.ok(ssoLoginService.exchange(ticket), traceId());
    }

    /** 用户管理：改显示名/角色/启停/统一登录放行（仅 ADMIN）。 */
    @PatchMapping("/users/{id}")
    public ApiResponse<AuthUser.UserView> updateUser(
            @RequestAttribute(name = SessionStore.REQUEST_ATTRIBUTE) SessionStore.Session session,
            @PathVariable String id,
            @RequestBody UpdateUserRequest request) {
        requireAdmin(session);
        return ApiResponse.ok(authService.updateUser(id, request, session), traceId());
    }

    /** 统一登录设置：读取当前生效配置（仅 ADMIN）。密钥只回"是否已配置"，不回显。 */
    @GetMapping("/sso/setting")
    public ApiResponse<SsoSettingView> getSsoSetting(
            @RequestAttribute(name = SessionStore.REQUEST_ATTRIBUTE) SessionStore.Session session) {
        requireAdmin(session);
        return ApiResponse.ok(ssoSettingService.view(), traceId());
    }

    /** 统一登录设置：保存（仅 ADMIN）。保存即生效，不需要重启。 */
    @PutMapping("/sso/setting")
    public ApiResponse<SsoSettingView> saveSsoSetting(
            @RequestAttribute(name = SessionStore.REQUEST_ATTRIBUTE) SessionStore.Session session,
            @RequestBody SaveSsoSettingRequest request) {
        requireAdmin(session);
        return ApiResponse.ok(ssoSettingService.save(request, session.username()), traceId());
    }

    /** 管理员重置他人密码（仅 ADMIN），成功后该用户全部会话失效。 */
    @PostMapping("/users/{id}/password")
    public ApiResponse<Void> resetUserPassword(
            @RequestAttribute(name = SessionStore.REQUEST_ATTRIBUTE) SessionStore.Session session,
            @PathVariable String id,
            @RequestBody ResetPasswordRequest request) {
        requireAdmin(session);
        authService.resetPassword(id, request.newPassword(), session);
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
