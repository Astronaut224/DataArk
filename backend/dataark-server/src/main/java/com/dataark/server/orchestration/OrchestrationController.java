package com.dataark.server.orchestration;

import com.dataark.server.backfill.dto.CreateBackfillRequest;
import com.dataark.server.common.api.ApiResponse;
import com.dataark.server.common.web.TraceIdFilter;
import com.dataark.server.task.TaskRecord;
import com.dataark.server.task.TaskService;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * 编排 API（B18）：「暂停实时 → 补数 → 恢复」。
 *
 * <p>流程刻意分成两步：**创建**（PENDING）与**确认**。停止生产实时同步这种动作
 * 不应该在用户点一次"上传参数"时自动发生——得让人再看一眼参数再按开始。
 */
@RestController
@RequestMapping("/api/v1")
public class OrchestrationController {

    private final OrchestrationService orchestrationService;
    private final TaskService taskService;

    public OrchestrationController(OrchestrationService orchestrationService,
                                   TaskService taskService) {
        this.orchestrationService = orchestrationService;
        this.taskService = taskService;
    }

    /** 创建编排（不会立即执行）。 */
    @PostMapping("/tasks/{taskId}/orchestrations")
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<OrchestrationView> create(@PathVariable String taskId,
                                                 @RequestBody CreateBackfillRequest request) {
        TaskRecord task = taskService.require(taskId);
        return ApiResponse.ok(orchestrationService.create(taskId, request, task.currentVersion()),
                traceId());
    }

    /** 某任务的编排记录。 */
    @GetMapping("/tasks/{taskId}/orchestrations")
    public ApiResponse<List<OrchestrationView>> list(@PathVariable String taskId) {
        return ApiResponse.ok(orchestrationService.listByTask(taskId), traceId());
    }

    @GetMapping("/orchestrations/{id}")
    public ApiResponse<OrchestrationView> get(@PathVariable String id) {
        return ApiResponse.ok(orchestrationService.get(id), traceId());
    }

    /** 确认并开始（第一步是停实时）。 */
    @PostMapping("/orchestrations/{id}/confirm")
    public ApiResponse<OrchestrationView> confirm(@PathVariable String id) {
        return ApiResponse.ok(orchestrationService.confirm(id), traceId());
    }

    /** 取消（同时取消补数并尽力恢复实时）。 */
    @PostMapping("/orchestrations/{id}/cancel")
    public ApiResponse<OrchestrationView> cancel(@PathVariable String id) {
        return ApiResponse.ok(orchestrationService.cancel(id), traceId());
    }

    /** 恢复失败后的重试（FAILED_RESUME 专用：实时同步当前未运行）。 */
    @PostMapping("/orchestrations/{id}/retry-resume")
    public ApiResponse<OrchestrationView> retryResume(@PathVariable String id) {
        return ApiResponse.ok(orchestrationService.retryResume(id), traceId());
    }

    private String traceId() {
        return TraceIdFilter.currentTraceId();
    }
}
