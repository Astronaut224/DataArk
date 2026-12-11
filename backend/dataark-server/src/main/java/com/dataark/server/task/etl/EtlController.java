package com.dataark.server.task.etl;

import com.dataark.engine.etl.FunctionRegistry;
import com.dataark.engine.etl.ExpressionJson;
import com.dataark.engine.etl.SqlType;
import com.dataark.server.common.api.ApiResponse;
import com.dataark.server.common.web.TraceIdFilter;
import com.dataark.server.task.etl.dto.EtlValidateRequest;
import com.dataark.server.task.etl.dto.EtlValidateResponse;
import jakarta.validation.Valid;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 实时 ETL 的校验与试算接口。
 *
 * <p>两个接口都受 **服务端开关** {@code dataark.etl.enabled} 控制（关闭时 403）：
 * 前端隐藏入口只是体验，安全边界必须在这里。
 *
 * <p>与保存的关系：这里只做"看"，不落库；保存仍走 {@code /api/v1/tasks}，
 * 且保存路径会**重新校验一遍**（不信任前端传来的校验结论）。
 */
@RestController
@RequestMapping("/api/v1/etl")
public class EtlController {

    private final EtlGate gate;
    private final EtlValidateService validateService;

    public EtlController(EtlGate gate, EtlValidateService validateService) {
        this.gate = gate;
        this.validateService = validateService;
    }

    /**
     * 能力清单：**唯一真源**，前端不重复维护一套白名单。
     *
     * <p>返回函数签名、可用类型与禁止项；这些值全部来自引擎的
     * {@link FunctionRegistry} 与 {@link SqlType}，不在服务端另写一份。
     */
    @GetMapping("/capabilities")
    public ApiResponse<Capabilities> capabilities() {
        gate.requireEnabled();
        List<FunctionView> functions = FunctionRegistry.allowedNames().stream()
                .map(name -> FunctionRegistry.find(name).orElseThrow())
                .map(spec -> new FunctionView(spec.name(), spec.arity(),
                        spec.kinds().stream().map(Enum::name).toList()))
                .toList();
        return ApiResponse.ok(new Capabilities(
                true,
                functions,
                List.of("INT", "BIGINT", "DECIMAL(p,s)", "VARCHAR(n)"),
                new Limits(SqlType.decimal(38, 0).precision(), 18, ExpressionJson.CURRENT_AST_VERSION,
                        50),
                forbidden()), TraceIdFilter.currentTraceId());
    }

    /**
     * 校验 + 可选样本试算。
     *
     * <p>结论四态（PASSED / FAILED / L4_UNAVAILABLE / UNVERIFIED）**不可折叠**：
     * L4 不可用时前端必须显示"未验证"，不能显示"通过"。
     */
    @PostMapping("/validate")
    public ApiResponse<EtlValidateResponse> validate(@Valid @RequestBody EtlValidateRequest request) {
        gate.requireEnabled();
        EtlValidateResponse response = validateService.validate(request);
        return ApiResponse.ok(response, TraceIdFilter.currentTraceId());
    }

    /** 能力清单响应。 */
    public record Capabilities(boolean enabled,
                               List<FunctionView> functions,
                               List<String> types,
                               Limits limits,
                               List<ForbiddenView> forbidden) {
    }

    /** 白名单函数。 */
    public record FunctionView(String name, int arity, List<String> arguments) {
    }

    /** 上限：精度、ROUND 位数、AST 版本、样本行数。 */
    public record Limits(int decimalPrecision, int roundScale, int astVersion, int sampleRows) {
    }

    /** 本期明确禁止的写法（界面要显式列出，避免用户以为支持所有 SQL）。 */
    public record ForbiddenView(String code, String text) {
    }

    private static List<ForbiddenView> forbidden() {
        return List.of(
                new ForbiddenView("F1", "子查询、JOIN、窗口函数、聚合、正则、日期函数"),
                new ForbiddenView("F2", "IN / NOT IN 列表（引擎侧编译会失败）"),
                new ForbiddenView("F3", "可空字段参与算术（NULL 参与运算会让作业崩溃）"),
                new ForbiddenView("F4", "裸除法（必须写成 ROUND(a / b, n)）"),
                new ForbiddenView("F5", "数值转字符串 CAST（两侧格式化规则不同）"),
                new ForbiddenView("F6", "过滤条件引用计算列（当前仅支持源表字段）"));
    }
}
