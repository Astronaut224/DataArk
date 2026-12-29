package com.dataark.server.task.flinksql;

import com.dataark.server.common.api.ApiResponse;
import com.dataark.server.common.web.TraceIdFilter;
import com.dataark.server.task.flinksql.dto.FlinkSqlSaveTaskRequest;
import com.dataark.server.task.flinksql.dto.FlinkSqlTaskVersionView;
import com.dataark.server.task.flinksql.dto.FlinkSqlTaskView;
import com.dataark.server.task.flinksql.dto.FlinkSqlValidateResponse;
import jakarta.validation.Valid;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Flink SQL 流式任务 API（R3-T02）。
 *
 * <p>与 {@code /api/v1/tasks} 完全独立；所有入口先过 {@link FlinkSqlGate}，
 * 功能开关关闭时统一 403 + {@code FLINK_SQL_DISABLED}。
 */
@RestController
@RequestMapping("/api/v1/flink-sql/tasks")
public class FlinkSqlTaskController {

    private final FlinkSqlTaskService taskService;
    private final FlinkSqlGate gate;

    public FlinkSqlTaskController(FlinkSqlTaskService taskService, FlinkSqlGate gate) {
        this.taskService = taskService;
        this.gate = gate;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<FlinkSqlTaskView> create(
            @Valid @RequestBody FlinkSqlSaveTaskRequest request) {
        gate.requireEnabled();
        return ApiResponse.ok(taskService.create(request), TraceIdFilter.currentTraceId());
    }

    @GetMapping
    public ApiResponse<List<FlinkSqlTaskView>> list() {
        gate.requireEnabled();
        return ApiResponse.ok(taskService.list(), TraceIdFilter.currentTraceId());
    }

    @GetMapping("/{id}")
    public ApiResponse<FlinkSqlTaskView> get(@PathVariable String id) {
        gate.requireEnabled();
        return ApiResponse.ok(taskService.get(id), TraceIdFilter.currentTraceId());
    }

    @PutMapping("/{id}")
    public ApiResponse<FlinkSqlTaskView> update(@PathVariable String id,
                                                @Valid @RequestBody FlinkSqlSaveTaskRequest request) {
        gate.requireEnabled();
        return ApiResponse.ok(taskService.update(id, request), TraceIdFilter.currentTraceId());
    }

    @DeleteMapping("/{id}")
    public ApiResponse<Void> delete(@PathVariable String id) {
        gate.requireEnabled();
        taskService.delete(id);
        return ApiResponse.ok(null, TraceIdFilter.currentTraceId());
    }

    @GetMapping("/{id}/versions")
    public ApiResponse<List<FlinkSqlTaskVersionView>> versions(@PathVariable String id) {
        gate.requireEnabled();
        return ApiResponse.ok(taskService.versions(id), TraceIdFilter.currentTraceId());
    }

    @GetMapping("/{id}/versions/{version}")
    public ApiResponse<FlinkSqlTaskVersionView> version(@PathVariable String id,
                                                        @PathVariable int version) {
        gate.requireEnabled();
        return ApiResponse.ok(taskService.version(id, version), TraceIdFilter.currentTraceId());
    }

    @PostMapping("/{id}/validate")
    public ApiResponse<FlinkSqlValidateResponse> validate(@PathVariable String id) {
        gate.requireEnabled();
        return ApiResponse.ok(taskService.validateStored(id), TraceIdFilter.currentTraceId());
    }
}
