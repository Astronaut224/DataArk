package com.dataark.server.backfill.dto;

import com.dataark.server.backfill.BackfillStatus;
import java.time.Instant;

/** 补数作业视图（含进度）。 */
public record BackfillJobView(
        String id,
        String taskId,
        String taskName,
        int taskVersion,
        String tableName,
        String sinkTable,
        String mode,
        String rangeColumn,
        String rangeStart,
        String rangeEnd,
        /** 作业说明（如「覆盖 N 个差异键、多余键补不了」）；执行期不被 message 覆盖 */
        String notes,
        int shardCount,
        int batchSize,
        int maxAttempts,
        BackfillStatus status,
        boolean cancelRequested,
        int totalShards,
        int succeededShards,
        int failedShards,
        long rowsLoaded,
        String message,
        Instant createdAt,
        Instant startedAt,
        Instant endedAt,
        Instant updatedAt) {

}
