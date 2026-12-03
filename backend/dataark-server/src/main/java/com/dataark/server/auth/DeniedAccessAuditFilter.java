package com.dataark.server.auth;

import com.dataark.server.common.audit.DeniedAccessRecorder;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * 越权拒绝留痕过滤器（B42，见 ADR-0025）。
 *
 * <p>为什么放在**最外层**（{@code @Order(5)}，比 {@link AuthFilter} 更外）：
 * 403 有两个来源 ——
 * <ol>
 *   <li>{@link AuthFilter} 自己拒绝（VIEWER 执行写操作）；</li>
 *   <li>控制器抛 {@code ApiException.forbidden(...)}，由全局异常处理器转成 403。</li>
 * </ol>
 * 只有包在一层的过滤器能在两种情况下都看到最终的 403 状态。
 * 放在 AuthFilter 内侧会漏掉第一种（AuthFilter 拒绝时根本没进链）。
 *
 * <p>操作者只能来自**服务端会话**：{@code ActorContext} 在 AuthFilter 的 finally 里已清理，
 * 所以那里会把会话放进请求属性，本过滤器只读请求属性——绝不读请求头或请求体
 * （否则就给了客户端伪造归属的入口，而登录请求体里还有明文密码）。
 */
@Component
@Order(5)
public class DeniedAccessAuditFilter extends OncePerRequestFilter {

    /** 控制器层拒绝 403 时的统一原因（过滤器层能区分得更细，见下）。 */
    static final String REASON_FORBIDDEN = "FORBIDDEN";

    private final DeniedAccessRecorder recorder;

    public DeniedAccessAuditFilter(DeniedAccessRecorder recorder) {
        this.recorder = recorder;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        try {
            chain.doFilter(request, response);
        } finally {
            // 用 finally：控制器抛异常时异常处理器已经把状态码写进 response，
            // 这里必须在链路结束后才读取状态。
            recordIfDenied(request, response);
        }
    }

    private void recordIfDenied(HttpServletRequest request, HttpServletResponse response) {
        if (response.getStatus() != HttpServletResponse.SC_FORBIDDEN) {
            return;
        }
        if (!request.getRequestURI().startsWith("/api/")) {
            return;
        }
        Object session = request.getAttribute(SessionStore.REQUEST_ATTRIBUTE);
        if (!(session instanceof SessionStore.Session authenticated)) {
            // 没有可信身份就不记录：401/匿名扫描器数量最大、信息最少，
            // 记下来既无法归属到人，又会把审计表变成垃圾场（与 ADR-0025 决策 3 一致）
            return;
        }
        String reason = request.getAttribute(DeniedAccessRecorder.REASON_ATTRIBUTE) instanceof String declared
                && !declared.isBlank()
                ? declared
                : REASON_FORBIDDEN;
        // 只记方法与路径：不记 query string（可能含敏感值），不记 body（登录请求体有密码）
        recorder.record(authenticated.username(), request.getMethod(), request.getRequestURI(), reason);
    }
}
