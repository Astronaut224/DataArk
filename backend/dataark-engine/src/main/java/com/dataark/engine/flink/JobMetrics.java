package com.dataark.engine.flink;

import java.time.Instant;

/**
 * 作业指标快照（V0.3.0）。
 *
 * <p>所有数值都可能为 {@code null}：Flink 版本/连接器不同，能拿到的指标不同。
 * null 表示"这次没取到"，**不是 0** —— 上层据此显示"未接入"，而不是画一条 0 曲线。
 *
 * @param sourceReads            Source 顶点读到的记录数（自作业启动累计）
 * @param sinkWrites             进入 Sink 顶点的记录数（自作业启动累计，不等于落库成功数）
 * @param completedCheckpoints   已完成 checkpoint 数
 * @param failedCheckpoints      失败 checkpoint 数
 * @param restarts               重启次数
 * @param lastCheckpointSizeBytes 最近一次 checkpoint 大小（字节）
 * @param uptimeMs               作业运行时长（毫秒）
 * @param cdcLagMs               CDC 源算子 currentFetchEventTimeLag（毫秒）；取各 subtask 最大值
 * @param checkpointDurationMs   最近一次 checkpoint 耗时（毫秒）；作业尚未完成过 checkpoint 时为 null
 * @param backpressureMs         源算子最大软背压时长（毫秒）；0 表示当前无背压
 * @param collectedAt            采集时间
 */
public record JobMetrics(
        Long sourceReads,
        Long sinkWrites,
        Long completedCheckpoints,
        Long failedCheckpoints,
        Long restarts,
        Long lastCheckpointSizeBytes,
        Long uptimeMs,
        Long cdcLagMs,
        Long checkpointDurationMs,
        Long backpressureMs,
        Instant collectedAt) {
}
