package com.dataark.engine.flinksql;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * R3-T05 首期受限表达式的静态类型推断（独立于批次 S 的 TypeChecker）。
 *
 * <p>只做首期白名单内的保守规则：数值字面量/算术/比较、三值逻辑布尔表达式、
 * IS [NOT] NULL、搜索式 CASE 与 CAST；函数调用已在解析阶段拒绝。
 * 不确定或写入目标列会收窄时，要求用户用 CAST 显式转换，不静默截断。
 */
final class FlinkSqlExpressionAnalyzer {

    private enum Side {
        LEFT, RIGHT, NONE
    }

    record Inferred(FlinkSqlType type, boolean nullable, boolean nullLiteral) {

        boolean isBoolean() {
            return type != null && type.isBoolean();
        }

        boolean canAssignTo(FlinkSqlType target) {
            if (target == null) {
                return false;
            }
            return nullLiteral || (type != null && type.canAssignTo(target));
        }

        String sqlType() {
            return type == null ? "NULL" : type.sqlType();
        }
    }

    private final FlinkSqlCapabilities capabilities;
    private final String leftAlias;
    private final String rightAlias;
    private final Map<String, FlinkSqlColumnSpec> leftColumns;
    private final Map<String, FlinkSqlColumnSpec> rightColumns;
    private final Map<String, FlinkSqlType> leftTypes;
    private final Map<String, FlinkSqlType> rightTypes;
    private final List<FlinkSqlProblem> problems;

    FlinkSqlExpressionAnalyzer(FlinkSqlCapabilities capabilities,
                               String leftAlias, String rightAlias,
                               Map<String, FlinkSqlColumnSpec> leftColumns,
                               Map<String, FlinkSqlType> leftTypes,
                               Map<String, FlinkSqlColumnSpec> rightColumns,
                               Map<String, FlinkSqlType> rightTypes,
                               List<FlinkSqlProblem> problems) {
        this.capabilities = capabilities;
        this.leftAlias = leftAlias;
        this.rightAlias = rightAlias;
        this.leftColumns = leftColumns;
        this.leftTypes = leftTypes;
        this.rightColumns = rightColumns;
        this.rightTypes = rightTypes;
        this.problems = problems;
    }

    Inferred analyze(FlinkSqlExpression expression, String scope) {
        if (expression == null || expression.kind() == null) {
            return null;
        }
        return switch (expression.kind()) {
            case COLUMN -> column(expression, scope);
            case LITERAL -> literal(expression, scope);
            case UNARY -> unary(expression, scope);
            case BINARY -> binary(expression, scope);
            case IS_NULL -> isNull(expression, scope);
            case CASE -> caseWhen(expression, scope);
            case CAST -> cast(expression, scope);
        };
    }

    private Inferred column(FlinkSqlExpression expression, String scope) {
        Side side = sideOf(expression.alias());
        if (side == Side.NONE) {
            problems.add(new FlinkSqlProblem(FlinkSqlProblemCodes.UNKNOWN_ALIAS, scope,
                    "未知的表别名：" + expression.alias(),
                    "只使用 FROM/JOIN 中声明的表别名", expression.position()));
            return null;
        }
        Map<String, FlinkSqlColumnSpec> columns = side == Side.LEFT ? leftColumns : rightColumns;
        Map<String, FlinkSqlType> types = side == Side.LEFT ? leftTypes : rightTypes;
        FlinkSqlColumnSpec column = columns.get(lower(expression.column()));
        if (column == null) {
            problems.add(new FlinkSqlProblem(FlinkSqlProblemCodes.UNKNOWN_COLUMN,
                    expression.alias() + "." + expression.column(),
                    "源列不存在：" + expression.alias() + "." + expression.column(),
                    "从该源表的现有列中选择；列名区分大小写时请与元数据保持一致",
                    expression.position()));
            return null;
        }
        FlinkSqlType type = types.get(lower(column.name()));
        if (type == null || !type.inCapabilityList(capabilities)) {
            return null;
        }
        return new Inferred(type, column.nullable(), false);
    }

    private Inferred literal(FlinkSqlExpression expression, String scope) {
        FlinkSqlExpression.LiteralKind literalKind = expression.literalKind();
        if (literalKind == null) {
            return null;
        }
        return switch (literalKind) {
            case NULL -> new Inferred(null, true, true);
            case BOOLEAN -> new Inferred(FlinkSqlType.ofBoolean(), false, false);
            case STRING -> stringLiteral(expression, scope);
            case NUMBER -> numberLiteral(expression, scope);
        };
    }

