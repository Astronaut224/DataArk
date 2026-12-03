package com.dataark.server.reconcile;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

/** 核对分片持久化（B21）。 */
@Repository
public class ReconcileShardRepository {

    private static final String COLUMNS = """
            id, job_id, shard_index, predicate, status, source_keys, sink_keys,
            missing_keys, extra_keys, field_diffs, truncated, attempts, last_error,
            started_at, ended_at, created_at
            """;

    private static final RowMapper<ReconcileShardRecord> ROW_MAPPER = ReconcileShardRepository::map;

    private final JdbcTemplate jdbcTemplate;

    public ReconcileShardRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public void insertAll(List<ReconcileShardRecord> shards) {
        if (shards.isEmpty()) {
            return;
        }
        jdbcTemplate.batchUpdate("""
                INSERT INTO sync_reconcile_shard (job_id, shard_index, predicate, status, source_keys,
                                                  sink_keys, missing_keys, extra_keys, field_diffs,
                                                  truncated, attempts, last_error, started_at, ended_at,
                                                  created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                shards.stream().map(shard -> new Object[] {
                        shard.jobId(), shard.shardIndex(), shard.predicate(), shard.status().name(),
                        shard.sourceKeys(), shard.sinkKeys(), shard.missingKeys(), shard.extraKeys(),
                        shard.fieldDiffs(), shard.truncated() ? 1 : 0, shard.attempts(), shard.lastError(),
                        toText(shard.startedAt()), toText(shard.endedAt()), shard.createdAt().toString()
                }).toList());
    }

    public List<ReconcileShardRecord> findByJob(String jobId) {
        return jdbcTemplate.query(
                "SELECT " + COLUMNS + " FROM sync_reconcile_shard WHERE job_id = ? ORDER BY shard_index",
                ROW_MAPPER, jobId);
    }

    public Optional<ReconcileShardRecord> findByJobAndIndex(String jobId, int shardIndex) {
        return jdbcTemplate.query(
                "SELECT " + COLUMNS + " FROM sync_reconcile_shard WHERE job_id = ? AND shard_index = ?",
                ROW_MAPPER, jobId, shardIndex).stream().findFirst();
    }

    /** 更新片结果（按 id 定位，避免依赖 index 唯一性的写法歧义）。 */
    public void update(ReconcileShardRecord shard) {
        jdbcTemplate.update("""
                UPDATE sync_reconcile_shard
                   SET status = ?, source_keys = ?, sink_keys = ?, missing_keys = ?, extra_keys = ?,
                       field_diffs = ?, truncated = ?, attempts = ?, last_error = ?,
                       started_at = ?, ended_at = ?
                 WHERE id = ?
                """,
                shard.status().name(), shard.sourceKeys(), shard.sinkKeys(), shard.missingKeys(),
                shard.extraKeys(), shard.fieldDiffs(), shard.truncated() ? 1 : 0, shard.attempts(),
                shard.lastError(), toText(shard.startedAt()), toText(shard.endedAt()), shard.id());
    }

    /** 重跑前把某片重置为 PLANNED（保留 attempts 累加，便于看出重试过几次）。 */
    public void resetForRetry(String jobId, int shardIndex) {
        jdbcTemplate.update("""
                UPDATE sync_reconcile_shard
                   SET status = 'PLANNED', source_keys = 0, sink_keys = 0, missing_keys = 0,
                       extra_keys = 0, field_diffs = 0, truncated = 0, started_at = NULL, ended_at = NULL
                 WHERE job_id = ? AND shard_index = ?
                """, jobId, shardIndex);
    }

    public void deleteByJob(String jobId) {
        jdbcTemplate.update("DELETE FROM sync_reconcile_shard WHERE job_id = ?", jobId);
    }

    private static ReconcileShardRecord map(ResultSet rs, int rowNum) throws SQLException {
        return new ReconcileShardRecord(
                rs.getLong("id"),
                rs.getString("job_id"),
                rs.getInt("shard_index"),
                rs.getString("predicate"),
                ReconcileShardStatus.valueOf(rs.getString("status")),
                rs.getLong("source_keys"),
                rs.getLong("sink_keys"),
                rs.getLong("missing_keys"),
                rs.getLong("extra_keys"),
                rs.getLong("field_diffs"),
                rs.getInt("truncated") == 1,
                rs.getInt("attempts"),
                rs.getString("last_error"),
                toInstant(rs.getString("started_at")),
                toInstant(rs.getString("ended_at")),
                Instant.parse(rs.getString("created_at")));
    }

    static String toText(Instant instant) {
        return instant == null ? null : instant.toString();
    }

    static Instant toInstant(String text) {
        return text == null || text.isBlank() ? null : Instant.parse(text);
    }
}
