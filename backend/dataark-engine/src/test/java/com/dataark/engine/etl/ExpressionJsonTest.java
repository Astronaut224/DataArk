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
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * 表达式 AST 的 JSON 契约。
 *
 * <p>这是**执行配置的唯一真实来源**，所以三类断言缺一不可：
 * 往返不丢信息、非法结构必须拒绝、版本不匹配必须拒绝（不许猜）。
 */
class ExpressionJsonTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static Expression roundTrip(Expression expression) {
        JsonNode json = ExpressionJson.toJson(expression);
        return ExpressionJson.fromJson(json, ExpressionJson.CURRENT_AST_VERSION);
    }

    @Nested
    @DisplayName("往返")
    class RoundTrip {

        @Test
        @DisplayName("列引用")
        void column() {
            assertThat(roundTrip(new ColumnRef("amount"))).isEqualTo(new ColumnRef("amount"));
        }

        @Test
        @DisplayName("数值字面量用字符串承载，不丢精度")
        void numericLiteralKeepsPrecision() {
            Expression expression = new Literal(new BigDecimal("0.1000000000000000055511151231257827"));
            Expression back = roundTrip(expression);
            assertThat(((Literal) back).numeric())
                    .isEqualByComparingTo(new BigDecimal("0.1000000000000000055511151231257827"));
        }

        @Test
        @DisplayName("字符串字面量")
        void textLiteral() {
            assertThat(roundTrip(Literal.of("O'Brien"))).isEqualTo(Literal.of("O'Brien"));
        }

        @Test
        @DisplayName("CAST DECIMAL / VARCHAR")
        void casts() {
            assertThat(roundTrip(new Cast(new ColumnRef("x"), SqlType.decimal(12, 4))))
                    .isEqualTo(new Cast(new ColumnRef("x"), SqlType.decimal(12, 4)));
            assertThat(roundTrip(new Cast(new ColumnRef("s"), SqlType.string(16))))
                    .isEqualTo(new Cast(new ColumnRef("s"), SqlType.string(16)));
        }

        @Test
        @DisplayName("函数调用（嵌套）")
        void calls() {
            Expression expression = new Call("ROUND",
                    java.util.List.of(new ColumnRef("amount"), Literal.of(2)));
            assertThat(roundTrip(expression)).isEqualTo(expression);
        }

        @Test
        @DisplayName("二元运算（含除法与比较）")
        void binary() {
            Expression expression = new BinaryExpr(BinaryOperator.DIVIDE,
                    new ColumnRef("a"), new ColumnRef("b"));
            assertThat(roundTrip(expression)).isEqualTo(expression);
            Expression compare = new BinaryExpr(BinaryOperator.GT, new ColumnRef("qty"), Literal.of(0));
            assertThat(roundTrip(compare)).isEqualTo(compare);
        }

        @Test
        @DisplayName("CASE WHEN（含 ELSE 与不含 ELSE）")
        void caseWhen() {
            Expression withElse = new CaseWhen(
                    java.util.List.of(new CaseWhen.Branch(
                            new BinaryExpr(BinaryOperator.GT, new ColumnRef("qty"), Literal.of(0)),
                            Literal.of("pos"))),
                    Literal.of("neg"));
            assertThat(roundTrip(withElse)).isEqualTo(withElse);

            Expression withoutElse = new CaseWhen(
                    java.util.List.of(new CaseWhen.Branch(
                            new BinaryExpr(BinaryOperator.GT, new ColumnRef("qty"), Literal.of(0)),
                            Literal.of("pos"))),
                    null);
            assertThat(roundTrip(withoutElse)).isEqualTo(withoutElse);
        }

        @Test
        @DisplayName("输出是确定性的（同一 AST 两次编码相同）")
        void deterministic() {
            Expression expression = new Call("ROUND",
                    java.util.List.of(new ColumnRef("amount"), Literal.of(2)));
            assertThat(ExpressionJson.toJson(expression).toString())
                    .isEqualTo(ExpressionJson.toJson(expression).toString());
        }
    }

    @Nested
    @DisplayName("必须拒绝")
    class Rejected {

        @Test
        @DisplayName("未知节点类型（不许尽力而为）")
        void unknownType() {
            ObjectNode node = MAPPER.createObjectNode().put("type", "subquery");
            assertThatThrownBy(() -> ExpressionJson.fromJson(node, 1))
                    .isInstanceOf(ExpressionJson.ExpressionJsonException.class)
                    .hasMessageContaining("subquery");
        }

        @Test
        @DisplayName("白名单外的函数")
        void unknownFunction() {
            ObjectNode node = MAPPER.createObjectNode().put("type", "call").put("function", "LOWER");
            node.putArray("arguments");
            assertThatThrownBy(() -> ExpressionJson.fromJson(node, 1))
                    .isInstanceOf(ExpressionJson.ExpressionJsonException.class)
                    .hasMessageContaining("LOWER");
        }

        @Test
        @DisplayName("未知运算符")
        void unknownOperator() {
            ObjectNode node = MAPPER.createObjectNode().put("type", "binary").put("operator", "LIKE");
            node.set("left", MAPPER.createObjectNode().put("type", "column").put("name", "a"));
            node.set("right", MAPPER.createObjectNode().put("type", "literal").put("value", "x"));
            assertThatThrownBy(() -> ExpressionJson.fromJson(node, 1))
                    .isInstanceOf(ExpressionJson.ExpressionJsonException.class)
                    .hasMessageContaining("LIKE");
        }

        @Test
        @DisplayName("AST 版本不匹配：拒绝而不是猜")
        void versionMismatch() {
            JsonNode json = ExpressionJson.toJson(new ColumnRef("a"));
            assertThatThrownBy(() -> ExpressionJson.fromJson(json, 99))
                    .isInstanceOf(ExpressionJson.ExpressionJsonException.class)
                    .hasMessageContaining("99");
        }

        @Test
        @DisplayName("节点数超限（用宽结构，避免先撞深度上限）")
        void tooManyNodes() {
            java.util.List<CaseWhen.Branch> branches = new java.util.ArrayList<>();
            for (int i = 0; i < ExpressionJson.MAX_NODES; i++) {
                branches.add(new CaseWhen.Branch(
                        new BinaryExpr(BinaryOperator.GT, new ColumnRef("a"), Literal.of(i)),
                        Literal.of("x")));
            }
            JsonNode json = ExpressionJson.toJson(new CaseWhen(branches, null));
            assertThatThrownBy(() -> ExpressionJson.fromJson(json, 1))
                    .isInstanceOf(ExpressionJson.ExpressionJsonException.class)
                    .hasMessageContaining("节点过多");
        }

        @Test
        @DisplayName("嵌套过深：编码阶段就拦（比等到解码更好）")
        void tooDeep() {
            Expression seed = new ColumnRef("a");
            for (int i = 0; i < ExpressionJson.MAX_DEPTH + 5; i++) {
                seed = new BinaryExpr(BinaryOperator.ADD, seed, Literal.of(1));
            }
            final Expression expression = seed;
            assertThatThrownBy(() -> ExpressionJson.toJson(expression))
                    .isInstanceOf(ExpressionJson.ExpressionJsonException.class)
                    .hasMessageContaining("嵌套过深");
        }

        @Test
        @DisplayName("缺字段 / 类型非法")
        void malformed() {
            assertThatThrownBy(() -> ExpressionJson.fromJson(MAPPER.createObjectNode(), 1))
                    .isInstanceOf(ExpressionJson.ExpressionJsonException.class);
            ObjectNode badNumber = MAPPER.createObjectNode().put("type", "literal")
                    .put("kind", "number").put("value", "abc");
            assertThatThrownBy(() -> ExpressionJson.fromJson(badNumber, 1))
                    .isInstanceOf(ExpressionJson.ExpressionJsonException.class)
                    .hasMessageContaining("数值字面量");
        }

        @Test
        @DisplayName("CAST 目标类型越界（DECIMAL(0,0)）")
        void invalidCastType() {
            ObjectNode node = MAPPER.createObjectNode().put("type", "cast")
                    .put("target", "DECIMAL").put("precision", 0).put("scale", 0);
            node.set("operand", MAPPER.createObjectNode().put("type", "column").put("name", "a"));
            assertThatThrownBy(() -> ExpressionJson.fromJson(node, 1))
                    .isInstanceOf(ExpressionJson.ExpressionJsonException.class);
        }

        @Test
        @DisplayName("CASE 没有分支")
        void caseWithoutBranches() {
            ObjectNode node = MAPPER.createObjectNode().put("type", "case");
            node.putArray("branches");
            assertThatThrownBy(() -> ExpressionJson.fromJson(node, 1))
                    .isInstanceOf(ExpressionJson.ExpressionJsonException.class)
                    .hasMessageContaining("CASE");
        }
    }
}
