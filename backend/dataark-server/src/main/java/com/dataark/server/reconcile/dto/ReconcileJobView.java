package com.dataark.server.reconcile.dto;

import java.time.Instant;
import java.util.List;

/**
 * 核对结果视图。
 *
 * @param taskVersion       核对依据的任务版本（报告可解释：拿哪一版映射比的）
 * @param truncated         是否达到扫描上限；**true 表示未完整核对**，不能当作一致
 * @param sequenceProtected 任务是否配置 sequence 列；未配置时结论需考虑乱序/并发写入影响
 * @param message           结论摘要（含截断提示与已知限制提示）
 * @param shardCount        计划的分片数（1 = 单次全表扫描；分片进度见 GET /reconciliations/{id}/shards）
 * @param schemaChecked     是否做过表结构对比（B22）；false 表示读不到结构，不能当作"结构一致"
 * @param schemaErrors      结构性不兼容条数（缺列/类型族不同）>0 ⇒ 结论为发现差异
 * @param schemaWarnings    容量收窄条数（长度/精度），仅提示

 */
public record ReconcileJobView(
        String id,
        String taskId,
        String taskName,
        int taskVersion,
        String tableName,
        String sinkTable,
        List<String> keyColumns,
        List<String> comparedColumns,
        String rangeMode,
        String rangeColumn,
        String rangeStart,
        String rangeEnd,
        String status,
        long sourceRows,
        long sinkRows,
        long sourceKeys,
        long sinkKeys,
        long missingKeys,
        long extraKeys,
        long fieldDiffs,
        boolean truncated,
        boolean sequenceProtected,
        boolean schemaChecked,
        int schemaErrors,
        int schemaWarnings,
        String message,
        int maxKeys,
        int sampleLimit,
        int shardCount,
        Instant createdAt,
        Instant startedAt,
        Instant endedAt,
        Instant updatedAt) {
}
