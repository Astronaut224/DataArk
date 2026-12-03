package com.dataark.engine.flink;

/**
 * Flink 集群概览（{@code GET /overview} 的容量相关字段）。
 *
 * <p>用途：提交前判断「有没有足够的 slot」。
 * {@code slots-available} 是集群当前空闲 slot 数；一个作业至少需要
 * {@code parallelism} 个 slot（同一 slot sharing group 内）。
 *
 * @param taskmanagers    TaskManager 数量（0 表示没有可用 TM）
 * @param slotsTotal      集群 slot 总数
 * @param slotsAvailable  当前可用 slot 数
 * @param jobsRunning     正在运行的作业数
 * @param flinkVersion    Flink 版本（排障用）
 */
public record ClusterOverview(
        int taskmanagers,
        int slotsTotal,
        int slotsAvailable,
        int jobsRunning,
        String flinkVersion) {

    /** 集群是否具备承载 {@code requiredSlots} 个 slot 的余量。 */
    public boolean canAdmit(int requiredSlots) {
        return requiredSlots > 0 && slotsAvailable >= requiredSlots;
    }
}
