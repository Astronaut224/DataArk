package com.dataark.engine.etl;

import com.dataark.engine.etl.Expression.BinaryExpr;
import com.dataark.engine.etl.Expression.BinaryOperator;
import com.dataark.engine.etl.Expression.Call;
import com.dataark.engine.etl.Expression.CaseWhen;
import com.dataark.engine.etl.Expression.Cast;
import com.dataark.engine.etl.Expression.ColumnRef;
import com.dataark.engine.etl.Expression.Literal;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 受限表达式解析器：把一段**受控文本**解析成 {@link Expression} AST。
 *
 * <p>本期界面不让用户直接写文本（P5 用结构化构建器），但解析器有两个确定用途：
 * <ol>
 *   <li>测试与真实引擎验证需要"用一段文本描述期望的 AST"；</li>
 *   <li>ADR-0061 决策 1 要求**预留**受限文本入口——解析器就是那个入口，将来开放时不必另造一套。</li>
 * </ol>
 *
 * <p>支持（且仅支持）白名单语法子集：
 * <pre>
 *   列名（可带反引号） / 数值 / 字符串 / ( ) / + - * /
 *   比较 = &lt;&gt; != &lt; &lt;= &gt; &gt;=  / 逻辑 AND OR
 *   CAST(x AS DECIMAL(p,s) | INT | BIGINT | VARCHAR(n) | STRING)
 *   ROUND(x, n) / UPPER(x)
 *   CASE WHEN 条件 THEN 值 [WHEN ...] [ELSE 值] END
 * </pre>
 *
 * <p>**明确不支持**（在语法层就拒绝，避免"能解析但引擎不认"）：
 * {@code IN / NOT IN}、子查询、{@code LIKE}、注释、分号、任何白名单外函数。
 */
public final class RestrictedExpressionParser {

    /** 表达式文本长度上限：防止有人把整段 SQL 塞进来。 */
    private static final int MAX_LENGTH = 2000;

    private final List<Token> tokens;
    private int index;

    private RestrictedExpressionParser(String text) {
        this.tokens = tokenize(text);
    }

    /** 语法错误（对应 {@link TypeIssue.Issues#SYNTAX}）。 */
    public static final class SyntaxException extends RuntimeException {
        public SyntaxException(String message) {
            super(message);
        }
    }

    public static Expression parse(String text) {
        if (text == null || text.isBlank()) {
            throw new SyntaxException("表达式不能为空");
        }
        if (text.length() > MAX_LENGTH) {
            throw new SyntaxException("表达式过长（上限 " + MAX_LENGTH + " 字符）");
        }
        RestrictedExpressionParser parser = new RestrictedExpressionParser(text);
        Expression expression = parser.parseOr();
        parser.expectEnd();
        return expression;
    }

    // ---------------------------------------------------------------- 递归下降

    private Expression parseOr() {
        Expression left = parseAnd();
        while (matchKeyword("OR")) {
            left = new BinaryExpr(BinaryOperator.OR, left, parseAnd());
        }
        return left;
    }

    private Expression parseAnd() {
        Expression left = parseComparison();
        while (matchKeyword("AND")) {
            left = new BinaryExpr(BinaryOperator.AND, left, parseComparison());
        }
        return left;
    }

    private Expression parseComparison() {
        Expression left = parseAdditive();
        if (peek() instanceof Token.Symbol symbol && symbol.isComparison()) {
            index++;
            return new BinaryExpr(symbol.comparisonOperator(), left, parseAdditive());
        }
        return left;
    }

    private Expression parseAdditive() {
        Expression left = parseMultiplicative();
        while (peek() instanceof Token.Symbol symbol
                && (symbol.text().equals("+") || symbol.text().equals("-"))) {
            index++;
            BinaryOperator operator = symbol.text().equals("+") ? BinaryOperator.ADD : BinaryOperator.SUBTRACT;
            left = new BinaryExpr(operator, left, parseMultiplicative());
        }
        return left;
    }

    private Expression parseMultiplicative() {
        Expression left = parseUnary();
        while (peek() instanceof Token.Symbol symbol
                && (symbol.text().equals("*") || symbol.text().equals("/"))) {
            index++;
            BinaryOperator operator = symbol.text().equals("*") ? BinaryOperator.MULTIPLY : BinaryOperator.DIVIDE;
            left = new BinaryExpr(operator, left, parseUnary());
        }
        return left;
    }

    private Expression parseUnary() {
        if (peek() instanceof Token.Symbol symbol && (symbol.text().equals("-") || symbol.text().equals("+"))) {
            index++;
            Expression operand = parseUnary();
            if (symbol.text().equals("+")) {
                return operand;
            }
            // 负号折叠到字面量上；列取负用 0 - x（两侧语法一致，且不会引入新函数）
            if (operand instanceof Literal literal && literal.value() instanceof BigDecimal number) {
                return new Literal(number.negate());
            }
            return new BinaryExpr(BinaryOperator.SUBTRACT, Literal.of(0), operand);
        }
        return parsePrimary();
    }

