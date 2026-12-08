package com.dataark.server.recovery;

import java.time.Instant;

/**
 * 一次「一键恢复」会话（ADR-0057 / B69 A2）。
 *
 * @param id         会话 id（rec_ 前缀）
 * @param status     PENDING（已计划、未提交任何作业）/ RUNNING / COMPLETED / CANCELED / INTERRUPTED
 * @param strategy   恢复策略；目前恒为 {@code CHECKPOINT_FIRST}（三级顺序见决策 2）
 * @param total      明细条数
 * @param succeeded  已提交（含排队）的条数
 * @param failed     提交失败的条数
 * @param skipped    跳过（无活跃资格、任务已删、版本已变、已有活跃 run 等）的条数
 * @param actor      触发人（后台线程本身记 system，创建者才是人）
 * @param message    总体结论 / 中断原因
 */
public record RecoveryJobRecord(
        String id,
        RecoveryJobStatus status,
        String strategy,
        int total,
        int succeeded,
        int failed,
        int skipped,
        String actor,
        String message,
        Instant createdAt,
        Instant startedAt,
        Instant endedAt) {

    /** 会话状态。 */
    public enum RecoveryJobStatus {
        /** 已计划：**没有提交任何作业**，等人点 start。 */
        PENDING,
        RUNNING,
        COMPLETED,
        /** 人点了取消：剩余条目置 SKIPPED。 */
        CANCELED,
        /** 平台重启打断（进程内线程没了）；明细保留，可再次 start 继续。 */
        INTERRUPTED;

        public boolean terminal() {
            return this == COMPLETED || this == CANCELED;
        }

        public boolean unfinished() {
            return this == PENDING || this == RUNNING;
        }
    }
}
