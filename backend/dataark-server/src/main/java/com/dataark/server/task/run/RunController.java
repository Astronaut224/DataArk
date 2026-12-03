package com.dataark.server.task.run;

import com.dataark.server.common.api.ApiResponse;
import com.dataark.server.common.web.TraceIdFilter;
import com.dataark.server.task.dto.RunView;
import com.dataark.server.task.dto.SubmitRequest;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * 任务运行 API（T006）：提交、恢复、状态刷新、停止/取消。
 *
 * <p>语义约定：
 * <ul>
 *   <li>一次提交/恢复 = 一条 run，绑定到不可变的任务版本；</li>
 *   <li>同一任务最多一个活跃 run（重复提交返回 409）；</li>
 *   <li>提交失败也会留下 FAILED run，便于排障，而不是只返回一个错误码；</li>
 *   <li>响应中不含 YAML、密码或连接串。</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/v1")
public class RunController {

    private final TaskRunService runService;
    private final SavepointService savepointService;

    public RunController(TaskRunService runService, SavepointService savepointService) {
        this.runService = runService;
        this.savepointService = savepointService;
    }

    /**
     * 某任务的保存点清单（B03）。
     *
     * <p>`inUse=true` 表示正被活跃运行使用，前端应禁用删除按钮。
     */
    @GetMapping("/tasks/{taskId}/savepoints")
    public ApiResponse<List<SavepointService.SavepointView>> savepoints(@PathVariable String taskId) {
        return ApiResponse.ok(savepointService.listByTask(taskId), traceId());
    }

    /** 所有可用保存点（供清理评估；不做自动清理，理由见 ADR-0028）。 */
    @GetMapping("/savepoints")
    public ApiResponse<List<SavepointService.SavepointView>> activeSavepoints() {
        return ApiResponse.ok(savepointService.listActive(), traceId());
    }

    /**
     * 删除一个保存点（B03）。
     *
     * <p>破坏性操作：由 Flink 的 {@code /savepoint-disposal} 执行；平台不会"先标记已删再祈祷"，
     * 拿不到删除结果就返回冲突并保留真实状态。
     */
    @DeleteMapping("/savepoints/{id}")
    public ApiResponse<SavepointService.SavepointView> deleteSavepoint(@PathVariable long id) {
        return ApiResponse.ok(savepointService.delete(id), traceId());
    }

    @GetMapping("/tasks/{taskId}/runs")
    public ApiResponse<List<RunView>> list(@PathVariable String taskId) {
        return ApiResponse.ok(runService.list(taskId), traceId());
    }

    /** 提交通前版本到 Flink 集群；body 可带 savepointPath（等价于恢复）。 */
    @PostMapping("/tasks/{taskId}/submit")
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<RunView> submit(
            @PathVariable String taskId, @RequestBody(required = false) SubmitRequest request) {
        String savepoint = request == null ? null : request.savepointPath();
        return ApiResponse.ok(runService.submit(taskId, savepoint), traceId());
    }

    /** 从保存点恢复（必须提供 savepointPath）。 */
    @PostMapping("/tasks/{taskId}/resume")
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<RunView> resume(
            @PathVariable String taskId, @RequestBody(required = false) SubmitRequest request) {
        String savepoint = request == null ? null : request.savepointPath();
        return ApiResponse.ok(runService.resume(taskId, savepoint), traceId());
    }

    @GetMapping("/runs/{runId}")
    public ApiResponse<RunView> get(@PathVariable String runId) {
        return ApiResponse.ok(runService.get(runId), traceId());
    }

    /** 查询 Flink REST 并落库（终态后不再查询）。 */
    @PostMapping("/runs/{runId}/refresh")
    public ApiResponse<RunView> refresh(@PathVariable String runId) {
        return ApiResponse.ok(runService.refresh(runId), traceId());
    }

    /** 当前活跃 run 列表（列表页状态标记用，不查询 Flink）。 */
    @GetMapping("/runs/active")
    public ApiResponse<List<RunView>> active() {
        return ApiResponse.ok(runService.listActive(), traceId());
    }

