package com.dataark.server.backfill;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/**
 * 启动收敛「进程死亡时遗留的补数作业」（2026-12-11 真机实测发现）。
 *
 * <p>真机现场：补数到一半 kill 平台进程，重启后作业仍是 {@code RUNNING}，
 * message 还是死进程写的「执行中：分片 0 已加载 6000 行」。
 * 后果是**永久卡死**：没有线程在跑，而 {@code retry-failed} 只认 FAILED 分片，
 * 于是既不会前进也重试不了。
 *
 * <p>这里直接构造那个状态（RUNNING 作业 + RUNNING 分片），再跑一次启动收敛，
 * 断言它变成「可重试」的终态——这是用户能自救的前提。
 */
@SpringBootTest
@ActiveProfiles("test")
class BackfillInterruptedStartupTest {

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private BackfillRepository repository;

    @Autowired
    private BackfillInterruptedStartup startup;

    /** 造一条最小可用的数据源（sync_task 对它有外键）。 */
    private String insertDatasource(String type) {
        String id = "ds_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        jdbcTemplate.update("""
                INSERT INTO sync_datasource
                    (id, name, type, host, port, http_port, database_name, username, status,
                     config_version, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                id, "ds-" + id, type, "127.0.0.1", 3306, null, "demo", "u", "UNKNOWN",
                1, now(), now());
        return id;
    }

    /** 造一条最小可用的任务（sync_backfill_job 对它有外键，且 task_version 要能对上）。 */
    private String insertTask() {
        String source = insertDatasource("MYSQL");
        String sink = insertDatasource("DORIS");
        String id = "task_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        jdbcTemplate.update("""
                INSERT INTO sync_task
                    (id, name, source_datasource_id, sink_datasource_id, status, current_version,
                     parallelism, schema_change_behavior, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                id, "t-" + id, source, sink, "DISABLED", 1, 1, "lenient", now(), now());
        return id;
    }

    private String insertJob(String status) {
        String jobId = "bf_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        String taskId = insertTask();
        // 列名与 V004/V009/V010 迁移一致（task_name 是视图字段，不是表列）
        jdbcTemplate.update("""
                INSERT INTO sync_backfill_job
                    (id, task_id, task_version, table_name, sink_table, mode, range_column,
                     range_start, range_end, keys, notes, shard_count, batch_size, max_attempts,
                     status, cancel_requested, total_shards, succeeded_shards, failed_shards,
                     rows_loaded, message, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                jobId, taskId, 1, "p3_orders", "p3_orders", "KEY", "id",
                "1", "1000", null, "notes-keep", 2, 100, 1,
                status, 0, 2, 0, 0, 0, null, now(), now());
        return jobId;
    }

    private void insertShard(String jobId, int index, String status) {
        jdbcTemplate.update("""
                INSERT INTO sync_backfill_shard
                    (id, job_id, shard_index, predicate, status, attempts, rows_read, rows_loaded,
                     last_error, started_at, ended_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                "bfs_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16),
                jobId, index, "`id` < " + index, status, 1, 10, 10, null, now(), null, now());
    }

    private static String now() {
        return Instant.now().toString();
    }

    private String statusOf(String jobId) {
        return jdbcTemplate.queryForObject(
                "SELECT status FROM sync_backfill_job WHERE id = ?", String.class, jobId);
    }

    private List<String> shardStatuses(String jobId) {
        return jdbcTemplate.queryForList(
                "SELECT status FROM sync_backfill_shard WHERE job_id = ? ORDER BY shard_index",
                String.class, jobId);
    }

    @Test
    @DisplayName("孤儿 RUNNING 作业在启动时收敛为可重试终态（否则永久卡死）")
    void reconcilesOrphanedRunningJob() {
        String jobId = insertJob("RUNNING");
        insertShard(jobId, 0, "SUCCEEDED");
        insertShard(jobId, 1, "RUNNING");   // 进程死在这一片上

        startup.run(null);

        assertThat(statusOf(jobId))
                .as("有分片成功过 → PARTIAL（只重跑失败分片），才是最小重跑代价")
                .isEqualTo("PARTIAL");
        assertThat(shardStatuses(jobId))
                .as("在飞分片必须变成 FAILED —— resetFailedShards 只认 FAILED，否则重试按钮是空的")
                .containsExactly("SUCCEEDED", "FAILED");
    }

    @Test
    @DisplayName("一个分片都没成功的孤儿作业收敛为 FAILED（需要整体重跑）")
    void reconcilesOrphanedJobWithoutSuccess() {
        String jobId = insertJob("RUNNING");
        insertShard(jobId, 0, "RUNNING");
        insertShard(jobId, 1, "PENDING");

        startup.run(null);

        assertThat(statusOf(jobId)).isEqualTo("FAILED");
        assertThat(shardStatuses(jobId)).containsExactly("FAILED", "PENDING");
    }

    @Test
    @DisplayName("收敛后必须能重试：resetFailedShards 能把中断分片复位")
    void interruptedShardsCanBeRetried() {
        String jobId = insertJob("RUNNING");
        insertShard(jobId, 0, "RUNNING");
        startup.run(null);

        int reset = repository.resetFailedShards(jobId);

        assertThat(reset).as("中断分片必须可被重试流程接手").isEqualTo(1);
        assertThat(shardStatuses(jobId)).containsExactly("PENDING");
    }

    @Test
    @DisplayName("说明文字要讲清「为什么停了、怎么继续」，不能只说失败")
    void recordsActionableMessage() {
        String jobId = insertJob("RUNNING");
        insertShard(jobId, 0, "RUNNING");

        startup.run(null);

        String message = jdbcTemplate.queryForObject(
                "SELECT message FROM sync_backfill_job WHERE id = ?", String.class, jobId);
        assertThat(message).contains("平台重启").contains("重试失败分片");
        // notes 是用户自己写的作业说明，不能被覆盖
        String notes = jdbcTemplate.queryForObject(
                "SELECT notes FROM sync_backfill_job WHERE id = ?", String.class, jobId);
        assertThat(notes).isEqualTo("notes-keep");
    }

    @Test
    @DisplayName("已终态的作业不受影响（不能把成功的作业改成失败）")
    void leavesTerminalJobsAlone() {
        String jobId = insertJob("SUCCEEDED");
        insertShard(jobId, 0, "SUCCEEDED");

        startup.run(null);

        assertThat(statusOf(jobId)).isEqualTo("SUCCEEDED");
        assertThat(shardStatuses(jobId)).containsExactly("SUCCEEDED");
    }
}
