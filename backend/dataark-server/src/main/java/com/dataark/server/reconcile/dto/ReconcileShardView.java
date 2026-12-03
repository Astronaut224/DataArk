package com.dataark.server.reconcile.dto;

import java.time.Instant;

/**
 * 一个核对分片的进度与结果（B21）。
 *
 * <p>为什么要单独暴露片：分片核对的分片像补数一样是「可续跑」的单元，
 * 用户需要看到「哪一片失败、失败原因是什么」，才能判断是重试还是改参数。
 *
 * @param shardIndex 片序号（0 起）
 * @param predicate  实际使用的范围谓词（结论可复现）
 * @param status     PLANNED / RUNNING / SUCCEEDED / FAILED / SKIPPED
 * @param truncated  该片是否达到 maxKeys 上限（任一片截断 ⇒ 整次核对不完整）
 * @param attempts   该片被执行过的次数（续跑会累加）
 * @param lastError  最近一次失败原因
 */
public record ReconcileShardView(
        int shardIndex,
        String predicate,
        String status,
        long sourceKeys,
        long sinkKeys,
        long missingKeys,
        long extraKeys,
        long fieldDiffs,
        boolean truncated,
        int attempts,
        String lastError,
        Instant startedAt,
        Instant endedAt) {
}
