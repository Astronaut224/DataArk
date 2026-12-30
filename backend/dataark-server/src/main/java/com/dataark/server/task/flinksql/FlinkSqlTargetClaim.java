package com.dataark.server.task.flinksql;

/**
 * 一行目标写入声明。
 *
 * <p>{@code taskId == null} 表示历史多写入者冲突占位：没有唯一 owner，但继续占用目标，
 * 阻止新写入，直到人工处理。
 */
public record FlinkSqlTargetClaim(FlinkSqlTargetIdentity target, String taskId, Integer taskVersion) {

    public boolean conflictMarker() {
        return taskId == null;
    }
}
