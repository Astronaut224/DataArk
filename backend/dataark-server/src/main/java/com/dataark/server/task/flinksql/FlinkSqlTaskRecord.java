package com.dataark.server.task.flinksql;

import java.time.Instant;

/** Flink SQL 任务行（仅任务级元信息与当前版本指针；版本内容在 {@code flink_sql_task_version}）。 */
public record FlinkSqlTaskRecord(
        String id,
        String name,
        String description,
        String sourceDatasourceId,
        String sinkDatasourceId,
        int currentVersion,
        String leftServerId,
        String rightServerId,
        String createdBy,
        Instant createdAt,
        Instant updatedAt) {
}
