package com.dataark.server.health;

import com.dataark.server.common.api.ApiResponse;
import com.dataark.server.common.web.TraceIdFilter;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 健康检查接口：{@code GET /api/v1/health}。
 *
 * <p>契约见 {@code docs/openapi/dataark-api-v1.yaml}；该接口为只读，无鉴权，供前端首屏、
 * 容器探针与发布冒烟脚本使用。
 */
@RestController
@RequestMapping("/api/v1")
public class HealthController {

    private final HealthService healthService;

    public HealthController(HealthService healthService) {
        this.healthService = healthService;
    }

    @GetMapping("/health")
    public ApiResponse<HealthStatus> health() {
        return ApiResponse.ok(healthService.current(), TraceIdFilter.currentTraceId());
    }
}
