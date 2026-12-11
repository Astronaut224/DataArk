package com.dataark.engine.etl;

import com.dataark.engine.etl.Expression.BinaryExpr;
import com.dataark.engine.etl.Expression.Call;
import com.dataark.engine.etl.Expression.CaseWhen;
import com.dataark.engine.etl.Expression.Cast;
import com.dataark.engine.etl.Expression.ColumnRef;
import com.dataark.engine.etl.Expression.Literal;
import java.math.BigDecimal;
import java.util.regex.Pattern;

/**
 * 把规范化后的 AST 渲染成 Flink CDC Pipeline {@code transform.projection / filter} 的表达式文本。
 *
 * <p>渲染目标是 **Calcite 语法**（CDC 用它解析成 Janino 脚本）：列名不加引号、函数名大写、
 * 类型名用 {@code DECIMAL(p,s)} / {@code VARCHAR(n)}。已验证可被 CDC 3.7 解析并执行的写法见
 * ETL-PLAN §5.1.1。
 *
 * <p>**只渲染、不校验**：调用方必须先过 {@link TypeChecker}。渲染器不认识的节点会抛异常，
 * 而不是悄悄输出一个"看起来像"的字符串。
 */
public final class CdcRenderer {

    /** 与 {@code TaskSpecValidator} 一致的标识符白名单：只有这类列名可以直接拼进表达式。 */
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z0-9_$]{1,64}");

    private CdcRenderer() {
    }

    /** 渲染单个表达式。 */
    public static String render(Expression expression) {
        StringBuilder out = new StringBuilder(128);
        append(expression, out);
        return out.toString();
    }

    private static void append(Expression expression, StringBuilder out) {
        if (expression instanceof ColumnRef column) {
            out.append(identifier(column.name()));
            return;
        }
        if (expression instanceof Literal literal) {
            out.append(literal(literal));
            return;
        }
        if (expression instanceof Cast cast) {
            out.append("CAST(");
            append(cast.operand(), out);
            out.append(" AS ").append(cast.type().sqlName()).append(')');
            return;
        }
        if (expression instanceof Call call) {
            out.append(call.function().toUpperCase(java.util.Locale.ROOT)).append('(');
            for (int i = 0; i < call.arguments().size(); i++) {
                if (i > 0) {
                    out.append(", ");
                }
                append(call.arguments().get(i), out);
            }
            out.append(')');
            return;
        }
        if (expression instanceof BinaryExpr binary) {
            out.append('(');
            append(binary.left(), out);
            out.append(' ').append(binary.operator().symbol()).append(' ');
            append(binary.right(), out);
            out.append(')');
            return;
        }
        if (expression instanceof CaseWhen caseWhen) {
            out.append("CASE");
            for (CaseWhen.Branch branch : caseWhen.branches()) {
                out.append(" WHEN ");
                append(branch.condition(), out);
                out.append(" THEN ");
                append(branch.result(), out);
            }
            if (caseWhen.otherwise() != null) {
                out.append(" ELSE ");
                append(caseWhen.otherwise(), out);
            }
            out.append(" END");
            return;
        }
        throw new IllegalArgumentException("CdcRenderer 不支持的节点：" + expression.getClass().getSimpleName());
    }

    /** 数值用 plain string（避免科学计数法）；字符串双写单引号。 */
    private static String literal(Literal literal) {
        if (literal.value() instanceof BigDecimal number) {
            return number.toPlainString();
        }
        return "'" + literal.text().replace("'", "''") + "'";
    }

    private static String identifier(String name) {
        if (!IDENTIFIER.matcher(name).matches()) {
            throw new IllegalArgumentException(
                    "列名不满足标识符白名单（[A-Za-z0-9_$]{1,64}），不能直接拼进表达式：" + name);
        }
        return name;
    }
}
