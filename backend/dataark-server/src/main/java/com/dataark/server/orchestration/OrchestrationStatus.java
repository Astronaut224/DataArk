package com.dataark.server.orchestration;

/**
 * 编排状态机（B18，见 ADR-0031）。
 *
 * <p>「暂停实时 → 补数 → 恢复」看着像三个步骤，实际是一个**安全约束下的序列**：
 * 没有 sequence 列的任务不允许实时与补数并发（ADR-0014 实测会回退），
 * 所以必须先把实时停干净，补数才能写同一张表；补数结束后必须把实时恢复，
 * 否则生产同步就停在那里没人管。
 *
 * <p>状态按推进方向排列；两条失败路径都是有意的：
 * <ul>
 *   <li>{@link #FAILED_BACKFILL}：补数失败，但**实时已恢复**——数据同步不再断流，
 *       只是历史区间没补齐，可以重跑补数；</li>
 *   <li>{@link #FAILED_RESUME}：恢复失败——这是最严重的状态，同步处于停止中，
 *       必须人工介入（平台会反复提示并提供重试）。</li>
 * </ul>
 */
public enum OrchestrationStatus {
    /** 已创建，等待人工确认（停生产同步这种动作不该由一次点击自动发生）。 */
    PENDING,
    /** 已请求停止实时同步。 */
    PAUSING,
    /** 实时同步已停止，可以开始补数。 */
    PAUSED,
    /** 补数执行中。 */
    BACKFILLING,
    /** 补数成功结束（含 PARTIAL 之外的成功），准备恢复。 */
    BACKFILL_DONE,
    /** 已请求恢复实时同步。 */
    RESUMING,
    /** 全部完成：补数成功 + 实时已恢复运行。 */
    SUCCEEDED,
    /** 补数失败，但已补偿性地恢复实时（不再断流）。 */
    FAILED_BACKFILL,
    /** 恢复失败：同步仍在停止中，必须人工处理。 */
    FAILED_RESUME,
    /** 人工取消（取消也会尽力恢复实时）。 */
    CANCELED;

    /** 是否已结束（不再被巡检推进）。 */
    public boolean terminal() {
        return this == SUCCEEDED || this == FAILED_BACKFILL || this == FAILED_RESUME
                || this == CANCELED;
    }

    /** 是否还需要巡检推进。 */
    public boolean active() {
        return !terminal();
    }

    /** 是否已经/正在停止实时（此后任何失败都必须补偿恢复）。 */
    public boolean pausedOrLater() {
        return this != PENDING;
    }
}
