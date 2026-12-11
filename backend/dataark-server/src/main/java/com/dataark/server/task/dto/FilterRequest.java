package com.dataark.server.task.dto;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * 行过滤请求。
 *
 * <p>当前版本只支持引用**源表字段**，不支持引用计算列（产品功能边界）。
 *
 * @param expression     AST JSON
 * @param expressionText 只读预览，后端会重新生成
 */
public record FilterRequest(JsonNode expression, String expressionText) {
}
