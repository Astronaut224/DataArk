package com.dataark.server.task.run;

/**
 * 运行状态。
 *
 * <p>与 Flink 作业状态不是一一对应：Flink 的 CREATED/INITIALIZING/RESTARTING/RUNNING 统一记作
 * {@link #RUNNING}（**原始 Flink 状态**另存 {@code sync_task_run.flink_state}，
 * 页面据此把「崩溃重启中」单独标出来）；CANCELLING 记作 {@link #STOPPING}
 * （我们已发出停止/取消请求，等待集群收敛）。
 */
public enum RunStatus {
    /**
     * 已受理但集群 slot 不足，排队等待（B01）。
     *
     * <p>排队中的 run 同样占用「同一任务一个活跃 run」的位置，避免一个任务既是运行中又是排队中。
     */
    QUEUED,
    /** 已发起提交，尚未拿到 jobId。 */
    SUBMITTING,
    /** 作业在集群中运行（含初始化、重启中；原始状态见 {@code flink_state}）。 */
    RUNNING,
    /** 已发出停止或取消请求，等待收敛。 */
    STOPPING,
    /** 作业正常结束（`stop` 后的收敛状态）。 */
    STOPPED,
    /** 被取消。 */
    CANCELED,
    /** 失败（提交失败或运行失败）。 */
    FAILED,
    /** 自然结束（流作业一般不会走到这里，保留以对齐 Flink FINISHED）。 */
    FINISHED;

    /** 是否活跃（占用一个 Flink 作业槽位）。 */
    public boolean active() {
        return this == QUEUED || this == SUBMITTING || this == RUNNING || this == STOPPING;
    }

    /** 是否终态。 */
    public boolean terminal() {
        return this == STOPPED || this == CANCELED || this == FAILED || this == FINISHED;
    }
}
