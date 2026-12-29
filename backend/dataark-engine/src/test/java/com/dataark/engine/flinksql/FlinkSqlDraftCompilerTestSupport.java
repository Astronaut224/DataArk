package com.dataark.engine.flinksql;

import java.util.List;

final class FlinkSqlDraftCompilerTestSupport {

    private FlinkSqlDraftCompilerTestSupport() {
    }

    static FlinkSqlDraftInput input() {
        return new FlinkSqlDraftInput("""
                SELECT c.name AS customer_name, o.id AS order_id, o.customer_id,
                       o.amount, o.status
                FROM orders o INNER JOIN customers c ON o.customer_id = c.id
                """,
                new FlinkSqlSourceTable("demo", "orders", List.of(
                        new FlinkSqlColumnSpec("id", "int", false),
                        new FlinkSqlColumnSpec("customer_id", "int", false),
                        new FlinkSqlColumnSpec("amount", "decimal(10,2)", false),
                        new FlinkSqlColumnSpec("status", "varchar(16)", true)),
                        List.of("id"), List.of(List.of("id")), false),
                new FlinkSqlSourceTable("demo", "customers", List.of(
                        new FlinkSqlColumnSpec("id", "int", false),
                        new FlinkSqlColumnSpec("name", "varchar(64)", false),
                        new FlinkSqlColumnSpec("tier", "varchar(8)", true)),
                        List.of("id"), List.of(List.of("id")), false),
                new FlinkSqlTargetTable("demo", "order_wide", "UNIQUE", List.of("order_id"), List.of(
                        new FlinkSqlColumnSpec("order_id", "int", false),
                        new FlinkSqlColumnSpec("customer_id", "int", false),
                        new FlinkSqlColumnSpec("amount", "decimal(12,2)", false),
                        new FlinkSqlColumnSpec("customer_name", "varchar(64)", false),
                        new FlinkSqlColumnSpec("status", "varchar(16)", true)), false),
                new FlinkSqlDatasource("mysql.local", 3306, null, "demo", "ark"),
                new FlinkSqlDatasource("doris.local", 9030, 8030, "demo", "ark"),
                "5401-5402", "5403-5404", "dataark-flink-sql-preview");
    }
}
