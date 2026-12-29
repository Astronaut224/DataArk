package com.dataark.engine.flinksql;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 首期受限 SQL 解析器（独立于批次 S 的 SQL 解析器）。
 *
 * <p>R3-T01 只接受：
 * {@code SELECT 列 [AS 目标列], ... FROM 表 [AS] 别名 INNER JOIN 表 [AS] 别名 ON 别名.列 = 别名.列 [AND ...]}。
 * 表达式、WHERE、注释、多语句等由解析阶段拒绝并给出稳定问题码。
 */
final class FlinkSqlParser {

    static final int MAX_SQL_LENGTH = 8000;

    record RawTable(String database, String table, String alias, int position) {
    }

    record RawColumn(String alias, String column, int position) {
    }

    record RawJoin(RawColumn left, RawColumn right, int position) {
    }

    record RawProjection(String alias, String column, String targetAlias, int position) {
    }

    record RawQuery(RawTable left, RawTable right, List<RawJoin> joins,
                    List<RawProjection> projections) {
    }

    record Result(RawQuery query, List<FlinkSqlProblem> problems) {
    }

    private FlinkSqlParser() {
    }

    static Result parse(String sql) {
        List<FlinkSqlProblem> problems = new ArrayList<>();
        if (sql == null || sql.isBlank()) {
            problems.add(problem(FlinkSqlProblemCodes.SQL_EMPTY, "sqlText",
                    "SQL 不能为空", "填写一条两表 INNER JOIN 的 SELECT 语句", 0));
            return new Result(null, problems);
        }
        if (sql.length() > MAX_SQL_LENGTH) {
            problems.add(problem(FlinkSqlProblemCodes.SQL_TOO_LONG, "sqlText",
                    "SQL 超过 " + MAX_SQL_LENGTH + " 字符上限（当前 " + sql.length() + "）",
                    "删除不必要的内容，首期 SQL 上限为 8000 字符", MAX_SQL_LENGTH));
            return new Result(null, problems);
        }
        List<Token> tokens;
        try {
            tokens = lex(sql);
        } catch (SqlError error) {
            return new Result(null, List.of(error.toProblem()));
        }
        // 只允许末尾分号；分号出现在中间或多个分号都按多语句拒绝。
        int semicolons = 0;
        for (int i = 0; i < tokens.size() - 1; i++) {
            if (tokens.get(i).isSymbol(";")) {
                semicolons++;
                if (i != tokens.size() - 2) {
                    problems.add(problem(FlinkSqlProblemCodes.MULTI_STATEMENT, "sqlText",
                            "只允许单条 SELECT 语句，分号只能出现在末尾",
                            "删除多余语句与分号", tokens.get(i).position()));
                    return new Result(null, problems);
                }
            }
        }
        List<Token> statement = semicolons == 1
                ? new ArrayList<>(tokens.subList(0, tokens.size() - 2))
                : tokens;
        statement.add(new Token(TokenKind.EOF, "", "", sql.length()));
        Parser parser = new Parser(statement, problems);
        try {
            RawQuery query = parser.parseQuery();
            if (query == null && problems.isEmpty()) {
                problems.add(problem(FlinkSqlProblemCodes.SQL_SYNTAX, "sqlText",
                        "SQL 结构不完整", "请按能力清单给出的首期语法骨架填写", 0));
            }
            return new Result(problems.isEmpty() ? query : null, problems);
        } catch (SqlError error) {
            problems.add(error.toProblem());
            return new Result(null, problems);
        }
    }

    private static FlinkSqlProblem problem(String code, String field, String message,
                                           String suggestion, int position) {
        return new FlinkSqlProblem(code, field, message, suggestion, position);
    }

    // ------------------------------------------------------------ lexer

    private enum TokenKind {
        WORD, QUOTED_IDENT, STRING, NUMBER, SYMBOL, EOF
    }

    private record Token(TokenKind kind, String text, String lower, int position) {

        boolean isSymbol(String symbol) {
            return kind == TokenKind.SYMBOL && text.equals(symbol);
        }

