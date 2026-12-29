package com.dataark.engine.etl;

import com.dataark.engine.etl.Expression.BinaryExpr;
import com.dataark.engine.etl.Expression.CaseWhen;
import com.dataark.engine.etl.Expression.Cast;
import com.dataark.engine.etl.Expression.ColumnRef;
import com.dataark.engine.etl.TypeIssue.Issues;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 受限 SQL 表输入编译门面：**SQL 文本 → 既有 AST / 列映射 → 双渲染 → L4**。
 *
 * <p>批次 S 只新增「输入前端」：本类只解析 {@code SELECT 列表 / FROM / WHERE} 骨架，
 * 每个投影表达式和 WHERE 都调用 {@link ExpressionCompiler}，不另建函数表、类型规则或渲染器。
 * 输出中的 AST 与现有构建器路径完全同形，执行侧仍只读 AST（ADR-0061、ADR-0064）。
 *
 * <p>语法白名单是本类唯一的 SQL 层规则：
 * <ul>
 *   <li>单条 {@code SELECT}，末尾分号可省略；不接受注释与多语句；</li>
 *   <li>FROM 只能指向当前路由的源表（可带库限定名与表别名，不支持 JOIN/逗号连接/子查询）；</li>
 *   <li>裸列成为列映射，* 按源表列展开，非裸列表达式必须声明目标列名；</li>
 *   <li>WHERE 只能引用源表列（F6 产品边界），未开放语法与函数在 SQL 层或表达式层拒绝。</li>
 * </ul>
 */
public final class SqlTableInputCompiler {

    /** SQL 文本长度上限：在解析前拦截，避免超长文本拖垮校验。 */
    public static final int MAX_SQL_LENGTH = 8000;

    /** SQL 专属稳定问题码段（E4xx）；语义类问题仍复用既有 E1xx/E2xx/E3xx。 */
    public static final class Codes {
        private Codes() {
        }

        public static final String TOO_LONG = "E400";
        public static final String SYNTAX = "E401";
        public static final String UNSUPPORTED = "E402";
        public static final String FROM_MISMATCH = "E403";
        public static final String EXPRESSION_ALIAS_REQUIRED = "E404";
        public static final String MISSING_TARGET_COLUMNS = "E405";
        public static final String UNKNOWN_TARGET_COLUMN = "E406";
        public static final String DUPLICATE_TARGET = "E340";
        public static final String FILTER_REFERENCES_SELECT_OUTPUT = "E310";
    }

    private SqlTableInputCompiler() {
    }

    /**
     * 编译输入。
     *
     * @param sql            用户原文 SQL（只在校验/保存期解析，执行期不读）
     * @param sourceTable    当前路由的源表（规范名，如 {@code db.orders}）
     * @param sourceColumns  源表可用于表达式的列（含类型与可空性）
     * @param targetColumns  该路由必须覆盖的目标写入列（为空表示不做目标列检查，仅供纯引擎测试）
     * @param options        类型校验选项；为空用 strict
     * @param l4Validator    L4 离线编译器；为空表示本次未执行 L4
     */
    public record Request(String sql,
                          String sourceTable,
                          List<EtlColumn> sourceColumns,
                          List<String> targetColumns,
                          ValidationOptions options,
                          L4Validator l4Validator) {

        public Request {
            sourceColumns = sourceColumns == null ? List.of() : List.copyOf(sourceColumns);
            targetColumns = targetColumns == null ? List.of() : List.copyOf(targetColumns);
        }
    }

    /** 一条结构化诊断：稳定码、字段、位置（1-based，可得时）、原因与可执行建议。 */
    public record Diagnostic(String code, String field, String message, String suggestion,
                             Integer position) {
    }

    /** 一条输出列：基础列映射（sourceColumn 非空）或计算列（expression 非空）。 */
    public record DerivedColumn(String sinkColumn,
                                String sourceColumn,
                                Expression expression,
                                String cdcText,
                                String mysqlText,
                                SqlType type,
                                boolean nullable) {

        public boolean mapping() {
            return sourceColumn != null;
        }
    }

    /** 从 SQL 派生出的路由结构：列映射 + 计算列 AST + 过滤 AST。 */
    public record Result(String normalizedSql,
                         List<DerivedColumn> columns,
                         List<ColumnMapping> mappings,
                         List<ComputedColumn> computedColumns,
                         Expression filter,
                         String filterCdcText,
                         String filterMysqlText,
                         L4Result l4,
                         List<Diagnostic> issues) {

        public Result {
            columns = columns == null ? List.of() : List.copyOf(columns);
            mappings = mappings == null ? List.of() : List.copyOf(mappings);
            computedColumns = computedColumns == null ? List.of() : List.copyOf(computedColumns);
            issues = issues == null ? List.of() : List.copyOf(issues);
        }

        public boolean ok() {
            return issues.isEmpty();
        }

        public boolean l4Verified() {
            return l4 != null && l4.verifiedOk();
        }

        public List<String> codes() {
            return issues.stream().map(Diagnostic::code).toList();
        }
    }

