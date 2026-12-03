package com.dataark.server.backfill;

import java.time.Instant;

/** 补数作业状态。 */
public enum BackfillStatus {
    /** 已规划分片，尚未开始执行。 */
    PLANNED,
    /** 执行中（可分片推进）。 */
    RUNNING,
    /** 全部分片成功。 */
    SUCCEEDED,
    /** 部分分片失败（其余成功），可重试失败分片。 */
    PARTIAL,
    /** 全部失败或整体异常。 */
    FAILED,
    /** 用户取消（已开始的分片会跑完，剩余标记 SKIPPED）。 */
    CANCELED;

    public boolean terminal() {
        return this == SUCCEEDED || this == PARTIAL || this == FAILED || this == CANCELED;
    }
}
