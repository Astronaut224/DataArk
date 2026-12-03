package com.dataark.server.reconcile;

/** 核对分片状态（B21）。 */
public enum ReconcileShardStatus {
    /** 已规划，尚未执行。 */
    PLANNED,
    /** 执行中。 */
    RUNNING,
    /** 完成（含发现差异的情况——差异是「结果」，不是「失败」）。 */
    SUCCEEDED,
    /** 执行失败（连接/权限/表不存在等）：该片结论未知，作业不能宣布完整。 */
    FAILED,
    /** 主动跳过（例如整片无数据）。 */
    SKIPPED;

    public boolean terminal() {
        return this == SUCCEEDED || this == FAILED || this == SKIPPED;
    }

    /** 是否贡献统计数字：只有成功/跳过片的计数可以汇总，失败片不能当作 0。 */
    public boolean countsTowardTotals() {
        return this == SUCCEEDED || this == SKIPPED;
    }
}
