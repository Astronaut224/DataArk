package com.dataark.server.task.dto;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.validation.constraints.NotBlank;

/**
 * 计算列请求。
 *
 * @param sinkColumn     目标列名（必须已存在于预建的 Doris 表）
 * @param expression     AST JSON（唯一真实来源）
 * @param expressionText 只读预览；请求里带了也会被后端忽略并重新生成
 * @param comment        可选备注
 */
public record ComputedColumnRequest(
        @NotBlank(message = "计算列的目标列名不能为空") String sinkColumn,
        JsonNode expression,
        String expressionText,
        String comment) {
}
