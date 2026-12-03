package com.dataark.server.engine;

import com.dataark.server.auth.SessionStore;
import com.dataark.server.common.api.ApiException;
import com.dataark.server.common.api.ApiResponse;
import com.dataark.server.common.web.TraceIdFilter;
import com.dataark.server.engine.dto.EngineSettingsView;
import com.dataark.server.engine.dto.UpdateEngineSettingsRequest;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 引擎准入策略 API（界面可配）。
 *
 * <p>只动**平台自己的准入门槛**：slot 上限、内存余量下限、排队开关与节奏、单任务并行度上限。
 * 集群里真实有多少 slot 是 Flink 部署期决定的，本接口改不了——容量页只如实展示，
 * 不假装平台能"扩容"（见 ADR-0041）。
 *
 * <p>权限：读所有登录用户可见（透明比隐藏更利于排障）；**写仅 ADMIN**
 * （改大上限等于放开集群资源闸门，影响所有人）。
 */
@RestController
@RequestMapping("/api/v1/engine")
public class EngineSettingsController {

    private final EngineSettingsService settingsService;

    public EngineSettingsController(EngineSettingsService settingsService) {
        this.settingsService = settingsService;
    }

    /**
     * 当前生效值 + 配置默认值 + 被改过的项。
     *
     * <p>同时带上集群实时容量，前端一屏就能看到「策略」与「实际」，不用再拉一次接口。
     */
    @GetMapping("/settings")
    public ApiResponse<EngineSettingsView> get() {
        return ApiResponse.ok(settingsService.view(), traceId());
    }

    @PutMapping("/settings")
    public ApiResponse<EngineSettingsView> update(
            @RequestAttribute(name = SessionStore.REQUEST_ATTRIBUTE) SessionStore.Session session,
            @Valid @RequestBody UpdateEngineSettingsRequest request) {
        if (!session.role().canManageEngine()) {
            throw ApiException.forbidden("只有 ADMIN 可以修改引擎设置");
        }
        EngineSettingsView view = settingsService.update(request, session.username());
        return ApiResponse.ok(view, traceId());
    }

    private String traceId() {
        return TraceIdFilter.currentTraceId();
    }
}
