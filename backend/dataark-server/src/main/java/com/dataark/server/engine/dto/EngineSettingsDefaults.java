package com.dataark.server.engine.dto;

/**
 * 引擎准入策略在 {@code application.yml} 里的默认值（只读，供设置页对照）。
 *
 * <p>字段语义与 {@link UpdateEngineSettingsRequest} 一致；{@code slotBudget} 为
 * {@code null} 表示配置里没设上限。
 */
public record EngineSettingsDefaults(
        Integer slotBudget,
        long minFreeMemoryMb,
        boolean queueEnabled,
        int queueIntervalSeconds,
        int queueTimeoutSeconds,
        int maxParallelismPerTask) {
}
