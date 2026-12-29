package com.dataark.server.task.flinksql;

/**
 * Flink SQL 运行状态（沿用现有 RunStatus 词汇，但**不包含 QUEUED**：专属集群不排队）。
 *
 * <p>Flink REST 的原始状态另存 {@code flink_state}；平台状态是投影。
 */
public enum FlinkSqlRunStatus {
    SUBMITTING,
    RUNNING,
    STOPPING,
    STOPPED,
    CANCELED,
    FAILED,
    FINISHED;

    public boolean active() {
        return this == SUBMITTING || this == RUNNING || this == STOPPING;
    }

    public boolean terminal() {
        return this == STOPPED || this == CANCELED || this == FAILED || this == FINISHED;
    }
}
