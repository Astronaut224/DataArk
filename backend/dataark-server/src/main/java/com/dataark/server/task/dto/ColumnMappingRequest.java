package com.dataark.server.task.dto;

import jakarta.validation.constraints.NotBlank;

/** 单列映射请求：源列 → 目标列（不相等即列改名）。 */
public record ColumnMappingRequest(
        @NotBlank(message = "源列不能为空") String sourceColumn,
        @NotBlank(message = "目标列不能为空") String sinkColumn) {
}
