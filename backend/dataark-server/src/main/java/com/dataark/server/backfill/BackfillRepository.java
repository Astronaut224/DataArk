package com.dataark.server.backfill;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 补数作业与分片的持久化。 */
@Repository
public class BackfillRepository {

    private static final String JOB_SELECT = """
            SELECT id, task_id, task_version, table_name, sink_table, mode, range_column, range_start,
                   range_end, keys, notes, shard_count, batch_size, max_attempts, status, cancel_requested,
                   total_shards, succeeded_shards, failed_shards, rows_loaded, message,
                   created_at, started_at, ended_at, updated_at
              FROM sync_backfill_job
            """;

    private static final String SHARD_SELECT = """
            SELECT id, job_id, shard_index, predicate, status, attempts, rows_read, rows_loaded,
                   last_error, started_at, ended_at, updated_at
              FROM sync_backfill_shard
            """;

    private final JdbcTemplate jdbcTemplate;

    public BackfillRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    // ------------------------------------------------------------------ job

    /**
     * 写入 ETL 绑定（创建补数作业时调用一次）。
     *
     * <p>绑定不可变：一旦写入，执行/续跑只读它，**不提供 update**。
     * 这是"补数期间不得因任务配置修改而切换规则"的落地点。
     */
    public void insertEtl(BackfillEtlBinding binding) {
        jdbcTemplate.update(
                """
                INSERT INTO sync_backfill_job_etl (job_id, task_version, rules_version, snapshot_hash,
                       projection_json, filter_sql, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """,
                binding.jobId(), binding.taskVersion(), binding.rulesVersion(),
                binding.snapshotHash(), binding.projectionJson(), binding.filterSql(),
                java.time.Instant.now().toString());
    }

    /** 读取 ETL 绑定；返回 empty 表示"非 ETL 补数"（旧作业天然走这条路）。 */
    public java.util.Optional<BackfillEtlBinding> findEtl(String jobId) {
        return jdbcTemplate.query(
                        """
                        SELECT job_id, task_version, rules_version, snapshot_hash, projection_json, filter_sql
                        FROM sync_backfill_job_etl WHERE job_id = ?
                        """,
                        (rs, rowNum) -> new BackfillEtlBinding(
                                rs.getString("job_id"), rs.getInt("task_version"),
                                rs.getInt("rules_version"), rs.getString("snapshot_hash"),
                                rs.getString("projection_json"), rs.getString("filter_sql")),
                        jobId)
                .stream().findFirst();
    }

