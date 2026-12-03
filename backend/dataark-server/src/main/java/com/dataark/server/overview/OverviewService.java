package com.dataark.server.overview;

import com.dataark.server.backfill.BackfillJobRecord;
import com.dataark.server.backfill.BackfillRepository;
import com.dataark.server.datasource.DataSourceRecord;
import com.dataark.server.datasource.DataSourceRepository;
import com.dataark.server.datasource.DataSourceStatus;
import com.dataark.server.datasource.DataSourceType;
import com.dataark.server.overview.dto.OverviewSummary;
import com.dataark.server.reconcile.ReconcileJobRecord;
import com.dataark.server.reconcile.ReconcileRepository;
import com.dataark.server.task.TaskRecord;
import com.dataark.server.task.TaskRepository;
import com.dataark.server.task.run.CapacityView;
import com.dataark.server.task.run.RunRecord;
import com.dataark.server.task.run.RunRepository;
import com.dataark.server.task.run.RunStatus;
import com.dataark.server.task.run.TaskRunService;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;

/**
 * 运行总览聚合（V0.3.0，只读）。
 *
 * <p>三条实现原则：
 * <ol>
 *   <li><b>只用平台元数据</b>：任务/运行/核对/补数/数据源表，全部带 LIMIT 或聚合 SQL，
 *       绝不为了一个卡片去扫 MySQL/Doris 业务大表；</li>
 *   <li><b>指标失败独立降级</b>：容量、核对任一取不到，只把对应区块标成 {@code NOT_AVAILABLE}，
 *       不拖垮整页；</li>
 *   <li><b>没有来源就不给数</b>：处理行数、CDC 延迟、吞吐趋势在 {@code sync_task_run} 里没有对应
 *       列，一律返回 {@code value=null} + {@code NOT_AVAILABLE} + reason。</li>
 * </ol>
 */
@Service
public class OverviewService {

    private static final Set<RunStatus> RUNNING_STATUSES =
            Set.of(RunStatus.SUBMITTING, RunStatus.RUNNING, RunStatus.STOPPING);
    private static final int LIST_LIMIT = 10;

    private final TaskRepository taskRepository;
    private final DataSourceRepository dataSourceRepository;
    private final RunRepository runRepository;
    private final ReconcileRepository reconcileRepository;
    private final BackfillRepository backfillRepository;
    private final TaskRunService runService;
    private final com.dataark.server.task.run.RunMetricSampleRepository sampleRepository;
    private final com.dataark.server.task.run.MetricsCollectionHealth metricsHealth;
    private final CapacityProbeCache capacityCache;

    public OverviewService(
            TaskRepository taskRepository,
            DataSourceRepository dataSourceRepository,
            RunRepository runRepository,
            ReconcileRepository reconcileRepository,
            BackfillRepository backfillRepository,
            TaskRunService runService,
            com.dataark.server.task.run.RunMetricSampleRepository sampleRepository,
            com.dataark.server.task.run.MetricsCollectionHealth metricsHealth,
            CapacityProbeCache capacityCache) {
        this.taskRepository = taskRepository;
        this.dataSourceRepository = dataSourceRepository;
        this.runRepository = runRepository;
        this.reconcileRepository = reconcileRepository;
        this.backfillRepository = backfillRepository;
        this.runService = runService;
        this.sampleRepository = sampleRepository;
        this.metricsHealth = metricsHealth;
        this.capacityCache = capacityCache;
    }

    /** 校验并归一化窗口参数；非法值退回 24h（总览不该因为参数写错就 500）。 */
    public static Duration parseWindow(String window) {
        if (window == null || window.isBlank()) {
            return Duration.ofHours(24);
        }
        String w = window.trim().toLowerCase();
        try {
            if (w.endsWith("h")) {
                return Duration.ofHours(Long.parseLong(w.substring(0, w.length() - 1)));
            }
            if (w.endsWith("d")) {
                return Duration.ofDays(Long.parseLong(w.substring(0, w.length() - 1)));
            }
        } catch (NumberFormatException ignored) {
            // 落到下面的默认值
        }
        return Duration.ofHours(24);
    }

