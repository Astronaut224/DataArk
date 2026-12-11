package com.dataark.engine.etl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.dataark.engine.etl.Expression.BinaryExpr;
import com.dataark.engine.etl.Expression.BinaryOperator;
import com.dataark.engine.etl.Expression.Call;
import com.dataark.engine.etl.Expression.CaseWhen;
import com.dataark.engine.etl.Expression.Cast;
import com.dataark.engine.etl.Expression.ColumnRef;
import com.dataark.engine.etl.Expression.Literal;
import java.math.BigDecimal;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * 受限解析器：能解析什么、必须在语法层拒绝什么。
 *
 * <p>拒绝项不是"还没实现"，而是**白名单明确禁止**的写法（IN 列表在 CDC 侧编译就会失败，
 * 见 ETL-PLAN §6.13.2），所以要在这里挡住，避免把引擎不认的语法放进去。
 */
class RestrictedExpressionParserTest {

    @Nested
    @DisplayName("能解析")
    class Supported {

        @Test
        @DisplayName("列名与字面量")
        void columnAndLiteral() {
            assertThat(RestrictedExpressionParser.parse("price")).isEqualTo(new ColumnRef("price"));
            assertThat(RestrictedExpressionParser.parse("12.50"))
                    .isEqualTo(new Literal(new BigDecimal("12.50")));
            assertThat(RestrictedExpressionParser.parse("'PAID'"))
                    .isEqualTo(new Literal("PAID"));
        }

        @Test
        @DisplayName("反引号列名（粘贴 SQL 时常见）")
        void backtickIdentifier() {
            assertThat(RestrictedExpressionParser.parse("`order_no`")).isEqualTo(new ColumnRef("order_no"));
        }

        @Test
        @DisplayName("算术与优先级：a + b * c")
        void arithmeticPrecedence() {
            Expression expression = RestrictedExpressionParser.parse("a + b * c");
            assertThat(expression).isInstanceOf(BinaryExpr.class);
            BinaryExpr add = (BinaryExpr) expression;
            assertThat(add.operator()).isEqualTo(BinaryOperator.ADD);
            assertThat(add.right()).isInstanceOf(BinaryExpr.class);
        }

        @Test
        @DisplayName("比较与逻辑组合")
        void comparisonAndLogical() {
            Expression expression = RestrictedExpressionParser.parse("status = 'PAID' AND qty > 0");
            assertThat(expression).isInstanceOf(BinaryExpr.class);
            assertThat(((BinaryExpr) expression).operator()).isEqualTo(BinaryOperator.AND);
        }

        @Test
        @DisplayName("CAST 与 DECIMAL 类型")
        void castDecimal() {
            Expression expression = RestrictedExpressionParser.parse("CAST(qty AS DECIMAL(10,0))");
            assertThat(expression).isEqualTo(new Cast(new ColumnRef("qty"), SqlType.decimal(10, 0)));
        }

        @Test
        @DisplayName("函数调用与嵌套")
        void callNested() {
            Expression expression = RestrictedExpressionParser.parse("ROUND(UPPER(name), 2)");
            assertThat(expression).isInstanceOf(Call.class);
            assertThat(((Call) expression).function()).isEqualTo("ROUND");
        }

        @Test
        @DisplayName("CASE WHEN 多分支 + ELSE")
        void caseWhen() {
            Expression expression = RestrictedExpressionParser.parse(
                    "CASE WHEN qty > 0 THEN 'pos' WHEN qty = 0 THEN 'zero' ELSE 'neg' END");
            assertThat(expression).isInstanceOf(CaseWhen.class);
            CaseWhen caseWhen = (CaseWhen) expression;
            assertThat(caseWhen.branches()).hasSize(2);
            assertThat(caseWhen.otherwise()).isEqualTo(new Literal("neg"));
        }

        @Test
        @DisplayName("负数字面量折叠到字面量上")
        void negativeLiteralFolded() {
            assertThat(RestrictedExpressionParser.parse("-3.5"))
                    .isEqualTo(new Literal(new BigDecimal("-3.5")));
        }
    }

    @Nested
    @DisplayName("必须拒绝")
    class Rejected {

        @Test
        @DisplayName("IN 列表：CDC 侧编译就会失败，语法层直接挡")
        void inList() {
            assertThatThrownBy(() -> RestrictedExpressionParser.parse("id IN (1, 2)"))
                    .isInstanceOf(RestrictedExpressionParser.SyntaxException.class)
                    .hasMessageContaining("IN");
        }

        @Test
        @DisplayName("NOT IN")
        void notIn() {
            assertThatThrownBy(() -> RestrictedExpressionParser.parse("id NOT IN (1, 2)"))
                    .isInstanceOf(RestrictedExpressionParser.SyntaxException.class);
        }

        @Test
        @DisplayName("子查询")
        void subquery() {
            assertThatThrownBy(() -> RestrictedExpressionParser.parse("(SELECT COUNT(*) FROM x)"))
                    .isInstanceOf(RestrictedExpressionParser.SyntaxException.class);
        }

        @Test
        @DisplayName("注释与分号（注入面）")
        void commentAndSemicolon() {
            assertThatThrownBy(() -> RestrictedExpressionParser.parse("a -- 注释"))
                    .isInstanceOf(RestrictedExpressionParser.SyntaxException.class)
                    .hasMessageContaining("注释");
            assertThatThrownBy(() -> RestrictedExpressionParser.parse("a; DROP TABLE t"))
                    .isInstanceOf(RestrictedExpressionParser.SyntaxException.class);
        }

        @Test
        @DisplayName("LIKE")
        void like() {
            assertThatThrownBy(() -> RestrictedExpressionParser.parse("name LIKE 'a%'"))
                    .isInstanceOf(RestrictedExpressionParser.SyntaxException.class);
        }

        @Test
        @DisplayName("不支持的 CAST 目标类型")
        void unsupportedCastType() {
            assertThatThrownBy(() -> RestrictedExpressionParser.parse("CAST(x AS JSON)"))
                    .isInstanceOf(RestrictedExpressionParser.SyntaxException.class)
                    .hasMessageContaining("不支持的目标类型");
        }

        @Test
        @DisplayName("括号不闭合 / 多余内容")
        void malformed() {
            assertThatThrownBy(() -> RestrictedExpressionParser.parse("ROUND(a, 2"))
                    .isInstanceOf(RestrictedExpressionParser.SyntaxException.class);
            assertThatThrownBy(() -> RestrictedExpressionParser.parse("a b"))
                    .isInstanceOf(RestrictedExpressionParser.SyntaxException.class)
                    .hasMessageContaining("多余");
        }

        @Test
        @DisplayName("空表达式与超长表达式")
        void emptyAndTooLong() {
            assertThatThrownBy(() -> RestrictedExpressionParser.parse("  "))
                    .isInstanceOf(RestrictedExpressionParser.SyntaxException.class);
            assertThatThrownBy(() -> RestrictedExpressionParser.parse("a".repeat(2001)))
                    .isInstanceOf(RestrictedExpressionParser.SyntaxException.class)
                    .hasMessageContaining("过长");
        }
    }
}