    private Expression parsePrimary() {
        Token token = peek();
        if (token == null) {
            throw new SyntaxException("表达式意外结束");
        }
        if (token instanceof Token.Number number) {
            index++;
            return new Literal(number.value());
        }
        if (token instanceof Token.Str str) {
            index++;
            return Literal.of(str.value());
        }
        if (token instanceof Token.Identifier identifier) {
            index++;
            String name = identifier.value();
            String upper = name.toUpperCase(Locale.ROOT);
            if (upper.equals("CASE")) {
                return parseCase();
            }
            if (upper.equals("CAST")) {
                return parseCast();
            }
            if (upper.equals("IN") || upper.equals("NOT") || upper.equals("LIKE") || upper.equals("SELECT")) {
                throw new SyntaxException("不支持 " + upper + "：白名单只允许列、字面量、ROUND/UPPER、CAST、CASE 与算术比较");
            }
            if (peek() instanceof Token.Symbol symbol && symbol.text().equals("(")) {
                return parseCall(name);
            }
            return new ColumnRef(name);
        }
        if (token instanceof Token.Symbol symbol && symbol.text().equals("(")) {
            index++;
            Expression inner = parseOr();
            expectSymbol(")");
            return inner;
        }
        throw new SyntaxException("无法解析的记号：" + token);
    }

    private Expression parseCall(String name) {
        String upper = name.toUpperCase(Locale.ROOT);
        // 白名单校验留给 TypeChecker（那里有统一文案）；这里只拒绝明显不是函数调用的写法
        expectSymbol("(");
        List<Expression> arguments = new ArrayList<>();
        if (!(peek() instanceof Token.Symbol close) || !close.text().equals(")")) {
            arguments.add(parseOr());
            while (peek() instanceof Token.Symbol comma && comma.text().equals(",")) {
                index++;
                arguments.add(parseOr());
            }
        }
        expectSymbol(")");
        return new Call(upper, arguments);
    }

    private Expression parseCast() {
        expectSymbol("(");
        Expression operand = parseOr();
        expectKeyword("AS");
        SqlType type = parseType();
        expectSymbol(")");
        return new Cast(operand, type);
    }

    private SqlType parseType() {
        Token token = next();
        if (!(token instanceof Token.Identifier identifier)) {
            throw new SyntaxException("CAST 的目标类型缺失");
        }
        String name = identifier.value().toUpperCase(Locale.ROOT);
        return switch (name) {
            case "INT" -> SqlType.intType();
            case "BIGINT" -> SqlType.bigint();
            case "STRING", "VARCHAR" -> {
                if (peek() instanceof Token.Symbol symbol && symbol.text().equals("(")) {
                    index++;
                    int length = readPositiveInt("VARCHAR 长度");
                    expectSymbol(")");
                    yield SqlType.string(length);
                }
                yield SqlType.string(255);
            }
            case "DECIMAL", "NUMERIC" -> {
                expectSymbol("(");
                int precision = readPositiveInt("DECIMAL 精度");
                expectSymbol(",");
                int scale = readNonNegativeInt("DECIMAL 小数位");
                expectSymbol(")");
                yield SqlType.decimal(precision, scale);
            }
            default -> throw new SyntaxException("不支持的目标类型：" + name
                    + "（只允许 INT / BIGINT / DECIMAL(p,s) / VARCHAR(n)）");
        };
    }

    private Expression parseCase() {
        List<CaseWhen.Branch> branches = new ArrayList<>();
        while (matchKeyword("WHEN")) {
            Expression condition = parseOr();
            expectKeyword("THEN");
            Expression result = parseOr();
            branches.add(new CaseWhen.Branch(condition, result));
        }
        if (branches.isEmpty()) {
            throw new SyntaxException("CASE 至少需要一个 WHEN 分支");
        }
        Expression otherwise = null;
        if (matchKeyword("ELSE")) {
            otherwise = parseOr();
        }
        expectKeyword("END");
        return new CaseWhen(branches, otherwise);
    }

    // ---------------------------------------------------------------- 词法

    /** 词法单元。 */
    private sealed interface Token permits Token.Number, Token.Str, Token.Identifier, Token.Symbol {
        record Number(BigDecimal value) implements Token {
        }

        record Str(String value) implements Token {
        }

        record Identifier(String value) implements Token {
        }

        record Symbol(String text) implements Token {
            boolean isComparison() {
                return switch (text) {
                    case "=", "<>", "!=", "<", "<=", ">", ">=" -> true;
                    default -> false;
                };
            }

