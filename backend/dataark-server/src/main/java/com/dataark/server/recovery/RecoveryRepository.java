package com.dataark.server.recovery;

import com.dataark.server.recovery.RecoveryItemRecord.RecoveryItemSource;
import com.dataark.server.recovery.RecoveryItemRecord.RecoveryItemStatus;
import com.dataark.server.recovery.RecoveryJobRecord.RecoveryJobStatus;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 恢复会话持久化（ADR-0057 / B69 A2）。 */
@Repository
public class RecoveryRepository {

    private static final String JOB_COLUMNS =
            "id, status, strategy, total, succeeded, failed, skipped, actor, message, "
                    + "created_at, started_at, ended_at";

    private final JdbcTemplate jdbcTemplate;

    public RecoveryRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    // ------------------------------------------------------------------ 会话

    public void insertJob(RecoveryJobRecord job) {
        jdbcTemplate.update(
                "INSERT INTO sync_recovery_job (" + JOB_COLUMNS + ") VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
                job.id(), job.status().name(), job.strategy(), job.total(), job.succeeded(),
                job.failed(), job.skipped(), job.actor(), job.message(),
                job.createdAt().toString(), nullableInstant(job.startedAt()),
                nullableInstant(job.endedAt()));
    }

    public Optional<RecoveryJobRecord> findJob(String id) {
        return jdbcTemplate.query("SELECT " + JOB_COLUMNS + " FROM sync_recovery_job WHERE id = ?",
                (rs, rowNum) -> mapJob(rs), id).stream().findFirst();
    }

    /** 未结束的会话（PENDING/RUNNING）；由部分唯一索引保证最多一条。 */
    public Optional<RecoveryJobRecord> findUnfinishedJob() {
        return jdbcTemplate.query(
                "SELECT " + JOB_COLUMNS + " FROM sync_recovery_job "
                        + "WHERE status IN ('PENDING','RUNNING') ORDER BY created_at DESC LIMIT 1",
                (rs, rowNum) -> mapJob(rs)).stream().findFirst();
    }

    public List<RecoveryJobRecord> findRecent(int limit) {
        return jdbcTemplate.query(
                "SELECT " + JOB_COLUMNS + " FROM sync_recovery_job ORDER BY created_at DESC LIMIT ?",
                (rs, rowNum) -> mapJob(rs), limit);
    }

    /**
     * 抢占启动权：只有 PENDING / INTERRUPTED 能转 RUNNING。
     *
     * <p>用条件 UPDATE + 影响行数判断，而不是"先查再改"——两个请求同时点 start 时，
     * 只有一个能把行数改成 1，另一个拿到 0 并据实报冲突。
     */
    public boolean claimStart(String id, Instant startedAt) {
        return jdbcTemplate.update(
                "UPDATE sync_recovery_job SET status = 'RUNNING', started_at = ? "
                        + "WHERE id = ? AND status IN ('PENDING','INTERRUPTED')",
                startedAt.toString(), id) == 1;
    }

    public void finishJob(String id, RecoveryJobStatus status, int succeeded, int failed,
                          int skipped, String message, Instant endedAt) {
        jdbcTemplate.update(
                "UPDATE sync_recovery_job SET status = ?, succeeded = ?, failed = ?, skipped = ?, "
                        + "message = ?, ended_at = ? WHERE id = ?",
                status.name(), succeeded, failed, skipped, message, endedAt.toString(), id);
    }

    /** 平台启动时把「上次进程里的 RUNNING」收成 INTERRUPTED（线程已经不在了，不能假装还在跑）。 */
    public int markInterruptedOnStartup(String message, Instant at) {
        return jdbcTemplate.update(
                "UPDATE sync_recovery_job SET status = 'INTERRUPTED', message = ?, ended_at = ? "
                        + "WHERE status = 'RUNNING'",
                message, at.toString());
    }

    // ------------------------------------------------------------------ 明细

    public void insertItems(List<RecoveryItemRecord> items) {
        for (RecoveryItemRecord item : items) {
            jdbcTemplate.update(
                    "INSERT INTO sync_recovery_item (job_id, task_id, task_name, lost_run_id, source, "
                            + "source_path, task_version, status, run_after, message, settled_at) "
                            + "VALUES (?,?,?,?,?,?,?,?,?,?,?)",
                    item.jobId(), item.taskId(), item.taskName(), item.lostRunId(),
                    item.source().name(), item.sourcePath(), item.taskVersion(),
                    item.status().name(), item.runAfter(), item.message(),
                    nullableInstant(item.settledAt()));
        }
    }