    public OverviewSummary summary(String window) {
        Duration span = parseWindow(window);
        Instant now = Instant.now();
        Instant since = now.minus(span);

        List<TaskRecord> tasks = taskRepository.findAll();
        List<DataSourceRecord> datasources = dataSourceRepository.findAll();
        List<RunRecord> latestRuns = runRepository.findLatestPerTask();

        Map<String, String> taskNames = new HashMap<>();
        for (TaskRecord task : tasks) {
            taskNames.put(task.id(), task.name());
        }

        OverviewSummary.TaskStats taskStats = taskStats(tasks, latestRuns);
        List<OverviewSummary.AbnormalTask> abnormal = abnormalTasks(latestRuns, taskNames);
        // 容量只查一次：查两次可能拿到不同的 slot 快照，页面上的"数值"和"状态"会自相矛盾
        CapacityProbe probe = capacityProbe();

        return new OverviewSummary(
                now,
                latestDataAsOf(),
                window == null || window.isBlank() ? "24h" : window.trim(),
                taskStats,
                abnormal.size(),
                datasourceStats(datasources),
                reconcileStats(since),
                backfillStats(since),
                probe.view(),
                probe.state(),
                metrics(span),
                collectionHealth(),
                recentRuns(latestRuns, taskNames),
                abnormal,
                recentReconciliations(),
                recentBackfills());
    }

    /**
     * 最近一条指标采样的时间；没有采样（或读失败）返回 {@code null}。
     *
     * <p>界面用它显示"数据时间"，与 {@code collectedAt}（本次聚合时间）分开。
     * 读失败不抛：这个字段只用于提示新旧，不该让整页 500。
     */
    private Instant latestDataAsOf() {
        try {
            return sampleRepository.latestSampledAt().orElse(null);
        } catch (RuntimeException ex) {
            return null;
        }
    }

    /**
     * 一次容量查询的结果：数值与状态必须同源。
     *
     * <p>走 3 秒合并缓存（{@link CapacityProbeCache}）：总览自动刷新后调用量按在线人数放大，
     * 而每次容量查询要打两次 Flink REST。缓存只用于展示，提交准入走实时数据。
     */
    private CapacityProbe capacityProbe() {
        return capacityCache.get(() -> {
            try {
                CapacityView view = runService.capacity();
                return new CapacityProbe(view, view.configured() ? "OK" : "NOT_CONFIGURED");
            } catch (RuntimeException ex) {
                return new CapacityProbe(null, "NOT_AVAILABLE");
            }
        });
    }

    /**
     * 任务计数：一个任务只算一次。
     *
     * <p>`failed` 与异常任务同口径（最近一次运行失败），避免"异常 1 个但失败任务 2 个"这类自相矛盾。
     */
    private OverviewSummary.TaskStats taskStats(List<TaskRecord> tasks, List<RunRecord> latestRuns) {
        int running = 0;
        int queued = 0;
        int failed = 0;
        for (RunRecord run : latestRuns) {
            if (RUNNING_STATUSES.contains(run.status())) {
                running++;
            } else if (run.status() == RunStatus.QUEUED) {
                queued++;
            } else if (run.status() == RunStatus.FAILED) {
                failed++;
            }
        }
        int total = tasks.size();
        int stopped = Math.max(0, total - running - queued - failed);
        return new OverviewSummary.TaskStats(total, running, queued, failed, stopped);
    }

    private List<OverviewSummary.AbnormalTask> abnormalTasks(
            List<RunRecord> latestRuns, Map<String, String> taskNames) {
        return latestRuns.stream()
                .filter(run -> run.status() == RunStatus.FAILED)
                .limit(LIST_LIMIT)
                .map(run -> new OverviewSummary.AbnormalTask(
                        run.taskId(),
                        taskNames.getOrDefault(run.taskId(), run.taskId()),
                        run.status().name(),
                        run.updatedAt(),
                        run.message()))
                .toList();
    }

    private OverviewSummary.DatasourceStats datasourceStats(List<DataSourceRecord> datasources) {
        int mysql = 0;
        int doris = 0;
        int up = 0;
        int down = 0;
        int unknown = 0;
        for (DataSourceRecord ds : datasources) {
            if (ds.type() == DataSourceType.MYSQL) {
                mysql++;
            } else if (ds.type() == DataSourceType.DORIS) {
                doris++;
            }
            if (ds.status() == DataSourceStatus.UP) {
                up++;
            } else if (ds.status() == DataSourceStatus.DOWN) {
                down++;
            } else {
                unknown++;
            }
        }
        return new OverviewSummary.DatasourceStats(datasources.size(), mysql, doris, up, down, unknown);
    }

    private OverviewSummary.ReconcileStats reconcileStats(Instant since) {
        try {
            ReconcileRepository.FinishedCounts counts = reconcileRepository.countFinishedSince(since);
            return new OverviewSummary.ReconcileStats(
                    counts.checked(), counts.passed(), counts.failed(), counts.lastFinishedAt(), "OK");
        } catch (RuntimeException ex) {
            // 核对表读失败只降级这一块，不影响任务/资源
            return new OverviewSummary.ReconcileStats(null, null, null, null, "NOT_AVAILABLE");
        }
    }

