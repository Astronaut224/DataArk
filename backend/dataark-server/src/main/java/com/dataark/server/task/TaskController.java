package com.dataark.server.task;

import com.dataark.server.common.api.ApiResponse;
import com.dataark.server.common.web.TraceIdFilter;
import com.dataark.server.task.dto.SaveTaskRequest;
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

    public TaskController(TaskService taskService) {
        this.taskService = taskService;
    }

    @GetMapping
    public ApiResponse<List<TaskView>> list() {
        return ApiResponse.ok(taskService.list(), traceId());
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<TaskView> create(@Valid @RequestBody SaveTaskRequest request) {
        return ApiResponse.ok(taskService.create(request), traceId());
    }

    /** 草稿试校验：返回问题列表 + 脱敏 YAML 预览，不产生任务与版本。 */
    @PostMapping("/validate")
    public ApiResponse<TaskValidationResult> validateDraft(@Valid @RequestBody SaveTaskRequest request) {
        return ApiResponse.ok(taskService.validateDraft(request), traceId());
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
        return ApiResponse.ok(taskService.update(id, request), traceId());
    }

    @DeleteMapping("/{id}")
    public ApiResponse<Void> delete(@PathVariable String id) {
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
}