    /** 基础列映射（与构建器路径同形：源列 → 目标列）。 */
    public record ColumnMapping(String sourceColumn, String sinkColumn) {
        public boolean renamed() {
            return !sourceColumn.equals(sinkColumn);
        }
    }

    /** 计算列（含双渲染文本与推断类型，便于校验响应直接展示）。 */
    public record ComputedColumn(String sinkColumn, Expression expression, String cdcText,
                                 String mysqlText, SqlType type, boolean nullable) {
    }

    public static Result compile(Request request) {
        List<Diagnostic> issues = new ArrayList<>();
        if (request == null || request.sql() == null || request.sql().isBlank()) {
            issues.add(diag(Codes.SYNTAX, "SQL", "SQL 不能为空", null));
            return failed(issues);
        }
        String sql = request.sql();
        if (sql.length() > MAX_SQL_LENGTH) {
            issues.add(diag(Codes.TOO_LONG, "SQL",
                    "SQL 文本过长（" + sql.length() + " 字符，上限 " + MAX_SQL_LENGTH + " 字符）", 1));
            return failed(issues);
        }

        List<SqlToken> tokens;
        try {
            tokens = tokenize(sql);
        } catch (SqlSyntaxException e) {
            issues.add(diag(e.code, "SQL", e.getMessage(), e.position + 1));
            return failed(issues);
        }

        // 末尾单个分号可省略；多语句/中间分号一律拒绝
        if (!tokens.isEmpty() && tokens.get(tokens.size() - 1).isSymbol(";")) {
            tokens = new ArrayList<>(tokens.subList(0, tokens.size() - 1));
        }
        for (SqlToken token : tokens) {
            if (token.isSymbol(";")) {
                issues.add(diag(Codes.UNSUPPORTED, "SQL",
                        "只支持单条 SELECT 语句，不接受多条语句或中间分号", token.start + 1));
                return failed(issues);
            }
        }
        if (tokens.isEmpty()) {
            issues.add(diag(Codes.SYNTAX, "SQL", "SQL 不能为空", 1));
            return failed(issues);
        }
        try {
            validateSkeleton(tokens);
        } catch (SqlSyntaxException e) {
            issues.add(diag(e.code, "SQL", e.getMessage(), e.position + 1));
            return failed(issues);
        }

        int fromIndex = -1;
        int whereIndex = -1;
        int depth = 0;
        for (int i = 0; i < tokens.size(); i++) {
            SqlToken token = tokens.get(i);
            if (token.isSymbol("(")) {
                depth++;
            } else if (token.isSymbol(")")) {
                depth--;
            }
            if (depth != 0) {
                continue;
            }
            if (token.isWord("FROM") && fromIndex < 0) {
                fromIndex = i;
            }
            if (token.isWord("WHERE")) {
                whereIndex = i;
            }
        }

        if (fromIndex < 0) {
            issues.add(diag(Codes.SYNTAX, "SQL", "缺少 FROM 子句", 1));
            return failed(issues);
        }
        if (fromIndex == 1) {
            issues.add(diag(Codes.SYNTAX, "SELECT", "SELECT 列表不能为空", tokens.get(0).start + 1));
            return failed(issues);
        }
        if (whereIndex >= 0 && whereIndex <= fromIndex) {
            issues.add(diag(Codes.SYNTAX, "WHERE", "WHERE 必须位于 FROM 之后", tokens.get(whereIndex).start + 1));
            return failed(issues);
        }

        try {
            validateFromClause(tokens.subList(fromIndex + 1,
                    whereIndex < 0 ? tokens.size() : whereIndex), request.sourceTable());
        } catch (SqlSyntaxException e) {
            issues.add(diag(e.code, "FROM", e.getMessage(), e.position + 1));
            return failed(issues);
        }

        Map<String, EtlColumn> sourceByName = new LinkedHashMap<>();
        request.sourceColumns().forEach(column -> sourceByName.put(column.name(), column));
        Set<String> targetNames = new LinkedHashSet<>(request.targetColumns());
        Set<String> seenSinks = new HashSet<>();
        List<DerivedColumn> columns = new ArrayList<>();
        List<ColumnMapping> mappings = new ArrayList<>();
        List<ComputedColumn> computedColumns = new ArrayList<>();
        List<L4Result> l4Results = new ArrayList<>();
        List<String> normalizedParts = new ArrayList<>();

        // 按顶层逗号切分投影项
        List<List<SqlToken>> items = new ArrayList<>();
        List<SqlToken> current = new ArrayList<>();
        depth = 0;
        for (int i = 1; i < fromIndex; i++) {
            SqlToken token = tokens.get(i);
            if (token.isSymbol("(")) {
                depth++;
            } else if (token.isSymbol(")")) {
                depth--;
            }
            if (depth == 0 && token.isSymbol(",")) {
                items.add(current);
                current = new ArrayList<>();
            } else {
                current.add(token);
            }
        }
        items.add(current);

        for (List<SqlToken> item : items) {
            if (item.isEmpty()) {
                int position = item.isEmpty()
                        ? (fromIndex > 0 ? tokens.get(fromIndex).start + 1 : 1)
                        : item.get(0).start + 1;
                issues.add(diag(Codes.SYNTAX, "SELECT", "SELECT 列表里存在空投影项", position));
                continue;
            }
            int position = item.get(0).start + 1;
            if (item.size() == 1 && item.get(0).isSymbol("*")) {
                for (EtlColumn source : request.sourceColumns()) {
                    String sink = source.name();
                    if (!seenSinks.add(sink)) {
                        issues.add(diag(Codes.DUPLICATE_TARGET, sink,
                                "SELECT * 展开后目标列重复：" + sink, position));
                        continue;
                    }
                    if (!targetNames.isEmpty() && !targetNames.contains(sink)) {
                        issues.add(diag(Codes.UNKNOWN_TARGET_COLUMN, sink,
                                "目标表不存在列：" + sink + "（SELECT * 按源表列展开）", position));
                    }
                    columns.add(new DerivedColumn(sink, source.name(), null, source.name(),
                            quote(sink), source.type(), source.nullable()));
                    mappings.add(new ColumnMapping(source.name(), sink));
                    normalizedParts.add(source.name());
                }
                continue;
            }

            Projection projection = parseProjectionItem(item, sql);
            if (projection == null) {
                issues.add(diag(Codes.SYNTAX, "SELECT", "无法解析投影项", position));
                continue;
            }
            if (projection.bareColumn() != null) {
                String sourceName = projection.bareColumn();
                String sink = projection.alias() == null ? sourceName : projection.alias();
                EtlColumn source = sourceByName.get(sourceName);
                if (!seenSinks.add(sink)) {
                    issues.add(diag(Codes.DUPLICATE_TARGET, sink,
                            "目标列重复：" + sink + "（同一目标列只能有一个来源）", position));
                    continue;
                }
                if (source == null) {
                    issues.add(diag(Issues.UNKNOWN_COLUMN, sink,
                            "未知源列：" + sourceName, position));
                }
                if (!targetNames.isEmpty() && !targetNames.contains(sink)) {
                    issues.add(diag(Codes.UNKNOWN_TARGET_COLUMN, sink,
                            "目标表不存在列：" + sink, position));
                }
                if (source != null) {
                    String cdc = sourceName.equals(sink) ? sourceName : sourceName + " AS " + sink;
                    String mysql = quote(sourceName) + (sourceName.equals(sink) ? "" : " AS " + quote(sink));
                    columns.add(new DerivedColumn(sink, sourceName, null, cdc, mysql,
                            source.type(), source.nullable()));
                    mappings.add(new ColumnMapping(sourceName, sink));
                    normalizedParts.add(cdc);
                }
                continue;
            }

            String sink = projection.alias();
            if (projection.alias() == null || projection.alias().isBlank()) {
                issues.add(diag(Codes.EXPRESSION_ALIAS_REQUIRED, "SELECT",
                        "非裸列表达式必须声明目标列名（AS 可省略）：" + sql.substring(item.get(0).start, item.get(item.size() - 1).end),
                        position));
                continue;
            }
            if (!seenSinks.add(sink)) {
                issues.add(diag(Codes.DUPLICATE_TARGET, sink,
                        "目标列重复：" + sink + "（同一目标列只能有一个来源）", position));
                continue;
            }
            if (!targetNames.isEmpty() && !targetNames.contains(sink)) {
                issues.add(diag(Codes.UNKNOWN_TARGET_COLUMN, sink,
                        "目标表不存在列：" + sink, position));
            }

            Expression ast;
            try {
                ast = RestrictedExpressionParser.parse(projection.expressionText());
            } catch (RestrictedExpressionParser.SyntaxException e) {
                issues.add(diag(Issues.SYNTAX, sink, e.getMessage(), position));
                continue;
            }
            ExpressionCompiler.CompileResult compiled = ExpressionCompiler.compileExpression(
                    ast, request.sourceColumns(),
                    request.options() == null ? ValidationOptions.strict() : request.options(),
                    request.l4Validator());
            if (compiled.l4() != null) {
                l4Results.add(compiled.l4());
            }
            addCompileIssues(compiled, sink, position, issues);
            boolean hardFailure = compiled.issues().stream()
                    .anyMatch(issue -> !isCompileStage(issue.code()));
            if (hardFailure || compiled.type() == null) {
                continue;
            }
            columns.add(new DerivedColumn(sink, null, ast, compiled.cdcText(),
                    compiled.mysqlText(), compiled.type(), compiled.nullable()));
            computedColumns.add(new ComputedColumn(sink, ast, compiled.cdcText(),
                    compiled.mysqlText(), compiled.type(), compiled.nullable()));
            normalizedParts.add(compiled.cdcText() + " AS " + sink);
        }

        // 全列覆盖：SQL 模式不开放 partial columns，缺失目标写入列必须报错并列出
        if (!targetNames.isEmpty()) {
            List<String> missing = targetNames.stream().filter(name -> !seenSinks.contains(name)).toList();
            if (!missing.isEmpty()) {
                issues.add(diag(Codes.MISSING_TARGET_COLUMNS, "SELECT",
                        "SQL 投影未覆盖目标写入列：" + String.join(", ", missing), 1));
            }
        }

        Expression filterAst = null;
        String filterCdc = null;
        String filterMysql = null;
        if (whereIndex >= 0) {
            List<SqlToken> whereTokens = tokens.subList(whereIndex + 1, tokens.size());
            if (whereTokens.isEmpty()) {
                issues.add(diag(Codes.SYNTAX, "WHERE", "WHERE 后缺少过滤条件",
                        tokens.get(whereIndex).start + 1));
            } else {
                int filterPosition = whereTokens.get(0).start + 1;
                String filterText = sql.substring(whereTokens.get(0).start,
                        whereTokens.get(whereTokens.size() - 1).end);
                try {
                    filterAst = RestrictedExpressionParser.parse(filterText);
                } catch (RestrictedExpressionParser.SyntaxException e) {
                    issues.add(diag(Issues.SYNTAX, "filter", e.getMessage(), filterPosition));
                }
                if (filterAst != null) {
                    // WHERE 引用 SELECT 输出（别名或计算列）是 F6 产品边界，给专门问题码
                    boolean aliasHit = false;
                    for (String name : referencedColumns(filterAst)) {
                        if (!sourceByName.containsKey(name) && seenSinks.contains(name)) {
                            issues.add(diag(Codes.FILTER_REFERENCES_SELECT_OUTPUT, "filter",
                                    "过滤条件引用了 SELECT 输出列 " + name + "：当前版本过滤条件仅支持引用源表字段，"
                                            + "不支持引用别名或计算列（这是 DataArk 当前的产品功能边界，不是 Flink CDC 引擎限制）",
                                    filterPosition));
                            aliasHit = true;
                        }
                    }
                    if (!aliasHit) {
                        ExpressionCompiler.CompileResult compiled = ExpressionCompiler.compileExpression(
                                filterAst, request.sourceColumns(),
                                request.options() == null ? ValidationOptions.strict() : request.options(),
                                request.l4Validator());
                        if (compiled.l4() != null) {
                            l4Results.add(compiled.l4());
                        }
                        addCompileIssues(compiled, "filter", filterPosition, issues);
                        boolean onlyCompileStage = compiled.issues().stream()
                                .allMatch(issue -> isCompileStage(issue.code()));
                        if ((compiled.ok() || onlyCompileStage) && compiled.type() != null) {
                            if (compiled.type().kind() != SqlType.Kind.BOOLEAN) {
                                issues.add(diag(Issues.LOGICAL_NOT_BOOLEAN, "filter",
                                        "WHERE 必须是布尔表达式（例如 qty > 0），实际结果类型 "
                                                + compiled.type().sqlName(),
                                        filterPosition));
                            } else if (compiled.nullable()) {
                                issues.add(diag(Issues.CASE_MAY_BE_NULL, "filter",
                                        "WHERE 可能返回 NULL（含可空列或缺少 ELSE 的 CASE），过滤语义未验证",
                                        filterPosition));
                            } else {
                                filterCdc = compiled.cdcText();
                                filterMysql = compiled.mysqlText();
                            }
                        }
                    }
                }
            }
        }

        L4Result aggregateL4 = aggregateL4(l4Results);
        String normalizedSql = null;
        if (issues.isEmpty()) {
            StringBuilder normalized = new StringBuilder("SELECT ");
            normalized.append(String.join(", ", normalizedParts));
            normalized.append(" FROM ").append(request.sourceTable());
            if (filterCdc != null) {
                normalized.append(" WHERE ").append(filterCdc);
            }
            normalizedSql = normalized.toString();
        }
        return new Result(normalizedSql, columns, mappings, computedColumns, filterAst,
                filterCdc, filterMysql, aggregateL4, issues);
    }

