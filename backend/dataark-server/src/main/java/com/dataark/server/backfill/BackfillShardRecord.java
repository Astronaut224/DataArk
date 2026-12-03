package com.dataark.server.backfill;

import java.time.Instant;

/**
 * 补数分片记录。
 *
 * @param predicate 平台生成的安全 WHERE 片段（左闭右开）
 * @param attempts  已尝试次数（重试会累加）
 */
public record BackfillShardRecord(
        String id,
        String jobId,
        int shardIndex,
        String predicate,
        ShardStatus status,
        int attempts,
        long rowsRead,
        long rowsLoaded,
        String lastError,
        Instant startedAt,
        Instant endedAt,
        Instant updatedAt) {
}
