package com.dataark.server.engine.dto;

/**
 * 界面用的引擎准入策略：当前生效值 + 默认值 + 哪些项被改过。
 *
 * <p>为什么要一起返回默认值：设置页要让用户知道"这一项原本是多少"，
 * 否则调大 slot 上限之后就没人记得原来的边界，也没法一键改回去。
 *
 * @param overridden 有覆盖行的配置键（其余项跟随 application.yml）
 * @param defaults   配置文件里的默认值，用于展示与"恢复默认"
 */
public record EngineSettingsView(
        Integer slotBudget,
        long minFreeMemoryMb,
        boolean queueEnabled,
        int queueIntervalSeconds,
        int queueTimeoutSeconds,
        int maxParallelismPerTask,
        java.util.List<String> overridden,
        EngineSettingsDefaults defaults) {
}
