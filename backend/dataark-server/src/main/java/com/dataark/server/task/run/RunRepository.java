package com.dataark.server.task.run;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 运行记录持久化。 */
@Repository
public class RunRepository {

    private final JdbcTemplate jdbcTemplate;

    public RunRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public void insert(RunRecord run) {
        insert(run, null);
    }

    /**
     * 插入一条 run（B04）。
     *
     * @param switchoverId 非 null 表示这是「先起后停」切换产生的**新** run：
     *                     它带标记，因此不占用「每任务一个普通活跃 run」的唯一位，
     *                     允许与旧 run 并存（部分唯一索引见 V019）
     */
    public void insert(RunRecord run, String switchoverId) {
        jdbcTemplate.update(
                """
                INSERT INTO sync_task_run (id, task_id, task_version, job_id, status, trigger,
                                           parallelism, queue_seq, savepoint_path,
                                           savepoint_trigger_id, message, created_at, started_at,
                                           ended_at, updated_at, switchover_id)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                run.id(),
                run.taskId(),
                run.taskVersion(),
                run.jobId(),
                run.status().name(),
                run.trigger(),
                run.parallelism(),
                run.queueSeq(),
                run.savepointPath(),
                run.savepointTriggerId(),
                run.message(),
                run.createdAt().toString(),
                nullableInstant(run.startedAt()),
                nullableInstant(run.endedAt()),
                run.updatedAt().toString(),
                switchoverId);
    }

    /**
     * 清除切换标记（B04）：切换成功后新 run 变成「普通活跃 run」，
     * 恢复「每任务最多一个活跃 run」的原有不变量。
     *
     * <p>只有在**旧 run 已终态**时才能清，否则会撞唯一索引——这正是我们想要的保护。
     */
    public int clearSwitchoverMarker(String switchoverId) {
        return jdbcTemplate.update(
                "UPDATE sync_task_run SET switchover_id = NULL WHERE switchover_id = ?", switchoverId);
    }

    /** 某条切换产生的新 run（切换状态机据此判断新作业死活）。 */
    public Optional<RunRecord> findBySwitchover(String switchoverId) {
        return jdbcTemplate.query(SELECT + " WHERE switchover_id = ?",
                (rs, rowNum) -> map(rs), switchoverId).stream().findFirst();
    }

    /**
     * 回写指标快照（V0.3.0）。
     *
     * <p>只写这三列，不动状态：指标采集失败或延迟都不该影响运行状态机的判断。
     * null 值表示这次没采到，用 {@code COALESCE} 保留上一次成功采集的值，
     * 避免"一次 REST 抖动就把已采集的数字抹成空"。
     */
    /**
     * 每个任务**最近一次运行**的指标读数（V0.3.0 总览用）。
     *
     * <p>刻意不把这三列塞进 {@link RunRecord}：那样会让状态机里所有
     * {@code new RunRecord(...)} 都要跟着改，而指标和状态流转毫无关系。
     * 单独一个只读查询更安全，也让"指标采不到"和"状态未知"互不干扰。
     *
     * @return taskId → 最近一次运行的读数（可能为 null 字段）
     */
    public List<TaskMetricRow> findLatestMetricsPerTask() {
        return jdbcTemplate.query("""
                SELECT task_id, source_reads, sink_writes, metrics_at
                  FROM sync_task_run
                 WHERE rowid IN (SELECT MAX(rowid) FROM sync_task_run GROUP BY task_id)
                   AND metrics_at IS NOT NULL
                """,
                (rs, rowNum) -> new TaskMetricRow(
                        rs.getString("task_id"),
                        nullableLong(rs, "source_reads"),
                        nullableLong(rs, "sink_writes"),
                        instantOrNull(rs.getString("metrics_at"))));
    }

    /**
     * 读可空 BIGINT。
     *
     * <p>不能用 {@code (Long) rs.getObject(...)}：SQLite INTEGER 在值较小时由 JDBC 驱动返回
     * {@code Integer}，强转会抛 ClassCastException（实测被上层 catch 吞掉，页面永远显示"未接入"）。
     */
    private static Long nullableLong(ResultSet rs, String column) throws SQLException {
        long value = rs.getLong(column);
        return rs.wasNull() ? null : value;
    }

    /** 指标读数行：只用于总览聚合。 */
    public record TaskMetricRow(String taskId, Long sourceReads, Long sinkWrites, Instant metricsAt) {
    }

    public void updateMetrics(String id, Long sourceReads, Long sinkWrites, Instant metricsAt) {
        jdbcTemplate.update(
                """
                UPDATE sync_task_run
                   SET source_reads = COALESCE(?, source_reads),
                       sink_writes  = COALESCE(?, sink_writes),
                       metrics_at   = COALESCE(?, metrics_at)
                 WHERE id = ?
                """,
                sourceReads,
                sinkWrites,
                nullableInstant(metricsAt),
                id);
    }

    public void update(RunRecord run) {
        jdbcTemplate.update(
                """
                UPDATE sync_task_run
                   SET job_id = ?, status = ?, parallelism = ?, queue_seq = ?, savepoint_path = ?,
                       savepoint_trigger_id = ?, message = ?,
                       started_at = ?, ended_at = ?, updated_at = ?, flink_state = ?
                 WHERE id = ?
                """,
                run.jobId(),
                run.status().name(),
                run.parallelism(),
                run.queueSeq(),
                run.savepointPath(),
                run.savepointTriggerId(),
                run.message(),
                nullableInstant(run.startedAt()),
                nullableInstant(run.endedAt()),
                run.updatedAt().toString(),
                run.flinkState(),
                run.id());
    }

    public Optional<RunRecord> findById(String id) {
        return jdbcTemplate.query(SELECT + " WHERE id = ?", (rs, rowNum) -> map(rs), id)
                .stream().findFirst();
    }

    public List<RunRecord> findByTask(String taskId) {
        return jdbcTemplate.query(
                SELECT + " WHERE task_id = ? ORDER BY created_at DESC, id DESC",
                (rs, rowNum) -> map(rs),
                taskId);
    }

    /**
     * 排队中的 run，按「先来先服务」排序（B01 推进用）。
     *
     * <p><b>为什么不用 created_at 排序</b>：时间以 {@code Instant.toString()} 存储，
     * 会省略末尾的 0（{@code .12Z} 与 {@code .9Z}），字符串比较与时间比较不一致，
     * 实测会导致「后来的先提交」——排队被插队。这里用 SQLite 的 {@code rowid}
     * （插入顺序且单调递增）保证严格 FIFO；换库时需改为显式序号列。
     */
    public List<RunRecord> findQueued() {
        return jdbcTemplate.query(
                SELECT + " WHERE status = 'QUEUED' ORDER BY queue_seq, created_at, id",
                (rs, rowNum) -> map(rs));
    }

    /**
     * 下一个排队序号（B16）。
     *
     * <p>用「当前最大值 + 1」而不是时间戳：时间戳会重复（同一毫秒入队），
     * 重复序号会让"先来先服务"变成不确定顺序。
     */
    public int nextQueueSeq() {
        Integer max = jdbcTemplate.queryForObject(
                "SELECT COALESCE(MAX(queue_seq), 0) FROM sync_task_run", Integer.class);
        return (max == null ? 0 : max) + 1;
    }

    /** 当前活跃 run（数据库另有部分唯一索引兜底）。 */
    public Optional<RunRecord> findActive(String taskId) {
        return jdbcTemplate.query(
                SELECT + " WHERE task_id = ? AND status IN ('QUEUED', 'SUBMITTING', 'RUNNING', 'STOPPING')",
                (rs, rowNum) -> map(rs),
                taskId).stream().findFirst();
    }

    public List<RunRecord> findActiveAll() {
        return jdbcTemplate.query(
                SELECT + " WHERE status IN ('QUEUED', 'SUBMITTING', 'RUNNING', 'STOPPING') ORDER BY updated_at DESC",
                (rs, rowNum) -> map(rs));
    }

    /**
     * 每个任务**最新**的一条运行记录（V0.3.0 总览聚合用）。
     *
     * <p>用 {@code MAX(rowid)} 而不是 {@code MAX(created_at)}：时间以 {@code Instant.toString()} 存储，
     * 会省略末尾 0，同 {@link #findQueued()} 里记录的问题一样，字符串比较与真实时间不一致。
     * {@code rowid} 是插入顺序且单调，取最大即"最后写入的那条"。
     *
     * <p>一条 SQL 取全部任务的最新运行，避免总览页对每个任务各发一次查询（N+1）。
     */
    public List<RunRecord> findLatestPerTask() {
        return jdbcTemplate.query(
                SELECT + """
                         WHERE rowid IN (SELECT MAX(rowid) FROM sync_task_run GROUP BY task_id)
                         ORDER BY created_at DESC, id DESC
                        """,
                (rs, rowNum) -> map(rs));
    }

    /**
     * 跨任务的最近运行记录（运行日志页 / 总览"最近运行"用）。
     *
     * @param limit  条数上限（调用方已做上限收敛）
     * @param taskId 可选：只看某个任务
     * @param status 可选：只看某个状态
     */
    public List<RunRecord> findRecent(int limit, String taskId, String status) {
        StringBuilder sql = new StringBuilder(SELECT).append(" WHERE 1 = 1");
        List<Object> args = new java.util.ArrayList<>();
        if (taskId != null && !taskId.isBlank()) {
            sql.append(" AND task_id = ?");
            args.add(taskId);
        }
        if (status != null && !status.isBlank()) {
            sql.append(" AND status = ?");
            args.add(status);
        }
        sql.append(" ORDER BY created_at DESC, id DESC LIMIT ?");
        args.add(limit);
        return jdbcTemplate.query(sql.toString(), (rs, rowNum) -> map(rs), args.toArray());
    }

    private static final String SELECT = """
            SELECT id, task_id, task_version, job_id, status, trigger, parallelism, queue_seq,
                   savepoint_path,
                   savepoint_trigger_id, message, created_at, started_at, ended_at, updated_at,
                   flink_state
              FROM sync_task_run
            """;

    private static RunRecord map(ResultSet rs) throws SQLException {
        return new RunRecord(
                rs.getString("id"),
                rs.getString("task_id"),
                rs.getInt("task_version"),
                rs.getString("job_id"),
                RunStatus.valueOf(rs.getString("status")),
                rs.getString("trigger"),
                rs.getInt("parallelism"),
                (Integer) rs.getObject("queue_seq"),
                rs.getString("savepoint_path"),
                rs.getString("savepoint_trigger_id"),
                rs.getString("message"),
                Instant.parse(rs.getString("created_at")),
                instantOrNull(rs.getString("started_at")),
                instantOrNull(rs.getString("ended_at")),
                Instant.parse(rs.getString("updated_at")),
                rs.getString("flink_state"));
    }

    private static String nullableInstant(Instant value) {
        return value == null ? null : value.toString();
    }

    private static Instant instantOrNull(String value) {
        return value == null || value.isBlank() ? null : Instant.parse(value);
    }
}
