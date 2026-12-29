package com.dataark.engine.etl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.dataark.engine.etl.SqlTableInputCompiler.Codes;
import com.dataark.engine.etl.SqlTableInputCompiler.Request;
import com.dataark.engine.etl.SqlTableInputCompiler.Result;
import com.dataark.engine.etl.TypeIssue.Issues;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 批次 S：受限 SQL 表输入门面的公开行为。
 *
 * <p>只断言外部可观察结果——派生映射/AST/双渲染文本、稳定问题码、L4 结论；
 * 不测试私有解析方法或 token 列表。
 */
class SqlTableInputCompilerTest {

    private static final List<EtlColumn> COLUMNS = List.of(
            EtlColumn.notNull("id", SqlType.bigint()),
            EtlColumn.notNull("qty", SqlType.intType()),
            EtlColumn.notNull("amount", SqlType.decimal(12, 4)),
            EtlColumn.notNull("name", SqlType.string(16)),
            EtlColumn.of("note", SqlType.intType()));
    private static final List<String> TARGETS =
            List.of("id", "qty", "c_amount", "name_upper");

    private static Result compile(String sql, List<String> targets, L4Validator l4) {
        return SqlTableInputCompiler.compile(new Request(
                sql, "db.orders", COLUMNS, targets, ValidationOptions.strict(), l4));
    }

    private static Result compile(String sql) {
        return compile(sql, TARGETS, null);
    }

    @Test
    @DisplayName("最小 SQL：裸列、别名、表达式与 WHERE 全部派生为既有执行结构")
    void minimalSqlCompilesToExistingAstShapes() {
        Result result = compile("""
                SELECT id, qty, ROUND(amount / 2, 2) AS c_amount, UPPER(name) name_upper
                FROM db.orders
                WHERE qty > 0;
                """);

        assertThat(result.issues()).isEmpty();
        assertThat(result.ok()).isTrue();
        assertThat(result.mappings()).hasSize(2);
        assertThat(result.mappings().get(0))
                .isEqualTo(new SqlTableInputCompiler.ColumnMapping("id", "id"));
        assertThat(result.computedColumns()).hasSize(2);
        assertThat(result.computedColumns().get(0).sinkColumn()).isEqualTo("c_amount");
        assertThat(result.computedColumns().get(0).cdcText())
                .isEqualTo("ROUND((amount / CAST(2 AS DECIMAL(12,4))), 2)");
        assertThat(result.computedColumns().get(1).cdcText()).isEqualTo("UPPER(name)");
        assertThat(result.filterCdcText()).isEqualTo("(CAST(qty AS BIGINT) > CAST(0 AS BIGINT))");
        assertThat(result.filterMysqlText()).contains("`qty`");
        assertThat(result.normalizedSql())
                .startsWith("SELECT id, qty, ROUND((amount / CAST(2 AS DECIMAL(12,4))), 2) AS c_amount")
                .contains("FROM db.orders WHERE (CAST(qty AS BIGINT) > CAST(0 AS BIGINT))");
    }

    @Test
    @DisplayName("SQL 派生 AST 与构建器路径语义一致：同一表达式得到同一份渲染")
    void derivedAstMatchesBuilderPath() {
        ExpressionCompiler.CompileResult expected = ExpressionCompiler.compileStatic(
                "ROUND(amount / 2, 2)", COLUMNS, ValidationOptions.strict());
        Result result = compile("SELECT id, qty, ROUND(amount / 2, 2) AS c_amount, UPPER(name) AS name_upper "
                + "FROM db.orders");

        assertThat(result.computedColumns().get(0).cdcText()).isEqualTo(expected.cdcText());
        assertThat(result.computedColumns().get(0).mysqlText()).isEqualTo(expected.mysqlText());
        assertThat(ExpressionJson.toJson(result.computedColumns().get(0).expression()))
                .isEqualTo(ExpressionJson.toJson(RestrictedExpressionParser.parse("ROUND(amount / 2, 2)")));
    }

    @Test
    @DisplayName("SELECT * 与计算列混写：* 按源列顺序展开，重复目标列明确拒绝")
    void starExpandsAndDetectsDuplicateTarget() {
        Result all = compile("SELECT * FROM db.orders", List.of("id", "qty", "amount", "name", "note"), null);
        assertThat(all.ok()).isTrue();
        assertThat(all.mappings()).hasSize(5);
        assertThat(all.computedColumns()).isEmpty();

        Result duplicated = compile("SELECT *, UPPER(name) AS name FROM db.orders",
                List.of("id", "qty", "amount", "name", "note"), null);
        assertThat(duplicated.codes()).contains(Codes.DUPLICATE_TARGET);
        assertThat(duplicated.issues()).anyMatch(issue -> "name".equals(issue.field()));
    }

    @Test
    @DisplayName("目标写入列缺失、非裸列缺别名与 FROM 指向其他表都被明确拒绝")
    void projectionAndFromErrors() {
        Result missing = compile("SELECT id, qty, ROUND(amount / 2, 2) AS c_amount FROM db.orders",
                TARGETS, null);
        assertThat(missing.codes()).contains(Codes.MISSING_TARGET_COLUMNS);
        assertThat(missing.issues()).anyMatch(issue -> issue.message().contains("name_upper"));

        Result noAlias = compile("SELECT id, qty, ROUND(amount / 2, 2), UPPER(name) AS name_upper FROM db.orders");
        assertThat(noAlias.codes()).contains(Codes.EXPRESSION_ALIAS_REQUIRED);

        Result wrongTable = compile("SELECT id, qty, ROUND(amount / 2, 2) AS c_amount, "
                + "UPPER(name) AS name_upper FROM db.other");
        assertThat(wrongTable.codes()).contains(Codes.FROM_MISMATCH);
    }

