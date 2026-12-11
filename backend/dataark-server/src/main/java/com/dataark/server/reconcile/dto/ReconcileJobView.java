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
        /** 该任务版本是否启用 ETL（false 时下面两个字段恒为 0/null）。 */
        boolean etlEnabled,
        /** ETL 规则版本（非 ETL 为 0）。报告要能说清"依据哪一版口径"。 */
        int etlRulesVersion,
        /** 该版本快照的 checksum；null 表示版本已不可读（历史作业）。 */
        String specChecksum,
        /**
         * 之后任务又被改过（当前版本 checksum ≠ 本作业依据的 checksum）。
         * <p>不阻断结论，但界面必须提示"这是旧口径的结论"，避免被当成"现在也一致"。
         */
        boolean rulesChanged,
        String message,
        int maxKeys,
        int sampleLimit,
        int shardCount,
        Instant createdAt,
        Instant startedAt,
        Instant endedAt,
        Instant updatedAt) {
}
