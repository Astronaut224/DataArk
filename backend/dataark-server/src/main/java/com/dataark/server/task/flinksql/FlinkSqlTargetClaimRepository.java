package com.dataark.server.task.flinksql;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Flink SQL 目标写入声明持久化。 */
@Repository
public class FlinkSqlTargetClaimRepository {

    private static final String SELECT = """
            SELECT sink_datasource_id, target_table, task_id, task_version
              FROM flink_sql_target_claim
            """;

    private final JdbcTemplate jdbcTemplate;

    public FlinkSqlTargetClaimRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public List<FlinkSqlTargetClaim> findByTask(String taskId) {
        return jdbcTemplate.query(
                SELECT + " WHERE task_id = ? ORDER BY sink_datasource_id, target_table",
                (rs, rowNum) -> map(rs), taskId);
    }

    public List<FlinkSqlTargetClaim> findAll() {
        return jdbcTemplate.query(
                SELECT + " ORDER BY sink_datasource_id, target_table",
                (rs, rowNum) -> map(rs));
    }

    public Optional<FlinkSqlTargetClaim> findByTarget(FlinkSqlTargetIdentity target) {
        return jdbcTemplate.query(
                SELECT + " WHERE sink_datasource_id = ? AND target_table = ?",
                (rs, rowNum) -> map(rs), target.sinkDatasourceId(), target.qualifiedTable())
                .stream().findFirst();
    }

    public void insert(FlinkSqlTargetIdentity target, String taskId, int taskVersion) {
        Instant now = Instant.now();
        jdbcTemplate.update(
                """
                INSERT INTO flink_sql_target_claim (sink_datasource_id, target_table, task_id,
                                                     task_version, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?)
                """,
                target.sinkDatasourceId(), target.qualifiedTable(), taskId, taskVersion,
                now.toString(), now.toString());
    }

    /**
     * 回填/巡检使用：存在即忽略，避免与并发写入抢同一目标时抛异常。
     * {@code taskId}/{@code taskVersion} 同时为空表示历史冲突占位。
     */
    public int insertIfAbsent(FlinkSqlTargetIdentity target, String taskId, Integer taskVersion) {
        Instant now = Instant.now();
        return jdbcTemplate.update(
                """
                INSERT OR IGNORE INTO flink_sql_target_claim (sink_datasource_id, target_table,
                    task_id, task_version, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?)
                """,
                target.sinkDatasourceId(), target.qualifiedTable(), taskId, taskVersion,
                now.toString(), now.toString());
    }

    public int updateVersion(FlinkSqlTargetIdentity target, String taskId, int taskVersion) {
        return jdbcTemplate.update(
                """
                UPDATE flink_sql_target_claim
                   SET task_version = ?, updated_at = ?
                 WHERE sink_datasource_id = ? AND target_table = ? AND task_id = ?
                """,
                taskVersion, Instant.now().toString(), target.sinkDatasourceId(),
                target.qualifiedTable(), taskId);
    }

    public int delete(FlinkSqlTargetIdentity target, String taskId) {
        return jdbcTemplate.update(
                """
                DELETE FROM flink_sql_target_claim
                 WHERE sink_datasource_id = ? AND target_table = ? AND task_id = ?
                """,
                target.sinkDatasourceId(), target.qualifiedTable(), taskId);
    }

    public int deleteByTarget(FlinkSqlTargetIdentity target) {
        return jdbcTemplate.update(
                "DELETE FROM flink_sql_target_claim WHERE sink_datasource_id = ? AND target_table = ?",
                target.sinkDatasourceId(), target.qualifiedTable());
    }

    public int deleteByTask(String taskId) {
        return jdbcTemplate.update("DELETE FROM flink_sql_target_claim WHERE task_id = ?", taskId);
    }

    private static FlinkSqlTargetClaim map(ResultSet rs) throws SQLException {
        FlinkSqlTargetIdentity target = new FlinkSqlTargetIdentity(
                rs.getString("sink_datasource_id"), rs.getString("target_table"));
        int version = rs.getInt("task_version");
        Integer taskVersion = rs.wasNull() ? null : version;
        return new FlinkSqlTargetClaim(target, rs.getString("task_id"), taskVersion);
    }
}
