package com.dataark.server.reconcile;

import com.dataark.server.common.api.ApiResponse;
import com.dataark.server.common.web.TraceIdFilter;
import com.dataark.server.reconcile.dto.CreateReconcileRequest;
import com.dataark.server.reconcile.dto.ReconcileDiffView;
import com.dataark.server.reconcile.dto.ReconcileJobView;
import com.dataark.server.reconcile.dto.ReconcileShardView;
import jakarta.validation.Valid;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * 数据核对 API（T008）。
 *
 * <p>语义：
 * <ul>
 *   <li>创建时校验列（组合键必须都在字段映射里，且必须包含在比对列里）；</li>
 *   <li>启动后异步执行：两侧各扫一次做集合比对；</li>
 *   <li>结果把数量、缺失键、多余键、字段差异**分开**返回，并给出可复现样本；</li>
 *   <li>超过扫描上限时 {@code truncated=true}，文案明确写「未完整核对」。</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/v1")
public class ReconcileController {

    private final ReconcileService reconcileService;

    public ReconcileController(ReconcileService reconcileService) {
        this.reconcileService = reconcileService;
    }

    @GetMapping("/tasks/{taskId}/reconciliations")
    public ApiResponse<List<ReconcileJobView>> list(@PathVariable String taskId) {
        return ApiResponse.ok(reconcileService.list(taskId), traceId());
    }

    @PostMapping("/tasks/{taskId}/reconciliations")
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<ReconcileJobView> create(
            @PathVariable String taskId,
            @Valid @RequestBody CreateReconcileRequest request) {
        return ApiResponse.ok(reconcileService.create(taskId, request), traceId());
    }

    @GetMapping("/reconciliations/{jobId}")
    public ApiResponse<ReconcileJobView> get(@PathVariable String jobId) {
        return ApiResponse.ok(reconcileService.get(jobId), traceId());
    }

    @PostMapping("/reconciliations/{jobId}/start")
    public ApiResponse<ReconcileJobView> start(@PathVariable String jobId) {
        return ApiResponse.ok(reconcileService.start(jobId), traceId());
    }

    /**
     * 断点续跑（B21）：只重跑未成功的分片，成功片的统计与样本保留。
     *
     * <p>与 {@code /start} 的区别：start = 全部重来；retry = 接着上次跑完。
     */
    @PostMapping("/reconciliations/{jobId}/retry")
    public ApiResponse<ReconcileJobView> retry(@PathVariable String jobId) {
        return ApiResponse.ok(reconcileService.retry(jobId), traceId());
    }

    /** 分片进度与结果（B21）；单片核对的作业返回一个 shardIndex=0 的片。 */
    @GetMapping("/reconciliations/{jobId}/shards")
    public ApiResponse<List<ReconcileShardView>> shards(@PathVariable String jobId) {
        return ApiResponse.ok(reconcileService.shards(jobId), traceId());
    }

    /**
     * 表结构差异明细（B22）：缺列/类型族不同为 ERROR，容量收窄为 WARNING。
     *
     * <p>与数据差异分开接口：schema 差异是「每张表一次」的结论，不分片，
     * 且需要展示两侧类型原文，塞进数据差异列表会混淆两类问题。
     */
    @GetMapping("/reconciliations/{jobId}/schema-diffs")
    public ApiResponse<List<SchemaComparator.Finding>> schemaDiffs(@PathVariable String jobId) {
        return ApiResponse.ok(reconcileService.schemaDiffs(jobId), traceId());
    }

    /** 差异样本：kind 可筛选 MISSING / EXTRA / FIELD。 */
    @GetMapping("/reconciliations/{jobId}/diffs")
    public ApiResponse<List<ReconcileDiffView>> diffs(
            @PathVariable String jobId,
            @RequestParam(required = false) String kind,
            @RequestParam(defaultValue = "100") int limit) {
        return ApiResponse.ok(reconcileService.diffs(jobId, kind, limit), traceId());
    }

    /**
     * 全表残留扫描（P4）：**不看分片边界**，找目标端有、源端没有的键。
     *
     * <p>为什么需要它：分片核对的 `extraKeys` 只覆盖各片谓词之内。收紧过滤条件或改过范围列之后，
     * 边界外的残留行永远不会被发现——而它们正是"该删没删"的那批数据。
     *
     * <p>**只读**：不删任何数据；真要清理仍走既有 B29 两步确认（并受共享表护栏约束）。
     */
    @GetMapping("/reconciliations/{jobId}/residual-scan")
    public ApiResponse<ExtraKeyScan> residualScan(
            @PathVariable String jobId,
            @RequestParam(defaultValue = "1000") int limit) {
        return ApiResponse.ok(reconcileService.scanExtraKeysFullTable(jobId, limit), traceId());
    }

    private String traceId() {
        return TraceIdFilter.currentTraceId();
    }
}
