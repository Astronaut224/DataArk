package com.dataark.server.task.etl;

import com.dataark.engine.etl.FunctionRegistry;
import com.dataark.engine.etl.ExpressionJson;
import com.dataark.engine.etl.SqlType;
import com.dataark.server.common.api.ApiResponse;
import com.dataark.server.common.web.TraceIdFilter;
import com.dataark.server.task.etl.dto.EtlConvertRequest;
import com.dataark.server.task.etl.dto.EtlConvertResponse;
import com.dataark.server.task.etl.dto.EtlValidateRequest;
import com.dataark.server.task.etl.dto.EtlValidateResponse;
import jakarta.validation.Valid;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.PathVariable;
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
    private final EtlImpactService impactService;
    private final com.dataark.server.task.TaskService taskService;
    private final EtlPublishService publishService;

    public EtlController(EtlGate gate, EtlValidateService validateService,
                         EtlImpactService impactService,
                         com.dataark.server.task.TaskService taskService,
                         EtlPublishService publishService) {
        this.gate = gate;
        this.validateService = validateService;
        this.impactService = impactService;
        this.taskService = taskService;
        this.publishService = publishService;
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
                forbidden(),
                new SqlCapability(true,
                        "单条 SELECT <列/表达式> [AS 目标列], ... FROM <当前源表> [WHERE <条件>]；末尾分号可省略",
                        forbidden())), TraceIdFilter.currentTraceId());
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

    /**
     * T07 表级编辑方式转换：构建器 ↔ SQL。只读、不落库、不提交作业；成功后仍须走既有校验/保存。
     */
    @PostMapping("/convert")
    public ApiResponse<EtlConvertResponse> convert(@Valid @RequestBody EtlConvertRequest request) {
        gate.requireEnabled();
        return ApiResponse.ok(validateService.convert(request), TraceIdFilter.currentTraceId());
    }

    /**
     * 影响预览（P5）：保存**之前**告诉用户这条规则会把目标端改成什么样。
     *
     * <p>为什么必须有：行过滤是「当前状态型」语义——把 {@code qty > 0} 改成 {@code qty > 100}
     * 在界面上只是改个数字，实际动作是**删除目标端大量既有行**且不可回滚。
     *
     * <p>只读：对源库/目标库各执行 COUNT，不改任何配置、不落库。
     */
    @PostMapping("/tasks/{taskId}/impact-preview")
    public ApiResponse<EtlImpactService.ImpactView> impactPreview(
            @PathVariable String taskId,
            @Valid @RequestBody ImpactPreviewRequest request) {
        gate.requireEnabled();
        com.dataark.server.task.spec.TaskSpecDocument document = taskService.currentDocument(taskId);
        return ApiResponse.ok(
                impactService.preview(taskId, request.tableName(), request.etl(), document),
                TraceIdFilter.currentTraceId());
    }

    /**
     * 影响预览请求。
     *
     * @param tableName 表名（裸名或 {@code db.table}，与任务配置里的源表匹配）
     * @param etl       草稿配置；传 null 表示"这次要关掉 ETL"
     */
    public record ImpactPreviewRequest(
            @jakarta.validation.constraints.NotBlank(message = "必须指定表")
            String tableName,
            com.dataark.server.task.spec.EtlTableConfig etl) {
    }

    /**
     * 发布 ETL 规则（GL7 §6.3）：**显式选择存量数据怎么处理**。
     *
     * <p>四种策略：仅增量生效（会形成混合口径）/ 指定范围重算 / 全量重算 / 暂不发布（默认）。
     * 高风险变更（过滤条件、sequence 等）必须 `acknowledgeHighRisk=true` 才能发布。
     */
    @PostMapping("/tasks/{taskId}/publish")
    public ApiResponse<EtlPublishService.PublishView> publish(
            @PathVariable String taskId,
            @RequestBody(required = false) EtlPublishService.PublishRequest request,
            java.security.Principal principal) {
        gate.requireEnabled();
        EtlPublishService.PublishRequest body = request == null
                ? new EtlPublishService.PublishRequest(null, null, null, null, null, null)
                : request;
        return ApiResponse.ok(publishService.publish(taskId, body,
                principal == null ? "unknown" : principal.getName()), TraceIdFilter.currentTraceId());
    }

    /** 发布预览：只看变更与风险，不落记录（向导第一步）。 */
    @GetMapping("/tasks/{taskId}/publish-preview")
    public ApiResponse<EtlPublishService.PublishView> publishPreview(@PathVariable String taskId) {
        gate.requireEnabled();
        return ApiResponse.ok(publishService.preview(taskId), TraceIdFilter.currentTraceId());
    }

    /** 任务当前的「混合口径」状态（详情页常驻提示，含"这是近似判断"的限制说明）。 */
    @GetMapping("/tasks/{taskId}/publish-state")
    public ApiResponse<EtlPublishService.StateView> publishState(@PathVariable String taskId) {
        gate.requireEnabled();
        return ApiResponse.ok(publishService.state(taskId), TraceIdFilter.currentTraceId());
    }

    /** 发布历史（审计：谁、何时、按什么策略）。 */
    @GetMapping("/tasks/{taskId}/publishes")
    public ApiResponse<java.util.List<EtlPublishRecord>> publishes(@PathVariable String taskId) {
        gate.requireEnabled();
        return ApiResponse.ok(publishService.history(taskId), TraceIdFilter.currentTraceId());
    }

    /** 能力清单响应。 */
    public record Capabilities(boolean enabled,
                               List<FunctionView> functions,
                               List<String> types,
                               Limits limits,
                               List<ForbiddenView> forbidden,
                               SqlCapability sql) {
    }

    /** SQL 模式能力边界：前端只展示这里返回的语法与禁止项。 */
    public record SqlCapability(boolean enabled, String syntax, List<ForbiddenView> forbidden) {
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
