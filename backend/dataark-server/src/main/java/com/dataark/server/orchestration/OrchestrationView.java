package com.dataark.server.orchestration;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Instant;

/**
 * 编排视图。
 *
 * @param savepointPath 暂停时拿到的保存点：恢复用它续跑，避免重做全量快照
 * @param message       人可读的当前进展/失败原因（失败时写明是否需要人工介入）
 */
public record OrchestrationView(
        String id,
        String taskId,
        int taskVersion,
        OrchestrationStatus status,
        String pausedRunId,
        String savepointPath,
        String backfillJobId,
        String resumeRunId,
        String message,
        Instant createdAt,
        Instant updatedAt,
        Instant finishedAt) {

    /** 是否还在推进中（前端据此轮询/展示进度）。 */
    // 必须显式序列化：record 的非组件方法默认不进 JSON，而前端 canCancel() 依赖这个字段，
    // 不输出会让「取消」按钮对进行中的编排一直是禁用的（契约测试会拦下这类漂移）。
    @JsonProperty("active")
    public boolean active() {
        return status != null && status.active();
    }
}
