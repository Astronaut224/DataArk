package com.dataark.server.task.flinksql;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Flink SQL 运行记录持久化（独立于 {@code sync_task_run}）。 */
@Repository
public class FlinkSqlRunRepository {

    private static final String SELECT = """
            SELECT id, task_id, task_version, job_id, job_name, status, trigger_type, parallelism,
                   message, flink_state, cluster_id, cluster_rest_url, cluster_rpc_address,
                   cluster_rest_port, created_by, created_at, started_at, ended_at,
                   stop_requested_at, updated_at
              FROM flink_sql_run
            """;

    private final JdbcTemplate jdbcTemplate;

    public FlinkSqlRunRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public void insert(FlinkSqlRunRecord run) {
        jdbcTemplate.update(
                """
                INSERT INTO flink_sql_run (id, task_id, task_version, job_id, job_name, status,
                                            trigger_type, parallelism, message, flink_state,
                                            cluster_id, cluster_rest_url, cluster_rpc_address,
                                            cluster_rest_port, created_by, created_at, started_at,
                                            ended_at, stop_requested_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                run.id(), run.taskId(), run.taskVersion(), run.jobId(), run.jobName(),
                run.status().name(), run.trigger(), run.parallelism(), run.message(),
                run.flinkState(), run.clusterId(), run.clusterRestUrl(), run.clusterRpcAddress(),
                run.clusterRestPort(), run.createdBy(), run.createdAt().toString(),
                nullableInstant(run.startedAt()), nullableInstant(run.endedAt()),
                nullableInstant(run.stopRequestedAt()),
                run.updatedAt().toString());
    }

    public int update(FlinkSqlRunRecord run) {
        return jdbcTemplate.update(
                """
                UPDATE flink_sql_run
                   SET job_id = ?, status = ?, message = ?, flink_state = ?, cluster_id = ?,
                       cluster_rest_url = ?, cluster_rpc_address = ?, cluster_rest_port = ?,
                       started_at = ?, ended_at = ?, stop_requested_at = ?, updated_at = ?
                 WHERE id = ?
                """,
                run.jobId(), run.status().name(), run.message(), run.flinkState(),
                run.clusterId(), run.clusterRestUrl(), run.clusterRpcAddress(),
                run.clusterRestPort(), nullableInstant(run.startedAt()),
                nullableInstant(run.endedAt()), nullableInstant(run.stopRequestedAt()),
                run.updatedAt().toString(), run.id());
    }

    public Optional<FlinkSqlRunRecord> findById(String id) {
        return jdbcTemplate.query(SELECT + " WHERE id = ?", (rs, rowNum) -> map(rs), id)
                .stream().findFirst();
    }

    public List<FlinkSqlRunRecord> findByTask(String taskId) {
        return jdbcTemplate.query(
                SELECT + " WHERE task_id = ? ORDER BY created_at DESC, id DESC",
                (rs, rowNum) -> map(rs), taskId);
    }

    /** 同一任务最多一个活跃运行（部分唯一索引保证）；不要在这里把 QUEUED 加回来。 */
    public Optional<FlinkSqlRunRecord> findActive(String taskId) {
        return jdbcTemplate.query(
                SELECT + " WHERE task_id = ? AND status IN ('SUBMITTING', 'RUNNING', 'STOPPING')",
                (rs, rowNum) -> map(rs), taskId).stream().findFirst();
    }

    public List<FlinkSqlRunRecord> findActiveAll() {
        return jdbcTemplate.query(
                SELECT + " WHERE status IN ('SUBMITTING', 'RUNNING', 'STOPPING') ORDER BY updated_at DESC",
                (rs, rowNum) -> map(rs));
    }

    private static FlinkSqlRunRecord map(ResultSet rs) throws SQLException {
        return new FlinkSqlRunRecord(
                rs.getString("id"),
                rs.getString("task_id"),
                rs.getInt("task_version"),
                rs.getString("job_id"),
                rs.getString("job_name"),
                FlinkSqlRunStatus.valueOf(rs.getString("status")),
                rs.getString("trigger_type"),
                rs.getInt("parallelism"),
                rs.getString("message"),
                rs.getString("flink_state"),
                rs.getString("cluster_id"),
                rs.getString("cluster_rest_url"),
                rs.getString("cluster_rpc_address"),
                nullableInt(rs, "cluster_rest_port"),
                rs.getString("created_by"),
                Instant.parse(rs.getString("created_at")),
                instantOrNull(rs.getString("started_at")),
                instantOrNull(rs.getString("ended_at")),
                instantOrNull(rs.getString("stop_requested_at")),
                Instant.parse(rs.getString("updated_at")));
    }

    private static Integer nullableInt(ResultSet rs, String column) throws SQLException {
        int value = rs.getInt(column);
        return rs.wasNull() ? null : value;
    }

    private static Instant instantOrNull(String value) {
        return value == null || value.isBlank() ? null : Instant.parse(value);
    }

    private static String nullableInstant(Instant value) {
        return value == null ? null : value.toString();
    }
}
