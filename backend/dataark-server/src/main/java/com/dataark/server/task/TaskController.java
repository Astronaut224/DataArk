package com.dataark.server.task;

import com.dataark.server.common.api.ApiResponse;
import com.dataark.server.common.api.ApiException;
import com.dataark.server.common.api.ErrorCodes;
import com.dataark.server.common.audit.AuditLogRepository;
import com.dataark.server.common.web.TraceIdFilter;
import com.dataark.server.task.dto.SaveTaskRequest;
import com.dataark.server.task.dto.SchemaCheckRequest;
import com.dataark.server.task.dto.TaskValidationResult;
import com.dataark.server.task.dto.TaskVersionView;
import com.dataark.server.task.dto.TaskView;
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
 * 同步任务 API（T005）。
 *
 * <p>约定：
 * <ul>
 *   <li>修改使用 {@code PUT}，每次修改都会产生**新版本**，历史版本只读；</li>
 *   <li>{@code POST /tasks/validate} 为草稿试校验，不落库；</li>
 *   <li>任何响应都不包含明文密码；YAML 预览为脱敏版本。</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/v1/tasks")
public class TaskController {

    private final TaskService taskService;
    /** S1 方案 A：任务级专属集群（默认关闭；关闭时所有方法都是空操作）。 */
    private final com.dataark.server.engine.cluster.DedicatedClusterService dedicatedClusters;
    private final com.dataark.server.task.compat.SchemaCheckService schemaCheckService;
    private final AuditLogRepository auditLogRepository;

    public TaskController(
            TaskService taskService,
            com.dataark.server.task.compat.SchemaCheckService schemaCheckService,
            com.dataark.server.engine.cluster.DedicatedClusterService dedicatedClusters,
            AuditLogRepository auditLogRepository) {
        this.taskService = taskService;
        this.dedicatedClusters = dedicatedClusters;
        this.schemaCheckService = schemaCheckService;
        this.auditLogRepository = auditLogRepository;
    }

    @GetMapping
    public ApiResponse<List<TaskView>> list() {
        return ApiResponse.ok(taskService.list(), traceId());
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<TaskView> create(@Valid @RequestBody SaveTaskRequest request) {
        try {
            return ApiResponse.ok(taskService.create(request), traceId());
        } catch (ApiException e) {
            auditTargetConflict(e, "new", request.name(), 1);
            throw e;
        }
    }

    /** 草稿试校验：返回问题列表 + 脱敏 YAML 预览，不产生任务与版本。 */
    @PostMapping("/validate")
    public ApiResponse<TaskValidationResult> validateDraft(@Valid @RequestBody SaveTaskRequest request) {
        return ApiResponse.ok(taskService.validateDraft(request), traceId());
    }

    /**
     * 建任务前的结构体检：源表（MySQL）vs 目标表（Doris），只读、不落库。
     *
     * <p>覆盖：目标缺列/窄列/类型不兼容、目标不是 UNIQUE KEY、Key 列与源主键不一致、
     * 源表无主键、目标多余的非空列。逐表返回，单表读取失败不影响其它表。
     */
    @PostMapping("/schema-check")
    public ApiResponse<List<com.dataark.server.task.compat.SchemaCompatibility.Report>> checkSchema(
            @Valid @RequestBody SchemaCheckRequest request) {
        return ApiResponse.ok(schemaCheckService.check(request), traceId());
    }

    /** 已占用的 server-id 清单（B06：界面提示与排障；后端是唯一性权威）。 */
    @GetMapping("/server-ids")
    public ApiResponse<List<TaskService.ServerIdAssignment>> serverIds() {
        return ApiResponse.ok(taskService.serverIdAssignments(), traceId());
    }

    @GetMapping("/{id}")
    public ApiResponse<TaskView> get(@PathVariable String id) {
        return ApiResponse.ok(taskService.get(id), traceId());
    }

    @PutMapping("/{id}")
    public ApiResponse<TaskView> update(@PathVariable String id, @Valid @RequestBody SaveTaskRequest request) {
        try {
            return ApiResponse.ok(taskService.update(id, request), traceId());
        } catch (ApiException e) {
            auditTargetConflict(e, id, request.name(), nextVersionQuietly(id));
            throw e;
        }
    }

    @DeleteMapping("/{id}")
    public ApiResponse<Void> delete(@PathVariable String id) {
        // 先回收专属集群再删任务：任务行删掉后就再也查不到"它用过哪套集群"，
        // 留在进程里的 JM/TM 会变成无人认领的孤儿（只有下一个平台重启才会被扫到）。
        dedicatedClusters.releaseByTask(id, "任务被删除，回收专属集群");
        taskService.delete(id);
        return ApiResponse.ok(null, traceId());
    }

    @GetMapping("/{id}/versions")
    public ApiResponse<List<TaskVersionView>> versions(@PathVariable String id) {
        return ApiResponse.ok(taskService.versions(id), traceId());
    }

    @GetMapping("/{id}/versions/{version}")
    public ApiResponse<TaskVersionView> version(@PathVariable String id, @PathVariable int version) {
        return ApiResponse.ok(taskService.version(id, version), traceId());
    }

    /** 对已保存任务的当前版本重新校验（数据源可能已变化）。 */
    @PostMapping("/{id}/validate")
    public ApiResponse<TaskValidationResult> validateStored(@PathVariable String id) {
        return ApiResponse.ok(taskService.validateStored(id), traceId());
    }

    private static String traceId() {
        return TraceIdFilter.currentTraceId();
    }

    /** 保存阶段的事务已回滚，这里在事务外记录目标冲突拒绝审计；只写治理信息，不写 SQL/凭据。 */
    private void auditTargetConflict(ApiException error, String objectId, String name, int version) {
        if (!ErrorCodes.FLINK_SQL_TARGET_CONFLICT.equals(error.code())) {
            return;
        }
        String reason = error.getMessage() == null ? ""
                : error.getMessage().replace('\n', ' ').replace('\r', ' ').trim();
        if (reason.length() > 400) {
            reason = reason.substring(0, 400) + "…";
        }
        auditLogRepository.recordFailure("TASK_SAVE_REJECT", "task", objectId,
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
