package com.dataark.engine.etl;

import com.dataark.engine.etl.Expression.BinaryExpr;
import com.dataark.engine.etl.Expression.BinaryOperator;
import com.dataark.engine.etl.Expression.Call;
import com.dataark.engine.etl.Expression.CaseWhen;
import com.dataark.engine.etl.Expression.Cast;
import com.dataark.engine.etl.Expression.ColumnRef;
import com.dataark.engine.etl.Expression.Literal;
import com.dataark.engine.etl.FunctionRegistry.ArgKind;
import com.dataark.engine.etl.FunctionRegistry.FunctionSpec;
import com.dataark.engine.etl.TypeIssue.Issues;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 受限表达式的类型推断与安全校验，并输出**规范化后的 AST**（显式 CAST 已插入）。
 *
 * <p>设计原则（ADR-0061 决策 3/9/14）：
 * <ul>
 *   <li>**逐层递归**：每个子表达式先得出"结果类型"，再作为父节点的输入；</li>
 *   <li>**显式 CAST**：两侧类型不同就插 {@link Cast}，不依赖引擎的隐式提升；</li>
 *   <li>**只加宽不缩窄**：自动插入的 CAST 只允许无损方向；用户显式写窄类型要显式确认；</li>
 *   <li>**未验证即拒绝**：可空列算术、裸除法、未验证的除法组合，默认一律拒绝。</li>
 * </ul>
 *
 * <p>校验**一次收集全部问题**再返回，便于界面一次性提示。
 */
public final class TypeChecker {

    private final Map<String, EtlColumn> sourceColumns;
    private final ValidationOptions options;

    /**
     * 当前正在推断的 ROUND 的小数位。
     *
     * <p>除法是否"已验证"取决于 ROUND 的 n（组合 = 操作数类型 + n），而 ROUND 的 n 在推断其第一个
     * 参数之前就能确定，所以这里用"进入 ROUND 时设置、离开时恢复"的方式传给除法校验。
     * 嵌套 ROUND 时内层覆盖外层，退出后恢复——不会串味。
     */
    private Integer activeRoundScale;

    public TypeChecker(List<EtlColumn> sourceColumns, ValidationOptions options) {
        Map<String, EtlColumn> map = new LinkedHashMap<>();
        for (EtlColumn column : sourceColumns) {
            map.put(column.name(), column);
        }
        this.sourceColumns = Map.copyOf(map);
        this.options = options == null ? ValidationOptions.strict() : options;
    }

    /**
     * 校验结果：{@code typed} 为规范化后的 AST（有错误时为 {@code null}）。
     *
     * @param issues 全部问题（空表示通过）
     * @param typed  规范化结果
     */
    public record Result(List<TypeIssue> issues, Typed typed) {

        public boolean ok() {
            return issues.isEmpty() && typed != null;
        }

        public List<String> codes() {
            return issues.stream().map(TypeIssue::code).toList();
        }
    }

    /** 规范化后的表达式与其结果类型。 */
    public record Typed(Expression expression, SqlType type, boolean nullable) {
    }

    public Result check(Expression expression) {
        List<TypeIssue> issues = new ArrayList<>();
        Typed typed = infer(expression, issues, false);
        if (!issues.isEmpty()) {
            return new Result(List.copyOf(issues), null);
        }
        return new Result(List.of(), typed);
    }

    /**
     * 在目标列上做容量/可空性校验；返回新增的问题（不改动 {@code typed}）。
     *
     * @param typed  已通过 {@link #check} 的结果
     * @param target 目标列（预建表为准，见 ADR-0061 决策 7）
     */
    public List<TypeIssue> checkTarget(Typed typed, EtlColumn target) {
        List<TypeIssue> issues = new ArrayList<>();
        if (typed == null) {
            return issues;
        }
        if (!SqlType.canHold(target.type(), typed.type())) {
            issues.add(new TypeIssue(Issues.TARGET_CAPACITY,
                    "表达式结果类型 " + typed.type().sqlName() + " 放不进目标列 " + target.name()
                            + "（" + target.type().sqlName() + "）：请放宽目标列，或在表达式里显式 CAST 并确认精度"));
        }
        if (typed.nullable() && !target.nullable()) {
            issues.add(new TypeIssue(Issues.CASE_MAY_BE_NULL,
                    "表达式可能返回 NULL（缺 ELSE 分支或可空输入），但目标列 " + target.name() + " 不允许 NULL"));
        }
        return issues;
    }