    // ---------------------------------------------------------------- SQL 骨架

    private static void validateSkeleton(List<SqlToken> tokens) {
        SqlToken first = tokens.get(0);
        if (!first.isWord("SELECT")) {
            if (first.kind == TokenKind.WORD) {
                throw new SqlSyntaxException(Codes.UNSUPPORTED,
                        "只支持单条 SELECT 语句，实际以 " + first.text + " 开头", first.start);
            }
            throw new SqlSyntaxException(Codes.SYNTAX, "SQL 必须以 SELECT 开头", first.start);
        }
        if (tokens.size() < 2) {
            throw new SqlSyntaxException(Codes.SYNTAX, "SELECT 后缺少投影与 FROM", first.start);
        }
        if (tokens.get(1).isWord("DISTINCT")) {
            throw new SqlSyntaxException(Codes.UNSUPPORTED, "不支持 DISTINCT", tokens.get(1).start);
        }

        Set<String> forbidden = Set.of(
                "DISTINCT", "GROUP", "HAVING", "ORDER", "LIMIT", "OFFSET", "JOIN", "INNER",
                "LEFT", "RIGHT", "FULL", "CROSS", "NATURAL", "UNION", "INTERSECT", "EXCEPT",
                "WITH", "INTO", "FOR", "LOCK", "OVER", "PARTITION", "EXISTS", "IN", "BETWEEN",
                "IS", "NOT", "LIKE", "REGEXP", "RLIKE", "DIV", "INSERT", "UPDATE", "DELETE",
                "DROP", "ALTER", "TRUNCATE", "CREATE", "REPLACE", "MERGE", "CALL", "GRANT",
                "REVOKE", "OUTFILE", "DUMPFILE");
        int depth = 0;
        boolean seenSelect = false;
        for (int i = 0; i < tokens.size(); i++) {
            SqlToken token = tokens.get(i);
            if (token.isSymbol("(")) {
                if (i + 1 < tokens.size() && tokens.get(i + 1).isWord("SELECT")) {
                    throw new SqlSyntaxException(Codes.UNSUPPORTED, "不支持子查询或派生表",
                            tokens.get(i + 1).start);
                }
                depth++;
                continue;
            }
            if (token.isSymbol(")")) {
                depth--;
                if (depth < 0) {
                    throw new SqlSyntaxException(Codes.SYNTAX, "括号不匹配", token.start);
                }
                continue;
            }
            if (depth < 0) {
                throw new SqlSyntaxException(Codes.SYNTAX, "括号不匹配", token.start);
            }
            if (token.kind != TokenKind.WORD) {
                continue;
            }
            String upper = token.text.toUpperCase(Locale.ROOT);
            if (upper.equals("SELECT")) {
                if (seenSelect) {
                    throw new SqlSyntaxException(Codes.UNSUPPORTED, "只支持单条 SELECT 语句", token.start);
                }
                seenSelect = true;
                continue;
            }
            if (depth > 0) {
                continue;
            }
            if (i + 1 < tokens.size() && tokens.get(i + 1).isSymbol("(")
                    && Set.of("COUNT", "SUM", "AVG", "MIN", "MAX").contains(upper)) {
                throw new SqlSyntaxException(Codes.UNSUPPORTED,
                        "不支持聚合函数：" + upper, token.start);
            }
            if (forbidden.contains(upper)) {
                throw new SqlSyntaxException(Codes.UNSUPPORTED,
                        "不支持的 SQL 写法/子句：" + upper, token.start);
            }
        }
        if (depth != 0) {
            throw new SqlSyntaxException(Codes.SYNTAX, "括号不匹配", tokens.get(tokens.size() - 1).start);
        }
    }