        boolean isWord(String word) {
            return kind == TokenKind.WORD && lower.equals(word);
        }
    }

    private static final class SqlError extends RuntimeException {
        private final String code;
        private final String field;
        private final String suggestion;
        private final int position;

        SqlError(String code, String field, String message, String suggestion, int position) {
            super(message);
            this.code = code;
            this.field = field;
            this.suggestion = suggestion;
            this.position = position;
        }

        FlinkSqlProblem toProblem() {
            return problem(code, field, getMessage(), suggestion, position);
        }
    }

    private static final Set<String> RESERVED = Set.of(
            "select", "from", "as", "inner", "join", "on", "where", "and", "or",
            "left", "right", "full", "cross", "group", "by", "having", "order",
            "limit", "offset", "union", "intersect", "except", "insert", "update",
            "delete", "create", "drop", "alter", "with", "case", "when", "then",
            "else", "end", "cast", "null", "true", "false", "distinct", "not", "is");

    private static boolean isReserved(String lower) {
        return RESERVED.contains(lower);
    }

    private static List<Token> lex(String sql) {
        List<Token> tokens = new ArrayList<>();
        int i = 0;
        int n = sql.length();
        while (i < n) {
            char c = sql.charAt(i);
            if (Character.isWhitespace(c)) {
                i++;
                continue;
            }
            if ((c == '-' && i + 1 < n && sql.charAt(i + 1) == '-') || c == '#') {
                throw new SqlError(FlinkSqlProblemCodes.SQL_COMMENT, "sqlText",
                        "SQL 中不允许注释", "删除注释后重试", i);
            }
            if (c == '/' && i + 1 < n && sql.charAt(i + 1) == '*') {
                throw new SqlError(FlinkSqlProblemCodes.SQL_COMMENT, "sqlText",
                        "SQL 中不允许注释", "删除注释后重试", i);
            }
            if (c == '\'') {
                int start = i;
                i++;
                StringBuilder value = new StringBuilder();
                boolean closed = false;
                while (i < n) {
                    char ch = sql.charAt(i);
                    if (ch == '\'') {
                        if (i + 1 < n && sql.charAt(i + 1) == '\'') {
                            value.append('\'');
                            i += 2;
                        } else {
                            i++;
                            closed = true;
                            break;
                        }
                    } else {
                        value.append(ch);
                        i++;
                    }
                }
                if (!closed) {
                    throw new SqlError(FlinkSqlProblemCodes.SQL_SYNTAX, "sqlText",
                            "字符串字面量未闭合", "检查单引号是否成对", start);
                }
                tokens.add(new Token(TokenKind.STRING, value.toString(), value.toString(), start));
                continue;
            }
            if (c == '`') {
                int start = i;
                i++;
                StringBuilder value = new StringBuilder();
                boolean closed = false;
                while (i < n) {
                    char ch = sql.charAt(i);
                    if (ch == '`') {
                        if (i + 1 < n && sql.charAt(i + 1) == '`') {
                            value.append('`');
                            i += 2;
                        } else {
                            i++;
                            closed = true;
                            break;
                        }
                    } else {
                        value.append(ch);
                        i++;
                    }
                }
                if (!closed || value.isEmpty()) {
                    throw new SqlError(FlinkSqlProblemCodes.SQL_SYNTAX, "sqlText",
                            "反引号标识符为空或未闭合", "检查反引号是否成对", start);
                }
                tokens.add(new Token(TokenKind.QUOTED_IDENT, value.toString(),
                        value.toString().toLowerCase(Locale.ROOT), start));
                continue;
            }
            if (Character.isLetter(c) || c == '_') {
                int start = i;
                i++;
                while (i < n) {
                    char ch = sql.charAt(i);
                    if (Character.isLetterOrDigit(ch) || ch == '_' || ch == '$') {
                        i++;
                    } else {
                        break;
                    }
                }
                String text = sql.substring(start, i);
                tokens.add(new Token(TokenKind.WORD, text, text.toLowerCase(Locale.ROOT), start));
                continue;
            }
            if (Character.isDigit(c)) {
                int start = i;
                i++;
                boolean dot = false;
                while (i < n) {
                    char ch = sql.charAt(i);
                    if (Character.isDigit(ch)) {
                        i++;
                    } else if (ch == '.' && !dot) {
                        dot = true;
                        i++;
                    } else {
                        break;
                    }
                }
                String text = sql.substring(start, i);
                tokens.add(new Token(TokenKind.NUMBER, text, text, start));
                continue;
            }
            String two = i + 1 < n ? sql.substring(i, i + 2) : "";
            if (two.equals("<=") || two.equals(">=") || two.equals("<>") || two.equals("!=")) {
                tokens.add(new Token(TokenKind.SYMBOL, two, two, i));
                i += 2;
                continue;
            }
            if ("(),.;=<>+-*/".indexOf(c) >= 0) {
                String text = String.valueOf(c);
                tokens.add(new Token(TokenKind.SYMBOL, text, text, i));
                i++;
                continue;
            }
            throw new SqlError(FlinkSqlProblemCodes.SQL_SYNTAX, "sqlText",
                    "无法识别的字符：" + c, "删除该字符或使用反引号包住标识符", i);
        }
        tokens.add(new Token(TokenKind.EOF, "", "", n));
        return tokens;
    }

