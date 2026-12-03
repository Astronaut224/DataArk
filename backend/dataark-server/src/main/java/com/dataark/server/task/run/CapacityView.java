package com.dataark.server.task.run;

/**
 * 集群容量与排队视图（供界面展示与排障）。
 *
 * @param configured     引擎是否已配置
 * @param slotsTotal     集群 slot 总数
 * @param slotsAvailable 集群当前空闲 slot
 * @param slotBudget     平台 slot 预算（0 表示未配置，等于不限制）
 * @param slotsInUse     平台已占用 slot（活跃 run 的并行度之和，不含排队）
 * @param queuedRuns     排队中的 run 数
 * @param message        状态说明（ok / 未配置 / 查询失败原因）
 */
public record CapacityView(
        boolean configured,
        int slotsTotal,
        int slotsAvailable,
        int slotBudget,
        int slotsInUse,
        int queuedRuns,
        String message,
        /** B16：集群 CPU 核数合计（取不到为 0）。 */
        int cpuCores,
        /** B16：集群物理内存合计 MiB（取不到为 0）。 */
        long physicalMemoryMb,
        /** B16：集群未分配内存 MiB（取不到为 0）。 */
        long freeMemoryMb,
        /** B16：准入要求的内存余量下限 MiB（0 表示不按内存限制）。 */
        long minFreeMemoryMb,
        /**
         * B16：内存维度是否取到。
         *
         * <p>做成字段而不是派生方法：Jackson 只序列化记录组件，
         * 方法不会出现在 JSON 里，前端就没法区分「内存是 0」和「没取到内存」。
         */
        boolean memoryKnown) {

    public CapacityView {
        // 取不到时 physicalMemoryMb 为 0，统一在这里判定，避免每个调用点各写一遍
        memoryKnown = physicalMemoryMb > 0;
    }
}
