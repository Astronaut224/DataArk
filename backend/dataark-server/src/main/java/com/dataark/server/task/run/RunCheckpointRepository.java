package com.dataark.server.task.run;

import com.dataark.engine.flink.CheckpointStatus;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 运行 checkpoint 状态持久化（V0.3.1）。
 *
 * <p>一个 run 一行（当前快照），不是时序——趋势看 V0.3.0 的
 * {@link RunMetricSampleRepository}，两者互补。
 *
 * <p>写入用 {@code ON CONFLICT(run_id) DO UPDATE}：采集每 30 秒跑一次，
 * "先查后插"会有竞态，upsert 一条语句既原子又少一次往返。
 */
@Repository
public class RunCheckpointRepository {

    private final JdbcTemplate jdbcTemplate;

    public RunCheckpointRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * 写入/覆盖某次运行的 checkpoint 快照。
     *
     * <p>计数用 {@code COALESCE(?, 列)} 保留上一次成功采集的值：
     * 一次 REST 抖动不该把已经采到的"完成 5 次"抹成空。
     */
    public void upsert(String runId, String taskId, CheckpointStatus status) {
        if (status == null) {
            return;
        }
        jdbcTemplate.update("""
                INSERT INTO sync_run_checkpoint (
                    run_id, task_id, completed, failed, restored, in_progress, total,
                    last_id, last_size_bytes, last_duration_ms, last_at, external_path, collected_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(run_id) DO UPDATE SET
                    task_id          = excluded.task_id,
                    completed        = COALESCE(excluded.completed,     completed),
                    failed           = COALESCE(excluded.failed,        failed),
                    restored         = COALESCE(excluded.restored,      restored),
                    in_progress      = excluded.in_progress,
                    total            = COALESCE(excluded.total,         total),
                    last_id          = COALESCE(excluded.last_id,       last_id),
                    last_size_bytes  = COALESCE(excluded.last_size_bytes,  last_size_bytes),
                    last_duration_ms = COALESCE(excluded.last_duration_ms, last_duration_ms),
                    last_at          = COALESCE(excluded.last_at,       last_at),
                    external_path    = COALESCE(excluded.external_path, external_path),
                    collected_at     = excluded.collected_at
                """,
                runId,
                taskId,
                status.completed(),
                status.failed(),
                status.restored(),
                status.inProgress(),
                status.total(),
                status.lastId(),
                status.lastSizeBytes(),
                status.lastDurationMs(),
                status.lastCompletedAt() == null ? null : status.lastCompletedAt().toString(),
                status.externalPath(),
                (status.collectedAt() == null ? Instant.now() : status.collectedAt()).toString());
    }

    /** 某次运行的 checkpoint 快照；没采过返回空。 */
    public Optional<CheckpointStatus> find(String runId) {
        List<CheckpointStatus> rows = jdbcTemplate.query("""
                SELECT completed, failed, restored, in_progress, total,
                       last_id, last_size_bytes, last_duration_ms, last_at, external_path, collected_at
                  FROM sync_run_checkpoint
                 WHERE run_id = ?
                """,
                (rs, rowNum) -> map(rs),
                runId);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    /** 任务最近一次运行的 checkpoint 快照（列表页/总览用，避免每行一次查询）。 */    public Optional<CheckpointStatus> findLatestForTask(String taskId) {
        List<CheckpointStatus> rows = jdbcTemplate.query("""
                SELECT completed, failed, restored, in_progress, total,
                       last_id, last_size_bytes, last_duration_ms, last_at, external_path, collected_at
                  FROM sync_run_checkpoint
                 WHERE task_id = ?
                 ORDER BY collected_at DESC
                 LIMIT 1
                """,
                (rs, rowNum) -> map(rs),
                taskId);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    /**
     * 有 checkpoint 异常的任务 id（V0.3.2 列表页红点）。
     *
     * <p>判定沿用 {@link CheckpointStatus#unhealthy()}（有失败且没成功过，或失败多于成功），
     * 但**只看每个任务最近一次运行**：历史失败不该让红点永久点亮。
     *
     * <p>SQL 里直接算，避免"取全部任务最新快照 → Java 过滤"那种 N 次查询。
     */
    public List<String> findFailingTaskIds() {
        return jdbcTemplate.query("""
                SELECT task_id
                  FROM sync_run_checkpoint c
                 WHERE c.collected_at = (
                         SELECT MAX(c2.collected_at) FROM sync_run_checkpoint c2 WHERE c2.task_id = c.task_id)
                   AND COALESCE(c.failed, 0) > 0
                   AND (COALESCE(c.completed, 0) = 0 OR COALESCE(c.failed, 0) > COALESCE(c.completed, 0))
                """,
                (rs, rowNum) -> rs.getString("task_id"));
    }

    private static CheckpointStatus map(ResultSet rs) throws SQLException {        return new CheckpointStatus(
                nullableLong(rs, "completed"),
                nullableLong(rs, "failed"),
                nullableLong(rs, "restored"),
                nullableLong(rs, "in_progress"),
                nullableLong(rs, "total"),
                nullableLong(rs, "last_id"),
                nullableLong(rs, "last_size_bytes"),
                nullableLong(rs, "last_duration_ms"),
                instantOrNull(rs.getString("last_at")),
                rs.getString("external_path"),
                instantOrNull(rs.getString("collected_at")));
    }

    /**
     * 读可空整数。
     *
     * <p>不能 {@code (Long) rs.getObject(...)}：SQLite 小整数会由驱动返回 {@code Integer}，
     * 强转抛 ClassCastException（V0.3.0 踩过一次，被上层 catch 吞掉后页面永远显示"未接入"）。
     */
    private static Long nullableLong(ResultSet rs, String column) throws SQLException {
        long value = rs.getLong(column);
        return rs.wasNull() ? null : value;
    }

    private static Instant instantOrNull(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(text.trim());
        } catch (RuntimeException e) {
            return null;
        }
    }
}
