package com.dataark.server.task.spec;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * 行过滤条件。
 *
 * <p>**产品边界（本期）**：过滤条件只允许引用**源表字段**，不允许引用计算列。
 * 这是 DataArk 当前的功能边界（执行顺序 + 异常保护尚未验证），
 * <b>不是</b> Flink CDC 引擎的限制——文案必须这样写（ETL-P2-DESIGN §5.2 决策 2）。
 *
 * @param expression     AST JSON（唯一真实来源）
 * @param expressionText 只读预览（CDC 侧写法）
 */
public record FilterSpec(JsonNode expression, String expressionText) {

    /** 兼容构造：不带预览。 */
    public FilterSpec(JsonNode expression) {
        this(expression, null);
    }
}
