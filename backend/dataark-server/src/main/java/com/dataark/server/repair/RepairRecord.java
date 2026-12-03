package com.dataark.server.repair;

import java.time.Instant;

/**
 * 一次「多余键修复」（B29）。
 *
 * @param reconcileJobId 发起依据的核对作业（追溯用；删除依据是执行时刻的复核）
 * @param plannedKeys    计划删除的键数（计划时刻复核结果）
 * @param deletedRows    实际删除行数（Doris 影响行数之和）
 * @param skippedKeys    执行前复核发现"已不满足删除条件"的键数（不会被删）
 * @param snapshotJson   删除前快照（键 + 行值，JSON；有上限）
 * @param reason         why：删除生产数据必须留下理由（必填）
 */
public record RepairRecord(
        String id,
        String taskId,
        String reconcileJobId,
        RepairType repairType,
        String sinkTable,
        String keyColumns,
        RepairStatus status,
        int plannedKeys,
        int deletedRows,
        int skippedKeys,
        String snapshotJson,
        String reason,
        String message,
        Instant createdAt,
        Instant updatedAt,
        Instant finishedAt) {

    /** 复制并替换字段（null 保持不变；数值用 Integer 以区分"未提供"）。 */
    public RepairRecord copy(RepairStatus status, Integer plannedKeys, Integer deletedRows,
                             Integer skippedKeys, String snapshotJson, String message,
                             Instant finishedAt) {
        return new RepairRecord(
                id, taskId, reconcileJobId, repairType, sinkTable, keyColumns,
                status == null ? this.status : status,
                plannedKeys == null ? this.plannedKeys : plannedKeys,
                deletedRows == null ? this.deletedRows : deletedRows,
                skippedKeys == null ? this.skippedKeys : skippedKeys,
                snapshotJson == null ? this.snapshotJson : snapshotJson,
                reason,
                message == null ? this.message : message,
                createdAt, Instant.now(), finishedAt == null ? this.finishedAt : finishedAt);
    }

    /** 修复类型；当前只有「多余键」一种（缺失键走补数，字段差异靠重同步）。 */
    public enum RepairType {
        EXTRA_KEYS
    }
}
