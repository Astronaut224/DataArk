package com.dataark.server.task.etl;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

/**
 * ETL 发布决策与「混合口径」状态的读写（GL7）。
 *
 * <p>发布记录 append-only：审计要回答"某次变更当时是谁、按什么策略发布的"，
 * 覆盖或删除历史就等于把审计抹掉。
 */
@Repository
public class EtlPublishRepository {

    private static final RowMapper<EtlPublishRecord> MAPPER = (rs, rowNum) -> new EtlPublishRecord(
            rs.getString("id"),
            rs.getString("task_id"),
            rs.getInt("task_version"),
            EtlPublishRecord.Strategy.valueOf(rs.getString("strategy")),
            rs.getString("range_column"),
            rs.getString("range_start"),
            rs.getString("range_end"),
            rs.getString("change_summary"),
            rs.getString("risk_level"),
            rs.getInt("risk_acknowledged") != 0,
            rs.getInt("mixed_rules") != 0,
            rs.getString("backfill_job_id"),
            rs.getString("note"),
            rs.getString("decided_by"),
            Instant.parse(rs.getString("decided_at")));

    private final JdbcTemplate jdbcTemplate;

    public EtlPublishRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public void insert(EtlPublishRecord record) {
        jdbcTemplate.update("""
                INSERT INTO sync_task_etl_publish
                    (id, task_id, task_version, strategy, range_column, range_start, range_end,
                     change_summary, risk_level, risk_acknowledged, mixed_rules, backfill_job_id,
                     note, decided_by, decided_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                record.id(), record.taskId(), record.taskVersion(), record.strategy().name(),
                record.rangeColumn(), record.rangeStart(), record.rangeEnd(),
                record.changeSummary(), record.riskLevel(),
                record.riskAcknowledged() ? 1 : 0, record.mixedRules() ? 1 : 0,
                record.backfillJobId(), record.note(), record.decidedBy(),
                record.decidedAt().toString());
    }

    public List<EtlPublishRecord> findByTask(String taskId) {
        return jdbcTemplate.query(
                "SELECT * FROM sync_task_etl_publish WHERE task_id = ? ORDER BY decided_at DESC",
                MAPPER, taskId);
    }

    public Optional<EtlPublishRecord> findLatest(String taskId) {
        return findByTask(taskId).stream().findFirst();
    }

    /** 当前「混合口径」状态；没有记录表示从未发布过（等价于未混用）。 */
    public record MixedState(boolean mixed, Integer sinceVersion, Instant sinceAt, String reason) {
        public static final MixedState NONE = new MixedState(false, null, null, null);
    }

    public Optional<MixedState> findState(String taskId) {
        List<MixedState> rows = jdbcTemplate.query("""
                SELECT mixed_rules, mixed_since_version, mixed_since_at, mixed_reason
                  FROM sync_task_etl_state WHERE task_id = ?
                """,
                (rs, rowNum) -> new MixedState(rs.getInt("mixed_rules") != 0,
                        (Integer) rs.getObject("mixed_since_version"),
                        rs.getString("mixed_since_at") == null
                                ? null : Instant.parse(rs.getString("mixed_since_at")),
                        rs.getString("mixed_reason")),
                taskId);
        return rows.stream().findFirst();
    }

    /** 覆盖式更新状态（一行一任务）。 */
    public void saveState(String taskId, MixedState state, Instant updatedAt) {
        int updated = jdbcTemplate.update("""
                UPDATE sync_task_etl_state
                   SET mixed_rules = ?, mixed_since_version = ?, mixed_since_at = ?,
                       mixed_reason = ?, updated_at = ?
                 WHERE task_id = ?
                """,
                state.mixed() ? 1 : 0, state.sinceVersion(),
                state.sinceAt() == null ? null : state.sinceAt().toString(),
                state.reason(), updatedAt.toString(), taskId);
        if (updated == 0) {
            jdbcTemplate.update("""
                    INSERT INTO sync_task_etl_state
                        (task_id, mixed_rules, mixed_since_version, mixed_since_at, mixed_reason, updated_at)
                    VALUES (?, ?, ?, ?, ?, ?)
                    """,
                    taskId, state.mixed() ? 1 : 0, state.sinceVersion(),
                    state.sinceAt() == null ? null : state.sinceAt().toString(),
                    state.reason(), updatedAt.toString());
        }
    }
}
