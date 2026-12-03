package com.dataark.server.reconcile;

import java.util.List;

/**
 * 「重新计算出来的当前多余键」（B29）。
 *
 * <p>为什么不用核对作业里已存的差异：`sync_reconcile_diff` 只保存**抽样**（`sampleLimit`），
 * 不是全部多余键。拿样本来做删除，等于"修一部分、假装修完了"。
 * 所以修复必须**按核对作业同一套参数重新扫描**，拿到真实的键集合。
 *
 * @param keyColumns    键列（顺序即 {@link ExtraKey#keyValues()} 的顺序）
 * @param extras        当前确实多余的键（源端没有、目标端有）
 * @param scannedSinkKeys 目标端本次扫描到的键数（用于报告与判断是否异常）
 * @param truncated     任一侧触顶（`maxKeys`）——**为 true 时禁止删除**：集合不完整
 */
public record ExtraKeyScan(
        String jobId,
        String taskId,
        String sinkTable,
        List<String> keyColumns,
        List<ExtraKey> extras,
        int scannedSinkKeys,
        boolean truncated) {

    /**
     * 一个多余键。
     *
     * @param keyText   组合键的规范化文本（展示与去重用的唯一标识）
     * @param keyValues 键列各自的原始值（顺序与 {@code keyColumns} 一致，删除时用它拼参数）
     * @param values    该行扫描到的全部列值（键列在前，用于删除前留快照）
     */
    public record ExtraKey(String keyText, List<String> keyValues, List<String> values) {
    }

    public boolean empty() {
        return extras.isEmpty();
    }
}
