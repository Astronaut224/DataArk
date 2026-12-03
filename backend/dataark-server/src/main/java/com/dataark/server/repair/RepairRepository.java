package com.dataark.server.repair;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 修复作业持久化（B29）。 */
@Repository
public class RepairRepository {

    private final JdbcTemplate jdbcTemplate;

    public RepairRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public void insert(RepairRecord record) {
        jdbcTemplate.update("""
                        INSERT INTO sync_repair_job
                            (id, task_id, reconcile_job_id, repair_type, sink_table, key_columns,
                             status, planned_keys, deleted_rows, skipped_keys, snapshot_json,
                             reason, message, created_at, updated_at, finished_at)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """,
                record.id(), record.taskId(), record.reconcileJobId(), record.repairType().name(),
                record.sinkTable(), record.keyColumns(), record.status().name(),
                record.plannedKeys(), record.deletedRows(), record.skippedKeys(),
                record.snapshotJson(), record.reason(), record.message(),
                record.createdAt().toString(), record.updatedAt().toString(),
                nullable(record.finishedAt()));
    }

    public void update(RepairRecord record) {
        jdbcTemplate.update("""
                        UPDATE sync_repair_job
                           SET status = ?, planned_keys = ?, deleted_rows = ?, skipped_keys = ?,
                               snapshot_json = ?, message = ?, updated_at = ?, finished_at = ?
                         WHERE id = ?
                        """,
                record.status().name(), record.plannedKeys(), record.deletedRows(),
                record.skippedKeys(), record.snapshotJson(), record.message(),
                record.updatedAt().toString(), nullable(record.finishedAt()), record.id());
    }

    public Optional<RepairRecord> findById(String id) {
        return jdbcTemplate.query("SELECT * FROM sync_repair_job WHERE id = ?",
                RepairRepository::map, id).stream().findFirst();
    }

    public List<RepairRecord> findByTask(String taskId) {
        return jdbcTemplate.query(
                "SELECT * FROM sync_repair_job WHERE task_id = ? ORDER BY created_at DESC, id DESC",
                RepairRepository::map, taskId);
    }

    /** 该任务是否已有待确认的修复（DB 另有部分唯一索引兜底）。 */
    public Optional<RepairRecord> findPending(String taskId) {
        return jdbcTemplate.query(
                "SELECT * FROM sync_repair_job WHERE task_id = ? AND status = 'PENDING'",
                RepairRepository::map, taskId).stream().findFirst();
    }

    public static String newId() {
        return "rep_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    }

    private static String nullable(Instant value) {
        return value == null ? null : value.toString();
    }

    private static Instant instantOrNull(String value) {
        return value == null || value.isBlank() ? null : Instant.parse(value);
    }

    private static RepairRecord map(ResultSet rs, int rowNum) throws SQLException {
        return new RepairRecord(
                rs.getString("id"),
                rs.getString("task_id"),
                rs.getString("reconcile_job_id"),
                RepairRecord.RepairType.valueOf(rs.getString("repair_type")),
                rs.getString("sink_table"),
                rs.getString("key_columns"),
                RepairStatus.valueOf(rs.getString("status")),
                rs.getInt("planned_keys"),
                rs.getInt("deleted_rows"),
                rs.getInt("skipped_keys"),
                rs.getString("snapshot_json"),
                rs.getString("reason"),
                rs.getString("message"),
                // 时间列是固定宽度的 TEXT（与审计/运行表同一约定），按字符串解析，
                // 不要用 getTimestamp——那会按 JDBC 方言重新解释时区与精度
                Instant.parse(rs.getString("created_at")),
                Instant.parse(rs.getString("updated_at")),
                instantOrNull(rs.getString("finished_at")));
    }
}
