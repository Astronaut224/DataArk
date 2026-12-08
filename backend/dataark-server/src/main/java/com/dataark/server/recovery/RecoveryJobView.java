package com.dataark.server.recovery;

import java.time.Instant;
import java.util.List;

/**
 * 恢复会话视图（ADR-0057 / B69 A2）。
 *
 * <p>`succeeded` 统计的是**已提交**（含排队）的条数，不代表作业已经跑起来——
 * 排队中的条目要等容量。要判断"是否真的在跑"，看明细里的 {@code runAfter} 去查运行记录。
 *
 * @param status     PENDING / RUNNING / COMPLETED / CANCELED / INTERRUPTED
 * @param message    总体结论；NEED_DECISION 的条数也写在这里
 * @param items      明细（含每个任务用了哪个恢复源、结果如何）
 */
public record RecoveryJobView(
        String id,
        String status,
        String strategy,
        int total,
        int succeeded,
        int failed,
        int skipped,
        String actor,
        String message,
        Instant createdAt,
        Instant startedAt,
        Instant endedAt,
        List<Item> items) {

    /**
     * @param status    PENDING / SUBMITTED / QUEUED / SKIPPED / FAILED / NEED_DECISION
     * @param runAfter  恢复提交后产生的 run；NEED_DECISION 时为 null
     */
    public record Item(
            long id,
            String taskId,
            String taskName,
            String lostRunId,
            String source,
            String sourcePath,
            int taskVersion,
            String status,
            String runAfter,
            String message) {
    }
}
