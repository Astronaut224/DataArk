package com.dataark.server.reconcile;

import java.time.Instant;

/**
 * 核对作业。
 *
 * @param taskVersion      核对依据的任务版本（报告可解释：是拿哪一版映射比的）
 * @param keyColumns       组合键列（目标列名）
 * @param comparedColumns  参与比对的列（目标列名），逗号分隔
 * @param rangeMode        范围模式 TIME/KEY（必须持久化，否则重新执行无法rebuild同一个谓词）
 * @param rangeColumn      可选的范围列（做「按月/日」核对时用）
 * @param shardCount       计划的分片数（1 = 单次全表扫描；B21）
 * @param schemaChecked    是否真的做过 schema 对比（B22）。false 与「检查过且干净」必须区分：
 *                         前者表示读不到表结构，结论强度更弱
 * @param schemaErrors     结构性不兼容数（缺列/类型族不同），>0 时核对判 DIFF_FOUND
 * @param schemaWarnings   容量收窄数（长度/精度/整数位），仅提示，不改判状态
 * @param truncated        是否达到 maxKeys 上限（true 表示**未完整核对**，结论不可当作通过）
 * @param sequenceProtected 任务当时是否配置 sequence 列（未配置时报告需提示乱序/并发风险）
 */
public record ReconcileJobRecord(
        String id,
        String taskId,
        String taskName,
        int taskVersion,
        String tableName,
        String sinkTable,
        String keyColumns,
        String comparedColumns,
        String rangeMode,
        String rangeColumn,
        String rangeStart,
        String rangeEnd,
        int maxKeys,
        int sampleLimit,
        int shardCount,
        ReconcileStatus status,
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
        Instant createdAt,
        Instant startedAt,
        Instant endedAt,
        Instant updatedAt) {
}
