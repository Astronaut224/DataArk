package com.dataark.server.reconcile;

import java.time.Instant;

/**
 * 一个核对分片（B21）。
 *
 * <p>片是核对的**执行与结果单元**：作业级统计由所有「计入总数」的片汇总得出，
 * 因此重试只重跑失败片也不会重复计数。
 *
 * @param predicate  实际使用的范围谓词（落库保证结论可复现）
 * @param truncated  该片是否达到 maxKeys 上限（任一片截断 ⇒ 整次核对不完整）
 * @param attempts   该片被执行的次数（重试会累加，便于判断「重试过几次」）
 * @param lastError  最近一次失败原因（成功后可保留历史，便于排障）
 */
public record ReconcileShardRecord(
        long id,
        String jobId,
        int shardIndex,
        String predicate,
        ReconcileShardStatus status,
        long sourceKeys,
        long sinkKeys,
        long missingKeys,
        long extraKeys,
        long fieldDiffs,
        boolean truncated,
        int attempts,
        String lastError,
        Instant startedAt,
        Instant endedAt,
        Instant createdAt) {

    /** 无数据的空片（源与目标都没有行）。 */
    public static ReconcileShardRecord planned(String jobId, int shardIndex, String predicate, Instant now) {
        return new ReconcileShardRecord(
                0, jobId, shardIndex, predicate, ReconcileShardStatus.PLANNED,
                0, 0, 0, 0, 0, false, 0, null, null, null, now);
    }
}
