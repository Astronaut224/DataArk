package com.dataark.engine.flink;

import java.time.Instant;

/**
 * 作业 checkpoint 状态快照（V0.3.1）。
 *
 * <p><b>为什么单独一个记录、并且不用 {@code /jobs/{id}/metrics}</b>：
 * 那个端点虽然也暴露 {@code numberOfCompletedCheckpoints} 之类的名字，但实测（Flink 1.20.1）
 * 在作业刚启动或刚恢复时返回 {@code 0} / {@code -1}，与
 * {@code /jobs/{id}/checkpoints} 的 {@code counts} 对不上——
 * 前者是"作业自带的 metric"，后者是 JobManager 的 checkpoint 协调器权威视角。
 * 界面要回答"这个作业的 checkpoint 到底稳不稳"，必须用后者。
 *
 * <p>接口响应形状（实测，Flink 1.20.1）：
 * <pre>
 * {"counts":{"restored":0,"total":5,"in_progress":0,"completed":5,"failed":0},
 *  "latest":{"completed":{"id":5,"checkpointed_size":1856,"end_to_end_duration":19,
 *                         "trigger_timestamp":1796176720120,"external_path":"file:/..."},
 *            "failed":{...},"restored":{...},"savepoint":{...}},
 *  "summary":{...}}
 * </pre>
 *
 * <p>所有数值都可能为 {@code null}：作业还没做过 checkpoint 时 Flink 用 {@code -1} 表示"没有值"，
 * 采集端必须转成 null。**不要写 0**——0 会被读成"确实成功过 0 次"。
 *
 * @param completed         已完成次数
 * @param failed            失败次数
 * @param restored          从 checkpoint/savepoint 恢复次数（&gt;0 说明这个作业是恢复出来的）
 * @param inProgress        当前正在做的次数（0 或 1）
 * @param total             触发过的总次数
 * @param lastId            最近一次成功的 checkpoint id
 * @param lastSizeBytes     最近一次成功的 checkpoint 大小（字节，= checkpointed_size）
 * @param lastDurationMs    最近一次成功的端到端耗时（毫秒）
 * @param lastCompletedAt   最近一次成功的时间（由 trigger_timestamp 换算）
 * @param externalPath      最近一次成功的落盘路径（file:/ 或 hdfs:/，排障时最有用）
 * @param collectedAt       采集时间
 */
public record CheckpointStatus(
        Long completed,
        Long failed,
        Long restored,
        Long inProgress,
        Long total,
        Long lastId,
        Long lastSizeBytes,
        Long lastDurationMs,
        Instant lastCompletedAt,
        String externalPath,
        Instant collectedAt) {

    /** 从未做过 checkpoint 的空快照（作业刚起来时的正常态）。 */
    public static CheckpointStatus empty(Instant collectedAt) {
        return new CheckpointStatus(0L, 0L, 0L, 0L, 0L, null, null, null, null, null, collectedAt);
    }

    /** 是否已经有过成功 checkpoint——界面据此区分"正常但还没开始"与"一直在失败"。 */
    public boolean hasCompleted() {
        return completed != null && completed > 0;
    }

    /** 是否存在需要关注的失败（有失败且没有成功过，或失败在持续累积）。 */
    public boolean unhealthy() {
        long f = failed == null ? 0L : failed;
        if (f == 0) {
            return false;
        }
        return !hasCompleted() || (completed != null && f > completed);
    }
}