    private OverviewSummary.BackfillStats backfillStats(Instant since) {
        try {
            return new OverviewSummary.BackfillStats(
                    backfillRepository.countActive(), backfillRepository.sumFailedShardsSince(since), "OK");
        } catch (RuntimeException ex) {
            return new OverviewSummary.BackfillStats(null, null, "NOT_AVAILABLE");
        }
    }

    /**
     * 指标区块：采样表是唯一数据源，没有采样就显式"未接入"。
     *
     * <p>三个指标现在都来自 {@code sync_run_metric_sample}（每 30s 一条），
     * 因此都有真实来源与采集时间，不再需要"未接入"的占位实现。
     */
    private OverviewSummary.Metrics metrics(Duration span) {
        Instant since = Instant.now().minus(span);
        return new OverviewSummary.Metrics(
                processedRows(since), cdcLag(), throughputTrend(since), checkpointDuration(), backpressure());
    }

    /**
     * 窗口内处理量 = 采样表 rows_delta 之和。
     *
     * <p>口径：**Source 读到的记录数增量**。不是"新增目标行数"，也不是"Doris 落库成功行数"——
     * 界面上必须这么写，否则会被拿去做对账。
     */
    private OverviewSummary.MetricValue processedRows(Instant since) {
        try {
            if (!sampleRepository.hasSampleSince(since)) {
                return new OverviewSummary.MetricValue(null, "NOT_AVAILABLE", "rows", "source_reads_window",
                        "窗口内还没有指标采样：需要作业处于运行中且引擎 REST 可访问");
            }
            long rows = sampleRepository.sumRowsSince(since);
            return new OverviewSummary.MetricValue(rows, "OK", "rows", "source_reads_window",
                    "窗口内各次采样之间 Source 读取行数的增量之和（不含作业历史累计）");
        } catch (RuntimeException ex) {
            return new OverviewSummary.MetricValue(null, "NOT_AVAILABLE", "rows", "source_reads_window",
                    "采样数据读取失败");
        }
    }

    /**
     * 增量延迟 = 最近一次采样的 CDC currentFetchEventTimeLag（毫秒转秒）。
     *
     * <p>取最近一次而不是窗口平均：延迟要回答"此刻能不能接受"，
     * 历史平均会把一次 30s 的卡顿稀释成几毫秒，看起来永远健康。
     */
    private OverviewSummary.MetricValue cdcLag() {
        try {
            java.util.Optional<Long> lag = sampleRepository.findLatestLagMs();
            if (lag.isEmpty()) {
                return new OverviewSummary.MetricValue(null, "NOT_AVAILABLE", "seconds", "cdc_fetch_lag",
                        "尚未采集到 CDC 延迟：源算子未暴露 currentFetchEventTimeLag 或作业未运行");
            }
            double seconds = Math.round(lag.get() / 100.0) / 10.0;
            return new OverviewSummary.MetricValue(seconds, "OK", "seconds", "cdc_fetch_lag",
                    "CDC 源算子最近一次采样的 currentFetchEventTimeLag（当前时间 - 最近事件时间）");
        } catch (RuntimeException ex) {
            return new OverviewSummary.MetricValue(null, "NOT_AVAILABLE", "seconds", "cdc_fetch_lag",
                    "延迟采样读取失败");
        }
    }

    /** 采集健康：把"采集静默失败"这件事显式暴露给首页。 */
    private OverviewSummary.CollectionHealth collectionHealth() {
        return new OverviewSummary.CollectionHealth(
                metricsHealth.state().name(),
                metricsHealth.consecutiveFailures(),
                metricsHealth.lastSuccessAt(),
                metricsHealth.lastError());
    }

    /** 最近一次 checkpoint 耗时（毫秒）；没有则为"尚无数据"，不按 0 处理。 */
    private OverviewSummary.MetricValue checkpointDuration() {
        try {
            var value = sampleRepository.findLatestCheckpointMs();
            if (value.isEmpty()) {
                return new OverviewSummary.MetricValue(null, "NOT_AVAILABLE", "ms", "last_checkpoint_duration",
                        "作业尚未完成过 checkpoint（Flink 此时返回 -1，已按未采集处理）");
            }
            return new OverviewSummary.MetricValue(value.get(), "OK", "ms", "last_checkpoint_duration",
                    "最近一次完成的 checkpoint 耗时；持续变长说明状态变大或存储变慢");
        } catch (RuntimeException ex) {
            return new OverviewSummary.MetricValue(null, "NOT_AVAILABLE", "ms", "last_checkpoint_duration",
                    "checkpoint 采样读取失败");
        }
    }

