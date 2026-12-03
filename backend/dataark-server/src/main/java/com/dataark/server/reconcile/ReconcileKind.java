package com.dataark.server.reconcile;

/** 差异类型（PRD：数量一致 ≠ 内容一致，四类分开报告）。 */
public enum ReconcileKind {
    /** 源端有、目标端没有。 */
    MISSING,
    /** 目标端有、源端没有。 */
    EXTRA,
    /** 两侧都有同一主键，但字段值不同。 */
    FIELD
}
