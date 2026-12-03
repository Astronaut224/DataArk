package com.dataark.server.overview.dto;

import com.dataark.server.task.run.CapacityView;
import java.time.Instant;
import java.util.List;

/**
 * 运行总览聚合视图（只读）。
 *
 * <p><b>为什么所有指标都带 {@code state}</b>：总览的第一职责是"别骗人"。平台当前**没有**采集
 * 读取行数、CDC 延迟和吞吐采样（{@code sync_task_run} 里没有这类列），因此这些卡片必须返回
 * {@code value = null} + {@code state = NOT_AVAILABLE}，由界面显示"未接入"，而不是拿任务数、
 * upsert 行数或 0 冒充。
 *
 * <p>状态取值统一为：{@code OK}（有可靠来源）、{@code NOT_AVAILABLE}（平台未采集）、
 * {@code NOT_CONFIGURED}（引擎未配置）、{@code NOT_TESTED}（尚未检测）。
 *
 * @param collectedAt 本次聚合时间（界面显示"刷新于"）
 * @param dataAsOf    最近一条指标采样的时间（界面显示"数据时间"）；没有采样时为 null。
 *                    必须与 {@code collectedAt} 分开显示：自动刷新会让 {@code collectedAt}
 *                    每 10 秒前进一次，而 {@code dataAsOf} 可能已经停在几十分钟前——
 *                    只显示前者会让一个停止采集的页面看起来一直是活的。
 * @param window      统计窗口，如 {@code 24h}
 */
public record OverviewSummary(
        Instant collectedAt,
        Instant dataAsOf,
        String window,
        TaskStats tasks,
        Integer abnormalTaskCount,
        DatasourceStats datasources,
        ReconcileStats reconciliation,
        BackfillStats backfill,
        CapacityView capacity,
        String capacityState,
        Metrics metrics,
        CollectionHealth metricsCollection,
        List<RunItem> recentRuns,
        List<AbnormalTask> abnormalTasks,
        List<ReconcileItem> recentReconciliations,
        List<BackfillItem> recentBackfills) {

    /**
     * 任务计数。
     *
     * <p>口径（写进 docs/metrics/overview-metrics.md）：
     * <ul>
     *   <li>{@code running}：存在状态为 SUBMITTING/RUNNING/STOPPING 的运行记录的任务数（一任务计一次）</li>
     *   <li>{@code queued}：存在 QUEUED 运行记录的任务数</li>
     *   <li>{@code failed}：**最近一次运行**为 FAILED 的任务数（与 abnormalTaskCount 同口径，去重）</li>
     *   <li>{@code stopped}：其余任务（既没在跑、也没排队、最近也没失败）</li>
     * </ul>
     */
    public record TaskStats(int total, int running, int queued, int failed, int stopped) {
    }

    /** 数据源计数：按类型与最近一次检测状态。 */
    public record DatasourceStats(int total, int mysql, int doris, int up, int down, int unknown) {
    }

    /** 窗口内**已完成**的核对（PENDING/RUNNING 不算"已核对"）。 */
    public record ReconcileStats(Integer checked, Integer passed, Integer failed, Instant lastFinishedAt, String state) {
    }

    /** 补数：进行中的作业数与失败分片数。 */
    public record BackfillStats(Integer active, Integer failedShards, String state) {
    }

    /** 未接入的指标：value 恒为 null，state 说明原因。 */
    public record MetricValue(Object value, String state, String unit, String definition, String reason) {
    }

    /** 吞吐趋势：当前没有采样来源，points 为空。 */
    public record Trend(String state, List<TrendPoint> points, String reason) {
    }

    public record TrendPoint(Instant at, long rows) {
    }

    public record Metrics(
            MetricValue processedRows,
            MetricValue cdcLagSeconds,
            Trend throughputTrend,
            MetricValue checkpointDuration,
            MetricValue backpressure) {
    }

    /**
     * 指标采集自身的健康状态。
     *
     * @param state              OK / DEGRADED（连续失败）/ NOT_COLLECTING（引擎未配置）
     * @param consecutiveFailures 连续失败轮次
     * @param lastSuccessAt      最近一次成功采集时间（可能为 null）
     * @param lastError          最近一次失败原因（可能为 null）
     */
    public record CollectionHealth(
            String state,
            int consecutiveFailures,
            Instant lastSuccessAt,
            String lastError) {
    }

    public record RunItem(
            String id,
            String taskId,
            String taskName,
            String status,
            String trigger,
            String message,
            Instant createdAt,
            Instant startedAt,
            Instant endedAt) {
    }

    /** 异常任务：最近一次运行失败，需要人看。 */
    public record AbnormalTask(
            String taskId,
            String taskName,
            String lastRunStatus,
            Instant lastRunAt,
            String message) {
    }

    public record ReconcileItem(String jobId, String taskId, String taskName, String status, Instant finishedAt) {
    }

    public record BackfillItem(String jobId, String taskId, String taskName, String status, Instant updatedAt) {
    }
}