    // ------------------------------------------------------------ parser

    private static final class Parser {
        private final List<Token> tokens;
        private final List<FlinkSqlProblem> problems;
        private int pos;

        Parser(List<Token> tokens, List<FlinkSqlProblem> problems) {
            this.tokens = tokens;
            this.problems = problems;
        }

        RawQuery parseQuery() {
            if (!matchWord("select")) {
                Token token = peek();
                String message = token.kind == TokenKind.WORD
                        ? "只允许单条 SELECT 语句，当前以 " + token.text() + " 开始"
                        : "SQL 必须以 SELECT 开始";
                throw new SqlError(FlinkSqlProblemCodes.UNSUPPORTED_STATEMENT, "sqlText",
                        message, "首期只支持双表 INNER JOIN 的 SELECT", token.position());
            }
            if (matchWord("distinct")) {
                problems.add(problem(FlinkSqlProblemCodes.UNSUPPORTED_CLAUSE, "SELECT",
                        "首期不支持 DISTINCT", "去掉 DISTINCT", tokens.get(pos - 1).position()));
            }
            List<RawProjection> projections = parseProjectionList();
            if (projections.isEmpty() && problems.isEmpty()) {
                throw new SqlError(FlinkSqlProblemCodes.SQL_SYNTAX, "SELECT",
                        "SELECT 列表不能为空", "列出目标表的全部列", peek().position());
            }
            if (!matchWord("from")) {
                throw new SqlError(FlinkSqlProblemCodes.SQL_SYNTAX, "FROM",
                        "缺少 FROM 子句", "写成 FROM 左表 别名 INNER JOIN 右表 别名 ON ...",
                        peek().position());
            }
            RawTable left = parseTableRef();
            if (matchWord("inner")) {
                if (!matchWord("join")) {
                    throw new SqlError(FlinkSqlProblemCodes.SQL_SYNTAX, "JOIN",
                            "INNER 后缺少 JOIN", "写成 INNER JOIN 右表 别名", peek().position());
                }
            } else if (isWord("left") || isWord("right") || isWord("full") || isWord("cross")) {
                Token token = peek();
                throw new SqlError(FlinkSqlProblemCodes.JOIN_TYPE_UNSUPPORTED, "JOIN",
                        "首期只支持 INNER JOIN，不支持 " + token.text().toUpperCase(Locale.ROOT),
                        "改为 INNER JOIN；LEFT/RIGHT/FULL/CROSS JOIN 不在首期", token.position());
            } else if (!matchWord("join")) {
                throw new SqlError(FlinkSqlProblemCodes.SQL_SYNTAX, "JOIN",
                        "缺少 INNER JOIN", "首期必须连接恰好两张表", peek().position());
            }
            RawTable right = parseTableRef();
            if (isWord("inner") || isWord("join") || isWord("left") || isWord("right")
                    || isWord("full") || isWord("cross")) {
                throw new SqlError(FlinkSqlProblemCodes.JOIN_TYPE_UNSUPPORTED, "JOIN",
                        "首期只支持两张源表", "删除多余的 JOIN", peek().position());
            }
            if (!matchWord("on")) {
                throw new SqlError(FlinkSqlProblemCodes.SQL_SYNTAX, "ON",
                        "缺少 ON 子句", "写成 ON 左表别名.列 = 右表别名.列", peek().position());
            }
            List<RawJoin> joins = new ArrayList<>();
            parseCondition(joins);
            if (isWord("where")) {
                Token where = next();
                problems.add(problem(FlinkSqlProblemCodes.WHERE_UNSUPPORTED, "WHERE",
                        "首期当前切片暂不支持 WHERE",
                        "删除 WHERE；行过滤在 R3-T05 开放", where.position()));
                skipToEnd();
            } else if (isWord("inner") || isWord("join") || isWord("left")
                    || isWord("right") || isWord("full") || isWord("cross")) {
                throw new SqlError(FlinkSqlProblemCodes.JOIN_TYPE_UNSUPPORTED, "JOIN",
                        "首期只支持两张源表，不支持更多 JOIN",
                        "删除多余的 JOIN；另一张表可先在源端加工成宽表", peek().position());
            } else if (!atEnd()) {
                Token token = peek();
                String clause = clauseName(token);
                if (clause != null) {
                    problems.add(problem(FlinkSqlProblemCodes.UNSUPPORTED_CLAUSE,
                            clause.toUpperCase(Locale.ROOT), "首期不支持 " + clause,
                            "删除该子句；当前只允许两表 INNER JOIN 与直通列投影", token.position()));
                } else {
                    problems.add(problem(FlinkSqlProblemCodes.SQL_SYNTAX, "sqlText",
                            "无法识别的 SQL 片段：" + token.text(),
                            "检查 SELECT / FROM / JOIN / ON 的写法", token.position()));
                }
                skipToEnd();
            }
            if (!problems.isEmpty()) {
                return null;
            }
            return new RawQuery(left, right, List.copyOf(joins), List.copyOf(projections));
        }

