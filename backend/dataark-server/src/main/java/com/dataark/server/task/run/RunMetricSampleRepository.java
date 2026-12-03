package com.dataark.server.task.run;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 运行指标采样持久化（V0.3.0）。
 *
 * <p>只做三件事：写入一条采样、取某 run 的上一条采样（算增量）、按时间窗聚合。
 * 刻意保持窄接口——采样表会随时间增长，查询必须都带时间窗或 LIMIT。
 */
@Repository
public class RunMetricSampleRepository {

    private final JdbcTemplate jdbcTemplate;

    public RunMetricSampleRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /** 一条采样。 */
    public record Sample(
            String runId,
            String taskId,
            Instant sampledAt,
            Long sourceReads,
            Long sinkWrites,
            Long rowsDelta,
            Long cdcLagMs,
            Long checkpointDurationMs,
            Long backpressureMs) {
    }

    /** 按小时聚合的吞吐点。 */
    public record ThroughputPoint(Instant bucket, long rows) {
    }

    public void insert(Sample sample) {
        jdbcTemplate.update("""
                INSERT INTO sync_run_metric_sample
                    (run_id, task_id, sampled_at, source_reads, sink_writes, rows_delta, cdc_lag_ms,
                     checkpoint_duration_ms, backpressure_ms)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                sample.runId(),
                sample.taskId(),
                sample.sampledAt().toString(),
                sample.sourceReads(),
                sample.sinkWrites(),
                sample.rowsDelta(),
                sample.cdcLagMs(),
                sample.checkpointDurationMs(),
                sample.backpressureMs());
    }

    /** 该 run 的上一条采样（用于算增量）；没有则空。 */
    public Optional<Sample> findLatest(String runId) {
        return jdbcTemplate.query("""
                        SELECT run_id, task_id, sampled_at, source_reads, sink_writes, rows_delta, cdc_lag_ms,
                               checkpoint_duration_ms, backpressure_ms
                          FROM sync_run_metric_sample
                         WHERE run_id = ?
                         ORDER BY sampled_at DESC, id DESC
                         LIMIT 1
                        """,
                (rs, rowNum) -> map(rs),
                runId).stream().findFirst();
    }

    /**
     * 最近一次**有延迟读数**的采样。
     *
     * <p>取最大而不是平均：延迟是"最慢的那个 subtask"决定用户感受，
     * 平均会把一次 30s 的卡顿稀释成几毫秒。
     */
    public Optional<Long> findLatestLagMs() {
        return jdbcTemplate.query(
                        "SELECT cdc_lag_ms FROM sync_run_metric_sample WHERE cdc_lag_ms IS NOT NULL "
                                + "ORDER BY sampled_at DESC, id DESC LIMIT 1",
                        (rs, rowNum) -> rs.getLong(1))
                .stream().findFirst();
    }

    /**
     * 最近一条采样的时间（不限 run）。
     *
     * <p>用途：告诉界面**数据本身是什么时候的**，与"页面刚刚请求过"区分开。
     * 自动刷新之后如果不显示这个时间，一个停止采集的页面会一直看起来是活的。
     *
     * <p>走 `ix_run_metric_sampled_at` 索引，只取一行，代价与一次计数相当。
     */
    public Optional<Instant> latestSampledAt() {
        return jdbcTemplate.query(
                        "SELECT sampled_at FROM sync_run_metric_sample "
                                + "ORDER BY sampled_at DESC, id DESC LIMIT 1",
                        (rs, rowNum) -> Instant.parse(rs.getString(1)))
                .stream().findFirst();
    }

    public Optional<Instant> findLatestLagAt() {
        return jdbcTemplate.query(
                        "SELECT sampled_at FROM sync_run_metric_sample WHERE cdc_lag_ms IS NOT NULL "
                                + "ORDER BY sampled_at DESC, id DESC LIMIT 1",
                        (rs, rowNum) -> Instant.parse(rs.getString(1)))
                .stream().findFirst();
    }

    /**
     * 按小时汇总窗口内的吞吐（SUM(rows_delta)）。
     *
     * <p>没有采样的整点不补 0：补 0 会让曲线出现"假的掉底"，看起来像同步中断。
     */
    public List<ThroughputPoint> throughputByHour(Instant since) {
        return jdbcTemplate.query("""
                SELECT strftime('%Y-%m-%dT%H:00:00Z', sampled_at) AS bucket,
                       COALESCE(SUM(rows_delta), 0) AS rows
                  FROM sync_run_metric_sample
                 WHERE sampled_at >= ?
                 GROUP BY bucket
                 ORDER BY bucket
                """,
                (rs, rowNum) -> new ThroughputPoint(Instant.parse(rs.getString("bucket")), rs.getLong("rows")),
                since.toString());
    }

    /** 窗口内总处理量（SUM(rows_delta)）；没有采样返回 0 由上层判断是否算"已接入"。 */
    public long sumRowsSince(Instant since) {
        Long total = jdbcTemplate.queryForObject(
                "SELECT COALESCE(SUM(rows_delta), 0) FROM sync_run_metric_sample WHERE sampled_at >= ?",
                Long.class, since.toString());
        return total == null ? 0L : total;
    }

    /** 最近一次有 checkpoint 时长的采样。 */
    public Optional<Long> findLatestCheckpointMs() {
        return jdbcTemplate.query(
                        "SELECT checkpoint_duration_ms FROM sync_run_metric_sample "
                                + "WHERE checkpoint_duration_ms IS NOT NULL ORDER BY sampled_at DESC, id DESC LIMIT 1",
                        (rs, rowNum) -> rs.getLong(1))
                .stream().findFirst();
    }

    /** 最近一次有背压读数的采样（0 是有效值，表示当前无背压）。 */
    public Optional<Long> findLatestBackpressureMs() {
        return jdbcTemplate.query(
                        "SELECT backpressure_ms FROM sync_run_metric_sample "
                                + "WHERE backpressure_ms IS NOT NULL ORDER BY sampled_at DESC, id DESC LIMIT 1",
                        (rs, rowNum) -> rs.getLong(1))
                .stream().findFirst();
    }

    // ------------------------------------------------------------------ 按任务维度（V0.3.2）

    /**
     * 某任务在窗口内的处理量（SUM(rows_delta)）。
     *
     * <p>口径与总览的 processedRows 完全一致（ADR-0049）：**窗口内 Source 读取行数的增量**，
     * 既不是"新增目标行数"，也不是 Doris 落库成功数。
     */
    public long sumRowsSince(String taskId, Instant since) {
        Long total = jdbcTemplate.queryForObject(
                "SELECT COALESCE(SUM(rows_delta), 0) FROM sync_run_metric_sample "
                        + "WHERE task_id = ? AND sampled_at >= ?",
                Long.class, taskId, since.toString());
        return total == null ? 0L : total;
    }

    /** 某任务最近一次有效延迟读数（毫秒）。 */
    public Optional<Long> findLatestLagMs(String taskId) {
        return jdbcTemplate.query(
                        "SELECT cdc_lag_ms FROM sync_run_metric_sample "
                                + "WHERE task_id = ? AND cdc_lag_ms IS NOT NULL "
                                + "ORDER BY sampled_at DESC, id DESC LIMIT 1",
                        (rs, rowNum) -> rs.getLong(1),
                        taskId)
                .stream().findFirst();
    }

    /** 某任务最近一次有效延迟的采样时间（用来判断读数是否已经过时）。 */
    public Optional<Instant> findLatestLagAt(String taskId) {
        return jdbcTemplate.query(
                        "SELECT sampled_at FROM sync_run_metric_sample "
                                + "WHERE task_id = ? AND cdc_lag_ms IS NOT NULL "
                                + "ORDER BY sampled_at DESC, id DESC LIMIT 1",
                        (rs, rowNum) -> Instant.parse(rs.getString(1)),
                        taskId)
                .stream().findFirst();
    }

    /** 某任务最近一次 checkpoint 耗时（毫秒）。 */
    public Optional<Long> findLatestCheckpointMs(String taskId) {
        return jdbcTemplate.query(
                        "SELECT checkpoint_duration_ms FROM sync_run_metric_sample "
                                + "WHERE task_id = ? AND checkpoint_duration_ms IS NOT NULL "
                                + "ORDER BY sampled_at DESC, id DESC LIMIT 1",
                        (rs, rowNum) -> rs.getLong(1),
                        taskId)
                .stream().findFirst();
    }

    /** 某任务窗口内是否有采样（区分"确实 0 行"与"没采集"）。 */
    public boolean hasSampleSince(String taskId, Instant since) {
        Integer n = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM sync_run_metric_sample WHERE task_id = ? AND sampled_at >= ?",
                Integer.class, taskId, since.toString());
        return n != null && n > 0;
    }

    /** 某任务按小时汇总的吞吐（同 {@link #throughputByHour(Instant)}，只是限定任务）。 */
    public List<ThroughputPoint> throughputByHour(String taskId, Instant since) {
        return jdbcTemplate.query("""
                SELECT strftime('%Y-%m-%dT%H:00:00Z', sampled_at) AS bucket,
                       COALESCE(SUM(rows_delta), 0) AS rows
                  FROM sync_run_metric_sample
                 WHERE task_id = ? AND sampled_at >= ?
                 GROUP BY bucket
                 ORDER BY bucket
                """,
                (rs, rowNum) -> new ThroughputPoint(Instant.parse(rs.getString("bucket")), rs.getLong("rows")),
                taskId, since.toString());
    }

    /** 窗口内是否有任何采样（区分"0 行"和"没采集"）。 */
    public boolean hasSampleSince(Instant since) {
        Integer n = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM sync_run_metric_sample WHERE sampled_at >= ?",
                Integer.class, since.toString());
        return n != null && n > 0;
    }

    /**
     * 清理过期采样。
     *
     * <p>采样每 30s 一条，一天就有近 3000 条/运行；不清理会无限增长。
     * 保留 7 天足够看趋势与排障。
     */
    public int deleteOlderThan(Instant before) {
        return jdbcTemplate.update("DELETE FROM sync_run_metric_sample WHERE sampled_at < ?", before.toString());
    }

    private static Sample map(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new Sample(
                rs.getString("run_id"),
                rs.getString("task_id"),
                Instant.parse(rs.getString("sampled_at")),
                nullableLong(rs, "source_reads"),
                nullableLong(rs, "sink_writes"),
                nullableLong(rs, "rows_delta"),
                nullableLong(rs, "cdc_lag_ms"),
                nullableLong(rs, "checkpoint_duration_ms"),
                nullableLong(rs, "backpressure_ms"));
    }

    /** SQLite INTEGER 小值经 getObject 可能是 Integer，统一用 getLong + wasNull。 */
    private static Long nullableLong(java.sql.ResultSet rs, String column) throws java.sql.SQLException {
        long value = rs.getLong(column);
        return rs.wasNull() ? null : value;
    }
}