    // ---------------------------------------------------------------- 递归推断

    /**
     * @param guardedByRound 当前节点是否**直接**处在 ROUND 的第一个参数位置——
     *                       除法只允许出现在这里（实测裸除法的 scale 与 MySQL 不一致）
     */
    private Typed infer(Expression expression, List<TypeIssue> issues, boolean guardedByRound) {
        if (expression instanceof ColumnRef columnRef) {
            EtlColumn column = sourceColumns.get(columnRef.name());
            if (column == null) {
                issues.add(new TypeIssue(Issues.UNKNOWN_COLUMN,
                        "源表里没有列 `" + columnRef.name() + "`；可用列：" + String.join(", ", sourceColumns.keySet())));
                return null;
            }
            return new Typed(columnRef, column.type(), column.nullable());
        }

        if (expression instanceof Literal literal) {
            return inferLiteral(literal, issues);
        }

        if (expression instanceof Cast cast) {
            return inferCast(cast, issues);
        }

        if (expression instanceof Call call) {
            return inferCall(call, issues);
        }

        if (expression instanceof BinaryExpr binary) {
            return inferBinary(binary, issues, guardedByRound);
        }

        if (expression instanceof CaseWhen caseWhen) {
            return inferCase(caseWhen, issues);
        }

        issues.add(new TypeIssue(Issues.SYNTAX, "不支持的表达式节点：" + expression.getClass().getSimpleName()));
        return null;
    }

    private Typed inferLiteral(Literal literal, List<TypeIssue> issues) {
        if (literal.value() instanceof String) {
            return new Typed(literal, SqlType.string(literal.text().length()), false);
        }
        BigDecimal value = literal.numeric();
        if (value.scale() <= 0) {
            // 整数常量：按数值大小选 INT/BIGINT，避免"小常量被当成 BIGINT 把整列抬宽"
            try {
                long asLong = value.longValueExact();
                if (asLong >= Integer.MIN_VALUE && asLong <= Integer.MAX_VALUE) {
                    return new Typed(literal, SqlType.intType(), false);
                }
                return new Typed(literal, SqlType.bigint(), false);
            } catch (ArithmeticException e) {
                issues.add(new TypeIssue(Issues.CONSTANT_OVERFLOW,
                        "整数字面量 " + value.toPlainString() + " 超出 BIGINT 范围"));
                return null;
            }
        }
        int precision = value.precision();
        int scale = value.scale();
        if (precision > 38) {
            issues.add(new TypeIssue(Issues.CONSTANT_OVERFLOW,
                    "小数字面量 " + value.toPlainString() + " 超出 DECIMAL(38) 可表示范围"));
            return null;
        }
        return new Typed(literal, SqlType.decimal(Math.max(precision, scale + 1), scale), false);
    }

    private Typed inferCast(Cast cast, List<TypeIssue> issues) {
        SqlType target = cast.type();
        if (target.kind() == SqlType.Kind.BOOLEAN) {
            issues.add(new TypeIssue(Issues.CAST_TYPE_NOT_ALLOWED,
                    "不允许 CAST 到 BOOLEAN；比较结果本身即可作为条件使用"));
            return null;
        }
        Typed operand = infer(cast.operand(), issues, false);
        if (operand == null) {
            return null;
        }
        if (!castAllowed(operand.type(), target)) {
            // 数值 → 字符串单独给更准确的提示：两侧格式化规则不同（小数位、E 记数法），不是"类型不合法"
            if (target.isString() && operand.type().isNumeric()) {
                issues.add(new TypeIssue(Issues.CAST_TYPE_NOT_ALLOWED,
                        "数值 CAST 成字符串两侧格式化规则不一致（未验证），本期不支持；请改用字符串列"));
                return null;
            }
            issues.add(new TypeIssue(Issues.CAST_TYPE_NOT_ALLOWED,
                    "不允许把 " + operand.type().sqlName() + " CAST 成 " + target.sqlName()
                            + "：只允许数值之间、字符串到字符串"));
            return null;
        }
        if (!SqlType.canHold(target, operand.type()) && !options.allowNarrowingCast()) {
            issues.add(new TypeIssue(Issues.CAST_LOSES_PRECISION,
                    "CAST 到 " + target.sqlName() + " 会丢失精度或长度（源类型 " + operand.type().sqlName()
                            + "）；确实需要请显式确认（会记审计）"));
            return null;
        }
        return new Typed(new Cast(operand.expression(), target), target, operand.nullable());
    }