        private List<RawProjection> parseProjectionList() {
            List<RawProjection> result = new ArrayList<>();
            while (true) {
                if (atEnd() || isWord("from")) {
                    return result;
                }
                if (isSymbol(",")) {
                    throw new SqlError(FlinkSqlProblemCodes.SQL_SYNTAX, "SELECT",
                            "投影列表中出现空项", "删除多余的逗号", peek().position());
                }
                int start = peek().position;
                Token token = peek();
                if (isSymbol("*")) {
                    next();
                    problems.add(problem(FlinkSqlProblemCodes.STAR_NOT_ALLOWED, "SELECT",
                            "首期不允许使用 * 或 t.*",
                            "逐列列出目标表的全部列", start));
                    skipToProjectionEnd();
                } else if (token.kind == TokenKind.STRING || token.kind == TokenKind.NUMBER
                        || token.kind == TokenKind.SYMBOL) {
                    problems.add(problem(FlinkSqlProblemCodes.UNSUPPORTED_EXPRESSION, "SELECT",
                            "首期当前切片只支持直通列与列别名，不支持表达式或字面量",
                            "改成 a.列 [AS 目标列]；表达式在 R3-T05 开放", start));
                    skipToProjectionEnd();
                } else if (token.kind == TokenKind.WORD
                        && (token.isWord("case") || token.isWord("cast") || token.isWord("null")
                        || token.isWord("true") || token.isWord("false"))) {
                    problems.add(problem(FlinkSqlProblemCodes.UNSUPPORTED_EXPRESSION, "SELECT",
                            "首期当前切片只支持直通列与列别名，不支持表达式或字面量",
                            "改成 a.列 [AS 目标列]；表达式在 R3-T05 开放", start));
                    skipToProjectionEnd();
                } else if (token.kind == TokenKind.WORD || token.kind == TokenKind.QUOTED_IDENT) {
                    if (peek(1).isSymbol(".") && peek(2).isSymbol("*")) {
                        next();
                        next();
                        next();
                        problems.add(problem(FlinkSqlProblemCodes.STAR_NOT_ALLOWED, "SELECT",
                                "首期不允许使用 * 或 t.*",
                                "逐列列出目标表的全部列", start));
                        skipToProjectionEnd();
                    } else if (peek(1).isSymbol("(")) {
                        problems.add(problem(FlinkSqlProblemCodes.UNSUPPORTED_EXPRESSION, "SELECT",
                                "首期当前切片只支持直通列与列别名，不支持函数调用",
                                "改成 a.列 [AS 目标列]；函数在 R3-T05 开放", start));
                        skipToProjectionEnd();
                    } else if (token.kind == TokenKind.WORD && isReserved(token.lower())
                            && !token.isWord("null") && !token.isWord("true")
                            && !token.isWord("false")) {
                        // 关键字不是合法列名（需用反引号包住）
                        problems.add(problem(FlinkSqlProblemCodes.SQL_SYNTAX, "SELECT",
                                "此处不能使用关键字 " + token.text(), "列名如与关键字冲突，请用反引号包住",
                                start));
                        skipToProjectionEnd();
                    } else {
                        Token first = next();
                        if (matchSymbol(".")) {
                            Token column = consumeIdentifier("列名");
                            RawProjection projection = finishProjection(first, column, start);
                            if (projection != null) {
                                result.add(projection);
                            }
                        } else {
                            problems.add(problem(FlinkSqlProblemCodes.BARE_COLUMN, "SELECT",
                                    "列引用必须用表别名限定：" + first.text(),
                                    "写成 左表别名." + first.text() + " 或 右表别名." + first.text(),
                                    start));
                            skipToProjectionEnd();
                        }
                    }
                } else {
                    problems.add(problem(FlinkSqlProblemCodes.UNSUPPORTED_EXPRESSION, "SELECT",
                            "首期当前切片只支持直通列与列别名",
                            "改成 a.列 [AS 目标列]", start));
                    skipToProjectionEnd();
                }
                if (matchSymbol(",")) {
                    continue;
                }
                return result;
            }
        }

