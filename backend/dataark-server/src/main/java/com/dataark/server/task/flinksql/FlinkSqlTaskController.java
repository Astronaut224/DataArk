package com.dataark.server.task.flinksql;

import com.dataark.server.common.api.ApiResponse;
import com.dataark.server.common.api.ApiException;
import com.dataark.server.common.api.ErrorCodes;
import com.dataark.server.common.audit.AuditLogRepository;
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
    private final AuditLogRepository auditLogRepository;

    public FlinkSqlTaskController(FlinkSqlTaskService taskService, FlinkSqlGate gate,
                                  AuditLogRepository auditLogRepository) {
        this.taskService = taskService;
        this.gate = gate;
        this.auditLogRepository = auditLogRepository;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<FlinkSqlTaskView> create(
            @Valid @RequestBody FlinkSqlSaveTaskRequest request) {
        gate.requireEnabled();
        try {
            return ApiResponse.ok(taskService.create(request), TraceIdFilter.currentTraceId());
        } catch (ApiException e) {
            auditTargetConflict(e, "new", request.name(), 1);
            throw e;
        }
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
        try {
            return ApiResponse.ok(taskService.update(id, request), TraceIdFilter.currentTraceId());
        } catch (ApiException e) {
            auditTargetConflict(e, id, request.name(), nextVersionQuietly(id));
            throw e;
        }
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

    /** 保存事务已回滚后记录目标冲突拒绝审计；只写任务/版本/目标等治理信息。 */
    private void auditTargetConflict(ApiException error, String objectId, String name, int version) {
        if (!ErrorCodes.FLINK_SQL_TARGET_CONFLICT.equals(error.code())) {
            return;
        }
        String reason = error.getMessage() == null ? ""
                : error.getMessage().replace('\n', ' ').replace('\r', ' ').trim();
        if (reason.length() > 400) {
            reason = reason.substring(0, 400) + "…";
        }
        auditLogRepository.recordFailure("FLINK_SQL_TASK_REJECT", "flink_sql_task", objectId,
                "name=" + name + ",version=" + version + ",code=" + error.code()
                        + ",reason=" + reason);
    }

    private int nextVersionQuietly(String id) {
        try {
            return taskService.get(id).currentVersion() + 1;
        } catch (RuntimeException e) {
            return 0;
        }
    }
}
