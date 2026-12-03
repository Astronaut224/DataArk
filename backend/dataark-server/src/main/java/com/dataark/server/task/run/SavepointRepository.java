package com.dataark.server.task.run;

import com.dataark.server.common.audit.AuditTimestamps;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 保存点登记（B03）。
 *
 * <p>保存点以 **path** 为唯一标识：Flink 每次生成的路径都不同，重复登记同一个路径
 * 只应该更新状态，不应该出现两条记录（否则"删除"会删一条留一条）。
 */
@Repository
public class SavepointRepository {

    /** 保存点状态。 */
    public enum Status {
        /** 可用（文件存在，可用于恢复）。 */
        ACTIVE,
        /** 已发起删除，异步操作进行中（防重复点击）。 */
        DELETING,
        /** 已删除。 */
        DELETED,
        /** 删除失败（message 有原因）。 */
        FAILED;

        public boolean usable() {
            return this == ACTIVE;
        }
    }

    /**
     * 一条保存点记录。
     *
     * @param runId  生成它的运行（可能为 null：历史数据或人工登记）
     * @param status 状态
     * @param message 删除失败原因等
     */
    public record SavepointRecord(
            long id,
            String taskId,
            String runId,
            String path,
            String triggerId,
            Status status,
            String message,
            Instant createdAt,
            Instant deletedAt) {
    }

    private final JdbcTemplate jdbcTemplate;

    public SavepointRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * 登记一个保存点；同一路径重复登记只更新状态（幂等）。
     *
     * <p>用 SQLite 的 {@code ON CONFLICT(path) DO UPDATE} 而不是"先查后插"：
     * 巡检与停止可能并发登记同一个路径，先查后插会撞 UNIQUE 约束。
     */
    public void register(String taskId, String runId, String path, String triggerId) {
        if (path == null || path.isBlank()) {
            return;
        }
        jdbcTemplate.update("""
                        INSERT INTO sync_task_savepoint
                            (task_id, run_id, path, trigger_id, status, created_at)
                        VALUES (?, ?, ?, ?, 'ACTIVE', ?)
                        ON CONFLICT(path) DO UPDATE SET
                            status = CASE WHEN sync_task_savepoint.status = 'DELETED'
                                          THEN sync_task_savepoint.status ELSE 'ACTIVE' END,
                            run_id = COALESCE(excluded.run_id, sync_task_savepoint.run_id),
                            trigger_id = COALESCE(excluded.trigger_id, sync_task_savepoint.trigger_id)
                        """,
                taskId, runId, path, triggerId, AuditTimestamps.now());
    }

    public List<SavepointRecord> findByTask(String taskId) {
        return jdbcTemplate.query(
                "SELECT * FROM sync_task_savepoint WHERE task_id = ? ORDER BY created_at DESC, id DESC",
                SavepointRepository::map, taskId);
    }

    public Optional<SavepointRecord> findById(long id) {
        return jdbcTemplate.query("SELECT * FROM sync_task_savepoint WHERE id = ?",
                SavepointRepository::map, id).stream().findFirst();
    }

    public List<SavepointRecord> findActive() {
        return jdbcTemplate.query(
                "SELECT * FROM sync_task_savepoint WHERE status = 'ACTIVE'"
                        + " ORDER BY created_at DESC", SavepointRepository::map);
    }

    /** 该保存点是否正被某个活跃运行使用（删除前必须挡住）。 */
    public boolean usedByActiveRun(String path) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(1) FROM sync_task_run WHERE savepoint_path = ?"
                        + " AND status IN ('QUEUED', 'SUBMITTING', 'RUNNING', 'STOPPING')",
                Integer.class, path);
        return count != null && count > 0;
    }

    public void markStatus(long id, Status status, String message) {
        jdbcTemplate.update(
                "UPDATE sync_task_savepoint SET status = ?, message = ?, deleted_at = ? WHERE id = ?",
                status.name(), message,
                status == Status.DELETED ? AuditTimestamps.now() : null, id);
    }

    private static SavepointRecord map(ResultSet rs, int rowNum) throws SQLException {
        return new SavepointRecord(
                rs.getLong("id"),
                rs.getString("task_id"),
                rs.getString("run_id"),
                rs.getString("path"),
                rs.getString("trigger_id"),
                Status.valueOf(rs.getString("status")),
                rs.getString("message"),
                Instant.parse(rs.getString("created_at")),
                rs.getString("deleted_at") == null ? null : Instant.parse(rs.getString("deleted_at")));
    }
}
