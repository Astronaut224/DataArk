package com.dataark.server.reconcile;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 核对作业与差异样本的持久化。 */
@Repository
public class ReconcileRepository {

    private static final String SELECT_BASE = """
            SELECT id, task_id, task_name, task_version, table_name, sink_table, key_columns, compared_columns,
                   range_mode, range_column, range_start, range_end, max_keys, sample_limit,
                   shard_count, status,
                   source_rows, sink_rows, source_keys, sink_keys, missing_keys, extra_keys,
                   field_diffs, truncated, sequence_protected, schema_checked, schema_errors,
                   schema_warnings, message,
                   created_at, started_at, ended_at, updated_at
              FROM sync_reconcile_job
            """;

    private final JdbcTemplate jdbcTemplate;

    public ReconcileRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public void insert(ReconcileJobRecord job) {
        jdbcTemplate.update("""
                INSERT INTO sync_reconcile_job (id, task_id, task_name, task_version, table_name, sink_table,
                                                key_columns, compared_columns, range_mode, range_column,
                                                range_start,
                                                range_end, max_keys, sample_limit, shard_count, status,
                                                source_rows,
                                                sink_rows, source_keys, sink_keys, missing_keys, extra_keys,
                                                field_diffs, truncated, sequence_protected, schema_checked,
                                                schema_errors, schema_warnings, message, created_at,
                                                started_at, ended_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                job.id(), job.taskId(), job.taskName(), job.taskVersion(), job.tableName(), job.sinkTable(),
                job.keyColumns(), job.comparedColumns(), job.rangeMode(), job.rangeColumn(),
                job.rangeStart(), job.rangeEnd(),
                job.maxKeys(), job.sampleLimit(), job.shardCount(), job.status().name(),
                job.sourceRows(), job.sinkRows(), job.sourceKeys(), job.sinkKeys(),
                job.missingKeys(), job.extraKeys(), job.fieldDiffs(),
                job.truncated() ? 1 : 0, job.sequenceProtected() ? 1 : 0,
                job.schemaChecked() ? 1 : 0, job.schemaErrors(), job.schemaWarnings(), job.message(),
                job.createdAt().toString(), toText(job.startedAt()), toText(job.endedAt()),
                job.updatedAt().toString());
    }

    public void update(ReconcileJobRecord job) {
        jdbcTemplate.update("""
                UPDATE sync_reconcile_job
                   SET status = ?, shard_count = ?, source_rows = ?, sink_rows = ?,
                       source_keys = ?, sink_keys = ?,
                       missing_keys = ?, extra_keys = ?, field_diffs = ?, truncated = ?,
                       sequence_protected = ?, schema_checked = ?, schema_errors = ?, schema_warnings = ?,
                       message = ?, started_at = ?, ended_at = ?, updated_at = ?
                 WHERE id = ?
                """,
                job.status().name(), job.shardCount(), job.sourceRows(), job.sinkRows(),
                job.sourceKeys(), job.sinkKeys(),
                job.missingKeys(), job.extraKeys(), job.fieldDiffs(), job.truncated() ? 1 : 0,
                job.sequenceProtected() ? 1 : 0, job.schemaChecked() ? 1 : 0, job.schemaErrors(),
                job.schemaWarnings(), job.message(), toText(job.startedAt()),
                toText(job.endedAt()), job.updatedAt().toString(), job.id());
    }

    public Optional<ReconcileJobRecord> findById(String id) {
        return jdbcTemplate.query(SELECT_BASE + " WHERE id = ?", (rs, rowNum) -> mapJob(rs), id)
                .stream().findFirst();
    }

    public List<ReconcileJobRecord> findByTask(String taskId) {
        return jdbcTemplate.query(SELECT_BASE + " WHERE task_id = ? ORDER BY created_at DESC",
                (rs, rowNum) -> mapJob(rs), taskId);
    }

    /** 跨任务的最近核对作业（V0.3.0 总览用；只取前 N 条，不做全表扫描）。 */
    public List<ReconcileJobRecord> findRecent(int limit) {
        return jdbcTemplate.query(SELECT_BASE + " ORDER BY created_at DESC, id DESC LIMIT ?",
                (rs, rowNum) -> mapJob(rs), limit);
    }

    /**
     * 窗口内**已完成**核对的汇总。
     *
     * <p>口径：`SUCCEEDED` 算通过；`DIFF_FOUND` / `FAILED` 算未通过；`PENDING`/`RUNNING`/`CANCELED`
     * 不计入"已核对"——把没跑完的算成通过，是这类页面最容易犯的错。
     * 时间以 {@code ended_at} 落在窗口内为准（没有 ended_at 的不算完成）。
     */
    public FinishedCounts countFinishedSince(Instant since) {
        return jdbcTemplate.queryForObject("""
                SELECT
                    COALESCE(SUM(CASE WHEN status IN ('SUCCEEDED', 'DIFF_FOUND', 'FAILED') THEN 1 ELSE 0 END), 0) AS checked,
                    COALESCE(SUM(CASE WHEN status = 'SUCCEEDED' THEN 1 ELSE 0 END), 0) AS passed,
                    COALESCE(SUM(CASE WHEN status IN ('DIFF_FOUND', 'FAILED') THEN 1 ELSE 0 END), 0) AS failed,
                    MAX(ended_at) AS last_finished
                  FROM sync_reconcile_job
                 WHERE ended_at IS NOT NULL AND ended_at >= ?
                """,
                (rs, rowNum) -> new FinishedCounts(
                        rs.getInt("checked"),
                        rs.getInt("passed"),
                        rs.getInt("failed"),
                        rs.getString("last_finished") == null ? null : Instant.parse(rs.getString("last_finished"))),
                since.toString());
    }

    /** 窗口内已完成核对的计数结果。 */
    public record FinishedCounts(int checked, int passed, int failed, Instant lastFinishedAt) {
    }

    public void insertDiffs(List<ReconcileDiffRecord> diffs) {
        insertDiffs(diffs, null);
    }

    /**
     * 写入差异样本（B21：按片归属）。
     *
     * @param shardIndex 所属片的序号；{@code null} 表示单次核对（无片）
     */
    public void insertDiffs(List<ReconcileDiffRecord> diffs, Integer shardIndex) {
        if (diffs.isEmpty()) {
            return;
        }
        jdbcTemplate.batchUpdate("""
                INSERT INTO sync_reconcile_diff (job_id, shard_id, kind, key_value, column_name,
                                                 source_value, sink_value, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """,
                diffs.stream().map(diff -> new Object[] {
                        diff.jobId(), shardIndex, diff.kind().name(), diff.keyValue(), diff.columnName(),
                        diff.sourceValue(), diff.sinkValue(), diff.createdAt().toString()
                }).toList());
    }

    /**
     * 重试前清理「将被重跑」的片的样本，保留成功片的样本。
     *
     * <p>为什么要保留：断点续跑的意义是「只补做没做完的部分」——
     * 如果重试时把成功片的样本也删了，那么已经查出来的差异就要重新跑一遍才能再拿到，
     * 续跑就退化成全量重跑。
     */
    public void deleteDiffsNotInShards(String jobId, List<Integer> keepShardIndexes) {
        if (keepShardIndexes.isEmpty()) {
            deleteDiffs(jobId);
            return;
        }
        String placeholders = String.join(",", java.util.Collections.nCopies(keepShardIndexes.size(), "?"));
        List<Object> params = new java.util.ArrayList<>();
        params.add(jobId);
        params.addAll(keepShardIndexes);
        jdbcTemplate.update(
                "DELETE FROM sync_reconcile_diff WHERE job_id = ?"
                        + " AND (shard_id IS NULL OR shard_id NOT IN (" + placeholders + "))",
                params.toArray());
    }

    public List<ReconcileDiffRecord> findDiffs(String jobId, ReconcileKind kind, int limit) {
        String sql = "SELECT id, job_id, kind, key_value, column_name, source_value, sink_value, created_at"
                + " FROM sync_reconcile_diff WHERE job_id = ?"
                + (kind == null ? "" : " AND kind = ?")
                + " ORDER BY id LIMIT ?";
        return kind == null
                ? jdbcTemplate.query(sql, (rs, rowNum) -> mapDiff(rs), jobId, limit)
                : jdbcTemplate.query(sql, (rs, rowNum) -> mapDiff(rs), jobId, kind.name(), limit);
    }

    public void deleteDiffs(String jobId) {
        jdbcTemplate.update("DELETE FROM sync_reconcile_diff WHERE job_id = ?", jobId);
    }

    // ---------------------------------------------------------------- schema 差异（B22）

    public void insertSchemaDiffs(String jobId, List<SchemaComparator.Finding> findings) {
        if (findings.isEmpty()) {
            return;
        }
        java.time.Instant now = java.time.Instant.now();
        jdbcTemplate.batchUpdate("""
                INSERT INTO sync_reconcile_schema_diff (job_id, severity, reason, column_name,
                                                        source_column, sink_column, source_type,
                                                        sink_type, message, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                findings.stream().map(finding -> new Object[] {
                        jobId, finding.severity().name(), finding.reason().name(), finding.columnName(),
                        finding.sourceColumn(), finding.sinkColumn(), finding.sourceType(),
                        finding.sinkType(), finding.message(), now.toString()
                }).toList());
    }

    public List<SchemaComparator.Finding> findSchemaDiffs(String jobId) {
        return jdbcTemplate.query("""
                        SELECT severity, reason, column_name, source_column, sink_column,
                               source_type, sink_type, message
                          FROM sync_reconcile_schema_diff
                         WHERE job_id = ?
                         ORDER BY CASE severity WHEN 'ERROR' THEN 0 ELSE 1 END, id
                        """,
                (rs, rowNum) -> new SchemaComparator.Finding(
                        SchemaComparator.Severity.valueOf(rs.getString("severity")),
                        SchemaComparator.Reason.valueOf(rs.getString("reason")),
                        rs.getString("column_name"), rs.getString("source_column"),
                        rs.getString("sink_column"), rs.getString("source_type"),
                        rs.getString("sink_type"), rs.getString("message")),
                jobId);
    }

    public void deleteSchemaDiffs(String jobId) {
        jdbcTemplate.update("DELETE FROM sync_reconcile_schema_diff WHERE job_id = ?", jobId);
    }

    private static ReconcileJobRecord mapJob(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new ReconcileJobRecord(
                rs.getString("id"),
                rs.getString("task_id"),
                rs.getString("task_name"),
                rs.getInt("task_version"),
                rs.getString("table_name"),
                rs.getString("sink_table"),
                rs.getString("key_columns"),
                rs.getString("compared_columns"),
                rs.getString("range_mode"),
                rs.getString("range_column"),
                rs.getString("range_start"),
                rs.getString("range_end"),
                rs.getInt("max_keys"),
                rs.getInt("sample_limit"),
                rs.getInt("shard_count"),
                ReconcileStatus.valueOf(rs.getString("status")),
                rs.getLong("source_rows"),
                rs.getLong("sink_rows"),
                rs.getLong("source_keys"),
                rs.getLong("sink_keys"),
                rs.getLong("missing_keys"),
                rs.getLong("extra_keys"),
                rs.getLong("field_diffs"),
                rs.getInt("truncated") == 1,
                rs.getInt("sequence_protected") == 1,
                rs.getInt("schema_checked") == 1,
                rs.getInt("schema_errors"),
                rs.getInt("schema_warnings"),
                rs.getString("message"),
                Instant.parse(rs.getString("created_at")),
                parseInstant(rs.getString("started_at")),
                parseInstant(rs.getString("ended_at")),
                Instant.parse(rs.getString("updated_at")));
    }

    private static ReconcileDiffRecord mapDiff(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new ReconcileDiffRecord(
                rs.getLong("id"),
                rs.getString("job_id"),
                ReconcileKind.valueOf(rs.getString("kind")),
                rs.getString("key_value"),
                rs.getString("column_name"),
                rs.getString("source_value"),
                rs.getString("sink_value"),
                Instant.parse(rs.getString("created_at")));
    }

    private static String toText(Instant instant) {
        return instant == null ? null : instant.toString();
    }

    private static Instant parseInstant(String value) {
        return value == null ? null : Instant.parse(value);
    }
}