    /**
     * 某次运行的 checkpoint 状态（V0.3.1）。
     *
     * <p>读的是巡检采集到的快照，**不实时打 Flink**：详情页刷新不该依赖集群可用性，
     * 也不该因为用户点了刷新就给集群加压。需要最新值时由定时巡检（30 秒）更新。
     */
    @GetMapping("/runs/{runId}/checkpoints")
    public ApiResponse<com.dataark.server.task.dto.CheckpointView> checkpoints(@PathVariable String runId) {
        return ApiResponse.ok(runService.checkpointOf(runId), traceId());
    }

    /** 任务最近一次运行的 checkpoint 状态（任务详情页用，不必先知道 runId）。 */
    @GetMapping("/tasks/{taskId}/checkpoints")
    public ApiResponse<com.dataark.server.task.dto.CheckpointView> taskCheckpoints(@PathVariable String taskId) {
        return ApiResponse.ok(runService.latestCheckpointOf(taskId), traceId());
    }

    /**
     * 任务维度的实时指标（V0.3.2）：处理量 + CDC 延迟 + checkpoint 耗时 + 吞吐趋势。
     *
     * <p>窗口必须显式带上（默认 24h）：界面要写清楚"这是窗口内处理量"，
     * 否则用户会把 0 读成"这个任务从没同步过数据"。
     */
    @GetMapping("/tasks/{taskId}/metrics")
    public ApiResponse<com.dataark.server.task.dto.TaskMetricsView> taskMetrics(
            @PathVariable String taskId,
            @RequestParam(required = false) String window) {
        return ApiResponse.ok(runService.metricsOf(taskId, window), traceId());
    }

    /**
     * 有 checkpoint 异常的任务 id 列表（列表页红点）。
     *
     * <p>单独一个轻量接口，而不是给任务列表每行都塞 checkpoint：
     * 列表页一次请求就能拿到全部红点，避免 N+1。
     */
    @GetMapping("/tasks/checkpoint-alerts")
    public ApiResponse<List<String>> checkpointAlerts() {
        return ApiResponse.ok(runService.checkpointAlertTaskIds(), traceId());
    }

    /** 批量刷新所有活跃 run（运维巡检/前端刷新按钮）。 */
    @PostMapping("/runs/refresh")
    public ApiResponse<List<RunView>> refreshActive() {
        return ApiResponse.ok(runService.refreshActive(), traceId());
    }

    /** 集群容量与排队情况（B01：界面展示「为什么排队」）。 */
    @GetMapping("/engine/capacity")
    public ApiResponse<CapacityView> capacity() {
        return ApiResponse.ok(runService.capacity(), traceId());
    }

    /** 手动推进排队队列（不必等定时器；排障与测试用）。 */
    @PostMapping("/engine/queue/drain")
    public ApiResponse<Integer> drainQueue() {
        return ApiResponse.ok(runService.drainQueue(), traceId());
    }

    /** 手动重试排队中的运行：容量够就立即提交，不够则保持排队并返回原因。 */
    @PostMapping("/runs/{runId}/retry")
    public ApiResponse<RunView> retryQueued(@PathVariable String runId) {
        return ApiResponse.ok(runService.retryQueued(runId), traceId());
    }

    /** 优雅停止：触发保存点后停止（Flink 1.20 为 POST /jobs/{id}/stop）。 */
    @PostMapping("/runs/{runId}/stop")
    public ApiResponse<RunView> stop(@PathVariable String runId) {
        return ApiResponse.ok(runService.stop(runId), traceId());
    }

    /** 立即取消（不等保存点）。 */
    @PostMapping("/runs/{runId}/cancel")
    public ApiResponse<RunView> cancel(@PathVariable String runId) {
        return ApiResponse.ok(runService.cancel(runId), traceId());
    }

    private static String traceId() {
        return TraceIdFilter.currentTraceId();
    }
}
