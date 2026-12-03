package com.dataark.server.common.audit;

import com.dataark.server.auth.SessionStore;
import com.dataark.server.common.api.ApiException;
import com.dataark.server.common.api.ApiResponse;
import com.dataark.server.common.audit.dto.AuditLogPage;
import com.dataark.server.common.audit.dto.AuditLogView;
import com.dataark.server.common.web.TraceIdFilter;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 审计查询 API（B11）。
 *
 * <p><b>只读</b>：审计记录一旦写入就不允许通过任何接口修改或删除 —— 可改的审计等于没有审计。
 * 清理只保留给带外脚本（见 {@code deploy/scripts/audit-retention.sh}，默认 dry-run）。
 *
 * <p><b>仅 ADMIN 可查</b>：审计会暴露「谁做了什么」的全局视图，
 * 属于比业务数据更敏感的横向信息，按最小权限只给管理员。
 *
 * <p>查询动作本身**不写审计**：否则每次查看都会插入新行，把结果集污染成
 * 「查询 → 出现自己的查询记录 → 再查询」，噪声远大于价值。此取舍记录在 ADR-0022。
 */
@RestController
@RequestMapping("/api/v1/audit-logs")
public class AuditLogController {

    private final AuditLogRepository auditLogRepository;

    public AuditLogController(AuditLogRepository auditLogRepository) {
        this.auditLogRepository = auditLogRepository;
    }

    /**
     * 分页查询审计记录（按时间倒序）。
     *
     * <p>所有筛选参数都可选；空串等同于不筛选。时间参数为 ISO-8601 时刻，
     * 形如 {@code 2026-11-24T00:00:00Z}，闭区间。
     */
    @GetMapping
    public ApiResponse<AuditLogPage> search(
            @RequestAttribute(name = SessionStore.REQUEST_ATTRIBUTE) SessionStore.Session session,
            @RequestParam(required = false) String actor,
            @RequestParam(required = false) String action,
            @RequestParam(required = false) String objectType,
            @RequestParam(required = false) String objectId,
            @RequestParam(required = false) String result,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) Integer page,
            @RequestParam(required = false) Integer size) {
        requireAdmin(session);
        AuditLogFilter filter = AuditLogFilter.of(
                actor, action, objectType, objectId, result, from, to, keyword, page, size);
        long total = auditLogRepository.count(filter);
        List<AuditLogView> items = auditLogRepository.search(filter);
        return ApiResponse.ok(
                AuditLogPage.of(items, filter.page(), filter.size(), total), traceId());
    }

    /** 库里实际出现过的动作清单，供前端筛选下拉。 */
    @GetMapping("/actions")
    public ApiResponse<List<String>> actions(
            @RequestAttribute(name = SessionStore.REQUEST_ATTRIBUTE) SessionStore.Session session) {
        requireAdmin(session);
        return ApiResponse.ok(auditLogRepository.distinctActions(), traceId());
    }

    private static void requireAdmin(SessionStore.Session session) {
        if (!session.role().canManageUsers()) {
            throw ApiException.forbidden("只有 ADMIN 可以查询审计日志");
        }
    }

    private String traceId() {
        return TraceIdFilter.currentTraceId();
    }
}
