package com.dataark.server.task.run;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 「作业已从 Flink 消失」的标记（ADR-0057 / B69）。
 *
 * <p>只解决一件事：把「哪个 run 是被 Flink 弄丢的，丢之前是什么状态」变成结构化事实。
 * 恢复策略（用哪个保存点/checkpoint）与提交动作不在这一层。
 */
@Repository
public class RunLostRepository {

    private final JdbcTemplate jdbcTemplate;

    public RunLostRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /**
     * 记一笔「这个 run 在 Flink 里没了」。
     *
     * <p>幂等（{@code INSERT OR IGNORE}）：巡检是每 30 秒一轮的，同一 run 可能被重复判定；
     * 重复写不该报错，也不该覆盖第一次的记录（第一次的 {@code lost_at} 才是真实时刻）。
     *
     * @param fromStatus 丢失**之前**的状态（RUNNING / STOPPING / SUBMITTING），决定能否进恢复候选
     */
    public void mark(String runId, String taskId, String fromStatus, Instant lostAt) {
        jdbcTemplate.update(
                "INSERT OR IGNORE INTO sync_run_lost (run_id, task_id, from_status, lost_at) "
                        + "VALUES (?, ?, ?, ?)",
                runId, taskId, fromStatus, lostAt.toString());
    }

    /**
     * 可恢复候选：一次查询取回判定所需的全部字段，避免每行再查一次（ADR-0033 的教训）。
     *
     * <p>五个过滤条件，每一个都对应一个具体的误报场景：
     * <ol>
     *   <li>{@code from_status = 'RUNNING'}：用户主动停止的不救活；
     *   <li>{@code r.status = 'FAILED'}：已经恢复过/还在跑的不用管；
     *   <li>{@code switchover_id IS NULL}：切换产生的 run 交给切换状态机收尾；
     *   <li>该 run 是任务**最近一次**运行：旧丢失不重复出现（恢复成功后新 run 会顶掉它）；
     *   <li>任务当前没有活跃/排队 run：运维可能已经手工点了一次，不制造第二条。
     * </ol>
     *
     * <p>恢复源在同一条 SQL 里带出：优先 checkpoint（{@code sync_run_checkpoint.external_path}），
     * 其次是**同 task_version** 的最新 ACTIVE 保存点——版本变了意味着映射可能变了，
     * 拿旧状态恢复是赌（ADR-0057 决策 2）。
     */
    public List<LostRow> findRecoverable() {
        return jdbcTemplate.query(
                """
                SELECT l.run_id, l.task_id, t.name AS task_name, l.from_status, l.lost_at,
                       r.task_version, t.current_version,
                       c.external_path AS checkpoint_path,
                       sp.path AS savepoint_path
                  FROM sync_run_lost l
                  JOIN sync_task_run  r ON r.id = l.run_id
                  JOIN sync_task      t ON t.id = l.task_id
                  LEFT JOIN sync_run_checkpoint c ON c.run_id = l.run_id
                  -- 保存点必须与「将要提交的版本」一致，即 t.current_version（不是丢失 run 的版本）：
                  -- 恢复走 taskService.currentDocument()，若任务在丢失后被编辑过，
                  -- 拿旧版本的保存点恢复就是拿旧映射套新表结构（ADR-0057 决策 2）。
                  LEFT JOIN sync_task_savepoint sp ON sp.id = (
                        SELECT sp2.id
                          FROM sync_task_savepoint sp2
                          JOIN sync_task_run r2 ON r2.id = sp2.run_id
                         WHERE sp2.task_id = l.task_id
                           AND sp2.status = 'ACTIVE'
                           AND r2.task_version = t.current_version
                         ORDER BY sp2.id DESC
                         LIMIT 1)
                 WHERE l.from_status = 'RUNNING'
                   AND r.status = 'FAILED'
                   AND r.switchover_id IS NULL
                   AND r.id = (SELECT r3.id FROM sync_task_run r3
                                WHERE r3.task_id = r.task_id
                                ORDER BY r3.rowid DESC
                                LIMIT 1)
                   AND NOT EXISTS (SELECT 1 FROM sync_task_run a
                                    WHERE a.task_id = r.task_id
                                      AND a.status IN ('QUEUED', 'SUBMITTING', 'RUNNING', 'STOPPING'))
                 ORDER BY l.lost_at DESC
                """,
                (rs, rowNum) -> map(rs));
    }

    /**
     * 该任务在指定版本下最新的 ACTIVE 保存点（B2 降级用）。
     *
     * <p>用途：checkpoint 路径失效时退到保存点。版本必须与**将要提交的版本**一致——
     * 与候选查询同一口径（见 {@link #findRecoverable()} 的注释）。
     */
    public java.util.Optional<String> findActiveSavepoint(String taskId, int version) {
        return jdbcTemplate.query(
                """
                SELECT sp.path
                  FROM sync_task_savepoint sp
                  JOIN sync_task_run r ON r.id = sp.run_id
                 WHERE sp.task_id = ?
                   AND sp.status = 'ACTIVE'
                   AND r.task_version = ?
                 ORDER BY sp.id DESC
                 LIMIT 1
                """,
                (rs, rowNum) -> rs.getString("path"), taskId, version).stream().findFirst();
    }

    /** 候选行的原始形状（不含策略判断）。 */
    public record LostRow(
            String runId,
            String taskId,
            String taskName,
            String fromStatus,
            Instant lostAt,
            int taskVersion,
            int currentVersion,
            String checkpointPath,
            String savepointPath) {
    }

    private static LostRow map(ResultSet rs) throws SQLException {
        return new LostRow(
                rs.getString("run_id"),
                rs.getString("task_id"),
                rs.getString("task_name"),
                rs.getString("from_status"),
                Instant.parse(rs.getString("lost_at")),
                rs.getInt("task_version"),
                rs.getInt("current_version"),
                rs.getString("checkpoint_path"),
                rs.getString("savepoint_path"));
    }
}
