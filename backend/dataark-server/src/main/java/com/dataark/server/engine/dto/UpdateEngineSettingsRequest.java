package com.dataark.server.engine.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

/**
 * 修改引擎准入策略的请求。
 *
 * <p>{@code slotBudget} 允许为 {@code null}（表示不限制），其余项必填：
 * 界面上的设置页是**全量提交**，这样"把某一项改回去"不需要额外的删除接口。
 *
 * @param slotBudget            平台可用 slot 上限；null = 不限
 * @param minFreeMemoryMb       内存余量下限（MiB），0 = 不按内存限制
 * @param queueEnabled          slot 不足时是否排队
 * @param queueIntervalSeconds  排队推进节流间隔（秒）
 * @param queueTimeoutSeconds   排队超时（秒），0 = 不超时
 * @param maxParallelismPerTask 单任务并行度上限
 */
public record UpdateEngineSettingsRequest(
        @Min(value = 0, message = "slot 上限不能为负数")
        @Max(value = 100000, message = "slot 上限不能超过 100000")
        Integer slotBudget,

        @NotNull(message = "必须提供内存余量下限")
        @Min(value = 0, message = "内存余量下限不能为负数")
        @Max(value = 1048576, message = "内存余量下限不能超过 1048576 MiB")
        Integer minFreeMemoryMb,

        @NotNull(message = "必须指定是否排队")
        Boolean queueEnabled,

        @NotNull(message = "必须提供排队推进间隔")
        @Min(value = 1, message = "排队推进间隔至少 1 秒")
        @Max(value = 3600, message = "排队推进间隔不能超过 3600 秒")
        Integer queueIntervalSeconds,

        @NotNull(message = "必须提供排队超时")
        @Min(value = 0, message = "排队超时不能为负数")
        @Max(value = 86400, message = "排队超时不能超过 86400 秒")
        Integer queueTimeoutSeconds,

        @NotNull(message = "必须提供单任务并行度上限")
        @Min(value = 1, message = "单任务并行度上限至少 1")
        @Max(value = 1024, message = "单任务并行度上限不能超过 1024")
        Integer maxParallelismPerTask) {
}