            BinaryOperator comparisonOperator() {
                return switch (text) {
                    case "=" -> BinaryOperator.EQ;
                    case "<>", "!=" -> BinaryOperator.NE;
                    case "<" -> BinaryOperator.LT;
                    case "<=" -> BinaryOperator.LE;
                    case ">" -> BinaryOperator.GT;
                    case ">=" -> BinaryOperator.GE;
                    default -> throw new SyntaxException("不是比较运算符：" + text);
                };
            }
        }
    }

    private static List<Token> tokenize(String text) {
        List<Token> tokens = new ArrayList<>();
        int i = 0;
        while (i < text.length()) {
            char c = text.charAt(i);
            if (Character.isWhitespace(c)) {
                i++;
                continue;
            }
            if (c == ';' || c == '—' || text.startsWith("--", i) || text.startsWith("/*", i)) {
                throw new SyntaxException("表达式里不允许注释或分号");
            }
            if (c == '\'') {
                StringBuilder value = new StringBuilder();
                i++;
                boolean closed = false;
                while (i < text.length()) {
                    char ch = text.charAt(i);
                    if (ch == '\'') {
                        if (i + 1 < text.length() && text.charAt(i + 1) == '\'') {
                            value.append('\'');
                            i += 2;
                            continue;
                        }
                        i++;
                        closed = true;
                        break;
                    }
                    value.append(ch);
                    i++;
                }
                if (!closed) {
                    throw new SyntaxException("字符串字面量没有闭合");
                }
                tokens.add(new Token.Str(value.toString()));
                continue;
            }
            if (c == '`') {
                int end = text.indexOf('`', i + 1);
                if (end < 0) {
                    throw new SyntaxException("反引号没有闭合");
                }
                tokens.add(new Token.Identifier(text.substring(i + 1, end)));
                i = end + 1;
                continue;
            }
            if (Character.isDigit(c)) {
                int start = i;
                while (i < text.length() && (Character.isDigit(text.charAt(i)) || text.charAt(i) == '.')) {
                    i++;
                }
                String number = text.substring(start, i);
                if (number.chars().filter(ch -> ch == '.').count() > 1) {
                    throw new SyntaxException("数值格式非法：" + number);
                }
                tokens.add(new Token.Number(new BigDecimal(number)));
                continue;
            }
            if (Character.isLetter(c) || c == '_' || c == '$') {
                int start = i;
                while (i < text.length()
                        && (Character.isLetterOrDigit(text.charAt(i)) || text.charAt(i) == '_' || text.charAt(i) == '$')) {
                    i++;
                }
                tokens.add(new Token.Identifier(text.substring(start, i)));
                continue;
            }
            String two = i + 1 < text.length() ? text.substring(i, i + 2) : "";
            if (two.equals("<>") || two.equals("<=") || two.equals(">=") || two.equals("!=")) {
                tokens.add(new Token.Symbol(two));
                i += 2;
                continue;
            }
            if ("()+-*/,<=>".indexOf(c) >= 0) {
                tokens.add(new Token.Symbol(String.valueOf(c)));
                i++;
                continue;
            }
            throw new SyntaxException("无法识别的字符：" + c);
        }
        return tokens;
    }

    // ---------------------------------------------------------------- 辅助

    private Token peek() {
        return index < tokens.size() ? tokens.get(index) : null;
    }

    private Token next() {
        Token token = peek();
        if (token == null) {
            throw new SyntaxException("表达式意外结束");
        }
        index++;
        return token;
    }

    private boolean matchKeyword(String keyword) {
        if (peek() instanceof Token.Identifier identifier
                && identifier.value().equalsIgnoreCase(keyword)) {
            index++;
            return true;
        }
        return false;
    }

    private void expectKeyword(String keyword) {
        if (!matchKeyword(keyword)) {
            throw new SyntaxException("缺少关键字 " + keyword);
        }
    }

    private void expectSymbol(String symbol) {
        if (peek() instanceof Token.Symbol token && token.text().equals(symbol)) {
            index++;
            return;
        }
        throw new SyntaxException("缺少符号 " + symbol);
    }

    private void expectEnd() {
        if (peek() != null) {
            throw new SyntaxException("表达式末尾有多余内容：" + peek());
        }
    }

    private int readPositiveInt(String label) {
        int value = readNonNegativeInt(label);
        if (value <= 0) {
            throw new SyntaxException(label + "必须大于 0");
        }
        return value;
    }

    private int readNonNegativeInt(String label) {
        Token token = next();
        if (!(token instanceof Token.Number number)) {
            throw new SyntaxException(label + "必须是整数");
        }
        try {
            int value = number.value().intValueExact();
            if (value < 0) {
                throw new SyntaxException(label + "不能为负");
            }
            return value;
        } catch (ArithmeticException e) {
            throw new SyntaxException(label + "必须是整数");
        }
    }
}
