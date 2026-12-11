package com.dataark.engine.etl;

import static org.assertj.core.api.Assertions.assertThat;

import com.dataark.engine.etl.TypeIssue.Issues;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 编译门面：解析 → 校验 → 双渲染 → L4，并且 **L4 不可用不能算通过**。
 *
 * <p>最后这条是 P0 反例的直接产物：表达式在 MySQL 上完全合法、在 CDC 上运行期崩，
 * 所以"没报错"不等于"可执行"。
 */
class ExpressionCompilerTest {

    private static final List<EtlColumn> COLUMNS = List.of(
            EtlColumn.notNull("id", SqlType.bigint()),
            EtlColumn.notNull("qty", SqlType.intType()),
            EtlColumn.notNull("price", SqlType.decimal(10, 2)),
            EtlColumn.notNull("status", SqlType.string(16)));

    @Test
    @DisplayName("正常表达式：两侧文本齐备、类型正确、无问题")
    void happyPath() {
        ExpressionCompiler.CompileResult result =
                ExpressionCompiler.compileStatic("ROUND(price, 2)", COLUMNS, ValidationOptions.strict());
        assertThat(result.ok()).isTrue();
        assertThat(result.cdcText()).isEqualTo("ROUND(price, 2)");
        assertThat(result.mysqlText()).isEqualTo("ROUND(`price`, 2)");
        assertThat(result.type().sqlName()).isEqualTo("DECIMAL(10,2)");
        assertThat(result.nullable()).isFalse();
    }

    @Test
    @DisplayName("语法错误：返回 E190，不产出任何渲染文本")
    void syntaxError() {
        ExpressionCompiler.CompileResult result =
                ExpressionCompiler.compileStatic("ROUND(price", COLUMNS, ValidationOptions.strict());
        assertThat(result.ok()).isFalse();
        assertThat(result.codes()).containsExactly(Issues.SYNTAX);
        assertThat(result.cdcText()).isNull();
        assertThat(result.mysqlText()).isNull();
    }

    @Test
    @DisplayName("类型错误：不渲染（避免把非法表达式交给引擎）")
    void typeError() {
        ExpressionCompiler.CompileResult result =
                ExpressionCompiler.compileStatic("price / 2", COLUMNS, ValidationOptions.strict());
        assertThat(result.ok()).isFalse();
        assertThat(result.codes()).containsExactly(Issues.DIVISION_NOT_ROUNDED);
        assertThat(result.cdcText()).isNull();
    }

    @Test
    @DisplayName("L4 通过：l4Verified 为真")
    void l4Passed() {
        L4Validator passing = (projection, columns) -> L4Result.passed();
        ExpressionCompiler.CompileResult result =
                ExpressionCompiler.compile("ROUND(price, 2)", COLUMNS, ValidationOptions.strict(), passing);
        assertThat(result.ok()).isTrue();
        assertThat(result.l4Verified()).isTrue();
        assertThat(result.issues()).isEmpty();
    }

    @Test
    @DisplayName("L4 拒绝：产出 E201，计入 issues")
    void l4Rejected() {
        L4Validator rejecting = (projection, columns) ->
                L4Result.rejected("No applicable constructor/method found ... times(BigDecimal, Integer)");
        ExpressionCompiler.CompileResult result =
                ExpressionCompiler.compile("ROUND(price * qty, 2)", COLUMNS, ValidationOptions.strict(), rejecting);
        assertThat(result.ok()).isFalse();
        assertThat(result.codes()).contains(Issues.L4_COMPILE_FAILED);
        assertThat(result.issues().get(0).message()).contains("times(BigDecimal, Integer)");
    }

    @Test
    @DisplayName("L4 不可用：必须显式报 E200，绝不能当成通过")
    void l4UnavailableIsNotSuccess() {
        ExpressionCompiler.CompileResult result = ExpressionCompiler.compile(
                "ROUND(price, 2)", COLUMNS, ValidationOptions.strict(), L4Validator.unavailable());
        assertThat(result.l4Verified()).isFalse();
        assertThat(result.codes()).containsExactly(Issues.L4_UNAVAILABLE);
        assertThat(result.ok()).isFalse();
    }

    @Test
    @DisplayName("未配置 L4（null）时不报问题，但 l4Verified 为假")
    void noL4Requested() {
        ExpressionCompiler.CompileResult result =
                ExpressionCompiler.compileStatic("ROUND(price, 2)", COLUMNS, ValidationOptions.strict());
        assertThat(result.ok()).isTrue();
        assertThat(result.l4Verified()).isFalse();
        assertThat(result.l4()).isNull();
    }

    @Test
    @DisplayName("L4 投影项带上了渲染后的 CDC 文本与输出列名")
    void l4ReceivesRenderedProjection() {
        StringBuilder seen = new StringBuilder();
        L4Validator capturing = (projection, columns) -> {
            seen.append(projection.get(0).cdcText()).append('|').append(projection.get(0).outputName());
            return L4Result.passed();
        };
        ExpressionCompiler.compile("UPPER(status)", COLUMNS, ValidationOptions.strict(), capturing);
        assertThat(seen.toString()).isEqualTo("UPPER(status)|c_etl_expr");
    }
}
