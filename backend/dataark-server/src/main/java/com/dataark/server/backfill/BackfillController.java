package com.dataark.server.backfill;

import com.dataark.server.backfill.dto.BackfillJobView;
import com.dataark.server.backfill.dto.BackfillShardView;
import com.dataark.server.backfill.dto.CreateBackfillFromReconcileRequest;
import com.dataark.server.backfill.dto.CreateBackfillRequest;
import com.dataark.server.common.api.ApiResponse;
import com.dataark.server.common.web.TraceIdFilter;
import jakarta.validation.Valid;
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
 * 历史补数 API（T007）。
 *
 * <p>语义：
 * <ul>
 *   <li>创建时一次性规划分片并落库，执行只推进分片状态（可复现、可续跑）；</li>
 *   <li>只重试失败分片，已成功分片跳过；</li>
 *   <li>取消后未执行分片标记 SKIPPED，已完成分片保留（不会回滚已写入的数据）。</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/v1")
public class BackfillController {

    private final BackfillService backfillService;

    public BackfillController(BackfillService backfillService) {
        this.backfillService = backfillService;
    }

    @GetMapping("/tasks/{taskId}/backfills")
    public ApiResponse<List<BackfillJobView>> list(@PathVariable String taskId) {
        return ApiResponse.ok(backfillService.list(taskId), traceId());
    }

    @PostMapping("/tasks/{taskId}/backfills")
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<BackfillJobView> create(
            @PathVariable String taskId, @RequestBody CreateBackfillRequest request) {
        return ApiResponse.ok(backfillService.create(taskId, request), traceId());
    }

    /**
     * 按核对差异发起补数（B20 补数联动）。
     *
     * <p>语义见 {@link BackfillService#createFromReconcile}：创建后立即启动，
     * 并把「覆盖了哪些键、哪些差异补不了」写进返回的 message。
     */
    @PostMapping("/tasks/{taskId}/backfills/from-reconcile")
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<BackfillJobView> createFromReconcile(
            @PathVariable String taskId,
            @Valid @RequestBody CreateBackfillFromReconcileRequest request) {
        return ApiResponse.ok(backfillService.createFromReconcile(taskId, request), traceId());
    }

    @GetMapping("/backfills/{jobId}")
    public ApiResponse<BackfillJobView> get(@PathVariable String jobId) {
        return ApiResponse.ok(backfillService.get(jobId), traceId());
    }

    @GetMapping("/backfills/{jobId}/shards")
    public ApiResponse<List<BackfillShardView>> shards(@PathVariable String jobId) {
        return ApiResponse.ok(backfillService.shards(jobId), traceId());
    }

    @PostMapping("/backfills/{jobId}/start")
    public ApiResponse<BackfillJobView> start(@PathVariable String jobId) {
        return ApiResponse.ok(backfillService.start(jobId), traceId());
    }

    @PostMapping("/backfills/{jobId}/cancel")
    public ApiResponse<BackfillJobView> cancel(@PathVariable String jobId) {
        return ApiResponse.ok(backfillService.cancel(jobId), traceId());
    }

    @PostMapping("/backfills/{jobId}/retry-failed")
    public ApiResponse<BackfillJobView> retryFailed(@PathVariable String jobId) {
        return ApiResponse.ok(backfillService.retryFailed(jobId), traceId());
    }

    private static String traceId() {
        return TraceIdFilter.currentTraceId();
    }
}
