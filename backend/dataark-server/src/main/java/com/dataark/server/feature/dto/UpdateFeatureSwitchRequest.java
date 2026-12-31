package com.dataark.server.feature.dto;

import jakarta.validation.constraints.NotNull;

/**
 * 修改功能开关的请求体。
 *
 * @param enabled 目标状态；必填，避免「空 body 把开关改成 false」这种隐式语义
 */
public record UpdateFeatureSwitchRequest(@NotNull(message = "enabled 必填") Boolean enabled) {
}