    @Test
    @DisplayName("一期不接受的 SQL 构造：JOIN/子查询/注释/多语句/聚合/排序/分号内嵌")
    void unsupportedSqlConstructs() {
        List<String> rejected = List.of(
                "SELECT id FROM db.orders JOIN db.other ON 1 = 1",
                "SELECT id FROM (SELECT id FROM db.orders) t",
                "SELECT id FROM db.orders -- comment",
                "SELECT id FROM db.orders; SELECT qty FROM db.orders",
                "SELECT id FROM db.orders GROUP BY id",
                "SELECT id FROM db.orders ORDER BY id",
                "SELECT id FROM db.orders LIMIT 10",
                "SELECT DISTINCT id FROM db.orders",
                "SELECT id FROM db.orders WHERE id IS NULL",
                "SELECT id FROM db.orders WHERE qty IN (1, 2)",
                "SELECT COUNT(*) FROM db.orders");
        for (String sql : rejected) {
            Result result = compile(sql, List.of("id", "qty", "amount", "name"), null);
            assertThat(result.ok()).as(sql).isFalse();
            assertThat(result.codes()).as(sql).contains(Codes.UNSUPPORTED);
        }
    }

    @Test
    @DisplayName("WHERE 引用 SELECT 别名/计算列：F6 专用问题码，而不是未知列")
    void whereCannotReferenceSelectOutput() {
        Result result = compile("SELECT id, UPPER(name) AS name_upper FROM db.orders WHERE name_upper = 'A'",
                List.of("id", "name_upper"), null);

        assertThat(result.codes()).contains(Codes.FILTER_REFERENCES_SELECT_OUTPUT);
        SqlTableInputCompiler.Diagnostic issue = result.issues().stream()
                .filter(item -> Codes.FILTER_REFERENCES_SELECT_OUTPUT.equals(item.code()))
                .findFirst().orElseThrow();
        assertThat(issue.message()).contains("仅支持引用源表字段", "不是 Flink CDC 引擎限制");
    }

    @Test
    @DisplayName("语义规则照旧：可空列算术、裸除法、数值转字符串 CAST 不被 SQL 入口绕过")
    void semanticRulesStillApply() {
        Result nullable = compile("SELECT id, qty, note + 1 AS c_amount, name_upper_missing FROM db.orders",
                List.of("id", "qty", "c_amount"), null);
        // 多写了一个未知列，仍应同时收集可空算术问题
        assertThat(nullable.codes()).contains(Issues.NULLABLE_ARITHMETIC);

        Result bareDivision = compile("SELECT id, qty, amount / 2 AS c_amount, UPPER(name) AS name_upper FROM db.orders");
        assertThat(bareDivision.codes()).contains(Issues.DIVISION_NOT_ROUNDED);

        Result castToString = compile("SELECT id, qty, CAST(amount AS VARCHAR(30)) AS c_amount, "
                + "UPPER(name) AS name_upper FROM db.orders");
        assertThat(castToString.codes()).contains(Issues.CAST_TYPE_NOT_ALLOWED);
    }

    @Test
    @DisplayName("L4 聚合：不可用 > 未通过 > 通过")
    void l4AggregateMostPessimisticWins() {
        Result unavailable = compile("SELECT id, qty, ROUND(amount / 2, 2) AS c_amount, "
                + "UPPER(name) AS name_upper FROM db.orders", TARGETS, (projection, columns) ->
                L4Result.unavailable("未配置 CDC 目录"));
        assertThat(unavailable.l4()).isNotNull();
        assertThat(unavailable.l4().available()).isFalse();
        assertThat(unavailable.l4Verified()).isFalse();
        assertThat(unavailable.codes()).contains(Issues.L4_UNAVAILABLE);

        AtomicInteger calls = new AtomicInteger();
        L4Validator mixed = (projection, columns) ->
                calls.getAndIncrement() == 0 ? L4Result.rejected("first failed") : L4Result.unavailable("later unavailable");
        Result mixedResult = compile("SELECT id, qty, ROUND(amount / 2, 2) AS c_amount, "
                + "UPPER(name) AS name_upper FROM db.orders", TARGETS, mixed);
        assertThat(mixedResult.l4().available()).isFalse();
        assertThat(mixedResult.l4().detail()).contains("later unavailable");
    }

    @Test
    @DisplayName("真实 L4：本机配置 Flink CDC 发行包时，最小 SQL 派生 AST 通过离线编译")
    void minimalSqlPassesRealL4WhenConfigured() {
        L4Validator validator = CdcClasspathL4Validator.fromEnvironment();
        Result result = compile("""
                SELECT id, qty, ROUND(amount / 2, 2) AS c_amount,
                       UPPER(name) AS name_upper
                FROM db.orders
                WHERE qty > 0
                """, TARGETS, validator);
        assumeTrue(result.l4() != null && result.l4().available(),
                "未配置 Flink CDC 发行包，跳过真实 L4");
        assertThat(result.issues()).isEmpty();
        assertThat(result.l4Verified()).isTrue();
        assertThat(result.l4().compiled()).isTrue();
    }
}
