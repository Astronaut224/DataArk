package com.dataark.engine.flink;

import java.time.Instant;

/**
 * Flink 作业状态快照（来自 REST {@code GET /jobs/:jobid}）。
 *
 * @param jobId     Flink job id
 * @param name      作业名（即 pipeline 名称）
 * @param state     Flink 状态：CREATED / RUNNING / FAILING / FAILED / CANCELLING / CANCELED / FINISHED / RESTARTING …
 * @param startedAt 开始时间；未知时为 {@code null}
 * @param endedAt   结束时间；仍在运行时为 {@code null}
 */
public record JobStatus(String jobId, String name, String state, Instant startedAt, Instant endedAt) {

    /** 是否已进入终态（不再消耗资源）。 */
    public boolean finished() {
        return state != null
                && (state.equals("FINISHED")
                || state.equals("CANCELED")
                || state.equals("FAILED"));
    }

    /** 是否处于运行中的活跃状态。 */
    public boolean running() {
        return state != null
                && (state.equals("RUNNING") || state.equals("RESTARTING") || state.equals("INITIALIZING"));
    }
}
