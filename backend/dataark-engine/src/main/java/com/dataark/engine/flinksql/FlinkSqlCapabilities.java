package com.dataark.engine.flinksql;

import java.util.List;

/**
 * 首期 Flink SQL 能力清单（服务端唯一真源）。
 *
 * <p>本清单只声明**已经通过证据验证**的能力：R3-T05 开放直通列/列别名、受限投影表达式与可选
 * WHERE、两表等值 INNER JOIN 与 {@code INT / BIGINT / DECIMAL(p,s) / VARCHAR(n)}；
 * 函数白名单初始为空，任何函数调用都必须等 L4 + 真机证据后逐项开放。
 */
public record FlinkSqlCapabilities(
        String phase,
        List<String> types,
        List<String> functions,
        List<String> operators,
        List<String> projections,
        List<String> forbidden,
        Limits limits,
        EngineVersions engine,
        boolean expressionsSupported,
        boolean whereSupported) {

    public record Limits(int maxSqlLength, int tableCount, int parallelism, int projectionItems) {
    }

    public record EngineVersions(String flink, String flinkCdc, String dorisConnector) {
    }

    public static FlinkSqlCapabilities current() {
        return new FlinkSqlCapabilities(
                "R3-T05",
                List.of("INT", "BIGINT", "DECIMAL(p,s)", "VARCHAR(n)"),
                List.of(),
                List.of("+", "-", "*", "/", "=", "<>", "!=", "<", "<=", ">", ">=",
                        "AND", "OR", "NOT", "IS NULL", "IS NOT NULL", "CASE WHEN", "CAST"),
                List.of("裸列", "列别名", "数值/字符串/NULL 字面量", "括号",
                        "算术 + - * /", "比较 = <> != < <= > >=", "逻辑 AND OR NOT",
                        "CASE WHEN ... THEN ... ELSE ... END", "CAST(expr AS <type>)",
                        "IS [NOT] NULL"),
                List.of(
                        "LEFT / RIGHT / FULL / CROSS JOIN",
                        "第三张表、跨数据源或跨库",
                        "子查询、派生表、CTE（WITH）",
                        "UNION / INTERSECT / EXCEPT、DISTINCT",
                        "GROUP BY / HAVING、聚合或窗口函数、表值函数",
                        "ORDER BY / LIMIT / OFFSET",
                        "* 或 t.*",
                        "UDF、未知或未声明函数、能力清单外的标量函数",
                        "非确定性函数（NOW / RAND / UUID 等）",
                        "DML / DDL / DCL 与多语句、注释",
                        "未声明的列类型（日期时间、浮点、布尔、TEXT/JSON、枚举等）"),
                new Limits(8000, 2, 1, 100),
                new EngineVersions("1.20.1", "3.7.0-1.20", "1.20-25.1.0"),
                true,
                true);
    }
}