    private boolean castAllowed(SqlType from, SqlType to) {
        if (from.equals(to)) {
            return true;
        }
        if (from.isNumeric() && to.isNumeric()) {
            return true;
        }
        return from.isString() && to.isString();
    }

    private Typed inferCall(Call call, List<TypeIssue> issues) {
        Optional<FunctionSpec> found = FunctionRegistry.find(call.function());
        if (found.isEmpty()) {
            issues.add(new TypeIssue(Issues.FUNCTION_NOT_ALLOWED,
                    "函数 " + call.function() + " 不在白名单 V1（允许：" 
                            + String.join(" / ", FunctionRegistry.allowedNames()) + "）；"
                            + "如需更多函数请等语义矩阵验证后再开放"));
            return null;
        }
        FunctionSpec spec = found.get();
        if (call.arguments().size() != spec.arity()) {
            issues.add(new TypeIssue(Issues.ARITY_MISMATCH,
                    spec.name() + " 需要 " + spec.arity() + " 个参数，实际 " + call.arguments().size() + " 个"));
            return null;
        }
        boolean roundGuard = "ROUND".equals(spec.name());
        // ROUND 的小数位要先解析出来：除法是否属于"已验证组合"取决于它
        Integer roundScale = null;
        if (roundGuard) {
            roundScale = resolveRoundScale(call, issues);
            if (roundScale == null) {
                return null;
            }
        }
        List<Typed> typedArgs = new ArrayList<>();
        Integer previousRoundScale = activeRoundScale;
        if (roundGuard) {
            activeRoundScale = roundScale;
        }
        try {
            for (int i = 0; i < spec.arity(); i++) {
                ArgKind kind = spec.kinds().get(i);
                Expression argument = call.arguments().get(i);
                // ROUND 的第一个参数位置是**唯一**允许出现除法的位置
                Typed typed = infer(argument, issues, roundGuard && i == 0);
                if (typed == null) {
                    return null;
                }
                typedArgs.add(typed);
                if (kind == ArgKind.NUMERIC && !typed.type().isNumeric()) {
                    issues.add(new TypeIssue(Issues.ARGUMENT_TYPE,
                            spec.name() + " 的第 " + (i + 1) + " 个参数需要数值，实际 " + typed.type().sqlName()));
                    return null;
                }
                if (kind == ArgKind.STRING && !typed.type().isString()) {
                    issues.add(new TypeIssue(Issues.ARGUMENT_TYPE,
                            spec.name() + " 的第 " + (i + 1) + " 个参数需要字符串，实际 " + typed.type().sqlName()));
                    return null;
                }
            }
        } finally {
            activeRoundScale = previousRoundScale;
        }
        // 用**规范化后**的参数重建 Call：直接返回原始 call 会把插入的 CAST 丢掉
        // （这也意味着渲染器拿到的是未规范化的 AST，等于校验白做了）
        List<Expression> normalizedArgs = typedArgs.stream().map(Typed::expression).toList();
        Call normalized = new Call(spec.name(), normalizedArgs);
        return switch (spec.name()) {
            case "ROUND" -> inferRound(normalized, typedArgs, roundScale, issues);
            case "UPPER" -> inferUpper(normalized, typedArgs);
            default -> {
                issues.add(new TypeIssue(Issues.FUNCTION_NOT_ALLOWED, "函数 " + spec.name() + " 没有实现类型推断"));
                yield null;
            }
        };
    }

