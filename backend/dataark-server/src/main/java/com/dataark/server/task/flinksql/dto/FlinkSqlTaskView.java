package com.dataark.server.task.flinksql.dto;

import com.dataark.server.task.flinksql.FlinkSqlTaskSpecDocument;
import java.time.Instant;

/** Flink SQL 任务视图：任务级元信息 + 当前版本快照。 */
public record FlinkSqlTaskView(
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
        Instant updatedAt,
        String latestChecksum,
        Instant currentVersionCreatedAt,
        String currentVersionCreatedBy,
        FlinkSqlTaskSpecDocument spec) {
}
