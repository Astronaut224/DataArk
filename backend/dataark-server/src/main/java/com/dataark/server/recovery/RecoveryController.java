package com.dataark.server.recovery;

import com.dataark.server.common.api.ApiResponse;
import com.dataark.server.common.web.TraceIdFilter;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * 作业恢复 API（ADR-0057 / B69）。
 *
 * <p>两步式：{@code POST /jobs} 只做计划（不提交任何作业），{@code POST /jobs/{id}/start}
 * 才真正逐条提交。这与 B29 的「计划 → 确认 → 执行」一致——一键恢复是运维动作，
 * 误点一次不应该等于「把几十个作业同时拉起来」。
 */
@RestController
@RequestMapping("/api/v1/recovery")
public class RecoveryController {

    private final RecoveryService recoveryService;

    public RecoveryController(RecoveryService recoveryService) {
        this.recoveryService = recoveryService;
    }

    /**
     * 可恢复候选清单（只读）。
     *
     * <p>{@code source=NONE} 表示既没有 checkpoint 也没有同版本保存点——此时
     * {@code recommendedAction=NEED_DECISION}，平台**不会**替人决定全量重扫。
     */
    @GetMapping("/candidates")
    public ApiResponse<List<RecoveryCandidate>> candidates() {
        return ApiResponse.ok(recoveryService.candidates(), traceId());
    }

    /** 创建恢复会话：**只做计划，不提交作业**。同一时刻只允许一个未结束会话。 */
    @PostMapping("/jobs")
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<RecoveryJobView> create() {
        return ApiResponse.ok(recoveryService.create(), traceId());
    }

    /** 最近的恢复会话（默认 10 条，最多 50）。 */
    @GetMapping("/jobs")
    public ApiResponse<List<RecoveryJobView>> recent(
            @RequestParam(required = false) Integer limit) {
        return ApiResponse.ok(recoveryService.recent(limit == null ? 10 : limit), traceId());
    }

    /** 会话详情（含每条明细的恢复源与结果）。 */
    @GetMapping("/jobs/{id}")
    public ApiResponse<RecoveryJobView> job(@PathVariable String id) {
        return ApiResponse.ok(recoveryService.job(id), traceId());
    }

    /**
     * 启动会话：后台单线程逐条提交，接口立即返回。
     *
     * <p>进度看 {@code GET /jobs/{id}}；未提交的条目在开始前可以取消。
     */
    @PostMapping("/jobs/{id}/start")
    public ApiResponse<RecoveryJobView> start(@PathVariable String id) {
        return ApiResponse.ok(recoveryService.start(id), traceId());
    }

    /** 取消会话：未执行的条目不再提交（已提交的不回滚）。 */
    @PostMapping("/jobs/{id}/cancel")
    public ApiResponse<RecoveryJobView> cancel(@PathVariable String id) {
        return ApiResponse.ok(recoveryService.cancel(id), traceId());
    }

    /**
     * 确认「全量重扫」：只对 {@code NEED_DECISION} 的明细有效。
     *
     * <p>必须填 reason：审计要回答「为什么选择全量重扫」（重读整张表、期间数据滞后）。
     */
    @PostMapping("/jobs/{id}/items/{itemId}/confirm")
    public ApiResponse<RecoveryJobView> confirmFullRestart(
            @PathVariable String id, @PathVariable long itemId,
            @RequestBody(required = false) ConfirmRequest request) {
        String reason = request == null ? null : request.reason();
        return ApiResponse.ok(recoveryService.confirmFullRestart(id, itemId, reason), traceId());
    }

    private static String traceId() {
        return TraceIdFilter.currentTraceId();
    }

    /** 确认全量重扫的请求体。 */
    public record ConfirmRequest(String reason) {
    }
}