    public List<RecoveryItemRecord> findItems(String jobId) {
        return jdbcTemplate.query(
                "SELECT id, job_id, task_id, task_name, lost_run_id, source, source_path, "
                        + "task_version, status, run_after, message, settled_at "
                        + "FROM sync_recovery_item WHERE job_id = ? ORDER BY id",
                (rs, rowNum) -> mapItem(rs), jobId);
    }

    public List<RecoveryItemRecord> findPendingItems(String jobId) {
        return jdbcTemplate.query(
                "SELECT id, job_id, task_id, task_name, lost_run_id, source, source_path, "
                        + "task_version, status, run_after, message, settled_at "
                        + "FROM sync_recovery_item WHERE job_id = ? AND status = 'PENDING' ORDER BY id",
                (rs, rowNum) -> mapItem(rs), jobId);
    }

    public Optional<RecoveryItemRecord> findItem(long id) {
        return jdbcTemplate.query(
                "SELECT id, job_id, task_id, task_name, lost_run_id, source, source_path, "
                        + "task_version, status, run_after, message, settled_at "
                        + "FROM sync_recovery_item WHERE id = ?",
                (rs, rowNum) -> mapItem(rs), id).stream().findFirst();
    }

    public void settleItem(long id, RecoveryItemStatus status, String runAfter, String message,
                           Instant settledAt) {
        settleItem(id, status, runAfter, message, settledAt, null);
    }

    /**
     * 结案并可选地改写恢复源（B2 降级：checkpoint 失效改用保存点时，来源要跟着改）。
     *
     * @param source 非 null 时覆盖明细的 source（审计与历史要能看出实际用的是哪一级）
     */
    public void settleItem(long id, RecoveryItemStatus status, String runAfter, String message,
                           Instant settledAt, RecoveryItemSource source) {
        jdbcTemplate.update(
                "UPDATE sync_recovery_item SET status = ?, run_after = COALESCE(?, run_after), "
                        + "message = ?, settled_at = ?, source = COALESCE(?, source) WHERE id = ?",
                status.name(), runAfter, message, settledAt.toString(),
                source == null ? null : source.name(), id);
    }

    /** 取消时把还没执行的条目统一标 SKIPPED（不留在 PENDING 里假装"还会跑"）。 */
    public int skipPendingItems(String jobId, String message, Instant at) {
        return jdbcTemplate.update(
                "UPDATE sync_recovery_item SET status = 'SKIPPED', message = ?, settled_at = ? "
                        + "WHERE job_id = ? AND status = 'PENDING'",
                message, at.toString(), jobId);
    }

    /**
     * 该任务是否正「等待恢复」（决策 5 的补数守卫）。
     *
     * <p>只统计未结束会话里的 PENDING 明细：一旦恢复提交出去（哪怕只是排队），
     * 既有的「实时运行中禁止补数」守卫就接管了，这里不必重复。
     */
    public boolean hasPendingRecovery(String taskId) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(1) FROM sync_recovery_item i "
                        + "JOIN sync_recovery_job j ON j.id = i.job_id "
                        + "WHERE i.task_id = ? AND i.status = 'PENDING' "
                        + "AND j.status IN ('PENDING','RUNNING')",
                Integer.class, taskId);
        return count != null && count > 0;
    }

    // ------------------------------------------------------------------ 映射

    private static RecoveryJobRecord mapJob(ResultSet rs) throws SQLException {
        return new RecoveryJobRecord(
                rs.getString("id"),
                RecoveryJobStatus.valueOf(rs.getString("status")),
                rs.getString("strategy"),
                rs.getInt("total"),
                rs.getInt("succeeded"),
                rs.getInt("failed"),
                rs.getInt("skipped"),
                rs.getString("actor"),
                rs.getString("message"),
                Instant.parse(rs.getString("created_at")),
                instantOrNull(rs.getString("started_at")),
                instantOrNull(rs.getString("ended_at")));
    }

    private static RecoveryItemRecord mapItem(ResultSet rs) throws SQLException {
        return new RecoveryItemRecord(
                rs.getLong("id"),
                rs.getString("job_id"),
                rs.getString("task_id"),
                rs.getString("task_name"),
                rs.getString("lost_run_id"),
                RecoveryItemSource.valueOf(rs.getString("source")),
                rs.getString("source_path"),
                rs.getInt("task_version"),
                RecoveryItemStatus.valueOf(rs.getString("status")),
                rs.getString("run_after"),
                rs.getString("message"),
                instantOrNull(rs.getString("settled_at")));
    }

    private static String nullableInstant(Instant value) {
        return value == null ? null : value.toString();
    }

    private static Instant instantOrNull(String value) {
        return value == null || value.isBlank() ? null : Instant.parse(value);
    }
}
