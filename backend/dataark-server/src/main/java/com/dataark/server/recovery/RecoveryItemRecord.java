package com.dataark.server.recovery;

import java.time.Instant;

/**
 * 恢复会话里的一条明细：一个任务打算怎么恢复、最后变成什么样（ADR-0057 / B69 A2）。
 *
 * @param id          自增主键
 * @param jobId       所属会话
 * @param taskId      任务
 * @param taskName    任务名**快照**（任务后来改名/删除，历史会话仍能对上）
 * @param lostRunId   被判定丢失的那条 run
 * @param source      CHECKPOINT / SAVEPOINT / FULL_RESTART（人确认后）/ NONE（无恢复源）
 * @param sourcePath  恢复源路径；NONE 时为 null
 * @param taskVersion 计划时的任务版本（执行前会与当时的 current_version 比对）
 * @param status      PENDING / SUBMITTED / QUEUED / SKIPPED / FAILED / NEED_DECISION
 * @param runAfter    恢复提交后产生的 run id
 */
public record RecoveryItemRecord(
        long id,
        String jobId,
        String taskId,
        String taskName,
        String lostRunId,
        RecoveryItemSource source,
        String sourcePath,
        int taskVersion,
        RecoveryItemStatus status,
        String runAfter,
        String message,
        Instant settledAt) {

    /** 恢复源。{@code FULL_RESTART} 只会在人确认「全量重扫」之后出现。 */
    public enum RecoveryItemSource {
        CHECKPOINT,
        SAVEPOINT,
        NONE,
        FULL_RESTART
    }

    /** 明细状态。 */
    public enum RecoveryItemStatus {
        PENDING,
        /** 已提交并落到 RUNNING。 */
        SUBMITTED,
        /** 已提交但进了队列（容量不足），等 drainQueue 推进——这不算失败。 */
        QUEUED,
        /** 没有提交：已有活跃 run、任务已删、版本在计划后变化等，原因写在 message。 */
        SKIPPED,
        FAILED,
        /** 没有恢复源，等人决定是否全量重扫（ADR-0057 决策 2：平台不替人决定）。 */
        NEED_DECISION;

        public boolean settled() {
            return this != PENDING;
        }
    }
}
