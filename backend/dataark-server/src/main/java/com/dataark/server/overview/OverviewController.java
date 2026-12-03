package com.dataark.server.overview;

import com.dataark.server.common.api.ApiResponse;
import com.dataark.server.common.web.TraceIdFilter;
import com.dataark.server.overview.dto.OverviewSummary;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 运行总览与运行日志的只读接口（V0.3.0）。
 *
 * <p>权限：所有登录用户可读（与任务列表一致）。这里只有聚合后的运行态势，
 * 不含凭据、主机地址或 SQL 明文，因此不需要 ADMIN 门槛。
 *
 * <p>为什么新开接口而不是让前端串联现有接口：
 * 首页要"异常任务数"和"最近运行"，现有 API 只有 `/runs/active`（不含已结束的失败运行）和
 * `/tasks/{id}/runs`（逐任务），前端拼装就会变成 N+1 次请求且拿不到失败任务。
 * 聚合放在服务端一条 SQL 解决，也保证了"数值与状态同源"。
 */
@RestController
@RequestMapping("/api/v1")
public class OverviewController {

    /** 运行列表条数上限：防止一次拉全表。 */
    private static final int MAX_RUN_LIMIT = 200;

    private final OverviewService overviewService;

    public OverviewController(OverviewService overviewService) {
        this.overviewService = overviewService;
    }

    /**
     * 总览聚合。
     *
     * @param window 统计窗口，支持 {@code 1h/24h/7d}，非法值按 24h 处理
     */
    @GetMapping("/overview/summary")
    public ApiResponse<OverviewSummary> summary(
            @RequestParam(name = "window", required = false) String window) {
        return ApiResponse.ok(overviewService.summary(window), traceId());
    }

    /**
     * 跨任务运行记录（运维中心 → 运行日志）。
     *
     * <p>路径刻意是集合根 `/runs`：`/runs/active` 与 `/runs/{runId}` 已存在，Spring 会优先匹配
     * 具体路径，不会冲突。
     */
    @GetMapping("/runs")
    public ApiResponse<Map<String, List<OverviewSummary.RunItem>>> runs(
            @RequestParam(name = "limit", required = false, defaultValue = "50") int limit,
            @RequestParam(name = "taskId", required = false) String taskId,
            @RequestParam(name = "status", required = false) String status) {
        int effective = Math.max(1, Math.min(limit, MAX_RUN_LIMIT));
        return ApiResponse.ok(Map.of("items", overviewService.listRuns(effective, taskId, status)), traceId());
    }

    private String traceId() {
        return TraceIdFilter.currentTraceId();
    }
}
