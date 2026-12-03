package com.dataark.server.orchestration;

import java.time.Instant;

/**
 * 一次「暂停 → 补数 → 恢复」编排。
 *
 * @param requestJson       创建时的补数参数（原样保存，便于复现与审计）
 * @param pausedRunId       被停止的实时运行 id
 * @param savepointPath     暂停时获取的保存点（恢复优先用它，避免重做全量快照）
 * @param backfillJobId     补数作业 id
 * @param resumeRunId       恢复产生的运行 id
 * @param compensationTried 是否已尝试过"失败后恢复实时"
 */
public record OrchestrationRecord(
        String id,
        String taskId,
        int taskVersion,
        OrchestrationStatus status,
        String requestJson,
        String pausedRunId,
        String savepointPath,
        String backfillJobId,
        String resumeRunId,
        String message,
        boolean compensationTried,
        Instant createdAt,
        Instant updatedAt,
        Instant finishedAt) {

    /**
     * 构造「重新尝试恢复」的记录。
     *
     * <p>为什么不能用 {@link #copy}：copy 的 null 表示"保持不变"，
     * 而重试必须**清空** {@code resumeRunId}——否则下一轮 checkResume 会去查上一次那条
     * 已经 FAILED 的 run，立刻再次判失败，重试永远无效（这就是这个功能第一版的 bug）。
     */
    public OrchestrationRecord forRetry() {
        return new OrchestrationRecord(
                id, taskId, taskVersion, OrchestrationStatus.RESUMING, requestJson,
                pausedRunId, savepointPath, backfillJobId,
                null,
                "正在重试恢复实时同步", false,
                createdAt, Instant.now(), null);
    }

    /** 复制并替换字段（null = 保持不变）；字段增长时不必改所有调用点。 */
    public OrchestrationRecord copy(OrchestrationStatus status, String message,
                                    String pausedRunId, String savepointPath,
                                    String backfillJobId, String resumeRunId,
                                    Boolean compensationTried, Instant finishedAt) {
        return new OrchestrationRecord(
                id,
                taskId,
                taskVersion,
                status == null ? this.status : status,
                requestJson,
                pausedRunId == null ? this.pausedRunId : pausedRunId,
                savepointPath == null ? this.savepointPath : savepointPath,
                backfillJobId == null ? this.backfillJobId : backfillJobId,
                resumeRunId == null ? this.resumeRunId : resumeRunId,
                message == null ? this.message : message,
                compensationTried == null ? this.compensationTried : compensationTried,
                createdAt,
                Instant.now(),
                finishedAt == null ? this.finishedAt : finishedAt);
    }
}
