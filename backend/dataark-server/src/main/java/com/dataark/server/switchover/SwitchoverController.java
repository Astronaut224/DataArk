package com.dataark.server.switchover;

import com.dataark.server.common.api.ApiResponse;
import com.dataark.server.common.web.TraceIdFilter;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 配置升级「先起后停」切换 API（B04）。
 *
 * <p>与编排（B18）同样的两步语义：**创建不动手，确认才启动新作业**。
 * 启动第二个写同一张表的作业属于有副作用的动作，不应由一次点击直接发生。
 */
@RestController
@RequestMapping("/api/v1")
public class SwitchoverController {

    private final SwitchoverService switchoverService;

    public SwitchoverController(SwitchoverService switchoverService) {
        this.switchoverService = switchoverService;
    }

    /** 创建切换（PENDING，不启动任何作业）。 */
    @PostMapping("/tasks/{taskId}/switchovers")
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<SwitchoverView> create(
            @PathVariable String taskId,
            @RequestBody(required = false) SwitchoverService.CreateSwitchoverRequest request) {
        return ApiResponse.ok(switchoverService.create(taskId, request), traceId());
    }

    /** 某任务的切换记录。 */
    @GetMapping("/tasks/{taskId}/switchovers")
    public ApiResponse<List<SwitchoverView>> list(@PathVariable String taskId) {
        return ApiResponse.ok(switchoverService.listByTask(taskId), traceId());
    }

    @GetMapping("/switchovers/{id}")
    public ApiResponse<SwitchoverView> get(@PathVariable String id) {
        return ApiResponse.ok(switchoverService.get(id), traceId());
    }

    /** 确认并开始（第一步是启动新版本，旧作业不动）。 */
    @PostMapping("/switchovers/{id}/confirm")
    public ApiResponse<SwitchoverView> confirm(@PathVariable String id) {
        return ApiResponse.ok(switchoverService.confirm(id), traceId());
    }

    /** 取消（停掉新作业，旧作业继续同步）。 */
    @PostMapping("/switchovers/{id}/cancel")
    public ApiResponse<SwitchoverView> cancel(@PathVariable String id) {
        return ApiResponse.ok(switchoverService.cancel(id), traceId());
    }

    private String traceId() {
        return TraceIdFilter.currentTraceId();
    }
}