    private Inferred stringLiteral(FlinkSqlExpression expression, String scope) {
        String value = expression.literalValue() == null ? "" : expression.literalValue();
        int length = value.codePointCount(0, value.length());
        if (length > 65535) {
            problems.add(new FlinkSqlProblem(FlinkSqlProblemCodes.LITERAL_OUT_OF_RANGE, scope,
                    "字符串字面量超过 VARCHAR(65535) 首期上限", "缩短字符串或改为源表列", expression.position()));
            return null;
        }
        return new Inferred(FlinkSqlType.ofVarchar(Math.max(1, length)), false, false);
    }

    private Inferred numberLiteral(FlinkSqlExpression expression, String scope) {
        String value = expression.literalValue();
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            if (!value.contains(".")) {
                long number = Long.parseLong(value);
                FlinkSqlType type = number <= Integer.MAX_VALUE
                        ? FlinkSqlType.ofInt() : FlinkSqlType.ofBigint();
                return new Inferred(type, false, false);
            }
            BigDecimal decimal = new BigDecimal(value);
            int scale = decimal.scale();
            int precision = Math.max(decimal.precision(), scale);
            if (precision > 38 || scale < 0 || scale > precision) {
                problems.add(new FlinkSqlProblem(FlinkSqlProblemCodes.LITERAL_OUT_OF_RANGE, scope,
                        "数值字面量超出 DECIMAL(38,s) 首期范围：" + value,
                        "缩小数值，或用 CAST 显式转换到目标类型的范围内", expression.position()));
                return null;
            }
            return new Inferred(FlinkSqlType.ofDecimal(precision, scale), false, false);
        } catch (NumberFormatException e) {
            problems.add(new FlinkSqlProblem(FlinkSqlProblemCodes.LITERAL_OUT_OF_RANGE, scope,
                    "数值字面量超出首期数值范围：" + value,
                    "缩小数值或使用 CAST 显式转换", expression.position()));
            return null;
        }
    }

    private Inferred unary(FlinkSqlExpression expression, String scope) {
        Inferred operand = analyze(expression.left(), scope);
        if (operand == null || expression.unaryOp() == null) {
            return null;
        }
        if (expression.unaryOp() == FlinkSqlExpression.UnaryOp.NOT) {
            requireBoolean(operand, scope, expression.position(), "NOT");
            return new Inferred(FlinkSqlType.ofBoolean(), true, false);
        }
        if (operand.nullLiteral()) {
            return operand;
        }
        if (operand.type() == null || !operand.type().isNumeric()) {
            problems.add(new FlinkSqlProblem(FlinkSqlProblemCodes.TYPE_INCOMPATIBLE, scope,
                    "一元负号只能作用于数值表达式，当前为 " + operand.sqlType(),
                    "使用 INT/BIGINT/DECIMAL 数值列或字面量", expression.position()));
            return null;
        }
        return new Inferred(operand.type(), operand.nullable(), false);
    }

    private Inferred binary(FlinkSqlExpression expression, String scope) {
        Inferred left = analyze(expression.left(), scope);
        Inferred right = analyze(expression.right(), scope);
        if (left == null || right == null || expression.binaryOp() == null) {
            return null;
        }
        return switch (expression.binaryOp()) {
            case AND, OR -> logical(left, right, scope, expression.position());
            case ADD, SUBTRACT, MULTIPLY, DIVIDE -> arithmetic(left, right, expression, scope);
            case EQ, NE, LT, LTE, GT, GTE -> comparison(left, right, scope, expression.position());
        };
    }

    private Inferred logical(Inferred left, Inferred right, String scope, int position) {
        requireBoolean(left, scope, position, "AND/OR");
        requireBoolean(right, scope, position, "AND/OR");
        return new Inferred(FlinkSqlType.ofBoolean(), true, false);
    }

    private void requireBoolean(Inferred inferred, String scope, int position, String where) {
        if (inferred.nullLiteral() || inferred.isBoolean()) {
            return;
        }
        problems.add(new FlinkSqlProblem(FlinkSqlProblemCodes.BOOLEAN_EXPRESSION_REQUIRED, scope,
                where + " 需要布尔表达式，当前为 " + inferred.sqlType(),
                "使用比较（=、<>、<、<=、>、>=）、IS NULL 或逻辑组合；先确保两侧类型兼容",
                position));
    }

    private Inferred arithmetic(Inferred left, Inferred right, FlinkSqlExpression expression,
                                String scope) {
        if (left.nullLiteral() && right.nullLiteral()) {
            return new Inferred(null, true, true);
        }
        if (left.nullLiteral() || right.nullLiteral()) {
            Inferred other = left.nullLiteral() ? right : left;
            if (other.type() == null || !other.type().isNumeric()) {
                problems.add(new FlinkSqlProblem(FlinkSqlProblemCodes.TYPE_INCOMPATIBLE, scope,
                        "算术运算需要数值操作数，当前为 " + other.sqlType(),
                        "使用 INT/BIGINT/DECIMAL 数值列或字面量，或先用 CAST 转换",
                        expression.position()));
                return null;
            }
            return new Inferred(other.type(), true, false);
        }
        if (left.type() == null || right.type() == null
                || !left.type().isNumeric() || !right.type().isNumeric()) {
            problems.add(new FlinkSqlProblem(FlinkSqlProblemCodes.TYPE_INCOMPATIBLE, scope,
                    "算术运算需要数值操作数，当前为 " + left.sqlType() + " 与 " + right.sqlType(),
                    "使用 INT/BIGINT/DECIMAL 数值列或字面量，或先用 CAST 转换",
                    expression.position()));
            return null;
        }
        FlinkSqlType result = numericType(left.type(), right.type(), expression.binaryOp(),
                scope, expression.position());
        if (result == null) {
            return null;
        }
        return new Inferred(result, left.nullable() || right.nullable(), false);
    }

    private FlinkSqlType numericType(FlinkSqlType left, FlinkSqlType right,
                                     FlinkSqlExpression.BinaryOp op, String scope, int position) {
        if (left.kind() == FlinkSqlType.Kind.DECIMAL || right.kind() == FlinkSqlType.Kind.DECIMAL) {
            DecimalType first = asDecimal(left);
            DecimalType second = asDecimal(right);
            int precision;
            int scale;
            switch (op) {
                case ADD, SUBTRACT -> {
                    precision = Math.max(first.precision() - first.scale(),
                            second.precision() - second.scale())
                            + Math.max(first.scale(), second.scale()) + 1;
                    scale = Math.max(first.scale(), second.scale());
                }
                case MULTIPLY -> {
                    precision = first.precision() + second.precision() + 1;
                    scale = first.scale() + second.scale();
                }
                case DIVIDE -> {
                    scale = Math.max(6, first.scale() + second.precision() + 1);
                    precision = first.precision() - first.scale() + second.scale() + scale;
                }
                default -> {
                    return null;
                }
            }
            if (precision > 38 || scale > 38 || precision < 1 || scale > precision) {
                problems.add(new FlinkSqlProblem(FlinkSqlProblemCodes.EXPRESSION_TYPE_OVERFLOW,
                        scope, "DECIMAL 运算结果超过 38 位精度（precision=" + precision
                                + ", scale=" + scale + "）",
                        "对操作数先做 CAST 收窄，或拆分计算后再写入目标列", position));
                return null;
            }
            return FlinkSqlType.ofDecimal(precision, scale);
        }
        if (left.kind() == FlinkSqlType.Kind.BIGINT || right.kind() == FlinkSqlType.Kind.BIGINT) {
            return FlinkSqlType.ofBigint();
        }
        return FlinkSqlType.ofInt();
    }

    private Inferred comparison(Inferred left, Inferred right, String scope, int position) {
        if (left.nullLiteral() || right.nullLiteral()) {
            return new Inferred(FlinkSqlType.ofBoolean(), true, false);
        }
        if (!comparable(left.type(), right.type())) {
            problems.add(new FlinkSqlProblem(FlinkSqlProblemCodes.TYPE_INCOMPATIBLE, scope,
                    "比较两侧类型不兼容：" + left.sqlType() + " 与 " + right.sqlType(),
                    "使用类型兼容的列/字面量，或先用 CAST 显式转换",
                    position));
            return null;
        }
        return new Inferred(FlinkSqlType.ofBoolean(), left.nullable() || right.nullable(), false);
    }

    private boolean comparable(FlinkSqlType left, FlinkSqlType right) {
        if (left == null || right == null) {
            return false;
        }
        if (left.isNumeric() && right.isNumeric()) {
            return true;
        }
        if (left.isString() && right.isString()) {
            return true;
        }
        return left.isBoolean() && right.isBoolean();
    }

    private Inferred isNull(FlinkSqlExpression expression, String scope) {
        Inferred operand = analyze(expression.left(), scope);
        if (operand == null) {
            return null;
        }
        return new Inferred(FlinkSqlType.ofBoolean(), false, false);
    }

    private Inferred caseWhen(FlinkSqlExpression expression, String scope) {
        List<Inferred> results = new ArrayList<>();
        for (FlinkSqlExpression.When when : expression.whens()) {
            Inferred condition = analyze(when.condition(), scope);
            if (condition != null) {
                requireBoolean(condition, scope, when.condition().position(), "CASE WHEN");
            }
            Inferred result = analyze(when.result(), scope);
            if (result != null) {
                results.add(result);
            }
        }
        if (expression.elseExpression() != null) {
            Inferred otherwise = analyze(expression.elseExpression(), scope);
            if (otherwise != null) {
                results.add(otherwise);
            }
        }
        Inferred common = commonType(results, scope, expression.position());
        if (common == null) {
            return null;
        }
        boolean nullable = common.nullable() || expression.elseExpression() == null;
        for (Inferred result : results) {
            nullable |= result.nullable();
        }
        return new Inferred(common.type(), nullable, common.nullLiteral());
    }

    private Inferred commonType(List<Inferred> values, String scope, int position) {
        List<Inferred> nonNull = values.stream().filter(value -> !value.nullLiteral()).toList();
        if (nonNull.isEmpty()) {
            return new Inferred(null, true, true);
        }
        boolean allDecimalOrNumeric = nonNull.stream().allMatch(value ->
                value.type() != null && value.type().isNumeric());
        if (allDecimalOrNumeric) {
            boolean anyDecimal = nonNull.stream().anyMatch(value ->
                    value.type().kind() == FlinkSqlType.Kind.DECIMAL);
            if (!anyDecimal) {
                boolean anyBigint = nonNull.stream().anyMatch(value ->
                        value.type().kind() == FlinkSqlType.Kind.BIGINT);
                return new Inferred(anyBigint ? FlinkSqlType.ofBigint() : FlinkSqlType.ofInt(),
                        nonNull.stream().anyMatch(Inferred::nullable), false);
            }
            int maxScale = 0;
            int maxIntegerDigits = 0;
            for (Inferred value : nonNull) {
                DecimalType decimal = asDecimal(value.type());
                maxScale = Math.max(maxScale, decimal.scale());
                maxIntegerDigits = Math.max(maxIntegerDigits,
                        decimal.precision() - decimal.scale());
            }
            int precision = maxIntegerDigits + maxScale;
            if (precision > 38) {
                problems.add(new FlinkSqlProblem(FlinkSqlProblemCodes.EXPRESSION_TYPE_OVERFLOW,
                        scope, "CASE 分支的 DECIMAL 公共类型超过 38 位精度",
                        "对分支先做 CAST 到同一 DECIMAL 类型", position));
                return null;
            }
            return new Inferred(FlinkSqlType.ofDecimal(precision, maxScale),
                    nonNull.stream().anyMatch(Inferred::nullable), false);
        }
        boolean allString = nonNull.stream().allMatch(value ->
                value.type() != null && value.type().isString());
        if (allString) {
            int length = nonNull.stream().mapToInt(value -> value.type().length()).max().orElse(1);
            return new Inferred(FlinkSqlType.ofVarchar(length),
                    nonNull.stream().anyMatch(Inferred::nullable), false);
        }
        boolean allBoolean = nonNull.stream().allMatch(value ->
                value.type() != null && value.type().isBoolean());
        if (allBoolean) {
            return new Inferred(FlinkSqlType.ofBoolean(),
                    nonNull.stream().anyMatch(Inferred::nullable), false);
        }
        FlinkSqlType first = nonNull.get(0).type();
        if (nonNull.stream().allMatch(value -> first.equals(value.type()))) {
            return new Inferred(first, nonNull.stream().anyMatch(Inferred::nullable), false);
        }
        problems.add(new FlinkSqlProblem(FlinkSqlProblemCodes.TYPE_INCOMPATIBLE, scope,
                "CASE 分支类型不兼容：" + nonNull.stream().map(Inferred::sqlType)
                        .distinct().toList(),
                "让 WHEN/ELSE 分支使用同一类型，或用 CAST 显式统一类型", position));
        return null;
    }

    private Inferred cast(FlinkSqlExpression expression, String scope) {
        Inferred operand = analyze(expression.left(), scope);
        if (operand == null) {
            return null;
        }
        FlinkSqlType target = expression.castType();
        if (target == null || !target.inCapabilityList(capabilities)) {
            problems.add(new FlinkSqlProblem(FlinkSqlProblemCodes.CAST_TYPE_UNSUPPORTED, scope,
                    "CAST 目标类型不在首期能力清单：" + (target == null ? "未声明" : target.sqlType()),
                    "使用 INT / BIGINT / DECIMAL(p,s) / VARCHAR(n)", expression.position()));
            return null;
        }
        return new Inferred(target, operand.nullable(), false);
    }

    private record DecimalType(int precision, int scale) {
    }

    private static DecimalType asDecimal(FlinkSqlType type) {
        return switch (type.kind()) {
            case INT -> new DecimalType(10, 0);
            case BIGINT -> new DecimalType(19, 0);
            case DECIMAL -> new DecimalType(type.precision(), type.scale());
            default -> new DecimalType(1, 0);
        };
    }

    private Side sideOf(String alias) {
        if (alias == null) {
            return Side.NONE;
        }
        if (alias.equalsIgnoreCase(leftAlias)) {
            return Side.LEFT;
        }
        if (alias.equalsIgnoreCase(rightAlias)) {
            return Side.RIGHT;
        }
        return Side.NONE;
    }

    private static String lower(String value) {
        return value == null ? null : value.toLowerCase(Locale.ROOT);
    }
}