    private static void validateFromClause(List<SqlToken> fromTokens, String sourceTable) {
        if (fromTokens.isEmpty()) {
            throw new SqlSyntaxException(Codes.SYNTAX, "FROM 后缺少源表", 0);
        }
        for (SqlToken token : fromTokens) {
            if (token.isSymbol(",") || token.isWord("JOIN")) {
                throw new SqlSyntaxException(Codes.UNSUPPORTED,
                        "只支持单表查询，不支持多表、逗号连接或 JOIN", token.start);
            }
        }
        int index = 0;
        SqlToken first = fromTokens.get(index);
        if (!first.isIdentifier()) {
            throw new SqlSyntaxException(Codes.SYNTAX, "FROM 后必须是源表名", first.start);
        }
        String qualified = first.text;
        index++;
        if (index < fromTokens.size() && fromTokens.get(index).isSymbol(".")) {
            index++;
            if (index >= fromTokens.size() || !fromTokens.get(index).isIdentifier()) {
                throw new SqlSyntaxException(Codes.SYNTAX, "库限定名缺少表名", first.start);
            }
            qualified = qualified + "." + fromTokens.get(index).text;
            index++;
        }
        // 可选表别名：AS alias 或 alias；别名本身不参与表达式解析（现有表达式只认列名）
        if (index < fromTokens.size() && fromTokens.get(index).isWord("AS")) {
            index++;
            if (index >= fromTokens.size() || !fromTokens.get(index).isIdentifier()) {
                throw new SqlSyntaxException(Codes.SYNTAX, "FROM 表别名缺失", first.start);
            }
            index++;
        } else if (index < fromTokens.size()) {
            SqlToken alias = fromTokens.get(index);
            if (!alias.isIdentifier() || isExpressionKeyword(alias.text)) {
                throw new SqlSyntaxException(Codes.UNSUPPORTED,
                        "FROM 子句存在不支持的写法：" + alias.text, alias.start);
            }
            index++;
        }
        if (index < fromTokens.size()) {
            SqlToken extra = fromTokens.get(index);
            throw new SqlSyntaxException(Codes.UNSUPPORTED,
                    "FROM 子句存在不支持的写法：" + extra.text, extra.start);
        }
        String expectedBare = sourceTable == null ? null : bareTable(sourceTable);
        if (!matchesSourceTable(qualified, sourceTable, expectedBare)) {
            throw new SqlSyntaxException(Codes.FROM_MISMATCH,
                    "FROM 必须是当前路由的源表 " + sourceTable + "，实际为 " + qualified, first.start);
        }
    }

