package com.dataark.server.reconcile;

/** 核对状态。 */
public enum ReconcileStatus {
    /** 已创建，尚未执行。 */
    PENDING,
    /** 执行中。 */
    RUNNING,
    /** 完成且四类差异均为 0。 */
    SUCCEEDED,
    /** 完成但发现差异。 */
    DIFF_FOUND,
    /** 执行失败（连接/权限/表不存在等）。 */
    FAILED,
    /** 已取消。 */
    CANCELED;

    public boolean terminal() {
        return this == SUCCEEDED || this == DIFF_FOUND || this == FAILED || this == CANCELED;
    }
}
