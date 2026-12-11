package com.dataark.engine.etl;

import java.math.BigDecimal;
import java.util.List;
import java.util.Objects;

/**
 * ETL 受限表达式的抽象语法树。
 *
 * <p>**为什么是 AST 而不是字符串**：同一份定义要渲染到两个执行器（Flink CDC 的 Calcite+Janino、
 * 源库 MySQL），只有把语义收敛到"已知函数 + 已知类型"的集合内，两侧一致才是构造性保证
 * （见 ADR-0061 决策 1）。用户界面将来可以点选生成 AST，也可能从受限文本解析出**同一个** AST。
 *
 * <p>本接口是 sealed 的：新增节点必须同时补上 {@link TypeChecker}、{@link CdcRenderer}、
 * {@link MysqlRenderer} 与 {@link RestrictedExpressionParser}，编译器会强制检查，避免"加了类型忘了渲染"。
 */
public sealed interface Expression
        permits Expression.ColumnRef, Expression.Literal, Expression.Cast,
                Expression.Call, Expression.BinaryExpr, Expression.CaseWhen {

    /** 源列引用（不做任何变换）。 */
    record ColumnRef(String name) implements Expression {
        public ColumnRef {
            Objects.requireNonNull(name, "name");
            if (name.isBlank()) {
                throw new IllegalArgumentException("列名不能为空");
            }
        }
    }

    /**
     * 字面量：只允许**数值**与**字符串**。
     *
     * <p>数值一律用 {@link BigDecimal} 承载——用 double 会在渲染期就引入二进制误差，
     * 与"禁止隐式精度损失"冲突。
     */
    record Literal(Object value) implements Expression {
        public Literal {
            Objects.requireNonNull(value, "value");
            if (!(value instanceof BigDecimal) && !(value instanceof String)) {
                throw new IllegalArgumentException("字面量只支持数值或字符串，实际：" + value.getClass());
            }
        }

        public static Literal of(long value) {
            return new Literal(BigDecimal.valueOf(value));
        }

        public static Literal of(BigDecimal value) {
            return new Literal(value);
        }

        public static Literal of(String value) {
            return new Literal(value);
        }

        public BigDecimal numeric() {
            return (BigDecimal) value;
        }

        public String text() {
            return (String) value;
        }
    }

    /** 显式类型转换：{@code CAST(x AS DECIMAL(10,2))}。 */
    record Cast(Expression operand, SqlType type) implements Expression {
        public Cast {
            Objects.requireNonNull(operand, "operand");
            Objects.requireNonNull(type, "type");
        }
    }

    /** 白名单函数调用（函数名与签名由 {@link FunctionRegistry} 决定）。 */
    record Call(String function, List<Expression> arguments) implements Expression {
        public Call {
            Objects.requireNonNull(function, "function");
            arguments = arguments == null ? List.of() : List.copyOf(arguments);
        }
    }

    /** 二元运算：算术、比较、逻辑。 */
    record BinaryExpr(BinaryOperator operator, Expression left, Expression right) implements Expression {
        public BinaryExpr {
            Objects.requireNonNull(operator, "operator");
            Objects.requireNonNull(left, "left");
            Objects.requireNonNull(right, "right");
        }
    }

    /**
     * {@code CASE WHEN cond THEN value [WHEN ...] [ELSE value] END}。
     *
     * <p>{@code otherwise} 为 {@code null} 表示没有 ELSE 分支——此时结果可能为 NULL，
     * 由 {@link TypeChecker} 根据目标列是否可空决定放行还是拒绝。
     */
    record CaseWhen(List<Branch> branches, Expression otherwise) implements Expression {
        public CaseWhen {
            branches = branches == null ? List.of() : List.copyOf(branches);
            if (branches.isEmpty()) {
                throw new IllegalArgumentException("CASE 至少需要一个 WHEN 分支");
            }
        }

        /** 单个 {@code WHEN condition THEN result} 分支。 */
        public record Branch(Expression condition, Expression result) {
            public Branch {
                Objects.requireNonNull(condition, "condition");
                Objects.requireNonNull(result, "result");
            }
        }
    }

    /** 二元运算符。 */
    enum BinaryOperator {
        ADD("+"),
        SUBTRACT("-"),
        MULTIPLY("*"),
        DIVIDE("/"),
        EQ("="),
        NE("<>"),
        LT("<"),
        LE("<="),
        GT(">"),
        GE(">="),
        AND("AND"),
        OR("OR");

        private final String symbol;

        BinaryOperator(String symbol) {
            this.symbol = symbol;
        }

        public String symbol() {
            return symbol;
        }

        public boolean isArithmetic() {
            return this == ADD || this == SUBTRACT || this == MULTIPLY || this == DIVIDE;
        }

        public boolean isComparison() {
            return this == EQ || this == NE || this == LT || this == LE || this == GT || this == GE;
        }

        public boolean isLogical() {
            return this == AND || this == OR;
        }
    }
}