    private static boolean matchesSourceTable(String actual, String expected, String expectedBare) {
        if (expected == null) {
            return false;
        }
        return actual.equals(expected) || (actual.indexOf('.') < 0 && actual.equals(expectedBare));
    }

    // ---------------------------------------------------------------- 投影项解析

    private record Projection(String expressionText, String bareColumn, String alias) {
    }

    /**
     * 拆出表达式与别名。裸列可省略别名；非裸列表达式必须声明目标列名（AS 可省略）。
     */
    private static Projection parseProjectionItem(List<SqlToken> item, String sql) {
        // 顶层 AS（CAST 内部的 AS 在括号里，不参与）
        int asIndex = -1;
        int depth = 0;
        for (int i = 0; i < item.size(); i++) {
            SqlToken token = item.get(i);
            if (token.isSymbol("(")) {
                depth++;
            } else if (token.isSymbol(")")) {
                depth--;
            } else if (depth == 0 && token.isWord("AS")) {
                asIndex = i;
            }
        }
        List<SqlToken> expressionTokens;
        String alias = null;
        if (asIndex >= 0) {
            if (asIndex == 0 || asIndex != item.size() - 2) {
                return null;
            }
            SqlToken aliasToken = item.get(asIndex + 1);
            if (!aliasToken.isIdentifier()) {
                return null;
            }
            alias = aliasToken.text;
            expressionTokens = item.subList(0, asIndex);
        } else {
            // 隐式别名：末尾标识符，且前一个记号不是运算符/关键字（避免 a + b / CASE ... END）
            SqlToken last = item.get(item.size() - 1);
            boolean aliasCandidate = item.size() >= 2
                    && last.isIdentifier()
                    && !isExpressionKeyword(last.text)
                    && item.get(item.size() - 2).isAliasPredecessor();
            if (aliasCandidate) {
                alias = last.text;
                expressionTokens = item.subList(0, item.size() - 1);
            } else {
                expressionTokens = item;
            }
        }
        if (expressionTokens.isEmpty()) {
            return null;
        }
        String expressionText = sql.substring(expressionTokens.get(0).start,
                expressionTokens.get(expressionTokens.size() - 1).end);
        SqlToken only = expressionTokens.size() == 1 ? expressionTokens.get(0) : null;
        boolean bare = only != null && only.isIdentifier()
                && (only.kind == TokenKind.IDENT || !isExpressionKeyword(only.text));
        return new Projection(expressionText, bare ? only.text : null, alias);
    }

