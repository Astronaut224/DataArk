package com.dataark.server.task.flinksql.dto;

import com.dataark.server.task.flinksql.FlinkSqlRunRecord;
import com.dataark.server.task.flinksql.FlinkSqlRunStatus;
import java.time.Instant;

/** Flink SQL 运行视图：只暴露脱敏后的运行摘要，不包含 SQL、口令或专属集群管理端点。 */
public record FlinkSqlRunView(
        String id,
        String taskId,
        String taskName,
        int taskVersion,
        String jobId,
        String jobName,
        FlinkSqlRunStatus status,
        String trigger,
        int parallelism,
        String message,
        String flinkState,
        String clusterId,
        String createdBy,
        Instant createdAt,
        Instant startedAt,
        Instant endedAt,
        Instant updatedAt) {

    public static FlinkSqlRunView from(FlinkSqlRunRecord run, String taskName) {
        return new FlinkSqlRunView(
                run.id(), run.taskId(), taskName, run.taskVersion(), run.jobId(), run.jobName(),
                run.status(), run.trigger(), run.parallelism(), run.message(), run.flinkState(),
                run.clusterId(), run.createdBy(), run.createdAt(), run.startedAt(), run.endedAt(),
                run.updatedAt());
    }
}
