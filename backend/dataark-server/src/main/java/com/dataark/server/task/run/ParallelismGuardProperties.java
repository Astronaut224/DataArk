package com.dataark.server.task.run;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 并行度护栏（**已验证范围的安全网**，不是修复本身）。
 *
 * <p><b>历史</b>：2026-12-12 实测发现——任务并行度 ≥ 2 时首轮快照能写入，但之后的增量
 * 一条都不到达目标端，平台状态仍是 RUNNING（静默丢数据）。
 * 当时把上限钉在 1，只允许被证明正确的那一种配置。
 *
 * <p><b>2026-12-13 根因已修复</b>：不是 CDC 的并行度逻辑有问题，而是
 * **作业级 checkpoint 从未开启**。Flink CDC 3.7 的 `MySqlSnapshotSplitAssigner` 在
 * `currentParallelism == 1` 时直接把状态置 finished；并行度 &gt; 1 时必须等到一次
 * **完成的 checkpoint** 才翻转状态并放行 binlog split。CDC 默认
 * `execution.checkpointing.interval = Long.MAX_VALUE`（等于不检查点）⇒ 永远不翻转 ⇒
 * 增量事件根本不进管道。平台已改为对**所有**集群注入 checkpoint（默认 30s）。
 *
 * <p><b>真机验证</b>（`tests/etl-g-gate/parallelism-matrix.py`，同脚本修复前后对照）：
 * <pre>
 *   组  表数  并行度  修复前增量  修复后增量  切换耗时
 *   A    1     1      ok        ok        5.4s
 *   B    1     2     MISSING     ok       31.4s
 *   C    2     1      ok        ok       21.4s
 *   D    2     2     MISSING     ok       32.2s
 *   E    2     3     MISSING     ok       21.3s
 *   F    4     4       未测        ok       17.5s
 * </pre>
 * ⇒ 已验证范围是 **1~4**；因此默认上限就是 4。超过它的配置**仍然被拒绝**，
 * 需要先在隔离环境按同一脚本跑过再显式调大。
 *
 * <p><b>代价</b>：并行度 &gt; 1 时"快照写完 → 增量可见"多一个 checkpoint 周期
 * （默认 30s 下实测 17~32s）。这是 CDC 保证 exactly-once 交接的设计，不是缺陷。
 *
 * <p><b>为什么仍然保留护栏</b>：已修复的是"缺 checkpoint"这一根因，但并行度上限还要与
 * slot 预算、单 TM 槽位、源库压力一起看。护栏的职责从"挡住已知缺陷"变成了
 * "挡住未经真机验证的配置"。
 *
 * @param maxSyncParallelism 允许的最大并行度；≤0 视为不限制
 */
@ConfigurationProperties(prefix = "dataark.engine")
public record ParallelismGuardProperties(Integer maxSyncParallelism) {

    /**
     * 默认上限：**4**（已被真机验证的最大并行度，`parallelism-matrix.py` 1/2/3/4 全过）。
     *
     * <p>为什么不直接 0（不限制）：未经验证的并行度仍然要保持拒绝/限制——这是授权原文的要求。
     * 需要更高并行度时，先按同一脚本在隔离环境验证，再显式调大
     * `dataark.engine.max-sync-parallelism`。
     */
    public static final int DEFAULT_MAX_PARALLELISM = 4;

    /**
     * 已被真机验证的并行度上限（1/2/3/4 全部实测增量不丢）。
     *
     * <p>超过它的配置不会被悄悄放行：文案会提示"未经验证"，
     * 运维需要先在隔离环境按 `parallelism-matrix.py` 跑过再放开。
     */
    public static final int VERIFIED_MAX_PARALLELISM = 4;

    public int maxAllowed() {
        Integer value = maxSyncParallelism;
        return value == null ? DEFAULT_MAX_PARALLELISM : value;
    }

    public boolean enabled() {
        return maxAllowed() > 0;
    }

    /** 该并行度是否落在"已真机验证"的范围内（用于文案与警告）。 */
    public boolean verified(int parallelism) {
        return parallelism >= 1 && parallelism <= VERIFIED_MAX_PARALLELISM;
    }
}