        private RawProjection finishProjection(Token alias, Token column, int start) {
            String targetAlias = null;
            if (matchWord("as")) {
                targetAlias = consumeIdentifier("目标列别名").text();
            } else if (atEnd() || isWord("from") || isSymbol(",")) {
                // 直通列可省略 AS，目标列名 = 源列名
            } else if ((peek().kind == TokenKind.WORD || peek().kind == TokenKind.QUOTED_IDENT)
                    && !(peek().kind == TokenKind.WORD && isReserved(peek().lower()))) {
                targetAlias = next().text();
            } else {
                problems.add(problem(FlinkSqlProblemCodes.UNSUPPORTED_EXPRESSION, "SELECT",
                        "首期当前切片只支持直通列与列别名，不支持表达式",
                        "改成 a.列 [AS 目标列]；表达式在 R3-T05 开放", start));
                skipToProjectionEnd();
                return null;
            }
            return new RawProjection(alias.text(), column.text(), targetAlias, start);
        }

        private void skipToProjectionEnd() {
            int depth = 0;
            while (!atEnd()) {
                Token token = peek();
                if (token.isSymbol("(")) {
                    depth++;
                } else if (token.isSymbol(")")) {
                    if (depth > 0) {
                        depth--;
                    }
                } else if (depth == 0 && (token.isSymbol(",") || token.isWord("from"))) {
                    return;
                }
                next();
            }
        }

