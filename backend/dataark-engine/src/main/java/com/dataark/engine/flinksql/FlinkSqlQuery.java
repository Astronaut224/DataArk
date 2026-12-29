package com.dataark.engine.flinksql;

import java.util.List;

/**
 * 规范化查询模型：首期只含两张源表、JOIN 等值条件与按目标列顺序排列的直通列投影。
 *
 * <p>它由解析结果 + 当前元数据派生，是生成 SQL 的真源；用户原文只用于展示/审计。
 */
public record FlinkSqlQuery(
        TableRef left,
        TableRef right,
        List<JoinCondition> joinConditions,
        List<Projection> projections) {

    public record TableRef(String database, String table, String alias) {
    }

    /** 一侧来自左表、一侧来自右表的等值条件；列名已解析为元数据中的规范名。 */
    public record JoinCondition(String leftColumn, String rightColumn) {
    }

    /** 直通列投影：源列（规范名）→ 目标列（规范名）。 */
    public record Projection(String sourceAlias, String sourceColumn, String targetColumn) {
    }
}