    // ---------------------------------------------------------------- 问题/建议

    private static boolean isCompileStage(String code) {
        return Issues.L4_UNAVAILABLE.equals(code) || Issues.L4_COMPILE_FAILED.equals(code);
    }

    private static void addCompileIssues(ExpressionCompiler.CompileResult compiled, String field,
                                         int position, List<Diagnostic> issues) {
        for (TypeIssue issue : compiled.issues()) {
            issues.add(new Diagnostic(issue.code(), field, issue.message(),
                    suggestionFor(issue.code()), position));
        }
    }

    static L4Result aggregateL4(List<L4Result> results) {
        if (results == null || results.isEmpty()) {
            return null;
        }
        boolean anyUnavailable = false;
        String unavailableDetail = "";
        L4Result rejected = null;
        for (L4Result result : results) {
            if (result == null) {
                continue;
            }
            if (!result.available()) {
                anyUnavailable = true;
                if (unavailableDetail.isEmpty()) {
                    unavailableDetail = result.detail();
                }
            } else if (!result.compiled() && rejected == null) {
                rejected = result;
            }
        }
        if (anyUnavailable) {
            return L4Result.unavailable(unavailableDetail);
        }
        if (rejected != null) {
            return rejected;
        }
        return L4Result.passed();
    }

    public static String suggestionFor(String code) {
        return switch (code) {
            case Codes.TOO_LONG -> "缩短 SQL（上限 " + MAX_SQL_LENGTH + " 字符），只保留当前路由需要的投影与 WHERE";
            case Codes.SYNTAX -> "检查 SELECT/FROM/WHERE 结构、引号与括号是否完整";
            case Codes.UNSUPPORTED -> "只写单条 SELECT ... FROM 当前源表 [WHERE ...]；不支持 JOIN、子查询、聚合、排序、限制、注释与多语句";
            case Codes.FROM_MISMATCH -> "把 FROM 改为当前路由配置的源表（可写库限定名或表别名）";
            case Codes.EXPRESSION_ALIAS_REQUIRED -> "给表达式加目标列名，例如 UPPER(name) AS name_upper 或 UPPER(name) name_upper";
            case Codes.MISSING_TARGET_COLUMNS -> "在 SELECT 中覆盖所有目标写入列，或用 * 展开源表全部列后再确认";
            case Codes.UNKNOWN_TARGET_COLUMN -> "删除该列或先在 Doris 目标表建好对应列；平台不会自动建列/改列";
            case Codes.DUPLICATE_TARGET -> "同一目标列只能有一种来源：要么列映射，要么计算列";
            case Codes.FILTER_REFERENCES_SELECT_OUTPUT -> "WHERE 改用源表字段；引用 SELECT 别名或计算列当前不开放";
            case Issues.UNKNOWN_COLUMN -> "请从源表已有字段中选择；列名区分大小写";
            case Issues.FUNCTION_NOT_ALLOWED -> "本期只支持 ROUND / UPPER；其他函数需先在测试环境验证语义后再开放";
            case Issues.ARITY_MISMATCH, Issues.ARGUMENT_TYPE -> "检查参数个数与类型：ROUND(数值, 小数位字面量)、UPPER(字符串)";
            case Issues.ARITHMETIC_NOT_NUMERIC -> "算术两侧都用数值字段，或先用 CAST 转成数值类型";
            case Issues.NULLABLE_ARITHMETIC -> "该列允许 NULL，而 CDC 的算术不做 NULL 传播（NULL+1 会抛异常）。请改用非空列；本期不支持用确认开关绕过";
            case Issues.NULLABLE_COMPARISON -> "请改用非空列做比较，或等可空列比较语义验证通过";
            case Issues.DIVISION_NOT_ROUNDED -> "写成 ROUND(被除数 / 除数, 小数位)，例如 ROUND(amount / rate, 2)";
            case Issues.DIVISION_BY_ZERO -> "除数不能是字面量 0";
            case Issues.DIVISION_DIVISOR_UNGUARDED -> "请改用非零常量作除数；列作除数可能导致除零异常";
            case Issues.DIVISION_COMBINATION_UNVERIFIED -> "该类型组合的除法尚未验证一致，请改为已验证组合（DECIMAL(12,4) 且 ROUND 到 2 位）";
            case Issues.CAST_LOSES_PRECISION -> "放宽目标类型，或改用不会丢精度的 CAST 目标";
            case Issues.CAST_TYPE_NOT_ALLOWED -> "只允许数值之间、字符串之间转换；本期不支持数值转字符串";
            case Issues.CASE_TYPE_MISMATCH -> "让 CASE 各分支返回同一类型（必要时显式 CAST）";
            case Issues.CASE_MAY_BE_NULL -> "补一个 ELSE 分支，或用非空列写过滤条件";
            case Issues.LOGICAL_NOT_BOOLEAN -> "WHERE 用比较（>、<、=、<>）或 AND/OR 组合出布尔条件";
            case Issues.TARGET_CAPACITY -> "放宽目标列精度/长度，或在表达式里显式 CAST 到你确认的精度";
            case Issues.CONSTANT_OVERFLOW -> "把常量改小，或拆成多步计算";
            case Issues.L4_UNAVAILABLE -> "在服务端配置 DATAARK_ENGINE_FLINK_CDC_HOME 后重新校验；未通过 L4 的表达式不会被保存";
            case Issues.L4_COMPILE_FAILED -> "按提示调整表达式（常见原因：跨类型运算、字面量类型不匹配）";
            default -> "按提示调整后再试；如需该能力，请先在测试环境做真机验证";
        };
    }

