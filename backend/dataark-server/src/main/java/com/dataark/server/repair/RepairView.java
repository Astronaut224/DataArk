package com.dataark.server.repair;

import java.time.Instant;
import java.util.List;

/**
 * 修复视图（B29）。
 *
 * @param snapshotSample 删除前快照的**样本**（完整快照可能上千行，接口只回前若干条，
 *                       完整内容在库里，供追溯与手工回补）
 * @param canConfirm     是否还能确认执行（前端据此决定按钮可用性）
 */
public record RepairView(
        String id,
        String taskId,
        String reconcileJobId,
        RepairRecord.RepairType repairType,
        String sinkTable,
        String keyColumns,
        RepairStatus status,
        int plannedKeys,
        int deletedRows,
        int skippedKeys,
        String reason,
        String message,
        List<SnapshotEntry> snapshotSample,
        boolean canConfirm,
        Instant createdAt,
        Instant updatedAt,
        Instant finishedAt) {

    /**
     * 快照条目。
     *
     * @param key    组合键的规范化文本
     * @param values 该行扫描到的列值（键列在前）
     */
    public record SnapshotEntry(String key, List<String> values) {
    }
}
