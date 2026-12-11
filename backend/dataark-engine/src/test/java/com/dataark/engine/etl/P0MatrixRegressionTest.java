package com.dataark.engine.etl;

import static org.assertj.core.api.Assertions.assertThat;

import com.dataark.engine.etl.TypeIssue.Issues;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * P0 数值语义矩阵（70 格）的回归：**每个原始表达式要么被规范化成一致的写法，要么被平台明确拒绝**。
 *
 * <p>矩阵来源：ETL-PLAN §6.13.1——同批边界数据同时喂给 CDC 与 MySQL，70 格里 8 格不一致。
 * 这里把那 10 个表达式形态固化为用例（10 × 7 行数据 = 70 格），
 * 断言平台对它们给出**确定的**处理结论，而不是"原样透传给引擎"。
 *
 * <p>不一致的 8 格归因与处理：
 * <ul>
 *   <li>{@code i1 / i2}、{@code d1 / d2}（7 格）：裸除法 scale 与 MySQL 不同 → <b>拒绝</b>（E120）；</li>
 *   <li>{@code i1 * i2} 溢出（1 格）：int 回绕 → <b>提升到 BIGINT</b> 后计算，
 *       一致性由真实引擎验证（tests/etl-numeric-semantics）保证。</li>
 * </ul>
 */
class P0MatrixRegressionTest {

    /** P0 矩阵用的源表结构（DECIMAL(12,4) 与 INT，与当时一致）。 */
    private static final List<EtlColumn> COLUMNS = List.of(
            EtlColumn.notNull("id", SqlType.bigint()),
            EtlColumn.notNull("i1", SqlType.intType()),
            EtlColumn.notNull("i2", SqlType.intType()),
            EtlColumn.notNull("d1", SqlType.decimal(12, 4)),
            EtlColumn.notNull("d2", SqlType.decimal(12, 4)));

    /** 矩阵里的 10 个表达式形态 → 期望结论。 */
    private static Map<String, String> matrix() {
        Map<String, String> cases = new LinkedHashMap<>();
        cases.put("i1 + i2", "OK");
        cases.put("i1 * i2", "OK");
        cases.put("CAST(i1 AS DECIMAL(30,10)) / CAST(i2 AS DECIMAL(30,10))", Issues.DIVISION_NOT_ROUNDED);
        cases.put("d1 + d2", "OK");
        cases.put("d1 * d2", "OK");
        cases.put("d1 / d2", Issues.DIVISION_NOT_ROUNDED);
        cases.put("ROUND(d1, 0)", "OK");
        // 除数是列 → 默认拒绝（可能为 0，CDC 除零会抛异常）；显式确认后走"已验证组合"
        cases.put("ROUND(d1 / d2, 2)", Issues.DIVISION_DIVISOR_UNGUARDED);
        cases.put("CAST(i1 AS DECIMAL(20,4))", "OK");
        cases.put("CASE WHEN i1 > 0 THEN 'pos' WHEN i1 = 0 THEN 'zero' ELSE 'neg' END", "OK");
        return cases;
    }

    @Test
    @DisplayName("10 个形态全部有确定结论：要么放行，要么按预期问题码拒绝")
    void everyMatrixExpressionHasDecision() {
        TypeChecker checker = new TypeChecker(COLUMNS, ValidationOptions.strict());
        for (Map.Entry<String, String> entry : matrix().entrySet()) {
            TypeChecker.Result result = checker.check(RestrictedExpressionParser.parse(entry.getKey()));
            if ("OK".equals(entry.getValue())) {
                assertThat(result.ok())
                        .as("应放行：%s（实际 %s）", entry.getKey(), result.codes())
                        .isTrue();
            } else {
                assertThat(result.codes())
                        .as("应拒绝：%s", entry.getKey())
                        .contains(entry.getValue());
            }
        }
    }

    @Test
    @DisplayName("整数乘法被提升到 BIGINT（对应矩阵里唯一那格整数溢出）")
    void integerMultiplicationWidened() {
        TypeChecker checker = new TypeChecker(COLUMNS, ValidationOptions.strict());
        TypeChecker.Result result = checker.check(RestrictedExpressionParser.parse("i1 * i2"));
        assertThat(result.ok()).isTrue();
        assertThat(result.typed().type().sqlName()).isEqualTo("BIGINT");
        assertThat(CdcRenderer.render(result.typed().expression()))
                .isEqualTo("(CAST(i1 AS BIGINT) * CAST(i2 AS BIGINT))");
    }

    @Test
    @DisplayName("列除除：默认拒绝，显式确认风险后按已验证组合放行")
    void columnDivisorRequiresConfirmation() {
        TypeChecker strict = new TypeChecker(COLUMNS, ValidationOptions.strict());
        assertThat(strict.check(RestrictedExpressionParser.parse("ROUND(d1 / d2, 2)")).codes())
                .containsExactly(Issues.DIVISION_DIVISOR_UNGUARDED);

        TypeChecker confirmed = new TypeChecker(COLUMNS,
                ValidationOptions.strict().withAllowNonLiteralDivisor(true));
        assertThat(confirmed.check(RestrictedExpressionParser.parse("ROUND(d1 / d2, 2)")).ok())
                .as("DECIMAL(12,4) + ROUND(_,2) 是 P0 实测一致的组合")
                .isTrue();
    }

    @Test
    @DisplayName("已验证的除法写法渲染成 ROUND(a / b, n)，两侧文本仅差标识符引用")
    void verifiedDivisionRendering() {
        TypeChecker checker = new TypeChecker(COLUMNS,
                ValidationOptions.strict().withAllowNonLiteralDivisor(true));
        TypeChecker.Result result = checker.check(RestrictedExpressionParser.parse("ROUND(d1 / d2, 2)"));
        assertThat(result.ok()).isTrue();
        assertThat(CdcRenderer.render(result.typed().expression()))
                .isEqualTo("ROUND((d1 / d2), 2)");
        assertThat(MysqlRenderer.render(result.typed().expression()))
                .isEqualTo("ROUND((`d1` / `d2`), 2)");
    }

    @Test
    @DisplayName("CASE 分档与 MySQL 语义一致（比较+分支）")
    void caseExpression() {
        TypeChecker checker = new TypeChecker(COLUMNS, ValidationOptions.strict());
        TypeChecker.Result result = checker.check(RestrictedExpressionParser.parse(
                "CASE WHEN i1 > 0 THEN 'pos' WHEN i1 = 0 THEN 'zero' ELSE 'neg' END"));
        assertThat(result.ok()).isTrue();
        assertThat(result.typed().type().sqlName()).isEqualTo("VARCHAR(4)");
    }
}