    /** 解析并校验 ROUND 的小数位字面量；非法时记问题并返回 {@code null}。 */
    private Integer resolveRoundScale(Call call, List<TypeIssue> issues) {
        Expression scaleArgument = call.arguments().get(1);
        if (!(scaleArgument instanceof Literal literal) || !(literal.value() instanceof BigDecimal scaleValue)) {
            issues.add(new TypeIssue(Issues.ARGUMENT_TYPE,
                    "ROUND 的小数位数必须是字面量整数（不接受列或表达式）：两侧对非常量 scale 的行为未验证"));
            return null;
        }
        int scale;
        try {
            scale = scaleValue.intValueExact();
        } catch (ArithmeticException e) {
            issues.add(new TypeIssue(Issues.ARGUMENT_TYPE, "ROUND 的小数位数必须是整数"));
            return null;
        }
        if (scale < 0 || scale > 18) {
            issues.add(new TypeIssue(Issues.ARGUMENT_TYPE, "ROUND 的小数位数必须在 0-18 之间，实际 " + scale));
            return null;
        }
        return scale;
    }

    private Typed inferRound(Call call, List<Typed> args, int scale, List<TypeIssue> issues) {
        Typed value = args.get(0);
        if (value.type().isInteger()) {
            if (scale != 0) {
                issues.add(new TypeIssue(Issues.ARGUMENT_TYPE,
                        "整数列做 ROUND 时小数位必须为 0（整数没有小数位可舍入）"));
                return null;
            }
            return new Typed(call, value.type(), value.nullable());
        }
        // DECIMAL(p,s) → ROUND(x, n)，按 MySQL 的口径：
        //   n <= s：precision 不变、只改 scale（缩小 scale 正好腾出进位需要的整数位，
        //           例如 99999999.99 → 100000000.0 用 DECIMAL(10,1) 装得下）
        //   n >  s：整数位不变、精度按 (p - s) + n 扩展
        int integerDigits = value.type().precision() - value.type().scale();
        int precision = Math.max(value.type().precision(), integerDigits + scale);
        if (precision > 38) {
            issues.add(new TypeIssue(Issues.TARGET_CAPACITY,
                    "ROUND 结果需要 DECIMAL(" + precision + "," + scale + ")，超出 38 位"));
            return null;
        }
        SqlType result = SqlType.decimal(Math.max(precision, scale + 1), scale);
        return new Typed(call, result, value.nullable());
    }

    private Typed inferUpper(Call call, List<Typed> args) {
        Typed value = args.get(0);
        return new Typed(call, value.type(), value.nullable());
    }

    private Typed inferBinary(BinaryExpr binary, List<TypeIssue> issues, boolean guardedByRound) {
        BinaryOperator operator = binary.operator();
        if (operator.isArithmetic()) {
            return inferArithmetic(binary, issues, guardedByRound);
        }
        if (operator.isComparison()) {
            return inferComparison(binary, issues);
        }
        return inferLogical(binary, issues);
    }

    private Typed inferArithmetic(BinaryExpr binary, List<TypeIssue> issues, boolean guardedByRound) {
        Typed left = infer(binary.left(), issues, false);
        Typed right = infer(binary.right(), issues, false);
        if (left == null || right == null) {
            return null;
        }
        if (!left.type().isNumeric() || !right.type().isNumeric()) {
            issues.add(new TypeIssue(Issues.ARITHMETIC_NOT_NUMERIC,
                    "算术运算两侧都必须是数值，实际 " + left.type().sqlName() + " " + binary.operator().symbol()
                            + " " + right.type().sqlName()));
            return null;
        }
        if (!options.allowNullableArithmetic() && (left.nullable() || right.nullable())) {
            String column = left.nullable() ? describe(left.expression()) : describe(right.expression());
            issues.add(new TypeIssue(Issues.NULLABLE_ARITHMETIC,
                    "可空列 " + column + " 参与算术会在 NULL 行抛 NullPointerException 打死作业（已实测）；"
                            + "请改用非空列，或由业务确认后显式开启（CDC 没有 COALESCE 语义保证）"));
            return null;
        }

        if (binary.operator() == BinaryOperator.DIVIDE) {
            return inferDivision(binary, left, right, issues, guardedByRound);
        }

        SqlType common = commonArithmeticType(left, right, issues);
        if (common == null) {
            return null;
        }
        Expression leftExpr = castTo(left.expression(), left.type(), common);
        Expression rightExpr = castTo(right.expression(), right.type(), common);
        SqlType result = resultTypeOfArithmetic(binary.operator(), common,
                isNumericLiteral(binary.left()), isNumericLiteral(binary.right()), issues);
        if (result == null) {
            return null;
        }
        return new Typed(new BinaryExpr(binary.operator(), leftExpr, rightExpr), result, false);
    }

