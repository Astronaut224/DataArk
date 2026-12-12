package com.dataark.server.task.run;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 并行度护栏（**临时安全网，不是修复**）。
 *
 * <p><b>为什么必须有</b>：2026-12-12 实测发现——任务的并行度 ≥ 2 时，
 * 首轮快照能正常写入，但**之后的增量变更一条都不会到达目标端**，而平台状态仍是 RUNNING。
 * 这是静默丢数据，比"任务失败"危险得多：界面、日志、核对之外几乎看不出异常。
 *
 * <p>证据（`tests/etl-g-gate/parallelism-matrix.py`，5 组单变量对照）：
 * <pre>
 *   组  表数  并行度  快照   增量
 *   A    1     1     ok    ok
 *   B    1     2     ok    MISSING
 *   C    2     1     ok    ok
 *   D    2     2     ok    MISSING
 *   E    2     3     ok    MISSING
 * </pre>
 * ⇒ 与表数量无关，**只要并行度 &gt; 1 就断供**。这也推翻了 `docs/SIZING-onepage.md` 里
 * "并行度建议 ≥ 表数量"的建议——那句话会引导用户踩进这个坑，文档已同步更正。
 *
 * <p><b>为什么用"拒绝"而不是"悄悄改成 1"</b>：静默改配置会让用户以为自己开了并行度，
 * 容量规划与排障都会失真。拒绝会把真实约束暴露出来，并给出下一步。
 *
 * <p><b>为什么参数化</b>：等根因修好后，只要把 {@code max-sync-parallelism} 调到目标值即可放开，
 * 不必再改代码。默认 1 = 当前唯一被证明正确的配置。
 *
 * @param maxSyncParallelism 允许的最大并行度；≤0 视为不限制（仅用于根因修复后放开）
 */
@ConfigurationProperties(prefix = "dataark.engine")
public record ParallelismGuardProperties(Integer maxSyncParallelism) {

    /** 默认 1：当前唯一被真机证明"增量不丢"的并行度。 */
    public int maxAllowed() {
        Integer value = maxSyncParallelism;
        return value == null ? 1 : value;
    }

    public boolean enabled() {
        return maxAllowed() > 0;
    }
}