    private static Diagnostic diag(String code, String field, String message, Integer position) {
        return new Diagnostic(code, field, message, suggestionFor(code), position);
    }

    private static Result failed(List<Diagnostic> issues) {
        return new Result(null, List.of(), List.of(), List.of(), null, null, null, null, issues);
    }

    private static List<String> referencedColumns(Expression expression) {
        List<String> names = new ArrayList<>();
        collect(expression, names);
        return names;
    }

    private static void collect(Expression expression, List<String> names) {
        if (expression instanceof ColumnRef column) {
            names.add(column.name());
        } else if (expression instanceof Cast cast) {
            collect(cast.operand(), names);
        } else if (expression instanceof Expression.Call call) {
            call.arguments().forEach(argument -> collect(argument, names));
        } else if (expression instanceof BinaryExpr binary) {
            collect(binary.left(), names);
            collect(binary.right(), names);
        } else if (expression instanceof CaseWhen caseWhen) {
            caseWhen.branches().forEach(branch -> {
                collect(branch.condition(), names);
                collect(branch.result(), names);
            });
            if (caseWhen.otherwise() != null) {
                collect(caseWhen.otherwise(), names);
            }
        }
    }

    private static String bareTable(String qualified) {
        int dot = qualified == null ? -1 : qualified.indexOf('.');
        return dot >= 0 ? qualified.substring(dot + 1) : qualified;
    }

    private static String quote(String identifier) {
        return "`" + identifier.replace("`", "``") + "`";
    }

    private static boolean isExpressionKeyword(String word) {
        if (word == null) {
            return false;
        }
        String upper = word.toUpperCase(Locale.ROOT);
        return Set.of("CASE", "WHEN", "THEN", "ELSE", "END", "CAST", "AS", "AND", "OR",
                "INT", "BIGINT", "DECIMAL", "NUMERIC", "VARCHAR", "STRING", "SELECT", "FROM",
                "WHERE", "DISTINCT", "GROUP", "HAVING", "ORDER", "LIMIT", "OFFSET", "JOIN",
                "INNER", "LEFT", "RIGHT", "FULL", "CROSS", "NATURAL", "UNION", "INTERSECT",
                "EXCEPT", "WITH", "INTO", "FOR", "LOCK", "OVER", "PARTITION", "EXISTS", "IN",
                "BETWEEN", "IS", "NOT", "LIKE", "REGEXP", "RLIKE", "DIV", "INSERT", "UPDATE",
                "DELETE", "DROP", "ALTER", "TRUNCATE", "CREATE", "REPLACE", "MERGE", "CALL",
                "GRANT", "REVOKE", "OUTFILE", "DUMPFILE").contains(upper);
    }

