package com.dataark.server.task.flinksql;

import com.dataark.server.common.api.ApiResponse;
import com.dataark.server.common.web.TraceIdFilter;
import com.dataark.server.task.flinksql.dto.FlinkSqlRunView;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Flink SQL 运行 API（R3-T03）。
 *
 * <p>所有入口先过 {@link FlinkSqlGate}；关闭时 403 + {@code FLINK_SQL_DISABLED}。
 * 不提供补流、核对、编排、保存点或恢复接口。
 */
@RestController
@RequestMapping("/api/v1/flink-sql")
public class FlinkSqlRunController {

    private final FlinkSqlRunService runService;
    private final FlinkSqlGate gate;

    public FlinkSqlRunController(FlinkSqlRunService runService, FlinkSqlGate gate) {
        this.runService = runService;
        this.gate = gate;
    }

    @PostMapping("/tasks/{id}/runs")
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<FlinkSqlRunView> start(@PathVariable String id) {
        gate.requireEnabled();
        return ApiResponse.ok(runService.start(id), TraceIdFilter.currentTraceId());
    }

    @GetMapping("/tasks/{id}/runs")
    public ApiResponse<List<FlinkSqlRunView>> list(@PathVariable String id) {
        gate.requireEnabled();
        return ApiResponse.ok(runService.list(id), TraceIdFilter.currentTraceId());
    }

    @GetMapping("/runs/{runId}")
    public ApiResponse<FlinkSqlRunView> get(@PathVariable String runId) {
        gate.requireEnabled();
        return ApiResponse.ok(runService.get(runId), TraceIdFilter.currentTraceId());
    }

    @PostMapping("/runs/{runId}/stop")
    public ApiResponse<FlinkSqlRunView> stop(@PathVariable String runId) {
        gate.requireEnabled();
        return ApiResponse.ok(runService.stop(runId), TraceIdFilter.currentTraceId());
    }
}
