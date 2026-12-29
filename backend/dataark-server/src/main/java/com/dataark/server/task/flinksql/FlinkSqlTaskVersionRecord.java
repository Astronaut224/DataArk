package com.dataark.server.task.flinksql;

import java.time.Instant;

/** Flink SQL 不可变版本行：只 INSERT / SELECT，数据库触发器拒绝 UPDATE。 */
public record FlinkSqlTaskVersionRecord(
        String id,
        String taskId,
        int version,
        String specJson,
        String checksum,
        String sqlPreviewMasked,
        Instant createdAt,
        String createdBy) {
}
