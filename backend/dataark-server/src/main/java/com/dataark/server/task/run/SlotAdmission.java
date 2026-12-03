package com.dataark.server.task.run;

/**
 * 提交准入判定（纯函数）。
 *
 * <p>B01 的核心：**提交前**判断集群有没有足够 slot，而不是交给 Flink 报
 * {@code NoResourceAvailableException}。判定考虑三层约束：
 *
 * <ol>
 *   <li>集群实际空闲 slot（{@code slots-available}，已扣除我们正在占用的部分）；</li>
 *   <li>平台自己的 slot 预算（{@code slotBudget}，多团队共用集群时给平台画边界）；</li>
 *   <li>本次运行需要的 slot = 任务并行度。</li>
 * </ol>
 *
 * <p>B16 起增加第四层：**内存余量**（{@code GET /taskmanagers} 的 freeMemory）。
 * slot 够不代表放得下——一个 slot 的作业可能吃掉大量堆内/托管内存，
 * 只看 slot 会"准入成功、运行即 OOM"。但内存**不能精确预估单个作业需要多少**
 * （要跑起来才知道），所以这里只判断"集群还有没有足够余量再接一个作业"：
 * 低于配置下限就拒绝并说明，而不是算一个看似精确的假数字。
 *
 * @param requiredSlots  本次提交需要的 slot（= 并行度）
 * @param clusterAvailable 集群当前空闲 slot
 * @param platformRemaining 平台预算剩余 slot（budget - 已占用；budget 未配置时等于 clusterAvailable）
 * @param admitted       是否允许立即提交
 * @param reason         人类可读的原因（含具体数字，便于用户理解为什么排队）
 */
public record SlotAdmission(
        int requiredSlots,
        int clusterAvailable,
        int platformRemaining,
        boolean admitted,
        String reason) {

    /**
     * 评估是否立即提交。
     *
     * @param requiredSlots     需要的 slot（并行度）
     * @param clusterAvailable  集群空闲 slot（来自 Flink /overview）
     * @param platformRemaining 平台预算剩余（budget - 平台已占用；无预算时传 Integer.MAX_VALUE）
     */
    /**
     * 带内存余量的准入（B16）。
     *
     * @param freeMemoryMb   集群未分配内存（MiB）；{@code -1} 表示取不到（不评估内存）
     * @param minFreeMemoryMb 内存余量下限（MiB）；{@code 0} 表示不按绝对值限制
     */
    public static SlotAdmission evaluateWithMemory(int requiredSlots, int clusterAvailable,
                                                   int platformRemaining, long freeMemoryMb,
                                                   long minFreeMemoryMb) {
        SlotAdmission slots = evaluate(requiredSlots, clusterAvailable, platformRemaining);
        if (!slots.admitted() || freeMemoryMb < 0 || minFreeMemoryMb <= 0) {
            return slots;
        }
        if (freeMemoryMb < minFreeMemoryMb) {
            return new SlotAdmission(requiredSlots, clusterAvailable, platformRemaining, false,
                    "集群内存余量不足：剩余 " + freeMemoryMb + " MiB，低于下限 " + minFreeMemoryMb
                            + " MiB（slot 本身够用；可等待其它作业释放或调低 "
                            + "dataark.engine.min-free-memory-mb）");
        }
        return new SlotAdmission(requiredSlots, clusterAvailable, platformRemaining, true,
                slots.reason() + "，内存余量 " + freeMemoryMb + " MiB");
    }

    public static SlotAdmission evaluate(int requiredSlots, int clusterAvailable, int platformRemaining) {
        if (requiredSlots <= 0) {
            return new SlotAdmission(requiredSlots, clusterAvailable, platformRemaining, false,
                    "并行度必须大于 0（当前 " + requiredSlots + "）");
        }
        if (clusterAvailable >= requiredSlots && platformRemaining >= requiredSlots) {
            return new SlotAdmission(requiredSlots, clusterAvailable, platformRemaining, true,
                    "集群可用 " + clusterAvailable + " slot，满足需要的 " + requiredSlots + " 个");
        }
        String reason;
        if (clusterAvailable < requiredSlots) {
            reason = "集群 slot 不足：需要 " + requiredSlots + " 个，当前可用 " + clusterAvailable + " 个";
        } else {
            reason = "超出平台 slot 配额：需要 " + requiredSlots + " 个，平台剩余 " + platformRemaining + " 个";
        }
        return new SlotAdmission(requiredSlots, clusterAvailable, platformRemaining, false, reason);
    }
}
