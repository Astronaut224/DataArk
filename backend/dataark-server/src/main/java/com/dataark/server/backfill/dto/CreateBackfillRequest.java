package com.dataark.server.backfill.dto;

import java.util.List;

/**
 * 创建补数作业的请求。
 *
 * <p><b>区间语义（全平台唯一口径，2026-12-13 统一）</b>：KEY 模式下 `rangeStart`/`rangeEnd`
 * 都是**包含**的（双闭区间），与核对、自动分片、手动分片共用同一个入口
 * `BackfillPlanner`（不允许各自维护一套边界逻辑）。内部再转成左闭右开谓词，
 * 只是为了"相邻分片首尾衔接、不重叠也不留空档"。
 *
 * @param tableName   源表裸名（库由任务里的源数据源决定）
 * @param rangeColumn 分片列（时间列或整型主键列）
 * @param rangeStart  TIME 用 ISO 时间，KEY 用整数；**包含**
 * @param rangeEnd    KEY 用整数且**包含**；TIME 仍按不包含（与补数历史口径一致，避免边界瞬间重复写入）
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
