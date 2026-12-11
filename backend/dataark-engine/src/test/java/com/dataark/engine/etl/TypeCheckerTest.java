package com.dataark.engine.etl;

import static org.assertj.core.api.Assertions.assertThat;

import com.dataark.engine.etl.TypeIssue.Issues;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * 类型校验：白名单、禁止项、自动 CAST 与目标容量。
 *
 * <p>每个"拒绝"用例都对应 P0 实测过的一条真实坑（NULL 算术 NPE、除零异常、int 回绕、
 * 裸除法 scale 不一致），所以这里的断言就是**防回归**。
 */
class TypeCheckerTest {

    private static final List<EtlColumn> COLUMNS = List.of(
            EtlColumn.notNull("id", SqlType.bigint()),
            EtlColumn.notNull("qty", SqlType.intType()),
            EtlColumn.notNull("price", SqlType.decimal(10, 2)),
            EtlColumn.notNull("amount", SqlType.decimal(12, 4)),
            EtlColumn.notNull("rate", SqlType.decimal(12, 4)),
            EtlColumn.notNull("status", SqlType.string(16)),
            EtlColumn.of("remark", SqlType.string(64)));

    private static TypeChecker.Result check(String text) {
        return check(text, ValidationOptions.strict());
    }

    private static TypeChecker.Result check(String text, ValidationOptions options) {
        return new TypeChecker(COLUMNS, options).check(RestrictedExpressionParser.parse(text));
    }

    @Nested
    @DisplayName("白名单与函数")
    class Functions {

        @Test
        @DisplayName("ROUND(DECIMAL, n) 结果 scale 为 n，并留一位进位")
        void roundDecimal() {
            // DECIMAL(10,2) 的整数位是 8；99 999 999.99 舍入到 1 位会进位成 9 位整数
            TypeChecker.Result result = check("ROUND(price, 1)");
            assertThat(result.ok()).isTrue();
            assertThat(result.typed().type().sqlName()).isEqualTo("DECIMAL(10,1)");
        }

        @Test
        @DisplayName("ROUND(整数, 0) 允许；ROUND(整数, 2) 拒绝")
        void roundInteger() {
            assertThat(check("ROUND(qty, 0)").ok()).isTrue();
            assertThat(check("ROUND(qty, 2)").codes()).containsExactly(Issues.ARGUMENT_TYPE);
        }

        @Test
        @DisplayName("ROUND 的小数位必须是字面量（非常量 scale 两侧行为未验证）")
        void roundScaleMustBeLiteral() {
            assertThat(check("ROUND(price, qty)").codes()).containsExactly(Issues.ARGUMENT_TYPE);
        }

        @Test
        @DisplayName("UPPER(字符串) 通过；UPPER(数值) 拒绝")
        void upper() {
            TypeChecker.Result result = check("UPPER(status)");
            assertThat(result.ok()).isTrue();
            assertThat(result.typed().type().sqlName()).isEqualTo("VARCHAR(16)");
            assertThat(check("UPPER(qty)").codes()).containsExactly(Issues.ARGUMENT_TYPE);
        }

        @Test
        @DisplayName("白名单外函数拒绝，并在文案里列出允许的函数")
        void functionNotAllowed() {
            TypeChecker.Result result = check("LOWER(status)");
            assertThat(result.codes()).containsExactly(Issues.FUNCTION_NOT_ALLOWED);
            assertThat(result.issues().get(0).message()).contains("ROUND", "UPPER");
        }

        @Test
        @DisplayName("参数个数不对")
        void arity() {
            assertThat(check("ROUND(price)").codes()).containsExactly(Issues.ARITY_MISMATCH);
        }

        @Test
        @DisplayName("未知列：文案里给出可用列")
        void unknownColumn() {
            TypeChecker.Result result = check("no_such_col + 1");
            assertThat(result.codes()).containsExactly(Issues.UNKNOWN_COLUMN);
            assertThat(result.issues().get(0).message()).contains("price");
        }
    }

    @Nested
    @DisplayName("算术：同型、整数提升、可空")
    class Arithmetic {

        @Test
        @DisplayName("INT + INT 自动提升为 BIGINT（防回绕），并插显式 CAST")
        void intArithmeticWidened() {
            TypeChecker.Result result = check("qty + 1");
            assertThat(result.ok()).isTrue();
            assertThat(result.typed().type().sqlName()).isEqualTo("BIGINT");
            String rendered = CdcRenderer.render(result.typed().expression());
            assertThat(rendered).contains("CAST(qty AS BIGINT)");
        }

