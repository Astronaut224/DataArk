package com.dataark.server.task.run;

import java.time.Instant;

/**
 * 一次任务运行（提交或从保存点恢复）。
 *
 * @param taskVersion 运行所用的**不可变版本号**
 * @param jobId       Flink job id；提交成功前为 null
 * @param trigger     SUBMIT | RESUME
 * @param parallelism 本次运行占用的 slot 数（= 任务并行度），容量评估用
 * @param queueSeq    排队序号（B16）：只在排队时有值，决定先来先服务顺序；
 *                    不用 SQLite 的 rowid —— 那是实现细节，换库就失效
 * @param savepointTriggerId Flink 保存点异步操作 id（B18）：停止时可能只拿到它，
 *                        巡检凭它继续查 operation.location 把路径补回来
 * @param message     脱敏摘要（失败原因、保存点位置等），不含 YAML/密码/连接串
 */
public record RunRecord(
        String id,
        String taskId,
        int taskVersion,
        String jobId,
        RunStatus status,
        String trigger,
        int parallelism,
        Integer queueSeq,
        String savepointPath,
        String savepointTriggerId,
        String message,
        Instant createdAt,
        Instant startedAt,
        Instant endedAt,
        Instant updatedAt) {

    /**
     * 复制并替换指定字段（null 表示「保持不变」）。
     *
     * <p>为什么要有它：这个记录的字段会随功能增长（已经加过 savepoint 相关字段）。
     * 每次加字段都去改十几个构造函数调用点既费事又容易改错，
     * 用「从现有记录复制」的方式，新字段自动继承，只有真正要改的地方才显式传值。
     */
    public RunRecord copy(String jobId, RunStatus status, String savepointPath,
                          String savepointTriggerId, String message,
                          Instant startedAt, Instant endedAt, Instant updatedAt) {
        return new RunRecord(
                id,
                taskId,
                taskVersion,
                jobId == null ? this.jobId : jobId,
                status == null ? this.status : status,
                trigger,
                parallelism,
                queueSeq,
                savepointPath == null ? this.savepointPath : savepointPath,
                savepointTriggerId == null ? this.savepointTriggerId : savepointTriggerId,
                message == null ? this.message : message,
                createdAt,
                startedAt == null ? this.startedAt : startedAt,
                endedAt == null ? this.endedAt : endedAt,
                updatedAt == null ? Instant.now() : updatedAt);
    }

    /** 只改状态的便捷写法（消息原样保留）。 */
    public RunRecord withStatus(RunStatus status) {
        return copy(null, status, null, null, null, null, null, null);
    }
}
