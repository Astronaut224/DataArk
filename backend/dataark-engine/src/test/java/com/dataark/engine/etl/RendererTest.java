package com.dataark.engine.etl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 双渲染：同一份 AST 在 CDC（Calcite）与 MySQL 两侧的文本差异必须**显式且可解释**。
 *
 * <p>只允许存在两类差异：标识符引用方式、字符串转义。出现第三类差异就说明渲染逻辑开始分叉，
 * 那时"三路口径一致"就不再是构造性保证了。
 */
class RendererTest {

    private static Expression ast(String text) {
        return RestrictedExpressionParser.parse(text);
    }

    @Test
    @DisplayName("列引用：CDC 裸名，MySQL 反引号")
    void columnQuoting() {
        assertThat(CdcRenderer.render(ast("order_no"))).isEqualTo("order_no");
        assertThat(MysqlRenderer.render(ast("order_no"))).isEqualTo("`order_no`");
    }

    @Test
    @DisplayName("函数名两侧都大写，参数顺序一致")
    void functionRendering() {
        assertThat(CdcRenderer.render(ast("round(price, 2)"))).isEqualTo("ROUND(price, 2)");
        assertThat(MysqlRenderer.render(ast("round(price, 2)"))).isEqualTo("ROUND(`price`, 2)");
    }

    @Test
    @DisplayName("CAST 类型名两侧**不同**：MySQL 只认 SIGNED/CHAR，不认 BIGINT/VARCHAR")
    void castTypeName() {
        // 这条是真机验证抓出来的：MySQL 写 AS BIGINT 直接 ERROR 1064
        assertThat(CdcRenderer.render(ast("CAST(CAST(qty AS DECIMAL(10,0)) AS DECIMAL(20,4))")))
                .contains("AS DECIMAL(20,4)");
        assertThat(MysqlRenderer.render(ast("CAST(IntegerMax AS BIGINT)")))
                .contains("AS SIGNED");
        assertThat(MysqlRenderer.render(ast("CAST(name AS VARCHAR(20))")))
                .contains("AS CHAR(20)");
        assertThat(CdcRenderer.render(ast("CAST(name AS VARCHAR(20))")))
                .contains("AS VARCHAR(20)");
    }

    @Test
    @DisplayName("数值字面量用 plain string，不出现科学计数法")
    void numericLiteralPlain() {
        Expression expression = new Expression.Literal(new BigDecimal("1.06"));
        assertThat(CdcRenderer.render(expression)).isEqualTo("1.06");
        assertThat(MysqlRenderer.render(expression)).isEqualTo("1.06");
        Expression big = new Expression.Literal(new BigDecimal("1E+3"));
        assertThat(CdcRenderer.render(big)).isEqualTo("1000");
    }

    @Test
    @DisplayName("字符串：CDC 只双写单引号；MySQL 还要转义反斜杠")
    void stringEscaping() {
        Expression quote = new Expression.Literal("O'Brien");
        assertThat(CdcRenderer.render(quote)).isEqualTo("'O''Brien'");
        assertThat(MysqlRenderer.render(quote)).isEqualTo("'O''Brien'");

        Expression backslash = new Expression.Literal("a\\b");
        assertThat(CdcRenderer.render(backslash)).isEqualTo("'a\\b'");
        assertThat(MysqlRenderer.render(backslash)).isEqualTo("'a\\\\b'");
    }

    @Test
    @DisplayName("CASE WHEN 结构两侧一致")
    void caseRendering() {
        String cdc = CdcRenderer.render(ast("CASE WHEN qty > 0 THEN 'pos' ELSE 'neg' END"));
        String mysql = MysqlRenderer.render(ast("CASE WHEN qty > 0 THEN 'pos' ELSE 'neg' END"));
        assertThat(cdc).isEqualTo("CASE WHEN (qty > 0) THEN 'pos' ELSE 'neg' END");
        assertThat(mysql).isEqualTo("CASE WHEN (`qty` > 0) THEN 'pos' ELSE 'neg' END");
    }

    @Test
    @DisplayName("渲染是确定性的（同一 AST 两次输出相同）")
    void deterministic() {
        Expression expression = ast("ROUND(price * 2, 2)");
        assertThat(CdcRenderer.render(expression)).isEqualTo(CdcRenderer.render(expression));
        assertThat(MysqlRenderer.render(expression)).isEqualTo(MysqlRenderer.render(expression));
    }

    @Test
    @DisplayName("非法列名不能拼进表达式（防注入）")
    void identifierWhitelist() {
        Expression evil = new Expression.ColumnRef("x`; DROP TABLE t; --");
        assertThatThrownBy(() -> CdcRenderer.render(evil))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("标识符白名单");
        assertThatThrownBy(() -> MysqlRenderer.render(evil))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("标识符白名单");
    }

    @Test
    @DisplayName("渲染器只渲染、不校验：未规范化的 AST 也能输出（校验由 TypeChecker 负责）")
    void rendererDoesNotValidate() {
        Expression raw = ast("amount / rate");
        assertThat(CdcRenderer.render(raw)).isEqualTo("(amount / rate)");
        assertThat(MysqlRenderer.render(raw)).isEqualTo("(`amount` / `rate`)");
    }

    @Test
    @DisplayName("完整 projection 文本：列直通不带 AS，计算列带 AS")
    void projectionText() {
        List<String> lines = List.of(
                "id",
                CdcRenderer.render(ast("ROUND(price, 2)")) + " AS price_rounded");
        assertThat(String.join(", ", lines)).isEqualTo("id, ROUND(price, 2) AS price_rounded");
    }
}
