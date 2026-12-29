package com.dataark.engine.flinksql;

import java.util.List;

/**
 * 首期 Flink SQL 能力清单（服务端唯一真源）。
 *
 * <p>本清单只声明**已经通过证据验证**的能力：R3-T01 仅开放直通列/列别名、
 * 两表等值 INNER JOIN 与 {@code INT / DECIMAL(p,s) / VARCHAR(n)}；
 * 表达式、WHERE、BIGINT 及函数调用要等 L4 + 真机证据后才逐项开放。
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
                "R3-T01",
                List.of("INT", "DECIMAL(p,s)", "VARCHAR(n)"),
                List.of(),
                List.of("=", "AND"),
                List.of("裸列", "列别名"),
                List.of(
                        "LEFT / RIGHT / FULL / CROSS JOIN",
                        "第三张表、跨数据源或跨库",
                        "子查询、派生表、CTE（WITH）",
                        "UNION / INTERSECT / EXCEPT、DISTINCT",
                        "GROUP BY / HAVING、聚合或窗口函数",
                        "ORDER BY / LIMIT / OFFSET",
                        "* 或 t.*",
                        "UDF、表函数、未知或未声明函数",
                        "DML / DDL / DCL 与多语句、注释",
                        "未声明的类型（BIGINT、日期时间、浮点、布尔等）",
                        "表达式与 WHERE（R3-T05 前暂未开放）"),
                new Limits(8000, 2, 1, 100),
                new EngineVersions("1.20.1", "3.7.0-1.20", "1.20-25.1.0"),
                false,
                false);
    }
}
