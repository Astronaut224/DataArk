package com.dataark.server.reconcile;

import java.time.Instant;

/**
 * 一条可复现的差异样本。
 *
 * @param keyValue    组合键的规范化字符串（可直接拿去两边查）
 * @param columnName  仅 FIELD 差异有值
 * @param sourceValue 源端值（规范化后的文本）
 * @param sinkValue   目标端值（规范化后的文本）
 */
public record ReconcileDiffRecord(
        long id,
        String jobId,
        ReconcileKind kind,
        String keyValue,
        String columnName,
        String sourceValue,
        String sinkValue,
        Instant createdAt) {
}