    /**
     * 算术的公共类型。
     *
     * <p>关键规则：**字面量适配另一侧的类型**，而不是让整列跟着变宽。
     * 否则 {@code DECIMAL(12,4) / 2} 会因为 2 是 INT 被提升成 {@code DECIMAL(14,4)}，
     * 既对不上"已验证除法组合"，也会把结果类型抬得比目标列宽。
     * 只有字面量放不进另一侧时才退化为常规加宽。
     */
    private SqlType commonArithmeticType(Typed left, Typed right, List<TypeIssue> issues) {
        // 整数提升优先于"字面量适配"：qty + 1 必须是 BIGINT，
        // 否则会退化成 Java int 语义（实测 2000000000*2 回绕成 -294967296）
        if (left.type().isInteger() && right.type().isInteger()) {
            return SqlType.bigint();
        }
        boolean leftLiteral = isNumericLiteral(left.expression());
        boolean rightLiteral = isNumericLiteral(right.expression());
        // 字面量按**实际数值**判断能否装进另一侧，而不是按 INT 的 10 位宽度：
        // 否则 `DECIMAL(12,4) / 2` 会因 "2 是 INT（10 位）" 被抬宽到 DECIMAL(14,4)
        if (leftLiteral && !rightLiteral && literalFits((Literal) left.expression(), right.type())) {
            return right.type();
        }
        if (rightLiteral && !leftLiteral && literalFits((Literal) right.expression(), left.type())) {
            return left.type();
        }
        return widenForArithmetic(left.type(), right.type(), issues);
    }

    /** 数值字面量能否无损放进目标类型（按字面量的实际整数位与小数位判断）。 */
    private static boolean literalFits(Literal literal, SqlType target) {
        if (!(literal.value() instanceof BigDecimal number)) {
            return false;
        }
        if (target.isInteger()) {
            if (number.scale() > 0 && number.stripTrailingZeros().scale() > 0) {
                return false;
            }
            try {
                number.longValueExact();
            } catch (ArithmeticException e) {
                return false;
            }
            return target.kind() == SqlType.Kind.BIGINT
                    || (number.longValue() >= Integer.MIN_VALUE && number.longValue() <= Integer.MAX_VALUE);
        }
        if (!target.isDecimal()) {
            return false;
        }
        BigDecimal normalized = number.stripTrailingZeros();
        int scale = Math.max(0, normalized.scale());
        int integerDigits = Math.max(0, normalized.precision() - scale);
        return scale <= target.scale() && integerDigits <= (target.precision() - target.scale());
    }

    private static boolean isNumericLiteral(Expression expression) {
        return expression instanceof Literal literal && literal.value() instanceof BigDecimal;
    }

    /**
     * 除法：必须包在 {@code ROUND} 里、除数必须是**非零字面量**（默认），
     * 且该参数组合必须出现在"已验证组合"表里。
     */
    private Typed inferDivision(BinaryExpr binary, Typed left, Typed right,
                                List<TypeIssue> issues, boolean guardedByRound) {
        if (!guardedByRound) {
            issues.add(new TypeIssue(Issues.DIVISION_NOT_ROUNDED,
                    "裸除法两侧的 scale 与 MySQL 不一致（实测：CDC 按 0 或 4 位取整）；"
                            + "请写成 ROUND(被除数 / 除数, n) 并显式给出小数位"));
            return null;
        }
        Expression divisor = binary.right();
        if (divisor instanceof Literal literal && literal.value() instanceof BigDecimal value) {
            if (value.compareTo(BigDecimal.ZERO) == 0) {
                issues.add(new TypeIssue(Issues.DIVISION_BY_ZERO,
                        "除数是字面量 0，会抛 ArithmeticException 打死作业（MySQL 返回 NULL）"));
                return null;
            }
        } else if (!options.allowNonLiteralDivisor()) {
            issues.add(new TypeIssue(Issues.DIVISION_DIVISOR_UNGUARDED,
                    "除数不是非零字面量，无法保证不为 0（CDC 除零会抛异常打死作业）；"
                            + "请改用常量除数，或由业务确认风险后显式开启"));
            return null;
        }

        SqlType common = commonArithmeticType(left, right, issues);
        if (common == null) {
            return null;
        }
        int roundScale = activeRoundScale == null ? -1 : activeRoundScale;
        if (!DivisionSupport.isVerified(common, roundScale)) {
            issues.add(new TypeIssue(Issues.DIVISION_COMBINATION_UNVERIFIED,
                    "除法组合 " + common.sqlName() + " + ROUND(_, " + (roundScale < 0 ? "?" : roundScale)
                            + ") 尚未经真实引擎验证（CDC 与 MySQL 的 scale 规则不同）；已验证组合："
                            + DivisionSupport.describe()));
            return null;
        }
        Expression leftExpr = castTo(left.expression(), left.type(), common);
        Expression rightExpr = castTo(right.expression(), right.type(), common);
        // 除法本身的"结果类型"只用于 ROUND 推断：按操作数 scale 保留
        return new Typed(new BinaryExpr(BinaryOperator.DIVIDE, leftExpr, rightExpr), common, false);
    }

