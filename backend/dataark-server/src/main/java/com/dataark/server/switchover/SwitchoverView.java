package com.dataark.server.switchover;

import java.time.Instant;

/**
 * 切换视图（B04）。
 *
 * @param previousRunId 继续运行的旧作业
 * @param newRunId      新作业
 * @param settleUntil   到点后才允许停旧作业（未到点前取消仍安全）
 * @param active        是否仍在推进（前端据此轮询与决定能否取消）
 */
public record SwitchoverView(
        String id,
        String taskId,
        int taskVersion,
        String previousRunId,
        String newRunId,
        SwitchoverStatus status,
        int settleSeconds,
        Instant settleUntil,
        String message,
        Instant createdAt,
        Instant updatedAt,
        Instant finishedAt,
        boolean active) {
}
