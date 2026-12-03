package com.dataark.server.backfill.dto;

import com.dataark.server.backfill.ShardStatus;
import java.time.Instant;

/** 分片视图。 */
public record BackfillShardView(
        int shardIndex,
        String predicate,
        ShardStatus status,
        int attempts,
        long rowsRead,
        long rowsLoaded,
        String lastError,
        Instant startedAt,
        Instant endedAt) {
}
