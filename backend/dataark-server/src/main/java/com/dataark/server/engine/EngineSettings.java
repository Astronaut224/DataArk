package com.dataark.server.engine;

import java.util.List;

/**
 * 平台准入策略的**生效值**（配置文件默认值 + 界面覆盖合并后的结果）。
 *
 * <p>与 {@code EngineProperties} 的区别：那个是"配置文件里写了什么"（只读、启动时定型），
 * 这个是"现在实际按什么判定"（可在界面上改，下一次提交/排队推进立即生效）。
 * 方法名刻意与 {@code EngineProperties} 保持一致，调用点只换来源、不改语义。
 *
 * @param slotBudget             平台可用 slot 上限；{@code null} 或 {@code <=0} 表示不限
 * @param minFreeMemoryMb        准入要求的内存余量下限（MiB），0 表示不按内存限制
 * @param queueEnabled           集群 slot 不足时是否排队（false 则直接 409 明确报错）
 * @param queueIntervalSeconds   排队推进的节流间隔（秒）
 * @param queueTimeoutSeconds    排队超时（秒），0 表示不超时
 * @param maxParallelismPerTask  单任务并行度上限（提交前校验）
 */
public record EngineSettings(
        Integer slotBudget,
        long minFreeMemoryMb,
        boolean queueEnabled,
        int queueIntervalSeconds,
        int queueTimeoutSeconds,
        int maxParallelismPerTask) {

    /** 平台可用 slot 上限：显式 budget 与集群实际可用量取小（budget 为空/0 则只看集群）。 */
    public int effectiveSlots(int clusterAvailable) {
        if (slotBudget == null || slotBudget <= 0) {
            return clusterAvailable;
        }
        return Math.min(slotBudget, clusterAvailable);
    }

    public boolean queueingEnabled() {
        return queueEnabled;
    }

    public int maxParallelism() {
        return maxParallelismPerTask;
    }

    public long minFreeMemory() {
        return minFreeMemoryMb;
    }

    public int queueTimeout() {
        return queueTimeoutSeconds;
    }

    public int queueInterval() {
        return queueIntervalSeconds;
    }

    /** 需要在界面上展示「哪些项被改过」时用：这些键有覆盖行。 */
    public static final List<String> KEYS = List.of(
            "slot-budget",
            "min-free-memory-mb",
            "queue-enabled",
            "queue-interval-seconds",
            "queue-timeout-seconds",
            "max-parallelism-per-task");
}
