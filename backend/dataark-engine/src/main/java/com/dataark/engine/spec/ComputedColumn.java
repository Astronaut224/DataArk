package com.dataark.engine.spec;

import java.util.Objects;

/**
 * 计算列：{@code 表达式 AS 目标列}。
 *
 * <p>两侧文本都在**装配期**由表达式引擎算好，YAML 生成器只负责拼装——
 * 这样渲染器不会反向依赖 AST 与类型系统（依赖方向保持 spec ← pipeline）。
 *
 * @param sinkColumn       目标列名（必须是预建 Doris 表里已存在的列，不自动建列）
 * @param cdcExpression    Flink CDC（Calcite）侧表达式文本
 * @param mysqlExpression  源库 MySQL 侧表达式文本（补数/核对用，保证三路同源）
 */
public record ComputedColumn(String sinkColumn, String cdcExpression, String mysqlExpression) {

    public ComputedColumn {
        Objects.requireNonNull(sinkColumn, "sinkColumn");
        Objects.requireNonNull(cdcExpression, "cdcExpression");
        Objects.requireNonNull(mysqlExpression, "mysqlExpression");
        if (sinkColumn.isBlank() || cdcExpression.isBlank()) {
            throw new IllegalArgumentException("计算列的目标列名与表达式不能为空");
        }
    }
}
