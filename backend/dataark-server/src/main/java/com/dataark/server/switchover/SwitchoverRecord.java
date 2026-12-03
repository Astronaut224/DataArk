package com.dataark.server.switchover;

import java.time.Instant;

/**
 * 一次配置升级切换（B04）：旧作业 → 新版本，过程中两者并存。
 *
 * @param taskVersion      切换到的目标版本（创建时冻结，必须高于旧作业跑的版本）
 * @param previousRunId    继续运行的旧作业（切换成功前**不会**停它）
 * @param newRunId         切换产生的新作业
 * @param settleSeconds    新作业需要稳定多久才允许停旧作业
 * @param settleUntil      到点时间（新作业进入 RUNNING 时计算）
 * @param oldStopDeadline  开始停旧作业后的截止时间（超时判 FAILED，需人工）
 * @param cancelRequested  人工取消请求；由巡检负责取消新作业并回到旧作业
 */
public record SwitchoverRecord(
        String id,
        String taskId,
        int taskVersion,
        String previousRunId,
        String newRunId,
        SwitchoverStatus status,
        int settleSeconds,
        Instant settleUntil,
        Instant oldStopDeadline,
        boolean cancelRequested,
        String message,
        Instant createdAt,
        Instant updatedAt,
        Instant finishedAt) {

    /** 复制并替换字段（null = 保持不变）；字段增长时不必改所有调用点。 */
    public SwitchoverRecord copy(SwitchoverStatus status, String newRunId, Instant settleUntil,
                                 Instant oldStopDeadline, Boolean cancelRequested,
                                 String message) {
        return new SwitchoverRecord(
                id,
                taskId,
                taskVersion,
                previousRunId,
                newRunId == null ? this.newRunId : newRunId,
                status == null ? this.status : status,
                settleSeconds,
                settleUntil == null ? this.settleUntil : settleUntil,
                oldStopDeadline == null ? this.oldStopDeadline : oldStopDeadline,
                cancelRequested == null ? this.cancelRequested : cancelRequested,
                message == null ? this.message : message,
                createdAt,
                Instant.now(),
                finishedAt);
    }

    /** 置为终态：写状态、消息与结束时间。 */
    public SwitchoverRecord finish(SwitchoverStatus status, String message) {
        return new SwitchoverRecord(
                id, taskId, taskVersion, previousRunId, newRunId, status, settleSeconds,
                settleUntil, oldStopDeadline, cancelRequested, message,
                createdAt, Instant.now(), Instant.now());
    }
}