    // ---------------------------------------------------------------- 词法

    private enum TokenKind {
        WORD,
        IDENT,
        STRING,
        NUMBER,
        SYMBOL
    }

    private static final class SqlToken {
        final TokenKind kind;
        final String text;
        final String sqlText;
        final int start;
        final int end;

        SqlToken(TokenKind kind, String text, String sqlText, int start, int end) {
            this.kind = kind;
            this.text = text;
            this.sqlText = sqlText;
            this.start = start;
            this.end = end;
        }

        boolean isSymbol(String symbol) {
            return kind == TokenKind.SYMBOL && text.equals(symbol);
        }

        boolean isWord(String word) {
            return kind == TokenKind.WORD && text.equalsIgnoreCase(word);
        }

        boolean isIdentifier() {
            return kind == TokenKind.IDENT || kind == TokenKind.WORD;
        }

        boolean isAliasPredecessor() {
            if (kind == TokenKind.SYMBOL) {
                return text.equals(")");
            }
            if (kind == TokenKind.NUMBER || kind == TokenKind.STRING || kind == TokenKind.IDENT) {
                return true;
            }
            if (kind == TokenKind.WORD) {
                return !Set.of("CASE", "WHEN", "THEN", "ELSE", "AS", "CAST", "AND", "OR",
                        "IN", "BETWEEN", "IS", "NOT", "LIKE", "REGEXP", "RLIKE", "DIV").contains(
                        text.toUpperCase(Locale.ROOT));
            }
            return false;
        }
    }

    private static final class SqlSyntaxException extends RuntimeException {
        final String code;
        final int position;

        SqlSyntaxException(String code, String message, int position) {
            super(message);
            this.code = code;
            this.position = position;
        }
    }

    private static List<SqlToken> tokenize(String sql) {
        List<SqlToken> tokens = new ArrayList<>();
        int i = 0;
        while (i < sql.length()) {
            char c = sql.charAt(i);
            if (Character.isWhitespace(c)) {
                i++;
                continue;
            }
            if (sql.startsWith("--", i) || sql.startsWith("/*", i) || c == '#') {
                throw new SqlSyntaxException(Codes.UNSUPPORTED,
                        "SQL 中不接受注释（--、/* */、#）", i);
            }
            if (c == '\'') {
                int start = i++;
                boolean closed = false;
                while (i < sql.length()) {
                    char ch = sql.charAt(i);
                    if (ch == '\'') {
                        if (i + 1 < sql.length() && sql.charAt(i + 1) == '\'') {
                            i += 2;
                            continue;
                        }
                        i++;
                        closed = true;
                        break;
                    }
                    i++;
                }
                if (!closed) {
                    throw new SqlSyntaxException(Codes.SYNTAX, "字符串字面量没有闭合", start);
                }
                tokens.add(new SqlToken(TokenKind.STRING, sql.substring(start, i),
                        sql.substring(start, i), start, i));
                continue;
            }
            if (c == '`') {
                int start = i;
                int end = sql.indexOf('`', i + 1);
                if (end < 0) {
                    throw new SqlSyntaxException(Codes.SYNTAX, "反引号没有闭合", start);
                }
                tokens.add(new SqlToken(TokenKind.IDENT, sql.substring(i + 1, end),
                        sql.substring(start, end + 1), start, end + 1));
                i = end + 1;
                continue;
            }
            if (c == '"') {
                throw new SqlSyntaxException(Codes.SYNTAX,
                        "字符串请使用单引号；标识符请使用反引号", i);
            }
            if (Character.isDigit(c)) {
                int start = i;
                while (i < sql.length() && (Character.isDigit(sql.charAt(i)) || sql.charAt(i) == '.')) {
                    i++;
                }
                String text = sql.substring(start, i);
                if (text.chars().filter(ch -> ch == '.').count() > 1) {
                    throw new SqlSyntaxException(Codes.SYNTAX, "数值格式非法：" + text, start);
                }
                tokens.add(new SqlToken(TokenKind.NUMBER, text, text, start, i));
                continue;
            }
            if (Character.isLetter(c) || c == '_' || c == '$') {
                int start = i;
                while (i < sql.length()
                        && (Character.isLetterOrDigit(sql.charAt(i)) || sql.charAt(i) == '_' || sql.charAt(i) == '$')) {
                    i++;
                }
                String text = sql.substring(start, i);
                tokens.add(new SqlToken(TokenKind.WORD, text, text, start, i));
                continue;
            }
            String two = i + 1 < sql.length() ? sql.substring(i, i + 2) : "";
            if (two.equals("<>") || two.equals("<=") || two.equals(">=") || two.equals("!=")) {
                tokens.add(new SqlToken(TokenKind.SYMBOL, two, two, i, i + 2));
                i += 2;
                continue;
            }
            if ("()+-*/,<=>.;".indexOf(c) >= 0) {
                String text = String.valueOf(c);
                tokens.add(new SqlToken(TokenKind.SYMBOL, text, text, i, i + 1));
                i++;
                continue;
            }
            throw new SqlSyntaxException(Codes.SYNTAX, "无法识别的字符：" + c, i);
        }
        return tokens;
    }
}
