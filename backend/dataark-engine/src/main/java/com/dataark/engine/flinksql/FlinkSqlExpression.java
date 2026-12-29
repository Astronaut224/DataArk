package com.dataark.engine.flinksql;

import java.util.List;

/**
 * Flink SQL 首期受限表达式 AST（独立于批次 S 的表达式体系）。
 *
 * <p>用什么节点：列引用、字面量、一元/二元运算、IS [NOT] NULL、搜索式 CASE、CAST。
 * 函数调用（含聚合/窗口/UDF）在解析阶段按能力清单拒绝，因此这里没有函数节点。
 * 所有节点都是可序列化的普通 record，便于写入不可变版本的 {@code queryModel} 并在运行期重放。
 */
public record FlinkSqlExpression(
        Kind kind,
        String alias,
        String column,
        LiteralKind literalKind,
        String literalValue,
        UnaryOp unaryOp,
        BinaryOp binaryOp,
        FlinkSqlExpression left,
        FlinkSqlExpression right,
        boolean negated,
        List<When> whens,
        FlinkSqlExpression elseExpression,
        FlinkSqlType castType,
        int position) {

    public enum Kind {
        COLUMN, LITERAL, UNARY, BINARY, IS_NULL, CASE, CAST
    }

    public enum LiteralKind {
        NUMBER, STRING, NULL, BOOLEAN
    }

    public enum UnaryOp {
        NEGATE, NOT
    }

    public enum BinaryOp {
        ADD, SUBTRACT, MULTIPLY, DIVIDE,
        EQ, NE, LT, LTE, GT, GTE,
        AND, OR
    }

    public record When(FlinkSqlExpression condition, FlinkSqlExpression result) {
    }

    public static FlinkSqlExpression column(String alias, String column, int position) {
        return new FlinkSqlExpression(Kind.COLUMN, alias, column, null, null, null, null,
                null, null, false, null, null, null, position);
    }

    public static FlinkSqlExpression literal(LiteralKind literalKind, String value, int position) {
        return new FlinkSqlExpression(Kind.LITERAL, null, null, literalKind, value, null, null,
                null, null, false, null, null, null, position);
    }

    public static FlinkSqlExpression unary(UnaryOp op, FlinkSqlExpression operand, int position) {
        return new FlinkSqlExpression(Kind.UNARY, null, null, null, null, op, null,
                operand, null, false, null, null, null, position);
    }

    public static FlinkSqlExpression binary(BinaryOp op, FlinkSqlExpression left,
                                            FlinkSqlExpression right, int position) {
        return new FlinkSqlExpression(Kind.BINARY, null, null, null, null, null, op,
                left, right, false, null, null, null, position);
    }

    public static FlinkSqlExpression isNull(FlinkSqlExpression operand, boolean negated,
                                            int position) {
        return new FlinkSqlExpression(Kind.IS_NULL, null, null, null, null, null, null,
                operand, null, negated, null, null, null, position);
    }

    public static FlinkSqlExpression caseWhen(List<When> whens,
                                               FlinkSqlExpression elseExpression,
                                               int position) {
        return new FlinkSqlExpression(Kind.CASE, null, null, null, null, null, null,
                null, null, false, whens == null ? List.of() : List.copyOf(whens),
                elseExpression, null, position);
    }

    public static FlinkSqlExpression cast(FlinkSqlExpression operand, FlinkSqlType type,
                                          int position) {
        return new FlinkSqlExpression(Kind.CAST, null, null, null, null, null, null,
                operand, null, false, null, null, type, position);
    }
}
