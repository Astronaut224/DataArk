package com.dataark.server.task;

import java.time.Instant;

/**
 * 任务主记录（可变部分：名称/描述/状态/当前版本指针/server-id 分配）。
 *
 * @param serverId MySQL CDC server-id 区间，**任务级权威值**且全库唯一（唯一索引保证）；
 *                 版本快照里也存一份，但那只是历史留痕，提交时以此字段为准
 */
public record TaskRecord(
        String id,
        String name,
        String description,
        String sourceDatasourceId,
        String sinkDatasourceId,
        TaskStatus status,
        int currentVersion,
        int parallelism,
        String schemaChangeBehavior,
        String serverId,
        Instant createdAt,
        Instant updatedAt) {
}
