package com.dataark.server.task.etl;

import java.time.Instant;

/**
 * 一次 ETL 规则发布决策（GL7 §6.3.2）。
 *
 * @param taskVersion  决策针对的版本（不可变，故这是稳定引用）
 * @param strategy     存量处理策略
 * @param rangeColumn  范围重算的列（仅 RANGE_RECOMPUTE）
 * @param changeSummary 变更摘要（由 {@link EtlChangeClassifier} 生成）
 * @param riskLevel    NONE / HIGH
 * @param riskAcknowledged 高风险变更是否已被显式接受
 * @param mixedRules   该决策是否使任务进入"混合口径"
 * @param backfillJobId 重算对应的补数作业（执行状态从补数作业表读，不重复存）
 */
public record EtlPublishRecord(
        String id,
        String taskId,
        int taskVersion,
        Strategy strategy,
        String rangeColumn,
        String rangeStart,
        String rangeEnd,
        String changeSummary,
        String riskLevel,
        boolean riskAcknowledged,
        boolean mixedRules,
        String backfillJobId,
        String note,
        String decidedBy,
        Instant decidedAt) {

    /**
     * 四种存量处理策略（§6.3.1）。
     *
     * <p>{@link #HOLD} 是**默认**：保存配置版本，但不改变运行中的口径。
     */
    public enum Strategy {
        /** 仅增量生效：新规则只作用于后续变更，存量保持旧口径（会形成混合口径）。 */
        INCREMENTAL_ONLY,
        /** 指定范围重算：复用补数，对指定范围按新规则重加工（范围外仍是旧口径）。 */
        RANGE_RECOMPUTE,
        /** 全量重算：对可重建存量按新规则重加工（执行前必须做过资源评估）。 */
        FULL_RECOMPUTE,
        /** 暂不发布（默认）：只存版本，继续用现有配置跑。 */
        HOLD;

        public boolean mixedRules() {
            // 只有"仅增量生效"和"范围重算"会让目标端长期存在两种口径
            return this == INCREMENTAL_ONLY || this == RANGE_RECOMPUTE;
        }
    }

    /** 是否需要用户显式接受高风险变更。 */
    public boolean needsAcknowledgement() {
        return "HIGH".equals(riskLevel) && !riskAcknowledged;
    }
}
