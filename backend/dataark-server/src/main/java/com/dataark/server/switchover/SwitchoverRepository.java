package com.dataark.server.switchover;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 切换持久化（B04）。 */
@Repository
public class SwitchoverRepository {

    private final JdbcTemplate jdbcTemplate;

    public SwitchoverRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public void insert(SwitchoverRecord record) {
        jdbcTemplate.update("""
                        INSERT INTO sync_task_switchover
                            (id, task_id, task_version, previous_run_id, new_run_id, status,
                             settle_seconds, settle_until, old_stop_deadline, cancel_requested,
                             message, created_at, updated_at, finished_at)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """,
                record.id(), record.taskId(), record.taskVersion(), record.previousRunId(),
                record.newRunId(), record.status().name(), record.settleSeconds(),
                nullable(record.settleUntil()), nullable(record.oldStopDeadline()),
                record.cancelRequested() ? 1 : 0, record.message(),
                record.createdAt().toString(), record.updatedAt().toString(),
                nullable(record.finishedAt()));
    }

    public void update(SwitchoverRecord record) {
        jdbcTemplate.update("""
                        UPDATE sync_task_switchover
                           SET new_run_id = ?, status = ?, settle_seconds = ?, settle_until = ?,
                               old_stop_deadline = ?, cancel_requested = ?, message = ?,
                               updated_at = ?, finished_at = ?
                         WHERE id = ?
                        """,
                record.newRunId(), record.status().name(), record.settleSeconds(),
                nullable(record.settleUntil()), nullable(record.oldStopDeadline()),
                record.cancelRequested() ? 1 : 0, record.message(),
                record.updatedAt().toString(), nullable(record.finishedAt()), record.id());
    }

    public Optional<SwitchoverRecord> findById(String id) {
        return jdbcTemplate.query("SELECT * FROM sync_task_switchover WHERE id = ?",
                SwitchoverRepository::map, id).stream().findFirst();
    }

    public List<SwitchoverRecord> findByTask(String taskId) {
        return jdbcTemplate.query(
                "SELECT * FROM sync_task_switchover WHERE task_id = ?"
                        + " ORDER BY created_at DESC, id DESC",
                SwitchoverRepository::map, taskId);
    }

    /** 该任务当前是否有未结束的切换（创建时挡重复；也用于列表展示）。 */
    public Optional<SwitchoverRecord> findActive(String taskId) {
        return jdbcTemplate.query("""
                        SELECT * FROM sync_task_switchover
                         WHERE task_id = ? AND status IN
                               ('PENDING', 'STARTING_NEW', 'RUNNING_BOTH', 'DRAINING_OLD')
                         ORDER BY created_at DESC LIMIT 1
                        """,
                SwitchoverRepository::map, taskId).stream().findFirst();
    }

    /** 所有未结束的切换（巡检推进用）。 */
    public List<SwitchoverRecord> findActiveAll() {
        return jdbcTemplate.query("""
                SELECT * FROM sync_task_switchover
                 WHERE status IN ('PENDING', 'STARTING_NEW', 'RUNNING_BOTH', 'DRAINING_OLD')
                 ORDER BY created_at ASC
                """, SwitchoverRepository::map);
    }

    public static String newId() {
        return "sw_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    }

    private static String nullable(Instant value) {
        return value == null ? null : value.toString();
    }

    private static SwitchoverRecord map(ResultSet rs, int rowNum) throws SQLException {
        return new SwitchoverRecord(
                rs.getString("id"),
                rs.getString("task_id"),
                rs.getInt("task_version"),
                rs.getString("previous_run_id"),
                rs.getString("new_run_id"),
                SwitchoverStatus.valueOf(rs.getString("status")),
                rs.getInt("settle_seconds"),
                instantOrNull(rs.getString("settle_until")),
                instantOrNull(rs.getString("old_stop_deadline")),
                rs.getInt("cancel_requested") != 0,
                rs.getString("message"),
                Instant.parse(rs.getString("created_at")),
                Instant.parse(rs.getString("updated_at")),
                instantOrNull(rs.getString("finished_at")));
    }

    private static Instant instantOrNull(String value) {
        return value == null || value.isBlank() ? null : Instant.parse(value);
    }
}
