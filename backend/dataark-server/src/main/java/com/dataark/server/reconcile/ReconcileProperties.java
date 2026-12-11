package com.dataark.server.reconcile;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 核对策略（`dataark.reconcile.*`）。
 *
 * @param settleSeconds 静默窗口（默认 120 秒，与切换双跑的 settle 默认值一致，ADR-0036）。
 *                      <p>作用：核对开始时若该任务**正在写入**（有活跃运行，或最近一次运行结束
 *                      不足这么多秒），默认拒绝创建核对，因为此时差异很可能是延迟而不是错误（R-6）。
 *                      <p>取 120 而不是 0：CDC 的写入是批式提交，作业刚停/刚重启时目标端可能还在
 *                      落地最后几批，立刻核对会把"正在落地"判成"丢数据"。
 */
@ConfigurationProperties(prefix = "dataark.reconcile")
public record ReconcileProperties(Integer settleSeconds) {

    /** 默认 120s：与 ADR-0036 的 settle 词汇保持一致，避免两套默认值。 */
    public static final int DEFAULT_SETTLE_SECONDS = 120;

    public int settleSecondsOrDefault() {
        return settleSeconds == null || settleSeconds < 0 ? DEFAULT_SETTLE_SECONDS : settleSeconds;
    }
}
