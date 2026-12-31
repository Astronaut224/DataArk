package com.dataark.server.feature.dto;

import java.time.Instant;

/**
 * 功能开关的界面视图：当前生效值 + 配置默认值 + 是否被页面覆盖 + 最近修改人/时间。
 *
 * <p>一起返回默认值，是为了让管理员知道「关掉后是不是回到配置」，
 * 也让「恢复默认」有明确的目标值。
 *
 * @param key            稳定英文键（如 {@code flink-sql}）
 * @param name           界面名称
 * @param description    功能说明（开启后能做什么）
 * @param effectHint     开关边界说明（关闭后的影响、是否影响运行中作业）
 * @param enabled        当前生效值
 * @param defaultEnabled 配置文件默认值
 * @param overridden     是否存在与默认值不同的库覆盖
 * @param updatedBy      最近一次覆盖写入人（跟随默认时为 null）
 * @param updatedAt      最近一次覆盖写入时间（跟随默认时为 null）
 */
public record FeatureSwitchView(
        String key,
        String name,
        String description,
        String effectHint,
        boolean enabled,
        boolean defaultEnabled,
        boolean overridden,
        String updatedBy,
        Instant updatedAt) {
}