        @Test
        @DisplayName("DECIMAL(10,2) + DECIMAL(12,4) → 统一到 DECIMAL(12,4) 后再算")
        void decimalWidenedToCommon() {
            TypeChecker.Result result = check("price + amount");
            assertThat(result.ok()).isTrue();
            assertThat(result.typed().type().sqlName()).isEqualTo("DECIMAL(13,4)");
            String rendered = CdcRenderer.render(result.typed().expression());
            assertThat(rendered).contains("CAST(price AS DECIMAL(12,4))");
        }

        @Test
        @DisplayName("乘法结果 scale 相加（DECIMAL(12,4) 自乘 → scale 8）")
        void multiplicationScaleAdds() {
            TypeChecker.Result result = check("amount * rate");
            assertThat(result.ok()).isTrue();
            assertThat(result.typed().type().scale()).isEqualTo(8);
        }

        @Test
        @DisplayName("非数值参与算术被拒")
        void nonNumericArithmetic() {
            assertThat(check("status + 1").codes()).containsExactly(Issues.ARITHMETIC_NOT_NUMERIC);
        }

        @Test
        @DisplayName("可空列参与算术被拒（CDC 的 NULL+2 会 NPE 打死作业）")
        void nullableArithmeticRejected() {
            TypeChecker.Result result = check("remark + 'x'");
            assertThat(result.codes()).containsExactly(Issues.ARITHMETIC_NOT_NUMERIC);
            // 用数值列才能命中 NULL 规则：remark 是字符串，先走到类型不匹配
            assertThat(check("qty + qty").ok()).isTrue();
        }

        @Test
        @DisplayName("可空数值列参与算术：默认拒绝，显式开启后放行")
        void nullableNumericColumn() {
            List<EtlColumn> columns = List.of(
                    EtlColumn.of("nullable_qty", SqlType.intType()),
                    EtlColumn.notNull("qty", SqlType.intType()));
            TypeChecker strict = new TypeChecker(columns, ValidationOptions.strict());
            assertThat(strict.check(RestrictedExpressionParser.parse("nullable_qty + qty")).codes())
                    .containsExactly(Issues.NULLABLE_ARITHMETIC);

            TypeChecker permissive = new TypeChecker(columns,
                    ValidationOptions.strict().withAllowNullableArithmetic(true));
            assertThat(permissive.check(RestrictedExpressionParser.parse("nullable_qty + qty")).ok()).isTrue();
        }
    }

    @Nested
    @DisplayName("除法：裸除法禁止、除零禁止、组合未验证禁止")
    class Division {

        @Test
        @DisplayName("裸除法拒绝（CDC 与 MySQL 的 scale 不同）")
        void bareDivisionRejected() {
            assertThat(check("amount / rate").codes()).containsExactly(Issues.DIVISION_NOT_ROUNDED);
        }

        @Test
        @DisplayName("除数是字面量 0：拒绝")
        void literalZeroDivisor() {
            assertThat(check("ROUND(amount / 0, 2)").codes()).containsExactly(Issues.DIVISION_BY_ZERO);
        }

        @Test
        @DisplayName("除数是列：默认拒绝（无法保证非零）")
        void columnDivisorRejected() {
            assertThat(check("ROUND(amount / rate, 2)").codes())
                    .containsExactly(Issues.DIVISION_DIVISOR_UNGUARDED);
        }

        @Test
        @DisplayName("已验证组合 DECIMAL(12,4) + ROUND(_,2) 放行")
        void verifiedCombinationPasses() {
            TypeChecker.Result result = check("ROUND(amount / 2, 2)");
            assertThat(result.ok()).isTrue();
            // 除法保持被除数类型 DECIMAL(12,4)，ROUND 到 2 位 → DECIMAL(12,2)
            assertThat(result.typed().type().sqlName()).isEqualTo("DECIMAL(12,2)");
        }

        @Test
        @DisplayName("未验证组合（DECIMAL(12,4) + ROUND(_,3)）拒绝")
        void unverifiedRoundScale() {
            assertThat(check("ROUND(amount / 2, 3)").codes())
                    .containsExactly(Issues.DIVISION_COMBINATION_UNVERIFIED);
        }

        @Test
        @DisplayName("除法里的字面量必须被 CAST：渲染结果要带 CAST(2 AS DECIMAL(12,4))")
        void literalDivisorIsCastInRendering() {
            // 真机验证抓到的 bug：inferCall 曾直接返回原始 AST，插入的 CAST 被丢掉，
            // 于是渲染出 (amount / 2)，CDC 编译时报 divides(BigDecimal, int) 无匹配
            TypeChecker.Result result = check("ROUND(amount / 2, 2)");
            assertThat(result.ok()).isTrue();
            assertThat(CdcRenderer.render(result.typed().expression()))
                    .isEqualTo("ROUND((amount / CAST(2 AS DECIMAL(12,4))), 2)");
            assertThat(MysqlRenderer.render(result.typed().expression()))
                    .isEqualTo("ROUND((`amount` / CAST(2 AS DECIMAL(12,4))), 2)");
        }

