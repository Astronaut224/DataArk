package com.dataark.server.overview;

import com.dataark.server.task.run.CapacityView;

/**
 * 一次容量查询的结果：数值与状态必须同源（V0.3.0）。
 *
 * <p>为什么单独成为类型：容量读数现在会被 {@link CapacityProbeCache} 短时间缓存，
 * 缓存要存的是"这一份快照"，而不是分开的两个字段——分开缓存会出现
 * 「slots 是新的、state 是旧的」这种自相矛盾的页面。
 *
 * @param view  容量视图；查询失败时为 {@code null}
 * @param state {@code OK} / {@code NOT_CONFIGURED} / {@code NOT_AVAILABLE}
 */
record CapacityProbe(CapacityView view, String state) {
}
