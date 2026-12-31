package com.dataark.server.task.flinksql;

import com.dataark.server.common.api.ApiResponse;
import com.dataark.server.common.web.TraceIdFilter;
import com.dataark.server.task.flinksql.dto.FlinkSqlCapabilitiesView;
import com.dataark.server.task.flinksql.dto.FlinkSqlValidateRequest;
import com.dataark.server.task.flinksql.dto.FlinkSqlValidateResponse;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Flink SQL 流式任务接口（首期 T01 只暴露能力清单与草稿校验）。
 *
 * <p>接口受运行时功能开关控制（默认值来自 {@code dataark.flink-sql.enabled=false}，
 * 管理员可在「运维中心 → 功能开关」运行时开启，ADR-0066）；关闭时 403 +
 * {@code FLINK_SQL_DISABLED}。保存、版本与运行接口在后续切片加入。
 */
@RestController
@RequestMapping("/api/v1/flink-sql")
public class FlinkSqlController {

    private final FlinkSqlGate gate;
    private final FlinkSqlValidateService validateService;

    public FlinkSqlController(FlinkSqlGate gate, FlinkSqlValidateService validateService) {
        this.gate = gate;
        this.validateService = validateService;
    }

    @GetMapping("/capabilities")
    public ApiResponse<FlinkSqlCapabilitiesView> capabilities() {
        gate.requireEnabled();
        return ApiResponse.ok(FlinkSqlCapabilitiesView.from(validateService.capabilities()),
                TraceIdFilter.currentTraceId());
    }

    @PostMapping("/validate")
    public ApiResponse<FlinkSqlValidateResponse> validate(
            @Valid @RequestBody FlinkSqlValidateRequest request) {
        gate.requireEnabled();
        return ApiResponse.ok(validateService.validate(request), TraceIdFilter.currentTraceId());
    }
}
