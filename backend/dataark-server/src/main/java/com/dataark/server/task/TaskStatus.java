package com.dataark.server.task;

/** 任务状态：T005 只表达“是否启用”，真正的运行状态在 T006 的 run 中。 */
public enum TaskStatus {
    ENABLED,
    DISABLED
}
