package com.dataark.server.task;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 任务与版本的持久化。
 *
 * <p>版本表**只执行 INSERT 与 SELECT**：数据库层另有 BEFORE UPDATE 触发器兜底，
 * 保证任何代码路径都无法改写历史版本。
 */
@Repository
public class TaskRepository {

    private static final String SELECT_BASE = """
            SELECT id, name, description, source_datasource_id, sink_datasource_id, status,
                   current_version, parallelism, schema_change_behavior, server_id,
                   created_at, updated_at
              FROM sync_task
            """;
    private static final String SELECT_ONE = SELECT_BASE;
    private static final String SELECT_ALL = SELECT_BASE;

    private final JdbcTemplate jdbcTemplate;

    public TaskRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    // ------------------------------------------------------------------ 任务

    public void insert(TaskRecord record) {
        jdbcTemplate.update(
                """
                INSERT INTO sync_task (id, name, description, source_datasource_id, sink_datasource_id,
                                       status, current_version, parallelism, schema_change_behavior,
                                       server_id, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                record.id(),
                record.name(),
                record.description(),
                record.sourceDatasourceId(),
                record.sinkDatasourceId(),
                record.status().name(),
                record.currentVersion(),
                record.parallelism(),
                record.schemaChangeBehavior(),
                record.serverId(),
                record.createdAt().toString(),
                record.updatedAt().toString());
    }

    /** 只更新可变字段；版本快照由 {@link #insertVersion} 追加。 */
    public void update(TaskRecord record) {
        jdbcTemplate.update(
                """
                UPDATE sync_task
                   SET name = ?, description = ?, status = ?, current_version = ?,
                       parallelism = ?, schema_change_behavior = ?, server_id = ?, updated_at = ?
                 WHERE id = ?
                """,
                record.name(),
                record.description(),
                record.status().name(),
                record.currentVersion(),
                record.parallelism(),
                record.schemaChangeBehavior(),
                record.serverId(),
                record.updatedAt().toString(),
                record.id());
    }

    public Optional<TaskRecord> findById(String id) {
        List<TaskRecord> rows = jdbcTemplate.query(
                SELECT_ONE + " WHERE id = ?",
                (rs, rowNum) -> mapTask(rs),
                id);
        return rows.stream().findFirst();
    }

    public List<TaskRecord> findAll() {
        return jdbcTemplate.query(
                SELECT_ALL + " ORDER BY created_at DESC, name",
                (rs, rowNum) -> mapTask(rs));
    }

    /** 占用某个 server-id 的任务（唯一索引之外的可读提示来源）。 */
    public Optional<TaskRecord> findByServerId(String serverId) {
        return jdbcTemplate.query(SELECT_ONE + " WHERE server_id = ?", (rs, rowNum) -> mapTask(rs), serverId)
                .stream().findFirst();
    }

    /** server-id 为空的旧数据（启动时回填用）。 */
    public List<TaskRecord> findWithoutServerId() {
        return jdbcTemplate.query(SELECT_ALL + " WHERE server_id IS NULL", (rs, rowNum) -> mapTask(rs));
    }

    public void updateServerId(String id, String serverId) {
        jdbcTemplate.update("UPDATE sync_task SET server_id = ? WHERE id = ?", serverId, id);
    }

    public boolean existsByName(String name, String excludeId) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM sync_task WHERE name = ? AND id <> ?",
                Integer.class,
                name,
                excludeId == null ? "" : excludeId);
        return count != null && count > 0;
    }

    public boolean delete(String id) {
        return jdbcTemplate.update("DELETE FROM sync_task WHERE id = ?", id) > 0;
    }

    // ------------------------------------------------------------------ 版本

    public void insertVersion(TaskVersionRecord version) {
        jdbcTemplate.update(
                """
                INSERT INTO sync_task_version (id, task_id, version, spec_json, checksum, yaml_preview,
                                               created_at, created_by)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """,
                version.id(),
                version.taskId(),
                version.version(),
                version.specJson(),
                version.checksum(),
                version.yamlPreview(),
                version.createdAt().toString(),
                version.createdBy());
    }

    public List<TaskVersionRecord> findVersions(String taskId) {
        return jdbcTemplate.query(
                """
                SELECT id, task_id, version, spec_json, checksum, yaml_preview, created_at, created_by
                  FROM sync_task_version WHERE task_id = ? ORDER BY version DESC
                """,
                (rs, rowNum) -> mapVersion(rs),
                taskId);
    }

    /**
     * 所有任务的**当前版本**（B08：列表页一次取回，避免 1+N）。
     *
     * <p>用 join 让数据库只返回「每个任务当前版本那一行」，而不是把全部历史版本捞上来
     * 再在内存里筛——版本多的任务会把内存打爆。
     */
    public List<TaskVersionRecord> findCurrentVersions() {
        return jdbcTemplate.query(
                """
                SELECT v.id, v.task_id, v.version, v.spec_json, v.checksum, v.yaml_preview,
                       v.created_at, v.created_by
                  FROM sync_task_version v
                  JOIN sync_task t ON t.id = v.task_id AND t.current_version = v.version
                """,
                (rs, rowNum) -> mapVersion(rs));
    }

    public Optional<TaskVersionRecord> findVersion(String taskId, int version) {
        List<TaskVersionRecord> rows = jdbcTemplate.query(
                """
                SELECT id, task_id, version, spec_json, checksum, yaml_preview, created_at, created_by
                  FROM sync_task_version WHERE task_id = ? AND version = ?
                """,
                (rs, rowNum) -> mapVersion(rs),
                taskId,
                version);
        return rows.stream().findFirst();
    }

    /** 契约测试与运维排查用：确认历史版本无法被修改（数据库触发器兜底）。 */
    public void tryUpdateVersionChecksum(String taskId, int version, String checksum) {
        jdbcTemplate.update(
                "UPDATE sync_task_version SET checksum = ? WHERE task_id = ? AND version = ?",
                checksum,
                taskId,
                version);
    }

    public static String checksumOf(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    private static TaskRecord mapTask(ResultSet rs) throws SQLException {
        return new TaskRecord(
                rs.getString("id"),
                rs.getString("name"),
                rs.getString("description"),
                rs.getString("source_datasource_id"),
                rs.getString("sink_datasource_id"),
                TaskStatus.valueOf(rs.getString("status")),
                rs.getInt("current_version"),
                rs.getInt("parallelism"),
                rs.getString("schema_change_behavior"),
                rs.getString("server_id"),
                Instant.parse(rs.getString("created_at")),
                Instant.parse(rs.getString("updated_at")));
    }

    private static TaskVersionRecord mapVersion(ResultSet rs) throws SQLException {
        return new TaskVersionRecord(
                rs.getString("id"),
                rs.getString("task_id"),
                rs.getInt("version"),
                rs.getString("spec_json"),
                rs.getString("checksum"),
                rs.getString("yaml_preview"),
                Instant.parse(rs.getString("created_at")),
                rs.getString("created_by"));
    }
}
