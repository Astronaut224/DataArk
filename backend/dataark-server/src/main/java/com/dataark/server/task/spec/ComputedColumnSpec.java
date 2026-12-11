package com.dataark.server.task.spec;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * 一个计算列。
 *
 * @param sinkColumn      目标列名（必须已存在于预建的 Doris 表；平台不自动建列/改列）
 * @param expression      AST JSON（唯一真实来源）
 * @param expressionText  只读预览（保存时由 AST 反渲染得到；请求里带什么都不采信）
 * @param comment         可选备注
 */
public record ComputedColumnSpec(String sinkColumn, JsonNode expression, String expressionText, String comment) {

    public ComputedColumnSpec {
        // 预览字段不参与语义，允许为空
        comment = comment == null || comment.isBlank() ? null : comment.trim();
    }

    /** 兼容构造：不带备注与预览。 */
    public ComputedColumnSpec(String sinkColumn, JsonNode expression) {
        this(sinkColumn, expression, null, null);
    }
}