        private RawTable parseTableRef() {
            int position = peek().position;
            Token first = consumeIdentifier("表名");
            String database = null;
            String table = first.text();
            if (matchSymbol(".")) {
                database = first.text();
                table = consumeIdentifier("表名").text();
                if (isSymbol(".")) {
                    throw new SqlError(FlinkSqlProblemCodes.SQL_SYNTAX, "FROM",
                            "表名最多包含 库.表 两段", "使用数据源库下的两张表", peek().position());
                }
            }
            String alias = null;
            if (matchWord("as")) {
                alias = consumeIdentifier("表别名").text();
            } else if ((peek().kind == TokenKind.WORD || peek().kind == TokenKind.QUOTED_IDENT)
                    && !(peek().kind == TokenKind.WORD && isReserved(peek().lower()))) {
                alias = next().text();
            }
            if (alias == null) {
                problems.add(problem(FlinkSqlProblemCodes.ALIAS_REQUIRED, "FROM/JOIN",
                        "源表必须起别名：" + table,
                        "写成 " + table + " a；两张表别名不能相同", position));
            }
            return new RawTable(database, table, alias, position);
        }

        private void parseCondition(List<RawJoin> joins) {
            parseAnd(joins);
            while (matchWord("or")) {
                problems.add(problem(FlinkSqlProblemCodes.JOIN_CONDITION_UNSUPPORTED, "ON",
                        "ON 条件只支持 AND 连接等值条件，不支持 OR",
                        "拆成多个 AND 反例；首个不满足的行会被平台拒绝", tokens.get(pos - 1).position()));
                parseAnd(joins);
            }
        }

        private void parseAnd(List<RawJoin> joins) {
            parseTerm(joins);
            while (matchWord("and")) {
                parseTerm(joins);
            }
        }

        private void parseTerm(List<RawJoin> joins) {
            if (matchSymbol("(")) {
                parseCondition(joins);
                if (!matchSymbol(")")) {
                    throw new SqlError(FlinkSqlProblemCodes.SQL_SYNTAX, "ON",
                            "ON 条件括号未闭合", "检查括号是否成对", peek().position());
                }
                return;
            }
            int start = peek().position;
            RawColumn left = parseColumnOperand();
            if (left == null) {
                // parseColumnOperand 已在字面量/函数等场景给出问题；这里兜底处理空操作数。
                if (problems.isEmpty() || !lastProblemAt(start)) {
                    problems.add(problem(FlinkSqlProblemCodes.JOIN_CONDITION_UNSUPPORTED, "ON",
                            "ON 条件缺少可比较的列", "写成 左表别名.列 = 右表别名.列", start));
                }
                skipConditionTerm(0);
                return;
            }
            Token op = peek();
            if (!op.isSymbol("=") && !op.isSymbol("<") && !op.isSymbol(">")
                    && !op.isSymbol("<=") && !op.isSymbol(">=") && !op.isSymbol("<>")
                    && !op.isSymbol("!=")) {
                problems.add(problem(FlinkSqlProblemCodes.JOIN_CONDITION_UNSUPPORTED, "ON",
                        "ON 条件只支持两表列之间的等值比较",
                        "写成 左表别名.列 = 右表别名.列", start));
                skipConditionTerm(0);
                return;
            }
            next();
            if (!op.isSymbol("=")) {
                problems.add(problem(FlinkSqlProblemCodes.JOIN_CONDITION_UNSUPPORTED, "ON",
                        "ON 条件只支持等值比较（=），不支持 " + op.text(),
                        "改为 = 比较两个表别名限定的列", op.position()));
                skipConditionTerm(0);
                return;
            }
            RawColumn right = parseColumnOperand();
            if (right == null) {
                skipConditionTerm(0);
                return;
            }
            joins.add(new RawJoin(left, right, start));
        }

