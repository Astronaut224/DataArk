package com.dataark.server.auth;

import com.dataark.server.common.api.ApiResponse;
import com.dataark.server.common.api.ErrorCodes;
import com.dataark.server.common.audit.ActorContext;
import com.dataark.server.common.web.TraceIdFilter;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * 鉴权过滤器（B12）：所有 {@code /api/**} 默认需要登录。
 *
 * <p>几个刻意的选择：
 * <ul>
 *   <li><b>白名单显式列出</b>（健康检查、登录、前端静态资源），而不是「默认放行、秘密路径要登录」——
 *       漏配的后果是「该保护的没保护」，与安全的默认方向相反；</li>
 *   <li><b>401 用统一错误体</b>，与其它错误同构（前端拦截器只需判断 HTTP 401）；</li>
 *   <li><b>不记录 token 明文</b>：日志里只出现用户与路径。</li>
 * </ul>
 */
@Component
@Order(10)
public class AuthFilter extends OncePerRequestFilter {

    /** 无需登录即可访问的路径（前缀匹配）。 */
    private static final List<String> PUBLIC_PATHS = List.of(
            "/api/v1/health",
            "/api/v1/auth/login",
            // 统一登录换票：票据本身就是凭据，验票由服务端用 PSK 完成。
            // **只加这一条精确路径**——不能放行 /api/v1/auth/sso 整段，
            // 因为 isPublic 是前缀匹配，那样会把同前缀下的管理接口一并放开。
            "/api/v1/auth/sso/exchange");

    /** 写操作需要的 HTTP 方法。 */
    private static final List<String> WRITE_METHODS = List.of("POST", "PUT", "PATCH", "DELETE");

    private final SessionStore sessionStore;
    private final ObjectMapper objectMapper;
    private final boolean disabled;

    public AuthFilter(SessionStore sessionStore, ObjectMapper objectMapper,
                      @org.springframework.beans.factory.annotation.Value("${dataark.security.auth-disabled:false}")
                      boolean disabled) {
        this.sessionStore = sessionStore;
        this.objectMapper = objectMapper;
        this.disabled = disabled;
        if (disabled) {
            // 只是方便自动化测试；生产误开等于没有鉴权，必须显眼地告警
            org.slf4j.LoggerFactory.getLogger(AuthFilter.class).warn(
                    "鉴权已关闭（dataark.security.auth-disabled=true）——仅限测试环境，禁止用于生产");
        }
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        String path = request.getRequestURI();
        if (!path.startsWith("/api/")) {
            // 前端静态资源走 Nginx/内置静态目录，不由本过滤器管
            chain.doFilter(request, response);
            return;
        }
        if (disabled || isPublic(path)) {
            // 鉴权关闭（仅测试）或公开接口（健康检查/登录）：确实没有可信身份。
            // 记成 anonymous 而不是 system —— system 表示「平台后台动作」，
            // 把开发/测试流量混进去会让审计里的系统动作失真。
            // 登录成功的审计由 AuthService 用会话用户身份覆盖写入。
            ActorContext.set(ActorContext.ANONYMOUS);
            try {
                chain.doFilter(request, response);
            } finally {
                ActorContext.clear();
            }
            return;
        }

        Optional<SessionStore.Session> session = sessionStore.resolve(bearerToken(request));
        if (session.isEmpty()) {
            reject(response, HttpStatus.UNAUTHORIZED, ErrorCodes.UNAUTHORIZED,
                    "未登录或登录已过期，请重新登录");
            return;
        }

        // 先登记会话，**再**做授权判断：
        // 外层过滤器（DeniedAccessAuditFilter）需要据此把 403 归属到人。
        // 放在拒绝分支之前是关键——被拒绝的请求同样要有身份，否则越权就记不到人。
        request.setAttribute(SessionStore.REQUEST_ATTRIBUTE, session.get());

        // 最小授权：VIEWER 只读。
        // 例外：/auth/** 是「自助接口」（登出、改自己密码、查自己身份），
        // 只读账号也必须能用 —— 否则用户连登出都做不到。用户管理类接口在控制器里单独判 ADMIN。
        boolean selfService = path.startsWith("/api/v1/auth/");
        if (!selfService && WRITE_METHODS.contains(request.getMethod().toUpperCase())
                && !session.get().role().canWrite()) {
            request.setAttribute(com.dataark.server.common.audit.DeniedAccessRecorder.REASON_ATTRIBUTE,
                    "ROLE_READ_ONLY");
            reject(response, HttpStatus.FORBIDDEN, ErrorCodes.FORBIDDEN,
                    "当前账号为只读角色（VIEWER），不能执行该操作");
            return;
        }
        // 操作者来自**服务端会话**，不读任何请求头 —— 否则客户端可以伪造归属。
        // 必须 try/finally：Servlet 线程会被复用，漏清理会让下一个请求继承上一个用户。
        ActorContext.set(session.get().username());
        try {
            chain.doFilter(request, response);
        } finally {
            ActorContext.clear();
        }
    }

    private static boolean isPublic(String path) {
        for (String prefix : PUBLIC_PATHS) {
            if (path.equals(prefix) || path.startsWith(prefix + "/")) {
                return true;
            }
        }
        return false;
    }

    /** 支持 {@code Authorization: Bearer <token>}；不读 Cookie（避免 CSRF 面）。 */
    static String bearerToken(HttpServletRequest request) {
        String header = request.getHeader("Authorization");
        if (header == null || header.isBlank()) {
            return null;
        }
        String value = header.trim();
        if (value.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return value.substring(7).trim();
        }
        return null;
    }

    private void reject(HttpServletResponse response, HttpStatus status, String code, String message)
            throws IOException {
        // 认证失败时**不**落审计（未登录调用者没有可信身份，且会被人刷满审计表）；
        // 登录失败本身由 AuthService 记审计。
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write(objectMapper.writeValueAsString(
                ApiResponse.failure(code, message, TraceIdFilter.currentTraceId(), null)));
    }
}
