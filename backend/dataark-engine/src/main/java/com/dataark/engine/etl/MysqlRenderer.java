package com.dataark.engine.etl;

import com.dataark.engine.etl.Expression.BinaryExpr;
import com.dataark.engine.etl.Expression.Call;
import com.dataark.engine.etl.Expression.CaseWhen;
import com.dataark.engine.etl.Expression.Cast;
import com.dataark.engine.etl.Expression.ColumnRef;
import com.dataark.engine.etl.Expression.Literal;
import java.math.BigDecimal;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 把规范化后的 AST 渲染成**源库 MySQL** 的 SQL 片段（补数的 SELECT、核对的期望值都用它）。
 *
 * <p>与 {@link CdcRenderer} 的差异必须显式建模，不能"看着差不多"就共用：
 * <ul>
 *   <li>列名一律反引号包裹（MySQL 的保留字、大小写敏感列名都要靠它）；</li>
 *   <li>字符串字面量除双写单引号外，反斜杠也要转义（MySQL 默认把 {@code \} 当转义符）。</li>
 * </ul>
 *
 * <p>其余语法（函数名、{@code CAST ... AS DECIMAL(p,s)}、{@code CASE WHEN}）与 CDC 侧一致——
 * 这正是"双渲染"能保证三路口径一致的原因（ADR-0061 决策 2）。
 */
public final class MysqlRenderer {

    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z0-9_$]{1,64}");

    private MysqlRenderer() {
    }

    /** 渲染单个表达式（不含 {@code SELECT}，可嵌入 WHERE 或选择列）。 */
    public static String render(Expression expression) {
        StringBuilder out = new StringBuilder(128);
        append(expression, out);
        return out.toString();
    }

    private static void append(Expression expression, StringBuilder out) {
        if (expression instanceof ColumnRef column) {
            out.append('`').append(identifier(column.name())).append('`');
            return;
        }
        if (expression instanceof Literal literal) {
            out.append(literal(literal));
            return;
        }
        if (expression instanceof Cast cast) {
            out.append("CAST(");
            append(cast.operand(), out);
            out.append(" AS ").append(mysqlCastType(cast.type())).append(')');
            return;
        }
        if (expression instanceof Call call) {
            out.append(call.function().toUpperCase(Locale.ROOT)).append('(');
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
        throw new IllegalArgumentException("MysqlRenderer 不支持的节点：" + expression.getClass().getSimpleName());
    }

    private static String literal(Literal literal) {
        if (literal.value() instanceof BigDecimal number) {
            return number.toPlainString();
        }
        // 先转义反斜杠，再双写单引号：顺序反了会把 \\' 变成 "\\" + "'"
        String escaped = literal.text().replace("\\", "\\\\").replace("'", "''");
        return "'" + escaped + "'";
    }

    /**
     * MySQL 的 {@code CAST} 目标类型名与 CDC/Calcite **不一致**（真机验证发现）：
     * MySQL 只认 {@code SIGNED} / {@code UNSIGNED} / {@code CHAR(n)} / {@code DECIMAL(p,s)}，
     * 写 {@code AS BIGINT} 会直接语法错误（ERROR 1064）；而 CDC 侧只认 {@code BIGINT} / {@code VARCHAR(n)}。
     *
     * <p>所以双渲染必须各自映射类型名——这是"同一 AST、两种方言"的具体体现，
     * 不能因为"看起来都是 SQL"就共用一份类型名。
     */
    private static String mysqlCastType(SqlType type) {
        return switch (type.kind()) {
            // MySQL 的 SIGNED 就是 64 位有符号整数，与我们的 INT/BIGINT 语义一致
            case INT, BIGINT -> "SIGNED";
            case DECIMAL -> "DECIMAL(" + type.precision() + "," + type.scale() + ")";
            case STRING -> "CHAR(" + type.precision() + ")";
            case BOOLEAN -> "SIGNED";
        };
    }

    private static String identifier(String name) {
        if (!IDENTIFIER.matcher(name).matches()) {
            throw new IllegalArgumentException(
                    "列名不满足标识符白名单（[A-Za-z0-9_$]{1,64}），不能直接拼进 SQL：" + name);
        }
        return name;
    }
}