    /**
     * 源算子软背压时长（毫秒，最近一次采样）。
     *
     * <p>0 是有效值（当前无背压），因此判空用 isEmpty 而不是"等于 0"。
     */
    private OverviewSummary.MetricValue backpressure() {
        try {
            var value = sampleRepository.findLatestBackpressureMs();
            if (value.isEmpty()) {
                return new OverviewSummary.MetricValue(null, "NOT_AVAILABLE", "ms", "source_backpressure",
                        "尚未采集到背压读数：源算子未暴露 maxSoftBackPressureTimeMs");
            }
            return new OverviewSummary.MetricValue(value.get(), "OK", "ms", "source_backpressure",
                    "源算子在最近采样窗口内处于软背压的毫秒数，0 表示无背压");
        } catch (RuntimeException ex) {
            return new OverviewSummary.MetricValue(null, "NOT_AVAILABLE", "ms", "source_backpressure",
                    "背压采样读取失败");
        }
    }

    /**
     * 吞吐趋势：按小时汇总 rows_delta。
     *
     * <p>没有采样的整点不补 0：补 0 会画出一条"假掉底"的曲线，看起来像同步中断。
     */
    private OverviewSummary.Trend throughputTrend(Instant since) {
        try {
            java.util.List<com.dataark.server.task.run.RunMetricSampleRepository.ThroughputPoint> points =
                    sampleRepository.throughputByHour(since);
            if (points.isEmpty()) {
                return new OverviewSummary.Trend("NOT_AVAILABLE", List.of(),
                        "窗口内没有吞吐采样（需作业运行并完成至少两次采集）");
            }
            return new OverviewSummary.Trend("OK",
                    points.stream().map(p -> new OverviewSummary.TrendPoint(p.bucket(), p.rows())).toList(),
                    "按小时聚合的 Source 读取行数增量");
        } catch (RuntimeException ex) {
            return new OverviewSummary.Trend("NOT_AVAILABLE", List.of(), "吞吐采样读取失败");
        }
    }

    private List<OverviewSummary.RunItem> recentRuns(List<RunRecord> latestRuns, Map<String, String> taskNames) {
        // 用"最新运行"而不是全量 run 表：一条 SQL 覆盖所有任务，且正是用户关心的当前态势
        return latestRuns.stream()
                .limit(LIST_LIMIT)
                .map(run -> new OverviewSummary.RunItem(
                        run.id(),
                        run.taskId(),
                        taskNames.getOrDefault(run.taskId(), run.taskId()),
                        run.status().name(),
                        run.trigger(),
                        run.message(),
                        run.createdAt(),
                        run.startedAt(),
                        run.endedAt()))
                .toList();
    }

    private List<OverviewSummary.ReconcileItem> recentReconciliations() {
        try {
            List<ReconcileJobRecord> jobs = reconcileRepository.findRecent(LIST_LIMIT);
            return jobs.stream()
                    .map(job -> new OverviewSummary.ReconcileItem(
                            job.id(), job.taskId(), job.taskName(), job.status().name(), job.endedAt()))
                    .toList();
        } catch (RuntimeException ex) {
            return List.of();
        }
    }

    private List<OverviewSummary.BackfillItem> recentBackfills() {
        try {
            List<BackfillJobRecord> jobs = backfillRepository.findRecent(LIST_LIMIT);
            return jobs.stream()
                    .map(job -> new OverviewSummary.BackfillItem(
                            job.id(), job.taskId(), null, job.status().name(), job.updatedAt()))
                    .toList();
        } catch (RuntimeException ex) {
            return List.of();
        }
    }

    /**
     * 跨任务运行列表（运维中心 → 运行日志）。
     *
     * @param limit  已由调用方收敛到 1..200
     * @param taskId 可选过滤
     * @param status 可选过滤
     */
    public List<OverviewSummary.RunItem> listRuns(int limit, String taskId, String status) {
        Map<String, String> names = new HashMap<>();
        for (TaskRecord task : taskRepository.findAll()) {
            names.put(task.id(), task.name());
        }
        return runRepository.findRecent(limit, taskId, status).stream()
                .map(run -> new OverviewSummary.RunItem(
                        run.id(),
                        run.taskId(),
                        names.getOrDefault(run.taskId(), run.taskId()),
                        run.status().name(),
                        run.trigger(),
                        run.message(),
                        run.createdAt(),
                        run.startedAt(),
                        run.endedAt()))
                .toList();
    }
}
