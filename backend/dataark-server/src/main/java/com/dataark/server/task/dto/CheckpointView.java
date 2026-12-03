package com.dataark.server.task.dto;

import java.time.Instant;

/**
 * checkpoint 状态视图（V0.3.1）。
 *
 * <p>为什么单独一个视图而不是塞进 {@link RunView}：
 * 与 V0.3.0 的指标取舍一致（见 RunRepository.findLatestMetricsPerTask）——
 * RunView 是状态机的投影，而 checkpoint 是采集到的观测值。
 * 分开后"没采到 checkpoint"不会让运行记录看起来像是状态未知。
 *
 * <p>{@code available()} 为 false 表示**还没采到过**（引擎未配置、作业刚启动、
 * 或作业已结束）。界面据此显示"未采集"，而不是画一排 0。
 *
 * @param status       健康判断：NONE（还没做过）/ HEALTHY / FAILING（有失败且没成功过）
 * @param lastSizeText 人类可读的最近一次大小（如 "1.8 KB"），避免前端各写一份格式化
 * @param lastDurationText 人类可读的耗时（如 "19 ms"）
 */
public record CheckpointView(
        String runId,
        String taskId,
        boolean available,
        String status,
        Long completed,
        Long failed,
        Long restored,
        Long inProgress,
        Long total,
        Long lastId,
        Long lastSizeBytes,
        String lastSizeText,
        Long lastDurationMs,
        String lastDurationText,
        Instant lastCompletedAt,
        String externalPath,
        Instant collectedAt) {

    /** 还没采到过时的占位视图。 */
    public static CheckpointView unavailable(String runId, String taskId) {
        return new CheckpointView(runId, taskId, false, "NONE",
                null, null, null, null, null, null, null, null, null, null, null, null, null);
    }
}