        private RawColumn parseColumnOperand() {
            Token token = peek();
            if (token.kind == TokenKind.STRING || token.kind == TokenKind.NUMBER) {
                next();
                problems.add(problem(FlinkSqlProblemCodes.JOIN_CONDITION_UNSUPPORTED, "ON",
                        "ON 条件不能与字面量比较", "写成 左表别名.列 = 右表别名.列", token.position()));
                return null;
            }
            if (token.kind == TokenKind.WORD && (token.isWord("null") || token.isWord("true")
                    || token.isWord("false"))) {
                next();
                problems.add(problem(FlinkSqlProblemCodes.JOIN_CONDITION_UNSUPPORTED, "ON",
                        "ON 条件不能与 NULL/布尔字面量比较", "写成 左表别名.列 = 右表别名.列",
                        token.position()));
                return null;
            }
            if (token.kind == TokenKind.WORD && isReserved(token.lower())) {
                return null;
            }
            if (token.kind != TokenKind.WORD && token.kind != TokenKind.QUOTED_IDENT) {
                return null;
            }
            Token first = next();
            if (matchSymbol("(")) {
                problems.add(problem(FlinkSqlProblemCodes.JOIN_CONDITION_UNSUPPORTED, "ON",
                        "ON 条件不能使用函数调用", "只比较两张表的普通列", first.position()));
                skipConditionTerm(1);
                return null;
            }
            if (!matchSymbol(".")) {
                problems.add(problem(FlinkSqlProblemCodes.JOIN_CONDITION_UNSUPPORTED, "ON",
                        "ON 中的列引用必须用表别名限定：" + first.text(),
                        "写成 别名." + first.text(), first.position()));
                return null;
            }
            Token column = consumeIdentifier("列名");
            return new RawColumn(first.text(), column.text(), first.position());
        }

        private void skipConditionTerm(int initialDepth) {
            int depth = initialDepth;
            while (!atEnd()) {
                Token token = peek();
                if (token.isSymbol("(")) {
                    depth++;
                } else if (token.isSymbol(")")) {
                    if (depth == 0) {
                        return;
                    }
                    depth--;
                    if (depth == 0) {
                        // 这个右括号属于当前条件项；消费后停在外层 AND/OR 之前
                        next();
                        return;
                    }
                } else if (depth == 0 && (token.isWord("and") || token.isWord("or")
                        || token.isWord("where"))) {
                    return;
                }
                next();
            }
        }

        private void skipToEnd() {
            while (!atEnd()) {
                next();
            }
        }

        private String clauseName(Token token) {
            if (token.kind != TokenKind.WORD) {
                return null;
            }
            return switch (token.lower()) {
                case "group" -> "GROUP BY";
                case "having" -> "HAVING";
                case "order" -> "ORDER BY";
                case "limit" -> "LIMIT";
                case "offset" -> "OFFSET";
                case "union" -> "UNION";
                case "intersect" -> "INTERSECT";
                case "except" -> "EXCEPT";
                case "distinct" -> "DISTINCT";
                default -> null;
            };
        }

        private Token peek() {
            return tokens.get(pos);
        }

        private Token peek(int offset) {
            int index = Math.min(pos + offset, tokens.size() - 1);
            return tokens.get(index);
        }

        private Token next() {
            Token token = tokens.get(pos);
            if (token.kind != TokenKind.EOF) {
                pos++;
            }
            return token;
        }

        private boolean atEnd() {
            return peek().kind == TokenKind.EOF;
        }

        private boolean isWord(String word) {
            return peek().isWord(word);
        }

        private boolean matchWord(String word) {
            if (isWord(word)) {
                next();
                return true;
            }
            return false;
        }

        private boolean isSymbol(String symbol) {
            return peek().isSymbol(symbol);
        }

        private boolean matchSymbol(String symbol) {
            if (isSymbol(symbol)) {
                next();
                return true;
            }
            return false;
        }

        private Token consumeIdentifier(String what) {
            Token token = peek();
            if (token.kind == TokenKind.QUOTED_IDENT) {
                next();
                return token;
            }
            if (token.kind == TokenKind.WORD && !isReserved(token.lower())) {
                next();
                return token;
            }
            if (token.kind == TokenKind.WORD && isReserved(token.lower())) {
                throw new SqlError(FlinkSqlProblemCodes.SQL_SYNTAX, what,
                        what + " 不能使用关键字 " + token.text(),
                        "如名称与关键字冲突，请用反引号包住", token.position());
            }
            throw new SqlError(FlinkSqlProblemCodes.SQL_SYNTAX, what,
                    "此处需要" + what, "检查 SQL 结构", token.position());
        }

        private boolean lastProblemAt(int position) {
            if (problems.isEmpty()) {
                return false;
            }
            Integer last = problems.get(problems.size() - 1).position();
            return last != null && last == position;
        }
    }
}