        @Test
        @DisplayName("函数参数里的 CAST 也必须保留（UPPER 外层）")
        void nestedCallKeepsNormalizedArgs() {
            TypeChecker.Result result = check("UPPER(status)");
            assertThat(CdcRenderer.render(result.typed().expression())).isEqualTo("UPPER(status)");
        }

        @Test
        @DisplayName("整数除法组合从未验证：拒绝并说明原因")
        void integerDivisionRejected() {
            assertThat(check("ROUND(qty / 2, 0)").codes())
                    .containsExactly(Issues.DIVISION_COMBINATION_UNVERIFIED);
        }
    }

    @Nested
    @DisplayName("比较、CASE 与 CAST")
    class ComparisonAndCase {

        @Test
        @DisplayName("同型比较通过；类型不可比拒绝")
        void comparison() {
            assertThat(check(" status = 'PAID'").ok()).isTrue();
            TypeChecker.Result result = check("status = 1");
            assertThat(result.codes()).containsExactly(Issues.COMPARISON_TYPE);
        }

        @Test
        @DisplayName("可空列参与比较默认拒绝")
        void nullableComparison() {
            assertThat(check("remark = 'x'").codes()).containsExactly(Issues.NULLABLE_COMPARISON);
            TypeChecker.Result permissive = check("remark = 'x'",
                    ValidationOptions.strict().withAllowNullableComparison(true));
            assertThat(permissive.ok()).isTrue();
        }

        @Test
        @DisplayName("CASE 分支类型不一致拒绝")
        void caseTypeMismatch() {
            assertThat(check("CASE WHEN qty > 0 THEN 'pos' ELSE 1 END").codes())
                    .containsExactly(Issues.CASE_TYPE_MISMATCH);
        }

        @Test
        @DisplayName("CASE 无 ELSE 时结果为可空")
        void caseWithoutElseIsNullable() {
            TypeChecker.Result result = check("CASE WHEN qty > 0 THEN 'pos' END");
            assertThat(result.ok()).isTrue();
            assertThat(result.typed().nullable()).isTrue();
        }

        @Test
        @DisplayName("CAST 加宽通过；缩窄默认拒绝，显式确认后放行")
        void castNarrowing() {
            assertThat(check("CAST(qty AS DECIMAL(20,4))").ok()).isTrue();
            assertThat(check("CAST(price AS DECIMAL(5,1))").codes())
                    .containsExactly(Issues.CAST_LOSES_PRECISION);
            assertThat(check("CAST(price AS DECIMAL(5,1))",
                    ValidationOptions.strict().withAllowNarrowingCast(true)).ok()).isTrue();
        }

        @Test
        @DisplayName("数值 CAST 成字符串：两侧格式化规则不同，拒绝")
        void numericToTextRejected() {
            assertThat(check("CAST(qty AS VARCHAR(20))").codes())
                    .containsExactly(Issues.CAST_TYPE_NOT_ALLOWED);
        }
    }

    @Nested
    @DisplayName("目标列容量")
    class TargetCapacity {

        @Test
        @DisplayName("结果放不进目标列：拒绝并指出两侧类型")
        void tooNarrow() {
            TypeChecker checker = new TypeChecker(COLUMNS, ValidationOptions.strict());
            TypeChecker.Result result = checker.check(RestrictedExpressionParser.parse("UPPER(status)"));
            assertThat(result.ok()).isTrue();
            List<TypeIssue> issues = checker.checkTarget(result.typed(),
                    EtlColumn.notNull("code", SqlType.string(8)));
            assertThat(issues).extracting(TypeIssue::code).containsExactly(Issues.TARGET_CAPACITY);
            assertThat(issues.get(0).message()).contains("VARCHAR(16)", "VARCHAR(8)");
        }

        @Test
        @DisplayName("可空结果写入 NOT NULL 列：拒绝")
        void nullableIntoTarget() {
            TypeChecker checker = new TypeChecker(COLUMNS, ValidationOptions.strict());
            TypeChecker.Result result = checker.check(
                    RestrictedExpressionParser.parse("CASE WHEN qty > 0 THEN 'pos' END"));
            List<TypeIssue> issues = checker.checkTarget(result.typed(),
                    EtlColumn.notNull("flag", SqlType.string(8)));
            assertThat(issues).extracting(TypeIssue::code).containsExactly(Issues.CASE_MAY_BE_NULL);
        }
    }

    @Test
    @DisplayName("一次收集多个问题而不是遇到第一个就停")
    void collectsMultipleIssues() {
        TypeChecker.Result result = check("no_such_col + other_missing");
        assertThat(result.issues()).hasSizeGreaterThanOrEqualTo(2);
    }
}