    public void insertJob(BackfillJobRecord job) {
        jdbcTemplate.update(
                """
                INSERT INTO sync_backfill_job (id, task_id, task_version, table_name, sink_table, mode,
                       range_column, range_start, range_end, keys, notes, shard_count, batch_size,
                       max_attempts,
                       status, cancel_requested, total_shards, succeeded_shards, failed_shards, rows_loaded,
                       message, created_at, started_at, ended_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                job.id(), job.taskId(), job.taskVersion(), job.tableName(), job.sinkTable(),
                job.mode().name(), job.rangeColumn(), job.rangeStart(), job.rangeEnd(), job.keys(),
                job.notes(), job.shardCount(), job.batchSize(), job.maxAttempts(), job.status().name(),
                job.cancelRequested() ? 1 : 0, job.totalShards(), job.succeededShards(),
                job.failedShards(), job.rowsLoaded(), job.message(),
                job.createdAt().toString(), nullable(job.startedAt()), nullable(job.endedAt()),
                job.updatedAt().toString());
    }

    public void updateJob(BackfillJobRecord job) {
        jdbcTemplate.update(
                """
                UPDATE sync_backfill_job
                   SET status = ?, cancel_requested = ?, succeeded_shards = ?, failed_shards = ?,
                       rows_loaded = ?, message = ?, started_at = ?, ended_at = ?, updated_at = ?
                 WHERE id = ?
                """,
                job.status().name(), job.cancelRequested() ? 1 : 0, job.succeededShards(),
                job.failedShards(), job.rowsLoaded(), job.message(), nullable(job.startedAt()),
                nullable(job.endedAt()), job.updatedAt().toString(), job.id());
    }

    /** 只置取消标记：执行器会在分片之间观察它。 */
    public void requestCancel(String jobId) {
        jdbcTemplate.update(
                "UPDATE sync_backfill_job SET cancel_requested = 1, updated_at = ? WHERE id = ?",
                Instant.now().toString(), jobId);
    }

    /**
     * 只更新进度列（B65）。
     *
     * <p>为什么不复用 {@link #updateJob}: 那条 SQL 会把 {@code cancel_requested} 一起写回去。
     * 执行器持有的是**分片开始前**的作业快照（cancel=false），于是每写一次进度就会把用户
     * 在此期间点的「取消」擦掉。原先每片写一次时这个窗口很小、很难撞上；
     * 改成每 2 秒写一次后，取消几乎必然被吞掉——必须用一条**不碰取消标记**的更新。
     */
    public void updateProgress(String jobId, int succeededShards, int failedShards,
                               long rowsLoaded, String message) {
        jdbcTemplate.update(
                """
                UPDATE sync_backfill_job
                   SET succeeded_shards = ?, failed_shards = ?, rows_loaded = ?, message = ?, updated_at = ?
                 WHERE id = ?
                """,
                succeededShards, failedShards, rowsLoaded, message,
                Instant.now().toString(), jobId);
    }

    public Optional<BackfillJobRecord> findJob(String id) {
        return jdbcTemplate.query(JOB_SELECT + " WHERE id = ?", (rs, n) -> mapJob(rs), id)
                .stream().findFirst();
    }

    public List<BackfillJobRecord> findJobsByTask(String taskId) {
        return jdbcTemplate.query(JOB_SELECT + " WHERE task_id = ? ORDER BY created_at DESC",
                (rs, n) -> mapJob(rs), taskId);
    }

    public Optional<BackfillJobRecord> findActiveJob(String taskId) {
        return jdbcTemplate.query(
                        JOB_SELECT + " WHERE task_id = ? AND status IN ('PLANNED','RUNNING')",
                        (rs, n) -> mapJob(rs), taskId)
                .stream().findFirst();
    }

    /** 该任务正在执行的补数作业（同一任务最多一条，由部分唯一索引保证）。 */
    public Optional<BackfillJobRecord> findRunningJob(String taskId) {
        return jdbcTemplate.query(
                        JOB_SELECT + " WHERE task_id = ? AND status = 'RUNNING'",
                        (rs, n) -> mapJob(rs), taskId)
                .stream().findFirst();
    }

    /**
     * 同一任务、同一张表是否已有未结束的补数（PLANNED/RUNNING）。
     *
     * <p>排队只针对**不同表**；同一张表重复建会把同一段数据灌两遍
     * （DUPLICATE KEY 表直接翻倍），所以要挡住。
     */
    public Optional<BackfillJobRecord> findActiveJobForTable(String taskId, String tableName) {
        return jdbcTemplate.query(
                        JOB_SELECT + " WHERE task_id = ? AND table_name = ? AND status IN ('PLANNED','RUNNING')",
                        (rs, n) -> mapJob(rs), taskId, tableName)
                .stream().findFirst();
    }

    /** 该任务排队中的作业数（PLANNED）。 */
    public int countPlanned(String taskId) {
        Integer n = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM sync_backfill_job WHERE task_id = ? AND status = 'PLANNED'",
                Integer.class, taskId);
        return n == null ? 0 : n;
    }

    /**
     * 可推进的队首作业：该任务没有 RUNNING，且自己是该任务最早的 PLANNED。
     *
     * <p>用一条 SQL 选出「每个任务的队首」，避免先查任务再 N 次查询。
     */
    public List<String> findNextQueuedJobIds(int limit) {
        return jdbcTemplate.queryForList(
                """
                SELECT p.id
                  FROM sync_backfill_job p
                 WHERE p.status = 'PLANNED'
                   AND NOT EXISTS (SELECT 1 FROM sync_backfill_job r
                                    WHERE r.task_id = p.task_id AND r.status = 'RUNNING')
                   AND NOT EXISTS (SELECT 1 FROM sync_backfill_job q
                                    WHERE q.task_id = p.task_id AND q.status = 'PLANNED'
                                      AND (q.created_at < p.created_at
                                           OR (q.created_at = p.created_at AND q.id < p.id)))
                 ORDER BY p.created_at, p.id
                 LIMIT ?
                """,
                String.class,
                limit);
    }

    /** 跨任务的最近补数作业（V0.3.0 总览用）。 */
    public List<BackfillJobRecord> findRecent(int limit) {
        return jdbcTemplate.query(JOB_SELECT + " ORDER BY created_at DESC, id DESC LIMIT ?",
                (rs, n) -> mapJob(rs), limit);
    }

    /** 进行中的补数作业数（PLANNED/RUNNING）。 */
    public int countActive() {
        Integer n = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM sync_backfill_job WHERE status IN ('PLANNED','RUNNING')", Integer.class);
        return n == null ? 0 : n;
    }

    /** 窗口内补数作业累计的失败分片数（没有作业时返回 0）。 */
    public int sumFailedShardsSince(Instant since) {
        Integer n = jdbcTemplate.queryForObject(
                "SELECT COALESCE(SUM(failed_shards), 0) FROM sync_backfill_job WHERE created_at >= ?",
                Integer.class, since.toString());
        return n == null ? 0 : n;
    }

    // ------------------------------------------------------------------ shard

    public void insertShards(List<BackfillShardRecord> shards) {
        jdbcTemplate.batchUpdate(
                """
                INSERT INTO sync_backfill_shard (id, job_id, shard_index, predicate, status, attempts,
                       rows_read, rows_loaded, last_error, started_at, ended_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                shards.stream().map(shard -> new Object[] {
                        shard.id(), shard.jobId(), shard.shardIndex(), shard.predicate(),
                        shard.status().name(), shard.attempts(), shard.rowsRead(), shard.rowsLoaded(),
                        shard.lastError(), nullable(shard.startedAt()), nullable(shard.endedAt()),
                        shard.updatedAt().toString()
                }).toList());
    }

    public void updateShard(BackfillShardRecord shard) {
        jdbcTemplate.update(
                """
                UPDATE sync_backfill_shard
                   SET status = ?, attempts = ?, rows_read = ?, rows_loaded = ?, last_error = ?,
                       started_at = ?, ended_at = ?, updated_at = ?
                 WHERE id = ?
                """,
                shard.status().name(), shard.attempts(), shard.rowsRead(), shard.rowsLoaded(),
                shard.lastError(), nullable(shard.startedAt()), nullable(shard.endedAt()),
                shard.updatedAt().toString(), shard.id());
    }

    public List<BackfillShardRecord> findShards(String jobId) {
        return jdbcTemplate.query(SHARD_SELECT + " WHERE job_id = ? ORDER BY shard_index",
                (rs, n) -> mapShard(rs), jobId);
    }

    /**
     * 重试失败分片：把 FAILED 复位为 PENDING（保持 predicate 与序号不变）。
     *
     * <p><b>必须同时把 attempts 清零</b>：否则重试时 {@code attempt = attempts + 1 > maxAttempts}，
     * 循环一次都不执行，分片会被立刻判为失败（集成测试抓到的真实缺陷）。
     */
    public int resetFailedShards(String jobId) {
        return jdbcTemplate.update(
                """
                UPDATE sync_backfill_shard
                   SET status = 'PENDING', attempts = 0, rows_read = 0, rows_loaded = 0,
                       last_error = NULL, started_at = NULL, ended_at = NULL, updated_at = ?
                 WHERE job_id = ? AND status = 'FAILED'
                """,
                Instant.now().toString(), jobId);
    }

    /**
     * 启动收敛：把「进程死亡时正在跑」的分片标记为失败（保持可重试）。
     *
     * <p>为什么标 FAILED 而不是删掉：{@code resetFailedShards} 只认 FAILED——
     * 标成 FAILED 之后 {@code retry-failed} 才能接手（会把 attempts 清零后重跑）。
     *
     * <p>为什么安全：补数的每批 Stream Load 用固定 label，重跑同一批不会写重（label 幂等已实测）。
     */
    public int markInterruptedShards(String jobId, String reason) {
        return jdbcTemplate.update(
                """
                UPDATE sync_backfill_shard
                   SET status = 'FAILED', last_error = ?, ended_at = ?, updated_at = ?
                 WHERE job_id = ? AND status = 'RUNNING'
                """,
                reason, Instant.now().toString(), Instant.now().toString(), jobId);
    }

    /** 启动收敛：所有「未结束」的补数作业 id（PLANNED / RUNNING）。 */
    public List<String> findUnfinishedJobIds() {
        return jdbcTemplate.queryForList(
                "SELECT id FROM sync_backfill_job WHERE status IN ('PLANNED', 'RUNNING')",
                String.class);
    }

    /** 启动收敛：作业级状态 + 说明（不覆盖 notes）。 */
    public void markJobInterrupted(String jobId, BackfillStatus status, String message) {
        jdbcTemplate.update(
                "UPDATE sync_backfill_job SET status = ?, message = ?, updated_at = ? WHERE id = ?",
                status.name(), message, Instant.now().toString(), jobId);
    }

    /** 取消时把未执行的分片标记为 SKIPPED。 */
    public int skipPendingShards(String jobId) {
        return jdbcTemplate.update(
                """
                UPDATE sync_backfill_shard
                   SET status = 'SKIPPED', updated_at = ?
                 WHERE job_id = ? AND status = 'PENDING'
                """,
                Instant.now().toString(), jobId);
    }

    // ------------------------------------------------------------------ mapping

    private static BackfillJobRecord mapJob(ResultSet rs) throws SQLException {
        return new BackfillJobRecord(
                rs.getString("id"),
                rs.getString("task_id"),
                rs.getInt("task_version"),
                rs.getString("table_name"),
                rs.getString("sink_table"),
                BackfillMode.valueOf(rs.getString("mode")),
                rs.getString("range_column"),
                rs.getString("range_start"),
                rs.getString("range_end"),
                rs.getString("keys"),
                rs.getString("notes"),
                rs.getInt("shard_count"),
                rs.getInt("batch_size"),
                rs.getInt("max_attempts"),
                BackfillStatus.valueOf(rs.getString("status")),
                rs.getInt("cancel_requested") == 1,
                rs.getInt("total_shards"),
                rs.getInt("succeeded_shards"),
                rs.getInt("failed_shards"),
                rs.getLong("rows_loaded"),
                rs.getString("message"),
                Instant.parse(rs.getString("created_at")),
                instantOrNull(rs.getString("started_at")),
                instantOrNull(rs.getString("ended_at")),
                Instant.parse(rs.getString("updated_at")));
    }

    private static BackfillShardRecord mapShard(ResultSet rs) throws SQLException {
        return new BackfillShardRecord(
                rs.getString("id"),
                rs.getString("job_id"),
                rs.getInt("shard_index"),
                rs.getString("predicate"),
                ShardStatus.valueOf(rs.getString("status")),
                rs.getInt("attempts"),
                rs.getLong("rows_read"),
                rs.getLong("rows_loaded"),
                rs.getString("last_error"),
                instantOrNull(rs.getString("started_at")),
                instantOrNull(rs.getString("ended_at")),
                Instant.parse(rs.getString("updated_at")));
    }

    private static String nullable(Instant value) {
        return value == null ? null : value.toString();
    }

    private static Instant instantOrNull(String value) {
        return value == null || value.isBlank() ? null : Instant.parse(value);
    }
}
