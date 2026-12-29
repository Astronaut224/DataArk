package com.dataark.server.task.flinksql.dto;

import com.dataark.server.task.flinksql.FlinkSqlTaskSpecDocument;
import java.time.Instant;

/** Flink SQL 不可变版本视图（只读）。 */
public record FlinkSqlTaskVersionView(
        int version,
        String checksum,
        Instant createdAt,
        String createdBy,
        String sqlPreviewMasked,
        FlinkSqlTaskSpecDocument spec) {
}
