package com.dataark.server.task.flinksql;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * Flink SQL 任务与版本的持久化。
 *
 * <p>版本表**只执行 INSERT 与 SELECT**（数据库层另有 BEFORE UPDATE 触发器兜底），
 * 与 {@code sync_task*} 完全独立。任务表不保存凭据。
 */
@Repository
public class FlinkSqlTaskRepository {

    private static final String SELECT_TASK = """
            SELECT id, name, description, source_datasource_id, sink_datasource_id,
                   current_version, left_server_id, right_server_id,
                   created_by, created_at, updated_at
              FROM flink_sql_task
            """;

    private static final String SELECT_VERSION = """
            SELECT id, task_id, version, spec_json, checksum, sql_preview_masked,
                   created_at, created_by
              FROM flink_sql_task_version
            """;

    private static final org.springframework.jdbc.core.RowMapper<FlinkSqlTaskRecord> TASK_MAPPER =
            (rs, rowNum) -> taskRecord(rs);
    private static final org.springframework.jdbc.core.RowMapper<FlinkSqlTaskVersionRecord> VERSION_MAPPER =
            (rs, rowNum) -> versionRecord(rs);

    private final JdbcTemplate jdbcTemplate;

    public FlinkSqlTaskRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    // ------------------------------------------------------------------ 任务

    public void insert(FlinkSqlTaskRecord record) {
        jdbcTemplate.update(
                """
                INSERT INTO flink_sql_task (id, name, description, source_datasource_id,
                                            sink_datasource_id, current_version, left_server_id,
                                            right_server_id, created_by, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                record.id(), record.name(), record.description(), record.sourceDatasourceId(),
                record.sinkDatasourceId(), record.currentVersion(), record.leftServerId(),
                record.rightServerId(), record.createdBy(), record.createdAt().toString(),
                record.updatedAt().toString());
    }

    public int update(FlinkSqlTaskRecord record) {
        return jdbcTemplate.update(
                """
                UPDATE flink_sql_task
                   SET name = ?, description = ?, source_datasource_id = ?, sink_datasource_id = ?,
                       current_version = ?, updated_at = ?
                 WHERE id = ?
                """,
                record.name(), record.description(), record.sourceDatasourceId(),
                record.sinkDatasourceId(), record.currentVersion(), record.updatedAt().toString(),
                record.id());
    }

    public boolean deleteById(String id) {
        return jdbcTemplate.update("DELETE FROM flink_sql_task WHERE id = ?", id) > 0;
    }

    public Optional<FlinkSqlTaskRecord> findById(String id) {
        List<FlinkSqlTaskRecord> rows = jdbcTemplate.query(SELECT_TASK + " WHERE id = ?",
                TASK_MAPPER, id);
        return rows.stream().findFirst();
    }

    public List<FlinkSqlTaskRecord> findAll() {
        return jdbcTemplate.query(SELECT_TASK + " ORDER BY created_at DESC, id", TASK_MAPPER);
    }

    /** 名称唯一性检查（创建时 excludeId 为 null；更新时排除自身）。 */
    public boolean existsByName(String name, String excludeId) {
        Integer count = excludeId == null
                ? jdbcTemplate.queryForObject(
                        "SELECT COUNT(1) FROM flink_sql_task WHERE name = ?", Integer.class, name)
                : jdbcTemplate.queryForObject(
                        "SELECT COUNT(1) FROM flink_sql_task WHERE name = ? AND id <> ?",
                        Integer.class, name, excludeId);
        return count != null && count > 0;
    }

    // ------------------------------------------------------------------ 版本

    public void insertVersion(FlinkSqlTaskVersionRecord record) {
        jdbcTemplate.update(
                """
                INSERT INTO flink_sql_task_version (id, task_id, version, spec_json, checksum,
                                                    sql_preview_masked, created_at, created_by)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """,
                record.id(), record.taskId(), record.version(), record.specJson(),
                record.checksum(), record.sqlPreviewMasked(), record.createdAt().toString(),
                record.createdBy());
    }

    public List<FlinkSqlTaskVersionRecord> findVersions(String taskId) {
        return jdbcTemplate.query(SELECT_VERSION + " WHERE task_id = ? ORDER BY version DESC",
                VERSION_MAPPER, taskId);
    }

    public Optional<FlinkSqlTaskVersionRecord> findVersion(String taskId, int version) {
        List<FlinkSqlTaskVersionRecord> rows = jdbcTemplate.query(
                SELECT_VERSION + " WHERE task_id = ? AND version = ?",
                VERSION_MAPPER, taskId, version);
        return rows.stream().findFirst();
    }

    /** 所有任务的当前版本（用于目标表独占与 server-id 冲突检查）。 */
    public List<FlinkSqlTaskVersionRecord> findCurrentVersions() {
        return jdbcTemplate.query(
                """
                SELECT v.id, v.task_id, v.version, v.spec_json, v.checksum,
                       v.sql_preview_masked, v.created_at, v.created_by
                  FROM flink_sql_task_version v
                  JOIN flink_sql_task t
                    ON t.id = v.task_id AND t.current_version = v.version
                 ORDER BY t.created_at DESC, v.task_id
                """,
                VERSION_MAPPER);
    }

    private static FlinkSqlTaskRecord taskRecord(ResultSet rs) throws SQLException {
        return new FlinkSqlTaskRecord(
                rs.getString("id"),
                rs.getString("name"),
                rs.getString("description"),
                rs.getString("source_datasource_id"),
                rs.getString("sink_datasource_id"),
                rs.getInt("current_version"),
                rs.getString("left_server_id"),
                rs.getString("right_server_id"),
                rs.getString("created_by"),
                Instant.parse(rs.getString("created_at")),
                Instant.parse(rs.getString("updated_at")));
    }

    private static FlinkSqlTaskVersionRecord versionRecord(ResultSet rs) throws SQLException {
        return new FlinkSqlTaskVersionRecord(
                rs.getString("id"),
                rs.getString("task_id"),
                rs.getInt("version"),
                rs.getString("spec_json"),
                rs.getString("checksum"),
                rs.getString("sql_preview_masked"),
                Instant.parse(rs.getString("created_at")),
                rs.getString("created_by"));
    }
}
