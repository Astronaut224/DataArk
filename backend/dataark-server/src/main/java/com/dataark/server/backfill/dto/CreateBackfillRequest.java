package com.dataark.server.backfill.dto;

import java.util.List;

/**
 * 创建补数作业的请求。
 *
 * @param tableName   源表裸名（库由任务里的源数据源决定）
 * @param rangeColumn 分片列（时间列或整型主键列）
 * @param rangeStart  TIME 用 ISO 时间，KEY 用整数
 * @param rangeEnd    左闭右开
 * @param columns     可选列映射；为空表示 SELECT * 并按同名写入
 */
public record CreateBackfillRequest(
        String tableName,
        String mode,
        String rangeColumn,
        String rangeStart,
        String rangeEnd,
        Integer shardCount,
        Integer batchSize,
        Integer maxAttempts,
        List<ColumnRequest> columns) {

    public record ColumnRequest(String sourceColumn, String sinkColumn) {
    }
}
