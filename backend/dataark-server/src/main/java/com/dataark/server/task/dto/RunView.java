package com.dataark.server.task.dto;

import com.dataark.server.task.run.RunStatus;
import java.time.Instant;

/** 运行记录视图。 */
public record RunView(
        String id,
        String taskId,
        String taskName,
        int taskVersion,
        String jobId,
        RunStatus status,
        String trigger,
        int parallelism,
        /** 排队序号（B16）：只在排队时有值，越小越先被调度。 */
        Integer queueSeq,
        String savepointPath,
        /** Flink 保存点异步操作 id（B18）：路径还没出来时，巡检凭它继续查。 */
        String savepointTriggerId,
        String message,
        Instant createdAt,
        Instant startedAt,
        Instant endedAt,
        Instant updatedAt,
        /**
         * Flink 原始作业状态（RUNNING / RESTARTING / FAILING …）。
         *
         * <p>单独暴露它是因为平台 status 把 RESTARTING 归入 RUNNING——
         * 崩溃重启的作业在页面上看起来"正常"，现场排查时看不出来（2026-12-03 事故）。
         */
        String flinkState) {
}
