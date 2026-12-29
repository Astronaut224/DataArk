package com.dataark.engine.flinksql;

import java.util.List;

/**
 * 规范化查询模型：两张源表、JOIN 等值条件、按目标列顺序排列的投影与可选 WHERE。
 *
 * <p>它由解析结果 + 当前元数据派生，是生成 SQL 的真源；用户原文只用于展示/审计。
 * 旧版本（R3-T03/T04）没有 where 与 expression 字段，反序列化时保持 null，渲染按直通列处理。
 */
public record FlinkSqlQuery(
        TableRef left,
        TableRef right,
        List<JoinCondition> joinConditions,
        List<Projection> projections,
        FlinkSqlExpression where) {

    public FlinkSqlQuery(TableRef left, TableRef right, List<JoinCondition> joinConditions,
                         List<Projection> projections) {
        this(left, right, joinConditions, projections, null);
    }

    public record TableRef(String database, String table, String alias) {
    }

    /** 一侧来自左表、一侧来自右表的等值条件；列名已解析为元数据中的规范名。 */
    public record JoinCondition(String leftColumn, String rightColumn) {
    }

    /**
     * 投影：直通列保留源列（规范名）→ 目标列；表达式投影使用 expression，源列字段为 null。
     * 二选一，渲染器优先使用 expression；旧版本 expression 为 null 时回落到直通列。
     */
    public record Projection(String sourceAlias, String sourceColumn, String targetColumn,
                             FlinkSqlExpression expression) {

        public Projection(String sourceAlias, String sourceColumn, String targetColumn) {
            this(sourceAlias, sourceColumn, targetColumn, null);
        }
    }
}
