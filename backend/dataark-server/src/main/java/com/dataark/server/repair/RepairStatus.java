package com.dataark.server.repair;

/**
 * 修复作业状态（B29）。
 *
 * <p>刻意只有四个状态：删除数据是**同步**完成的（单次上限内、分块执行），
 * 不需要像补数/编排那样引入巡检状态机——状态越多，越容易出现"半执行"的模糊态。
 *
 * <p>`PENDING` 表示"已复核、已留快照、尚未删除"，这是人工确认的窗口。
 */
public enum RepairStatus {
    /** 已计划（含键集合与删除前快照），等待人工确认。 */
    PENDING,
    /** 已执行完成（`deleted_rows` 为实际删除行数，可能为 0）。 */
    SUCCEEDED,
    /** 执行失败（原因在 message；已删除的块数如实记录，不重试）。 */
    FAILED,
    /** 人工取消（未执行任何删除）。 */
    CANCELED;

    public boolean terminal() {
        return this != PENDING;
    }
}
