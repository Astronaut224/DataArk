package com.dataark.engine.flinksql;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class FlinkSqlDraftCompilerTest {

    private static final String VALID_SQL = """
            SELECT c.name AS customer_name, o.id AS order_id, o.customer_id,
                   o.amount, o.status
            FROM orders o INNER JOIN customers c ON o.customer_id = c.id
            """;

    private static FlinkSqlOfflineCompiler passed(AtomicReference<List<String>> captured) {
        return statements -> {
            if (captured != null) {
                captured.set(List.copyOf(statements));
            }
            return FlinkSqlCompileResult.passed();
        };
    }

    private static FlinkSqlSourceTable left() {
        return new FlinkSqlSourceTable("demo", "orders", List.of(
                new FlinkSqlColumnSpec("id", "int", false),
                new FlinkSqlColumnSpec("customer_id", "int", false),
                new FlinkSqlColumnSpec("amount", "decimal(10,2)", false),
                new FlinkSqlColumnSpec("status", "varchar(16)", true)),
                List.of("id"), List.of(List.of("id")), false);
    }

    private static FlinkSqlSourceTable right() {
        return new FlinkSqlSourceTable("demo", "customers", List.of(
                new FlinkSqlColumnSpec("id", "int", false),
                new FlinkSqlColumnSpec("name", "varchar(64)", false),
                new FlinkSqlColumnSpec("tier", "varchar(8)", true)),
                List.of("id"), List.of(List.of("id")), false);
    }

    private static FlinkSqlTargetTable target() {
        return new FlinkSqlTargetTable("demo", "order_wide", "UNIQUE", List.of("order_id"), List.of(
                new FlinkSqlColumnSpec("order_id", "int", false),
                new FlinkSqlColumnSpec("customer_id", "int", false),
                new FlinkSqlColumnSpec("amount", "decimal(12,2)", false),
                new FlinkSqlColumnSpec("customer_name", "varchar(64)", false),
                new FlinkSqlColumnSpec("status", "varchar(16)", true)), false);
    }

    private static FlinkSqlDraftInput input() {
        return input(VALID_SQL, left(), right(), target());
    }

    private static FlinkSqlDraftInput input(String sql, FlinkSqlSourceTable left,
                                            FlinkSqlSourceTable right, FlinkSqlTargetTable target) {
        return new FlinkSqlDraftInput(sql, left, right, target,
                new FlinkSqlDatasource("mysql.local", 3306, null, "demo", "ark"),
                new FlinkSqlDatasource("doris.local", 9030, 8030, "demo", "ark"),
                "5401-5402", "5403-5404", "dataark-flink-sql-preview");
    }

    @Test
    @DisplayName("直通列双表 INNER JOIN：PASSED、查询模型按目标列顺序归一、预览脱敏")
    void validDraftPasses() {
        AtomicReference<List<String>> offline = new AtomicReference<>();
        FlinkSqlValidationResult result = new FlinkSqlDraftCompiler(passed(offline))
                .validate(input());

        assertThat(result.status()).isEqualTo(FlinkSqlStatus.PASSED);
        assertThat(result.problems()).isEmpty();
        assertThat(result.query()).isNotNull();
        assertThat(result.query().projections()).extracting(FlinkSqlQuery.Projection::targetColumn)
                .containsExactly("order_id", "customer_id", "amount", "customer_name", "status");
        assertThat(result.query().projections().get(0).sourceAlias()).isEqualTo("o");
        assertThat(result.query().projections().get(0).sourceColumn()).isEqualTo("id");
        assertThat(result.query().joinConditions())
                .containsExactly(new FlinkSqlQuery.JoinCondition("customer_id", "id"));
        assertThat(result.previewSql())
                .contains("-- 专属集群配置：execution.checkpointing.num-retained = 3")
                .contains("SET 'pipeline.name' = 'dataark-flink-sql-preview'")
                .contains("SET 'parallelism.default' = '1'")
                .contains("SET 'execution.checkpointing.interval' = '30s'")
                .contains("SET 'execution.checkpointing.mode' = 'EXACTLY_ONCE'")
                .contains("'password' = '******'")
                .contains("'sink.enable-delete' = 'true'")
                .contains("'sink.enable-2pc' = 'false'")
                .contains("'server-id' = '5401-5402'")
                .contains("'server-id' = '5403-5404'")
                .contains("'table.identifier' = 'demo.order_wide'")
                .doesNotContain("'sink.enable-delete' = 'false'")
                .doesNotContain("SET 'execution.checkpointing.num-retained'");
        assertThat(offline.get()).hasSize(4);
        assertThat(offline.get().get(2))
                .contains("'sink.enable-delete' = 'true'")
                .contains("'table.identifier' = ''")
                .doesNotContain("'table.identifier' = 'demo.order_wide'");
        assertThat(result.l4().compiled()).isTrue();
    }

    @Test
    @DisplayName("复合主键/UNIQUE KEY：左表复合主键一一映射目标键，右表复合键参与 ON")
    void compositeKeysPass() {
        FlinkSqlSourceTable left = new FlinkSqlSourceTable("demo", "orders_ck", List.of(
                new FlinkSqlColumnSpec("tenant_id", "int", false),
                new FlinkSqlColumnSpec("id", "bigint", false),
                new FlinkSqlColumnSpec("customer_tenant_id", "int", false),
                new FlinkSqlColumnSpec("customer_id", "int", false),
                new FlinkSqlColumnSpec("amount", "decimal(12,2)", false),
                new FlinkSqlColumnSpec("status", "varchar(16)", true)),
                List.of("tenant_id", "id"),
                List.of(List.of("tenant_id", "id")), false);
        FlinkSqlSourceTable right = new FlinkSqlSourceTable("demo", "customers_ck", List.of(
                new FlinkSqlColumnSpec("tenant_id", "int", false),
                new FlinkSqlColumnSpec("id", "int", false),
                new FlinkSqlColumnSpec("name", "varchar(64)", false),
                new FlinkSqlColumnSpec("tier", "varchar(8)", true)),
                List.of("tenant_id", "id"),
                List.of(List.of("tenant_id", "id")), false);
        FlinkSqlTargetTable target = new FlinkSqlTargetTable("demo", "order_wide_ck", "UNIQUE",
                List.of("tenant_id", "order_id"), List.of(
                new FlinkSqlColumnSpec("tenant_id", "int", false),
                new FlinkSqlColumnSpec("order_id", "bigint", false),
                new FlinkSqlColumnSpec("total_amount", "decimal(14,2)", false),
                new FlinkSqlColumnSpec("customer_name", "varchar(64)", false),
                new FlinkSqlColumnSpec("status_label", "varchar(16)", true)), false);
        String sql = """
                SELECT o.tenant_id AS tenant_id, o.id AS order_id,
                       CAST(o.amount * 2 AS DECIMAL(14,2)) AS total_amount,
                       CAST(CASE WHEN c.tier = 'gold' THEN c.name ELSE 'standard' END AS VARCHAR(64))
                           AS customer_name,
                       CAST(CASE WHEN o.status = 'PAID' THEN 'PAID' ELSE 'OTHER' END AS VARCHAR(16))
                           AS status_label
                FROM orders_ck o
                INNER JOIN customers_ck c
                  ON o.tenant_id = c.tenant_id AND o.customer_id = c.id
                WHERE o.status <> 'VOID'
                """;
        FlinkSqlValidationResult result = new FlinkSqlDraftCompiler(passed(null))
                .validate(input(sql, left, right, target));

        assertThat(result.status())
                .as("problems=%s", result.problems())
                .isEqualTo(FlinkSqlStatus.PASSED);
        assertThat(result.query().joinConditions()).hasSize(2);
        assertThat(result.query().projections()).extracting(FlinkSqlQuery.Projection::targetColumn)
                .containsExactly("tenant_id", "order_id", "total_amount", "customer_name",
                        "status_label");
        assertThat(result.previewSql())
                .contains("PRIMARY KEY (`tenant_id`, `order_id`) NOT ENFORCED")
                .contains("PRIMARY KEY (`tenant_id`, `id`) NOT ENFORCED")
                .contains("`o`.`tenant_id` = `c`.`tenant_id`")
                .contains("`o`.`customer_id` = `c`.`id`")
                .contains("WHERE");
    }

    @Test
    @DisplayName("复合目标键必须恰好覆盖左表主键集合，不能用非主键列凑数")
    void compositeTargetKeyMustMatchWholeLeftPrimaryKey() {
        FlinkSqlSourceTable compositeLeft = new FlinkSqlSourceTable("demo", "orders_ck", List.of(
                new FlinkSqlColumnSpec("tenant_id", "int", false),
                new FlinkSqlColumnSpec("id", "bigint", false),
                new FlinkSqlColumnSpec("customer_id", "int", false)),
                List.of("tenant_id", "id"),
                List.of(List.of("tenant_id", "id")), false);
        FlinkSqlSourceTable right = new FlinkSqlSourceTable("demo", "customers_ck", List.of(
                new FlinkSqlColumnSpec("tenant_id", "int", false),
                new FlinkSqlColumnSpec("id", "int", false),
                new FlinkSqlColumnSpec("name", "varchar(64)", false)),
                List.of("tenant_id", "id"),
                List.of(List.of("tenant_id", "id")), false);
        FlinkSqlTargetTable wrongTarget = new FlinkSqlTargetTable("demo", "wrong_key", "UNIQUE",
                List.of("tenant_id", "customer_id"), List.of(
                new FlinkSqlColumnSpec("tenant_id", "int", false),
                new FlinkSqlColumnSpec("customer_id", "int", false),
                new FlinkSqlColumnSpec("customer_name", "varchar(64)", false)), false);
        String sql = """
                SELECT o.tenant_id AS tenant_id, o.customer_id AS customer_id,
                       c.name AS customer_name
                FROM orders_ck o
                INNER JOIN customers_ck c
                  ON o.tenant_id = c.tenant_id AND o.customer_id = c.id
                """;
        FlinkSqlValidationResult result = new FlinkSqlDraftCompiler(passed(null))
                .validate(input(sql, compositeLeft, right, wrongTarget));
        assertThat(result.status()).isEqualTo(FlinkSqlStatus.FAILED);
        assertThat(result.problems()).extracting(FlinkSqlProblem::code)
                .contains(FlinkSqlProblemCodes.TARGET_KEY_NOT_FROM_LEFT_PK);
    }

    @Test
    @DisplayName("裸 JOIN 等价 INNER JOIN；反引号、大小写与空白不影响结果")
    void bareJoinAndBackticksAreEquivalent() {
        String sql = """
                select `o`.`id` as `order_id`, `o`.`customer_id`, `o`.`amount`,
                       `o`.`status`, `c`.`name` as `customer_name`
                from `orders` `o`
                join `customers` `c` on `o`.`customer_id` = `c`.`id`
                """;
        FlinkSqlValidationResult result = new FlinkSqlDraftCompiler(passed(null))
                .validate(input(sql, left(), right(), target()));
        assertThat(result.status()).isEqualTo(FlinkSqlStatus.PASSED);
        assertThat(result.query().projections()).extracting(FlinkSqlQuery.Projection::targetColumn)
                .containsExactly("order_id", "customer_id", "amount", "customer_name", "status");
    }

    @Test
    @DisplayName("空白占位与预览确定性：同输入渲染完全一致")
    void previewIsDeterministic() {
        FlinkSqlDraftCompiler compiler = new FlinkSqlDraftCompiler(passed(null));
        String first = compiler.validate(input()).previewSql();
        String second = compiler.validate(input()).previewSql();
        assertThat(first).isEqualTo(second);
    }

    @Test
    @DisplayName("表达式与 WHERE 已支持：投影/WHERE 归一、脱敏预览并执行 L4")
    void expressionsAndWhereSupported() {
        AtomicReference<List<String>> offline = new AtomicReference<>();
        FlinkSqlDraftCompiler compiler = new FlinkSqlDraftCompiler(passed(offline));
        String expressionSql = """
                SELECT CAST(o.amount * 2 AS DECIMAL(12,2)) AS amount,
                       o.id AS order_id,
                       CAST(CASE WHEN c.tier = 'gold' THEN c.name ELSE 'standard' END AS VARCHAR(64))
                           AS customer_name,
                       o.customer_id,
                       CAST(CASE WHEN o.status = 'PAID' THEN 'PAID' ELSE 'OTHER' END AS VARCHAR(16))
                           AS status
                FROM orders o INNER JOIN customers c ON o.customer_id = c.id
                WHERE o.status <> 'VOID' AND (o.amount >= 0 OR o.status = 'PAID')
                """;

        FlinkSqlValidationResult result = compiler.validate(input(expressionSql, left(), right(), target()));

        assertThat(result.status()).isEqualTo(FlinkSqlStatus.PASSED);
        assertThat(result.problems()).isEmpty();
        assertThat(result.query().projections()).extracting(FlinkSqlQuery.Projection::targetColumn)
                .containsExactly("order_id", "customer_id", "amount", "customer_name", "status");
        assertThat(result.query().projections().get(2).expression()).isNotNull();
        assertThat(result.query().where()).isNotNull();
        assertThat(result.previewSql())
                .contains("CAST((`o`.`amount` * 2) AS DECIMAL(12,2))")
                .contains("CASE WHEN")
                .contains("WHERE")
                .contains("`o`.`status`", "VOID", "PAID");
        assertThat(offline.get()).isNotNull();
        assertThat(String.join("\n", offline.get())).contains("WHERE");
    }

    @Test
    @DisplayName("语法/边界：注释、多语句、超长、星号、未限定列、非 INNER JOIN")
    void lexicalAndClauseRejections() {
        FlinkSqlDraftCompiler compiler = new FlinkSqlDraftCompiler(passed(null));
        assertCode(compiler, "SELECT o.id FROM orders o -- x\n INNER JOIN customers c ON o.customer_id=c.id",
                FlinkSqlProblemCodes.SQL_COMMENT);
        assertCode(compiler, "SELECT o.id FROM orders o; SELECT 1;", FlinkSqlProblemCodes.MULTI_STATEMENT);
        assertCode(compiler, "SELECT * FROM orders o INNER JOIN customers c ON o.customer_id=c.id",
                FlinkSqlProblemCodes.STAR_NOT_ALLOWED);
        assertCode(compiler, "SELECT o.* FROM orders o INNER JOIN customers c ON o.customer_id=c.id",
                FlinkSqlProblemCodes.STAR_NOT_ALLOWED);
        assertCode(compiler, "SELECT id FROM orders o INNER JOIN customers c ON o.customer_id=c.id",
                FlinkSqlProblemCodes.BARE_COLUMN);
        assertCode(compiler, "SELECT o.id FROM orders o LEFT JOIN customers c ON o.customer_id=c.id",
                FlinkSqlProblemCodes.JOIN_TYPE_UNSUPPORTED);
        assertCode(compiler, "SELECT o.id FROM orders o INNER JOIN customers c ON o.customer_id=c.id "
                        + "INNER JOIN customers d ON c.id=d.id",
                FlinkSqlProblemCodes.JOIN_TYPE_UNSUPPORTED);
        String tooLong = "SELECT o.id FROM orders o INNER JOIN customers c ON o.customer_id=c.id AND "
                + "o.id=c.id AND ".repeat(2000);
        assertCode(compiler, tooLong, FlinkSqlProblemCodes.SQL_TOO_LONG);
    }

    @Test
    @DisplayName("别名限定与表顺序：未知别名、同别名、反序、错表")
    void aliasAndTableReferenceRejections() {
        FlinkSqlDraftCompiler compiler = new FlinkSqlDraftCompiler(passed(null));
        FlinkSqlValidationResult unknownAlias = compiler.validate(input("""
                SELECT x.id AS order_id, o.customer_id, o.amount, o.status, c.name AS customer_name
                FROM orders o INNER JOIN customers c ON o.customer_id=c.id
                """, left(), right(), target()));
        assertThat(unknownAlias.problems()).extracting(FlinkSqlProblem::code)
                .contains(FlinkSqlProblemCodes.UNKNOWN_ALIAS);

        FlinkSqlValidationResult swapped = compiler.validate(input("""
                SELECT c.id AS order_id, o.customer_id, o.amount, o.status, c.name AS customer_name
                FROM customers c INNER JOIN orders o ON c.id=o.customer_id
                """, left(), right(), target()));
        assertThat(swapped.problems()).extracting(FlinkSqlProblem::code)
                .contains(FlinkSqlProblemCodes.TABLE_MISMATCH);

        FlinkSqlValidationResult wrongRight = compiler.validate(input(VALID_SQL.replace(
                "customers c", "customers c INNER JOIN customers d ON c.id=d.id"), left(), right(), target()));
        assertThat(wrongRight.problems()).extracting(FlinkSqlProblem::code)
                .contains(FlinkSqlProblemCodes.JOIN_TYPE_UNSUPPORTED);
    }

    @Test
    @DisplayName("JOIN 安全：右表 ON 列不含唯一键、同表比较、非等值")
    void joinSafetyRejections() {
        FlinkSqlDraftCompiler compiler = new FlinkSqlDraftCompiler(passed(null));
        FlinkSqlValidationResult notUnique = compiler.validate(input(
                VALID_SQL.replace("c.id\n", "c.tier\n"), left(), right(), target()));
        assertThat(notUnique.problems()).extracting(FlinkSqlProblem::code)
                .contains(FlinkSqlProblemCodes.RIGHT_KEY_NOT_UNIQUE);

        FlinkSqlValidationResult sameTable = compiler.validate(input(
                VALID_SQL.replace("o.customer_id = c.id", "o.customer_id = o.id"), left(), right(), target()));
        assertThat(sameTable.problems()).extracting(FlinkSqlProblem::code)
                .contains(FlinkSqlProblemCodes.JOIN_CONDITION_UNSUPPORTED);

        FlinkSqlValidationResult nonEquality = compiler.validate(input(
                VALID_SQL.replace("o.customer_id = c.id", "o.customer_id > c.id"), left(), right(), target()));
        assertThat(nonEquality.problems()).extracting(FlinkSqlProblem::code)
                .contains(FlinkSqlProblemCodes.JOIN_CONDITION_UNSUPPORTED);
    }

    @Test
    @DisplayName("输出覆盖与目标键：缺列、多列、目标键来自右表、目标非 UNIQUE")
    void coverageAndTargetKeyRejections() {
        FlinkSqlDraftCompiler compiler = new FlinkSqlDraftCompiler(passed(null));

        FlinkSqlValidationResult missing = compiler.validate(input("""
                SELECT o.id AS order_id, o.customer_id, o.amount, o.status
                FROM orders o INNER JOIN customers c ON o.customer_id=c.id
                """, left(), right(), target()));
        assertThat(missing.problems()).extracting(FlinkSqlProblem::code)
                .contains(FlinkSqlProblemCodes.TARGET_COLUMN_MISSING);

        FlinkSqlValidationResult extra = compiler.validate(input("""
                SELECT o.id AS order_id, o.customer_id, o.amount, o.status,
                       c.name AS customer_name, c.tier AS extra_col
                FROM orders o INNER JOIN customers c ON o.customer_id=c.id
                """, left(), right(), target()));
        assertThat(extra.problems()).extracting(FlinkSqlProblem::code)
                .contains(FlinkSqlProblemCodes.OUTPUT_NOT_IN_TARGET);

        FlinkSqlValidationResult keyFromRight = compiler.validate(input("""
                SELECT c.id AS order_id, o.customer_id, o.amount, o.status, c.name AS customer_name
                FROM orders o INNER JOIN customers c ON o.customer_id=c.id
                """, left(), right(), target()));
        assertThat(keyFromRight.problems()).extracting(FlinkSqlProblem::code)
                .contains(FlinkSqlProblemCodes.TARGET_KEY_NOT_FROM_LEFT_PK);

        FlinkSqlTargetTable nonUnique = new FlinkSqlTargetTable("demo", "order_wide", "DUPLICATE",
                List.of(), target().columns(), false);
        FlinkSqlValidationResult targetNotUnique = compiler.validate(input(VALID_SQL, left(), right(), nonUnique));
        assertThat(targetNotUnique.problems()).extracting(FlinkSqlProblem::code)
                .contains(FlinkSqlProblemCodes.TARGET_NOT_UNIQUE_KEY);
    }

    @Test
    @DisplayName("类型：不安全缩小拒绝；BIGINT 未进能力清单；未声明类型拒绝")
    void typeRejections() {
        FlinkSqlDraftCompiler compiler = new FlinkSqlDraftCompiler(passed(null));
        FlinkSqlSourceTable narrower = new FlinkSqlSourceTable("demo", "orders", List.of(
                new FlinkSqlColumnSpec("id", "int", false),
                new FlinkSqlColumnSpec("customer_id", "int", false),
                new FlinkSqlColumnSpec("amount", "decimal(20,2)", false),
                new FlinkSqlColumnSpec("status", "varchar(16)", true)),
                List.of("id"), List.of(List.of("id")), false);
        FlinkSqlValidationResult mismatch = compiler.validate(input(VALID_SQL, narrower, right(), target()));
        assertThat(mismatch.problems()).extracting(FlinkSqlProblem::code)
                .contains(FlinkSqlProblemCodes.TYPE_INCOMPATIBLE);

        FlinkSqlSourceTable withBigint = new FlinkSqlSourceTable("demo", "orders", List.of(
                new FlinkSqlColumnSpec("id", "int", false),
                new FlinkSqlColumnSpec("customer_id", "int", false),
                new FlinkSqlColumnSpec("amount", "decimal(10,2)", false),
                new FlinkSqlColumnSpec("status", "varchar(16)", true),
                new FlinkSqlColumnSpec("big_id", "bigint", false)),
                List.of("id"), List.of(List.of("id")), false);
        FlinkSqlValidationResult bigint = compiler.validate(input(VALID_SQL, withBigint, right(), target()));
        assertThat(bigint.status()).isEqualTo(FlinkSqlStatus.PASSED);

        FlinkSqlSourceTable withDateTime = new FlinkSqlSourceTable("demo", "orders", List.of(
                new FlinkSqlColumnSpec("id", "int", false),
                new FlinkSqlColumnSpec("customer_id", "int", false),
                new FlinkSqlColumnSpec("amount", "decimal(10,2)", false),
                new FlinkSqlColumnSpec("status", "varchar(16)", true),
                new FlinkSqlColumnSpec("created_at", "datetime", false)),
                List.of("id"), List.of(List.of("id")), false);
        FlinkSqlValidationResult dateTime = compiler.validate(input(VALID_SQL, withDateTime, right(), target()));
        assertThat(dateTime.problems()).extracting(FlinkSqlProblem::code)
                .contains(FlinkSqlProblemCodes.SOURCE_TYPE_UNSUPPORTED);
    }

    @Test
    @DisplayName("四态：元数据被截断=UNVERIFIED；L4 不可用=L4_UNAVAILABLE；L4 编译失败=FAILED")
    void fourStatesAndL4Problems() {
        FlinkSqlDraftCompiler compiler = new FlinkSqlDraftCompiler(passed(null));
        FlinkSqlSourceTable truncated = new FlinkSqlSourceTable("demo", "orders", left().columns(),
                left().primaryKey(), left().uniqueKeys(), true);
        FlinkSqlValidationResult unverified = compiler.validate(input(VALID_SQL, truncated, right(), target()));
        assertThat(unverified.status()).isEqualTo(FlinkSqlStatus.UNVERIFIED);
        assertThat(unverified.problems()).extracting(FlinkSqlProblem::code)
                .contains(FlinkSqlProblemCodes.METADATA_UNAVAILABLE);
        assertThat(unverified.previewSql()).isNull();

        FlinkSqlValidationResult l4Unavailable = new FlinkSqlDraftCompiler(
                FlinkSqlOfflineCompiler.unavailable("测试环境缺少 Flink")).validate(input());
        assertThat(l4Unavailable.status()).isEqualTo(FlinkSqlStatus.L4_UNAVAILABLE);
        assertThat(l4Unavailable.problems()).extracting(FlinkSqlProblem::code)
                .contains(FlinkSqlProblemCodes.L4_UNAVAILABLE);
        assertThat(l4Unavailable.query()).isNotNull();
        assertThat(l4Unavailable.previewSql()).contains("'sink.enable-delete' = 'true'");

        AtomicReference<List<String>> offline = new AtomicReference<>();
        FlinkSqlValidationResult l4Failed = new FlinkSqlDraftCompiler(statements -> {
            offline.set(List.copyOf(statements));
            return FlinkSqlCompileResult.rejected("模拟离线编译失败");
        }).validate(input());
        assertThat(l4Failed.status()).isEqualTo(FlinkSqlStatus.FAILED);
        assertThat(l4Failed.problems()).extracting(FlinkSqlProblem::code)
                .contains(FlinkSqlProblemCodes.L4_COMPILE_FAILED);
        assertThat(offline.get().get(2))
                .contains("'sink.enable-delete' = 'true'")
                .contains("'table.identifier' = ''");
    }

    private static void assertCode(FlinkSqlDraftCompiler compiler, String sql, String expectedCode) {
        FlinkSqlValidationResult result = compiler.validate(
                input(sql, FlinkSqlDraftCompilerTest.left(), right(), target()));
        assertThat(result.status()).isEqualTo(FlinkSqlStatus.FAILED);
        assertThat(result.problems()).extracting(FlinkSqlProblem::code).contains(expectedCode);
    }
}
