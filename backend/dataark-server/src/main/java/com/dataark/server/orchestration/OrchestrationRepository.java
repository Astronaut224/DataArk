package com.dataark.server.orchestration;

import com.dataark.server.common.audit.AuditTimestamps;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 编排持久化（B18）。 */
@Repository
public class OrchestrationRepository {

    private final JdbcTemplate jdbcTemplate;

    public OrchestrationRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public void insert(OrchestrationRecord record) {
        jdbcTemplate.update("""
                        INSERT INTO sync_task_orchestration
                            (id, task_id, task_version, status, request_json, paused_run_id,
                             savepoint_path, backfill_job_id, resume_run_id, message,
                             compensation_tried, created_at, updated_at, finished_at)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """,
                record.id(), record.taskId(), record.taskVersion(), record.status().name(),
                record.requestJson(), record.pausedRunId(), record.savepointPath(),
                record.backfillJobId(), record.resumeRunId(), record.message(),
                record.compensationTried() ? 1 : 0,
                record.createdAt().toString(), record.updatedAt().toString(),
                nullable(record.finishedAt()));
    }

    public void update(OrchestrationRecord record) {
        jdbcTemplate.update("""
                        UPDATE sync_task_orchestration
                           SET status = ?, paused_run_id = ?, savepoint_path = ?, backfill_job_id = ?,
                               resume_run_id = ?, message = ?, compensation_tried = ?,
                               updated_at = ?, finished_at = ?
                         WHERE id = ?
                        """,
                record.status().name(), record.pausedRunId(), record.savepointPath(),
                record.backfillJobId(), record.resumeRunId(), record.message(),
                record.compensationTried() ? 1 : 0,
                record.updatedAt().toString(), nullable(record.finishedAt()), record.id());
    }

    public Optional<OrchestrationRecord> findById(String id) {
        return jdbcTemplate.query("SELECT * FROM sync_task_orchestration WHERE id = ?",
                OrchestrationRepository::map, id).stream().findFirst();
    }

    public List<OrchestrationRecord> findByTask(String taskId) {
        return jdbcTemplate.query(
                "SELECT * FROM sync_task_orchestration WHERE task_id = ?"
                        + " ORDER BY created_at DESC, id DESC",
                OrchestrationRepository::map, taskId);
    }

    /** 该任务当前是否有未结束的编排（创建时用来挡重复）。 */
    public Optional<OrchestrationRecord> findActive(String taskId) {
        return jdbcTemplate.query("""
                        SELECT * FROM sync_task_orchestration
                         WHERE task_id = ? AND status IN
                               ('PENDING', 'PAUSING', 'PAUSED', 'BACKFILLING', 'BACKFILL_DONE',
                                'RESUMING')
                         ORDER BY created_at DESC LIMIT 1
                        """,
                OrchestrationRepository::map, taskId).stream().findFirst();
    }

    /** 所有未结束的编排（巡检推进用）。 */
    public List<OrchestrationRecord> findActiveAll() {
        return jdbcTemplate.query("""
                SELECT * FROM sync_task_orchestration
                 WHERE status IN ('PENDING', 'PAUSING', 'PAUSED', 'BACKFILLING',
                                  'BACKFILL_DONE', 'RESUMING')
                 ORDER BY created_at ASC
                """, OrchestrationRepository::map);
    }

    private static String nullable(Instant value) {
        return value == null ? null : value.toString();
    }

    private static OrchestrationRecord map(ResultSet rs, int rowNum) throws SQLException {
        return new OrchestrationRecord(
                rs.getString("id"),
                rs.getString("task_id"),
                rs.getInt("task_version"),
                OrchestrationStatus.valueOf(rs.getString("status")),
                rs.getString("request_json"),
                rs.getString("paused_run_id"),
                rs.getString("savepoint_path"),
                rs.getString("backfill_job_id"),
                rs.getString("resume_run_id"),
                rs.getString("message"),
                rs.getInt("compensation_tried") != 0,
                Instant.parse(rs.getString("created_at")),
                Instant.parse(rs.getString("updated_at")),
                rs.getString("finished_at") == null ? null : Instant.parse(rs.getString("finished_at")));
    }

    /** 新建编排的 id。 */
    public static String newId() {
        return "orc_" + java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    }

    /** 当前时间戳（与审计表同一格式，长度固定便于排序）。 */
    static String now() {
        return AuditTimestamps.now();
    }
}
