package com.dataark.engine.flinksql;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** R3-T05 首期表达式/WHERE 语义：正向能力、类型规则与稳定拒绝码。 */
class FlinkSqlExpressionTest {

    private static final String BASE_SELECT = """
            SELECT c.name AS customer_name, o.id AS order_id, o.customer_id,
                   o.amount, o.status
            FROM orders o INNER JOIN customers c ON o.customer_id = c.id
            """;

    private static FlinkSqlDraftInput base() {
        return FlinkSqlDraftCompilerTestSupport.input();
    }

    private static FlinkSqlDraftInput withSql(String sql) {
        FlinkSqlDraftInput base = base();
        return new FlinkSqlDraftInput(sql, base.left(), base.right(), base.target(),
                base.sourceDatasource(), base.sinkDatasource(), base.leftServerId(),
                base.rightServerId(), base.labelPrefix());
    }

    private static FlinkSqlValidationResult validate(String sql) {
        return new FlinkSqlDraftCompiler(statements -> FlinkSqlCompileResult.passed())
                .validate(withSql(sql));
    }

    private static void assertCode(String sql, String expectedCode) {
        FlinkSqlValidationResult result = validate(sql);
        assertThat(result.status()).isEqualTo(FlinkSqlStatus.FAILED);
        assertThat(result.problems()).extracting(FlinkSqlProblem::code).contains(expectedCode);
    }

    @Test
    @DisplayName("WHERE：比较、IS [NOT] NULL、AND/OR/NOT 与括号渲染为 JOIN 后置过滤")
    void wherePredicatePassesAndRenders() {
        FlinkSqlValidationResult result = validate(BASE_SELECT
                + " WHERE o.status IS NOT NULL AND o.amount > 0"
                + " AND NOT (c.tier IS NULL OR c.tier = 'silver')");

        assertThat(result.status()).isEqualTo(FlinkSqlStatus.PASSED);
        assertThat(result.query().where()).isNotNull();
        assertThat(result.previewSql())
                .contains("WHERE")
                .contains("(`o`.`status` IS NOT NULL)")
                .contains("(`o`.`amount` > 0)")
                .contains("NOT ((`c`.`tier` IS NULL) OR (`c`.`tier` = 'silver'))");
    }

    @Test
    @DisplayName("CASE/CAST/字面量：搜索式 CASE 与显式 CAST 可写目标列")
    void caseCastAndLiteralsPass() {
        String sql = """
                SELECT c.name AS customer_name, o.id AS order_id, o.customer_id, o.amount,
                       CAST(CASE WHEN o.status = 'PAID' AND o.amount >= 1
                                 THEN o.status ELSE 'OTHER' END AS VARCHAR(16)) AS status
                FROM orders o INNER JOIN customers c ON o.customer_id = c.id
                WHERE o.status IS NOT NULL
                """;
        FlinkSqlValidationResult result = validate(sql);

        assertThat(result.status()).isEqualTo(FlinkSqlStatus.PASSED);
        assertThat(result.previewSql())
                .contains("CASE WHEN")
                .contains("ELSE 'OTHER'")
                .contains("AS VARCHAR(16)")
                .contains("(`o`.`status` = 'PAID')");
    }

    @Test
    @DisplayName("BIGINT：CAST 到 BIGINT 可写入 BIGINT 目标列")
    void bigintCastAndTargetPass() {
        FlinkSqlDraftInput base = base();
        List<FlinkSqlColumnSpec> columns = new ArrayList<>(base.target().columns());
        columns.set(2, new FlinkSqlColumnSpec("amount", "bigint", false));
        FlinkSqlTargetTable target = new FlinkSqlTargetTable(base.target().database(),
                base.target().table(), base.target().keyModelType(),
                base.target().uniqueKeyColumns(), columns, base.target().truncated());
        String sql = """
                SELECT c.name AS customer_name, o.id AS order_id, o.customer_id,
                       CAST(o.id AS BIGINT) AS amount, o.status
                FROM orders o INNER JOIN customers c ON o.customer_id = c.id
                """;
        FlinkSqlDraftInput input = new FlinkSqlDraftInput(sql, base.left(), base.right(),
                target, base.sourceDatasource(), base.sinkDatasource(), base.leftServerId(),
                base.rightServerId(), base.labelPrefix());

        FlinkSqlValidationResult result = new FlinkSqlDraftCompiler(
                statements -> FlinkSqlCompileResult.passed()).validate(input);

        assertThat(result.status()).isEqualTo(FlinkSqlStatus.PASSED);
        assertThat(result.previewSql()).contains("CAST(`o`.`id` AS BIGINT)");
    }