    private SqlType widenForArithmetic(SqlType left, SqlType right, List<TypeIssue> issues) {
        try {
            return SqlType.widenNumeric(left, right);
        } catch (IllegalArgumentException e) {
            issues.add(new TypeIssue(Issues.ARITHMETIC_NOT_NUMERIC, e.getMessage()));
            return null;
        }
    }

    /**
     * 算术结果类型。
     *
     * @param leftLiteral  左操作数是否是数值字面量（字面量没有"列的精度"，不能按它的 scale 翻倍）
     * @param rightLiteral 右操作数是否是数值字面量
     */
    private SqlType resultTypeOfArithmetic(BinaryOperator operator, SqlType common,
                                           boolean leftLiteral, boolean rightLiteral,
                                           List<TypeIssue> issues) {
        if (common.isInteger()) {
            // 整数加/减/乘统一按 BIGINT 收口（乘法必然放大位数，加减可能进位）
            return SqlType.bigint();
        }
        if (operator != BinaryOperator.MULTIPLY) {
            // 加/减：唯一的变化是**进位**——99999999.99 + 0.01 需要多一位整数位
            int integerDigits = common.precision() - common.scale();
            int precision = Math.min(38, integerDigits + 1 + common.scale());
            return SqlType.decimal(precision, common.scale());
        }
        // 乘法：列与列 → scale 相加；含字面量 → 字面量的 scale 为 0，不叠加
        boolean bothColumns = !leftLiteral && !rightLiteral;
        int scale = bothColumns ? Math.min(38, common.scale() * 2) : common.scale();
        int integerDigits = bothColumns
                ? (common.precision() - common.scale()) * 2
                : (common.precision() - common.scale()) + 1;
        int precision = integerDigits + scale;
        if (precision > 38) {
            // 不能静默截断：让调用方显式 CAST 或放宽目标列
            precision = 38;
            if (integerDigits + scale > 38) {
                issues.add(new TypeIssue(Issues.TARGET_CAPACITY,
                        "乘法结果需要 " + (integerDigits + scale) + " 位有效数字，超出 DECIMAL 上限 38；"
                                + "请先缩小操作数范围（例如 CAST 到较小精度）"));
                return null;
            }
        }
        return SqlType.decimal(Math.max(precision, scale + 1), scale);
    }

    private Typed inferComparison(BinaryExpr binary, List<TypeIssue> issues) {
        Typed left = infer(binary.left(), issues, false);
        Typed right = infer(binary.right(), issues, false);
        if (left == null || right == null) {
            return null;
        }
        if (!SqlType.comparable(left.type(), right.type())) {
            issues.add(new TypeIssue(Issues.COMPARISON_TYPE,
                    "比较两侧类型不可比：" + left.type().sqlName() + " " + binary.operator().symbol()
                            + " " + right.type().sqlName()));
            return null;
        }
        if (!options.allowNullableComparison() && (left.nullable() || right.nullable())) {
            String column = left.nullable() ? describe(left.expression()) : describe(right.expression());
            issues.add(new TypeIssue(Issues.NULLABLE_COMPARISON,
                    "可空列 " + column + " 参与比较在 NULL 行的行为尚未验证（CDC 可能抛 NPE）；"
                            + "请先确认该列非空，或等 P1 验证结论"));
            return null;
        }
        SqlType common = left.type();
        if (left.type().isNumeric() && right.type().isNumeric()) {
            common = widenForArithmetic(left.type(), right.type(), issues);
            if (common == null) {
                return null;
            }
        }
        return new Typed(new BinaryExpr(binary.operator(),
                castTo(left.expression(), left.type(), common),
                castTo(right.expression(), right.type(), common)), SqlType.bool(), false);
    }

