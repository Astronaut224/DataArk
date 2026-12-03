package com.dataark.server.repair;

import com.dataark.server.common.api.ApiResponse;
import com.dataark.server.common.web.TraceIdFilter;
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
 * 多余键修复 API（B29）。
 *
 * <p>四个操作刻意分成「计划」与「执行」两步：**计划不删数据**，只返回复核结果与快照；
 * 执行必须显式调用 `confirm`。删除生产数据不应该发生在一个"填参数"的请求里。
 */
@RestController
@RequestMapping("/api/v1")
public class RepairController {

    private final RepairService repairService;

    public RepairController(RepairService repairService) {
        this.repairService = repairService;
    }

    /** 创建修复计划（不删数据；必须带 reason 与 acknowledgeDestructive=true）。 */
    @PostMapping("/tasks/{taskId}/repairs")
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<RepairView> plan(
            @PathVariable String taskId,
            @RequestBody(required = false) RepairService.PlanRequest request) {
        return ApiResponse.ok(repairService.plan(taskId, request), traceId());
    }

    @GetMapping("/tasks/{taskId}/repairs")
    public ApiResponse<List<RepairView>> list(@PathVariable String taskId) {
        return ApiResponse.ok(repairService.listByTask(taskId), traceId());
    }

    @GetMapping("/repairs/{id}")
    public ApiResponse<RepairView> get(@PathVariable String id) {
        return ApiResponse.ok(repairService.get(id), traceId());
    }

    /** 确认并执行删除（执行前会再复核一次）。 */
    @PostMapping("/repairs/{id}/confirm")
    public ApiResponse<RepairView> confirm(@PathVariable String id) {
        return ApiResponse.ok(repairService.confirm(id), traceId());
    }

    /** 取消（仅待确认状态；未删除任何数据）。 */
    @PostMapping("/repairs/{id}/cancel")
    public ApiResponse<RepairView> cancel(@PathVariable String id) {
        return ApiResponse.ok(repairService.cancel(id), traceId());
    }

    private String traceId() {
        return TraceIdFilter.currentTraceId();
    }
}
