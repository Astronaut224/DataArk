package com.dataark.engine.flink;

/**
 * 集群资源规格（B16）：来自 {@code GET /taskmanagers} 的逐 TM 硬件信息汇总。
 *
 * <p>为什么需要它：{@code /overview} 只给 slot 数。**slot 不等于内存**——
 * 一个 slot 的作业可能吃掉远超预期的堆内/托管内存，只看 slot 会「准入成功、运行即 OOM」。
 * 这个记录把「集群还有多少内存余量」变成准入可用的输入。
 *
 * <p>字段口径（依据 Flink 1.20 官方 OpenAPI）：
 * <ul>
 *   <li>{@code hardware.cpuCores}：该 TM 的可用核数；</li>
 *   <li>{@code hardware.physicalMemory}：TM 总物理内存（字节）；</li>
 *   <li>{@code hardware.freeMemory}：TM 当前**未被分配**的内存（字节）——
 *       这才是「还能不能再接一个作业」的判断依据；</li>
 *   <li>{@code hardware.managedMemory}：托管内存（RocksDB 等），单列出来便于排障。</li>
 * </ul>
 *
 * <p>所有内存字段统一换算成 **MiB**，避免调用方到处除 1024²。
 *
 * @param taskmanagers TM 数量（0 表示集群没有可用 TM）
 * @param cpuCores      所有 TM 的核数之和
 * @param physicalMb    所有 TM 物理内存之和（MiB）
 * @param freeMb        所有 TM 未分配内存之和（MiB）
 * @param managedMb     所有 TM 托管内存之和（MiB）
 */
public record ClusterResources(
        int taskmanagers,
        int cpuCores,
        long physicalMb,
        long freeMb,
        long managedMb) {

    /** 兜底对象：取不到资源信息时用它表示「内存维度未知」，而不是假装有/没有。 */
    public static ClusterResources unknown() {
        return new ClusterResources(0, 0, 0, 0, 0);
    }

    /** 是否真的取到了资源信息（false 时上游应退化为只看 slot，并如实说明）。 */
    public boolean known() {
        return taskmanagers > 0 && physicalMb > 0;
    }

    /** 未分配内存占比（0–100）；取不到时返回 -1。 */
    public int freeMemoryPercent() {
        if (!known()) {
            return -1;
        }
        return (int) Math.round(freeMb * 100.0 / physicalMb);
    }
}