    @Test
    @DisplayName("算术结果收窄：DECIMAL 放大后必须用 CAST 写回更窄的目标列")
    void arithmeticResultRequiresExplicitCast() {
        String sql = BASE_SELECT.replace("o.amount, o.status", "o.amount + 1 AS amount, o.status");
        FlinkSqlValidationResult result = validate(sql);

        assertThat(result.status()).isEqualTo(FlinkSqlStatus.FAILED);
        assertThat(result.problems()).extracting(FlinkSqlProblem::code)
                .contains(FlinkSqlProblemCodes.TYPE_INCOMPATIBLE);
        assertThat(result.problems()).anySatisfy(problem ->
                assertThat(problem.suggestion()).contains("CAST"));
    }

    @Test
    @DisplayName("函数调用按空白名单拒绝：聚合/标量函数不进入首期")
    void functionCallsRejected() {
        assertCode(BASE_SELECT.replace("c.name AS customer_name", "UPPER(c.name) AS customer_name"),
                FlinkSqlProblemCodes.FUNCTION_NOT_ALLOWED);
        assertCode("""
                SELECT COUNT(*) AS customer_name, o.id AS order_id, o.customer_id, o.amount, o.status
                FROM orders o INNER JOIN customers c ON o.customer_id = c.id
                """, FlinkSqlProblemCodes.FUNCTION_NOT_ALLOWED);
    }

    @Test
    @DisplayName("非裸列表达式必须显式 AS；WHERE 列必须别名限定")
    void aliasRules() {
        assertCode(BASE_SELECT.replace("o.amount, o.status", "o.amount + 1, o.status"),
                FlinkSqlProblemCodes.EXPRESSION_ALIAS_REQUIRED);
        assertCode(BASE_SELECT + " WHERE amount > 0", FlinkSqlProblemCodes.BARE_COLUMN);
        assertCode(BASE_SELECT + " WHERE x.amount > 0", FlinkSqlProblemCodes.UNKNOWN_ALIAS);
    }

    @Test
    @DisplayName("WHERE/逻辑要求布尔：数值列或字符串列不能直接作为谓词")
    void booleanPredicateRequired() {
        assertCode(BASE_SELECT + " WHERE o.amount", FlinkSqlProblemCodes.BOOLEAN_EXPRESSION_REQUIRED);
        assertCode(BASE_SELECT + " WHERE o.amount > 0 AND o.status",
                FlinkSqlProblemCodes.BOOLEAN_EXPRESSION_REQUIRED);
        assertCode(BASE_SELECT.replace("o.amount, o.status",
                        "o.amount, CASE WHEN o.status THEN o.status ELSE o.status END AS status"),
                FlinkSqlProblemCodes.BOOLEAN_EXPRESSION_REQUIRED);
    }

    @Test
    @DisplayName("范围外语法/类型：IN/LIKE、非法 CAST 类型与超范围字面量给稳定码")
    void unsupportedSyntaxAndTypes() {
        assertCode(BASE_SELECT + " WHERE o.status IN ('PAID')",
                FlinkSqlProblemCodes.UNSUPPORTED_EXPRESSION);
        assertCode(BASE_SELECT + " WHERE o.status LIKE 'P%'",
                FlinkSqlProblemCodes.UNSUPPORTED_EXPRESSION);
        assertCode(BASE_SELECT.replace("o.amount, o.status",
                        "CAST(o.amount AS FLOAT) AS amount, o.status"),
                FlinkSqlProblemCodes.CAST_TYPE_UNSUPPORTED);
        assertCode(BASE_SELECT.replace("o.amount, o.status",
                        "CAST(9999999999999999999999999999999999999999 AS BIGINT) AS amount, o.status"),
                FlinkSqlProblemCodes.LITERAL_OUT_OF_RANGE);
    }
}
