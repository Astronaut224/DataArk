package com.dataark.server.backfill;

import java.time.Instant;

/**
 * 补数作业记录。
 *
 * @param rangeColumn 分片列（时间列或主键列）
 * @param keys        KEYS 模式下的差异键（逗号分隔整数）；其它模式为 null
 * @param notes       作业说明（如「覆盖 N 个键、多余键补不了」）；**执行期不会被 message 覆盖**
 * @param cancelRequested 取消标记：执行器在分片之间检查，避免「取消后仍在跑下一片」
 */
public record BackfillJobRecord(
        String id,
        String taskId,
        int taskVersion,
        String tableName,
        String sinkTable,
        BackfillMode mode,
        String rangeColumn,
        String rangeStart,
        String rangeEnd,
        String keys,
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