    private Typed inferLogical(BinaryExpr binary, List<TypeIssue> issues) {
        Typed left = infer(binary.left(), issues, false);
        Typed right = infer(binary.right(), issues, false);
        if (left == null || right == null) {
            return null;
        }
        if (left.type().kind() != SqlType.Kind.BOOLEAN || right.type().kind() != SqlType.Kind.BOOLEAN) {
            issues.add(new TypeIssue(Issues.LOGICAL_NOT_BOOLEAN,
                    binary.operator().symbol() + " 两侧必须是布尔条件"));
            return null;
        }
        return new Typed(binary, SqlType.bool(), false);
    }

    private Typed inferCase(CaseWhen caseWhen, List<TypeIssue> issues) {
        List<Typed> results = new ArrayList<>();
        for (CaseWhen.Branch branch : caseWhen.branches()) {
            Typed condition = infer(branch.condition(), issues, false);
            if (condition == null) {
                return null;
            }
            if (condition.type().kind() != SqlType.Kind.BOOLEAN) {
                issues.add(new TypeIssue(Issues.LOGICAL_NOT_BOOLEAN, "CASE 的 WHEN 必须是比较条件"));
                return null;
            }
            Typed result = infer(branch.result(), issues, false);
            if (result == null) {
                return null;
            }
            results.add(result);
        }
        Typed otherwise = null;
        if (caseWhen.otherwise() != null) {
            otherwise = infer(caseWhen.otherwise(), issues, false);
            if (otherwise == null) {
                return null;
            }
            results.add(otherwise);
        }

        SqlType common = unifyCaseTypes(results, issues);
        if (common == null) {
            return null;
        }
        List<CaseWhen.Branch> branches = new ArrayList<>();
        for (int i = 0; i < caseWhen.branches().size(); i++) {
            CaseWhen.Branch branch = caseWhen.branches().get(i);
            branches.add(new CaseWhen.Branch(branch.condition(),
                    castTo(results.get(i).expression(), results.get(i).type(), common)));
        }
        Expression otherwiseExpr = null;
        if (otherwise != null) {
            otherwiseExpr = castTo(otherwise.expression(), otherwise.type(), common);
        }
        boolean nullable = otherwise == null || results.stream().anyMatch(Typed::nullable);
        return new Typed(new CaseWhen(branches, otherwiseExpr), common, nullable);
    }

    private SqlType unifyCaseTypes(List<Typed> results, List<TypeIssue> issues) {
        List<SqlType> types = results.stream().map(Typed::type).toList();
        boolean allNumeric = types.stream().allMatch(SqlType::isNumeric);
        boolean allString = types.stream().allMatch(SqlType::isString);
        if (allNumeric) {
            try {
                return SqlType.commonNumeric(types);
            } catch (IllegalArgumentException e) {
                issues.add(new TypeIssue(Issues.CASE_TYPE_MISMATCH, e.getMessage()));
                return null;
            }
        }
        if (allString) {
            int maxLength = types.stream().mapToInt(SqlType::precision).max().orElse(0);
            return SqlType.string(maxLength);
        }
        if (types.stream().distinct().count() == 1) {
            return types.get(0);
        }
        issues.add(new TypeIssue(Issues.CASE_TYPE_MISMATCH,
                "CASE 各分支结果类型不一致：" + types.stream().map(SqlType::sqlName).distinct().toList()
                        + "；请显式 CAST 到同一类型"));
        return null;
    }

    /** 只在需要时插 CAST；已经是目标类型就原样返回（避免无意义的 CAST 噪声）。 */
    private static Expression castTo(Expression expression, SqlType from, SqlType to) {
        if (from.equals(to) || expression instanceof Cast cast && cast.type().equals(to)) {
            return expression;
        }
        return new Cast(expression, to);
    }

    private static String describe(Expression expression) {
        if (expression instanceof ColumnRef columnRef) {
            return "`" + columnRef.name() + "`";
        }
        return "该表达式";
    }
}
