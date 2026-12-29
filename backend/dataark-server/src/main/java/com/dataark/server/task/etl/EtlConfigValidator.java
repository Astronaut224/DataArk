package com.dataark.server.task.etl;

import com.dataark.engine.etl.EtlColumn;
import com.dataark.engine.etl.Expression;
import com.dataark.engine.etl.ExpressionCompiler;
import com.dataark.engine.etl.ExpressionJson;
import com.dataark.engine.etl.L4Validator;
import com.dataark.engine.etl.SqlType;
import com.dataark.engine.etl.TypeIssue;
import com.dataark.engine.etl.ValidationOptions;
import com.dataark.server.metadata.ColumnInfo;
import com.dataark.server.metadata.MetadataService;
import com.dataark.server.metadata.TableSchema;
import com.dataark.server.task.spec.ComputedColumnSpec;
import com.dataark.server.task.spec.EtlTableConfig;
import com.dataark.server.task.spec.FilterSpec;
import com.dataark.server.task.spec.ColumnMapping;
import com.dataark.server.task.spec.TableRouteSpec;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * ETL 配置校验：把持久化的 AST 变成"可执行 + 已渲染"的形态，并把所有不该放行的配置拦在保存期。
 *
 * <p>职责（ETL-P2-DESIGN §5.3）：
 * <ol>
 *   <li>读**源表**结构 → 每个表达式走 {@link ExpressionCompiler}（类型校验 + 双渲染 + L4）；</li>
 *   <li>读**目标表**结构 → 计算列必须已存在、类型放得下、不能是主键列（不自动建列/改列）；</li>
 *   <li>过滤器必须是布尔、且**只引用源表字段**（当前产品功能边界，不是引擎限制）；</li>
 *   <li>一次收集全部问题，并给每条问题带**字段 + 可执行建议**（试算接口直接展示）。</li>
 * </ol>
 */
@Component
public class EtlConfigValidator {

    private static final Logger log = LoggerFactory.getLogger(EtlConfigValidator.class);

    /** 过滤条件引用了计算列时的专用问题码（产品边界，不是引擎限制）。 */
    public static final String FILTER_REFERENCES_COMPUTED = "E310";

    /** 目标列缺失/类型不兼容。 */
    public static final String TARGET_MISMATCH = "E320";

    /** 计算列落在主键/键列上。 */
    public static final String COMPUTED_ON_KEY = "E330";

    /** 目标列重复（字段映射与计算列重名）。 */
    public static final String DUPLICATE_TARGET = "E340";

    private final MetadataService metadataService;
    private final L4Validator l4Validator;

    public EtlConfigValidator(MetadataService metadataService, L4Validator l4Validator) {
        this.metadataService = metadataService;
        this.l4Validator = l4Validator;
    }

    /**
     * 一条结构化问题：**问题码 + 字段 + 原因 + 可执行建议**。
     *
     * <p>为什么不用纯字符串：试算接口要把"哪一列、为什么、怎么改"分别给到界面，
     * 靠中文文案反解析既脆弱又容易随文案改动失效（ETL-P2-DESIGN §4.1）。
     *
     * @param code       稳定问题码（引擎的 {@code E1xx} 或本层的 {@code E3xx}）
     * @param field      出错的对象（计算列名 / 源表列名 / {@code filter}）
     * @param message    面向用户的原因
     * @param suggestion 可执行的修正建议
     */
    public record Problem(String code, String field, String message, String suggestion,
                          Integer position) {

        /** 兼容构造：没有 SQL 位置的既有问题。 */
        public Problem(String code, String field, String message, String suggestion) {
            this(code, field, message, suggestion, null);
        }

        /** 保存路径只关心文案，用这个转成字符串。 */
        public String toMessage() {
            return field == null || field.isBlank()
                    ? "[" + code + "] " + message
                    : "[" + code + "] " + field + "：" + message;
        }
    }

    /** 修正建议：按问题码给"下一步怎么做"，避免用户只看到"不合法"。 */
    static String suggestionFor(String code) {
        return switch (code) {
            case TypeIssue.Issues.UNKNOWN_COLUMN -> "请从源表已有字段中选择；列名区分大小写";
            case TypeIssue.Issues.FUNCTION_NOT_ALLOWED ->
                    "本期只支持 ROUND / UPPER；其他函数需先在测试环境验证语义后再开放";
            case TypeIssue.Issues.ARITY_MISMATCH, TypeIssue.Issues.ARGUMENT_TYPE ->
                    "检查参数个数与类型：ROUND(数值, 小数位字面量)、UPPER(字符串)";
            case TypeIssue.Issues.ARITHMETIC_NOT_NUMERIC -> "算术两侧都用数值字段，或先用 CAST 转成数值类型";
            case TypeIssue.Issues.NULLABLE_ARITHMETIC ->
                    "该列允许 NULL，而 CDC 的算术不做 NULL 传播（NULL+1 会抛异常）。请改用非空列；"
                            + "本期不支持用确认开关绕过";
            case TypeIssue.Issues.NULLABLE_COMPARISON -> "请改用非空列做比较，或等可空列比较语义验证通过";
            case TypeIssue.Issues.DIVISION_NOT_ROUNDED ->
                    "写成 ROUND(被除数 / 除数, 小数位)，例如 ROUND(amount / rate, 2)";
            case TypeIssue.Issues.DIVISION_BY_ZERO -> "除数不能是字面量 0";
            case TypeIssue.Issues.DIVISION_DIVISOR_UNGUARDED -> "请改用非零常量作除数；列作除数可能导致除零异常";
            case TypeIssue.Issues.DIVISION_COMBINATION_UNVERIFIED ->
                    "该类型组合的除法尚未验证一致，请改为已验证组合（DECIMAL(12,4) 且 ROUND 到 2 位）";
            case TypeIssue.Issues.CAST_LOSES_PRECISION -> "放宽目标类型，或改用不会丢精度的 CAST 目标";
            case TypeIssue.Issues.CAST_TYPE_NOT_ALLOWED -> "只允许数值之间、字符串之间转换；本期不支持数值转字符串";
            case TypeIssue.Issues.CASE_TYPE_MISMATCH -> "让 CASE 各分支返回同一类型（必要时显式 CAST）";
            case TypeIssue.Issues.CASE_MAY_BE_NULL -> "补一个 ELSE 分支，或让目标列允许 NULL";
            case TypeIssue.Issues.TARGET_CAPACITY -> "放宽目标列精度/长度，或在表达式里显式 CAST 到你确认的精度";
            case TypeIssue.Issues.CONSTANT_OVERFLOW -> "把常量改小，或拆成多步计算";
            case TypeIssue.Issues.SYNTAX -> "检查表达式结构是否完整（括号、分支、参数）";
            case TypeIssue.Issues.L4_UNAVAILABLE ->
                    "在服务端配置 DATAARK_ENGINE_FLINK_CDC_HOME 后重新校验；未通过 L4 的表达式不会被保存";
            case TypeIssue.Issues.L4_COMPILE_FAILED -> "按提示调整表达式（常见原因：跨类型运算、字面量类型不匹配）";
            case FILTER_REFERENCES_COMPUTED -> "过滤条件改用源表字段；引用计算列的能力尚未开放";
            case TARGET_MISMATCH -> "先在 Doris 建好目标列并放宽精度，或在表达式里显式 CAST";
            case COMPUTED_ON_KEY -> "改用普通列承载计算结果，不要改写主键/键列";
            case DUPLICATE_TARGET -> "同一目标列只能有一种来源：要么字段映射，要么计算列";
            case "E400" -> "缩短 SQL（上限 8000 字符），只保留当前路由需要的投影与 WHERE";
            case "E401" -> "检查 SELECT/FROM/WHERE 结构、引号与括号是否完整";
            case "E402" -> "只写单条 SELECT ... FROM 当前源表 [WHERE ...]；不支持 JOIN、子查询、聚合、排序、限制、注释与多语句";
            case "E403" -> "把 FROM 改为当前路由配置的源表（可写库限定名或表别名）";
            case "E404" -> "给表达式加目标列名，例如 UPPER(name) AS name_upper";
            case "E405" -> "在 SELECT 中覆盖所有目标写入列，或用 * 展开源表全部列后再确认";
            case "E406" -> "删除该列或先在 Doris 目标表建好对应列；平台不会自动建列/改列";
            case "E407" -> "语句只支持单条 SELECT FROM 当前源表 [WHERE ...]";
            case "E300" -> "该配置由更高版本平台保存，请升级平台后再打开";
            default -> "按提示调整后再试；如需该能力，请先在测试环境做真机验证";
        };
    }

    /** 渲染结果：装配器直接用它拼 {@code TableTransform}，不再自己解析 AST。 */
    public record RenderedColumn(String sinkColumn, String cdcText, String mysqlText, SqlType type) {
    }

    /** 编译阶段问题码（L4）：它们不阻止渲染，只影响"是否已验证"的结论。 */
    static boolean isCompileStage(String code) {
        return TypeIssue.Issues.L4_UNAVAILABLE.equals(code)
                || TypeIssue.Issues.L4_COMPILE_FAILED.equals(code);
    }

    private static boolean hasHardIssue(List<Problem> issues) {
        return issues.stream().anyMatch(issue -> !isCompileStage(issue.code()));
    }

    /**
     * 一张表的渲染结果。
     *
     * @param l4 该表所有表达式（含过滤）的 L4 聚合结论：任一"不可用"即不可用，任一"未通过"即未通过。
     *           界面据此区分"校验通过 / 编译未通过 / 未验证"，**不能**把不可用当成通过。
     */
    public record RenderedRoute(String sourceTable, List<RenderedColumn> columns, String filterCdcText,
                                String filterMysqlText, com.dataark.engine.etl.L4Result l4) {
    }

    /** 校验结果：{@code issues} 非空时不得保存。 */
    public record Result(List<RenderedRoute> routes, List<Problem> issues) {

        public boolean ok() {
            return issues.isEmpty();
        }

        /** 兼容视图：保存路径与既有测试只关心文案。 */
        public List<String> problems() {
            return issues.stream().map(Problem::toMessage).toList();
        }
    }

    // ---------------------------------------------------------------- 对外入口

    /** 兼容入口（字符串问题）：保存链与既有测试使用。 */
    public RenderedRoute validateRoute(String sourceDatasourceId, String sinkDatasourceId,
                                       TableRouteSpec route, List<String> problems) {
        List<Problem> issues = new ArrayList<>();
        RenderedRoute rendered = validateRouteDetailed(sourceDatasourceId, sinkDatasourceId, route, issues);
        issues.forEach(issue -> problems.add(issue.toMessage()));
        return rendered;
    }

    /** 兼容入口（字符串问题）：整份文档。 */
    public Result validateAll(String sourceDatasourceId, String sinkDatasourceId, List<TableRouteSpec> routes) {
        List<Problem> issues = new ArrayList<>();
        List<RenderedRoute> rendered = new ArrayList<>();
        for (TableRouteSpec route : routes) {
            RenderedRoute routeResult =
                    validateRouteDetailed(sourceDatasourceId, sinkDatasourceId, route, issues);
            if (routeResult != null) {
                rendered.add(routeResult);
            }
        }
        checkDuplicateSinkColumns(routes, issues);
        return new Result(List.copyOf(rendered), List.copyOf(issues));
    }

    /**
     * 校验一张表并返回结构化问题（试算接口使用）。
     *
     * @param issues 问题收集器（就地追加）
     * @return 渲染结果；有错误时为 {@code null}
     */
    public RenderedRoute validateRouteDetailed(String sourceDatasourceId, String sinkDatasourceId,
                                               TableRouteSpec route, List<Problem> issues) {
        EtlTableConfig etl = route.etl();
        if (etl == null || etl.isEmpty()) {
            return null;
        }
        String label = "表 " + route.sourceTable();
        if (etl.expressionAstVersion() != ExpressionJson.CURRENT_AST_VERSION) {
            issues.add(new Problem("E300", null,
                    label + " 的表达式结构版本 " + etl.expressionAstVersion()
                            + " 不受支持（当前 " + ExpressionJson.CURRENT_AST_VERSION + "）",
                    suggestionFor("E300")));
            return null;
        }

        ReadColumns sourceSchema = readColumns(sourceDatasourceId, route.sourceTable(), "源表", issues);
        if (sourceSchema == null) {
            return null;
        }
        Set<String> computedNames = new HashSet<>();
        etl.computedColumns().forEach(column -> computedNames.add(column.sinkColumn()));

        List<RenderedColumn> rendered = new ArrayList<>();
        List<com.dataark.engine.etl.L4Result> l4Results = new ArrayList<>();
        for (ComputedColumnSpec column : etl.computedColumns()) {
            RenderedColumn renderedColumn = compile(column.expression(), etl.expressionAstVersion(),
                    sourceSchema, column.sinkColumn(), label, issues, l4Results);
            if (renderedColumn != null) {
                rendered.add(renderedColumn);
            }
        }

        String filterCdc = null;
        String filterMysql = null;
        if (etl.filter() != null) {
            FilterCompiled compiled = validateFilter(etl.filter(), etl.expressionAstVersion(),
                    sourceSchema, computedNames, label, issues, l4Results);
            if (compiled != null) {
                filterCdc = compiled.cdc();
                filterMysql = compiled.mysql();
            }
        }

        // 编译阶段问题（L4 不可用/不通过）**不丢弃渲染结果**：界面要能同时显示
        // "表达式文本长这样"和"但它没通过真实引擎校验"，这是两件事（你的要求：四态不可折叠）
        if (hasHardIssue(issues)) {
            return null;
        }
        validateTarget(sinkDatasourceId, route.sinkTable(), rendered, route, sourceSchema, label, issues);
        if (hasHardIssue(issues)) {
            return null;
        }
        return new RenderedRoute(route.sourceTable(), List.copyOf(rendered), filterCdc, filterMysql,
                aggregateL4(l4Results));
    }

    // ---------------------------------------------------------------- 内部

    private record FilterCompiled(String cdc, String mysql) {
    }

    /** 聚合多份 L4 结论：最悲观者胜（不可用 > 未通过 > 通过）。 */
    static com.dataark.engine.etl.L4Result aggregateL4(List<com.dataark.engine.etl.L4Result> results) {
        if (results.isEmpty()) {
            return null;
        }
        boolean anyUnavailable = false;
        String unavailableDetail = "";
        for (com.dataark.engine.etl.L4Result result : results) {
            if (!result.available()) {
                anyUnavailable = true;
                if (unavailableDetail.isEmpty()) {
                    unavailableDetail = result.detail();
                }
            } else if (!result.compiled()) {
                return result;
            }
        }
        if (anyUnavailable) {
            return com.dataark.engine.etl.L4Result.unavailable(unavailableDetail);
        }
        return com.dataark.engine.etl.L4Result.passed();
    }

    private RenderedColumn compile(JsonNode ast, int astVersion, ReadColumns sourceSchema,
                                   String sinkColumn, String label, List<Problem> issues,
                                   List<com.dataark.engine.etl.L4Result> l4Results) {
        Expression expression;
        try {
            expression = ExpressionJson.fromJson(ast, astVersion);
        } catch (ExpressionJson.ExpressionJsonException e) {
            issues.add(new Problem(e.code(), sinkColumn, label + "：" + e.getMessage(),
                    suggestionFor(e.code())));
            return null;
        }
        if (rejectUnsupportedRefs(expression, sourceSchema, sinkColumn, label, issues)) {
            return null;
        }
        ExpressionCompiler.CompileResult result = ExpressionCompiler.compileExpression(
                expression, sourceSchema.usable(), validationOptions(), l4Validator);
        if (result.l4() != null) {
            l4Results.add(result.l4());
        }
        if (!result.ok()) {
            addIssues(result, sinkColumn, label, issues);
            boolean onlyCompileStage = result.issues().stream().allMatch(issue -> isCompileStage(issue.code()));
            if (!onlyCompileStage) {
                return null;
            }
        }
        return new RenderedColumn(sinkColumn, result.cdcText(), result.mysqlText(), result.type());
    }

    private FilterCompiled validateFilter(FilterSpec filter, int astVersion, ReadColumns sourceSchema,
                                          Set<String> computedNames, String label, List<Problem> issues,
                                          List<com.dataark.engine.etl.L4Result> l4Results) {
        Expression expression;
        try {
            expression = ExpressionJson.fromJson(filter.expression(), astVersion);
        } catch (ExpressionJson.ExpressionJsonException e) {
            issues.add(new Problem(e.code(), "filter", label + " 的过滤条件：" + e.getMessage(),
                    suggestionFor(e.code())));
            return null;
        }
        // 先做"引用计算列"的专门检查：这是**产品功能边界**，要给用户看得懂的文案，
        // 不能让他看到"未知列"而以为列名写错了（ETL-P2-DESIGN §5.2 决策 2）
        List<String> hits = referencedColumns(expression).stream().filter(computedNames::contains).toList();
        if (!hits.isEmpty()) {
            issues.add(new Problem(FILTER_REFERENCES_COMPUTED, "filter",
                    label + " 的过滤条件引用了计算列 " + hits
                            + "：当前版本过滤条件仅支持引用源表字段，暂不支持引用计算列"
                            + "（这是 DataArk 当前的产品功能边界，不是 Flink CDC 引擎限制）",
                    suggestionFor(FILTER_REFERENCES_COMPUTED)));
            return null;
        }
        if (rejectUnsupportedRefs(expression, sourceSchema, "filter", label + " 的过滤条件", issues)) {
            return null;
        }
        ExpressionCompiler.CompileResult result = ExpressionCompiler.compileExpression(
                expression, sourceSchema.usable(), validationOptions(), l4Validator);
        if (result.l4() != null) {
            l4Results.add(result.l4());
        }
        if (!result.ok()) {
            addIssues(result, "filter", label + " 的过滤条件", issues);
            boolean onlyCompileStage = result.issues().stream().allMatch(issue -> isCompileStage(issue.code()));
            if (!onlyCompileStage) {
                return null;
            }
        }
        if (result.type().kind() != SqlType.Kind.BOOLEAN) {
            issues.add(new Problem(TypeIssue.Issues.LOGICAL_NOT_BOOLEAN, "filter",
                    label + " 的过滤条件必须是布尔表达式（例如 qty > 0），实际结果类型 " + result.type().sqlName(),
                    "用比较（>、<、=、<>）或 AND/OR 组合出布尔条件"));
            return null;
        }
        if (result.nullable()) {
            issues.add(new Problem(TypeIssue.Issues.CASE_MAY_BE_NULL, "filter",
                    label + " 的过滤条件可能返回 NULL（含可空列或缺少 ELSE 的 CASE），NULL 行的过滤语义尚未验证",
                    "改用非空列，或补全 CASE 分支"));
            return null;
        }
        return new FilterCompiled(result.cdcText(), result.mysqlText());
    }

    private void addIssues(ExpressionCompiler.CompileResult result, String field, String label,
                           List<Problem> issues) {
        for (TypeIssue issue : result.issues()) {
            issues.add(new Problem(issue.code(), field, label + "：" + issue.message(),
                    suggestionFor(issue.code())));
        }
    }

    private void validateTarget(String sinkDatasourceId, String sinkTable, List<RenderedColumn> columns,
                                TableRouteSpec route, ReadColumns sourceSchema,
                                String label, List<Problem> issues) {
        boolean sqlMode = route.etl() != null && route.etl().sqlMode();
        if (columns.isEmpty() && !sqlMode) {
            return;
        }
        ReadColumns targetSchema = readColumns(sinkDatasourceId, sinkTable, "目标表", issues);
        if (targetSchema == null) {
            return;
        }
        Map<String, EtlColumn> byName = new LinkedHashMap<>();
        targetSchema.usable().forEach(column -> byName.put(column.name(), column));

        for (RenderedColumn column : columns) {
            EtlColumn target = byName.get(column.sinkColumn());
            if (target == null) {
                String unsupported = targetSchema.unsupported().get(column.sinkColumn());
                if (unsupported != null) {
                    // 列**存在**，只是类型落不进受支持集合：照实说是"类型不支持"，
                    // 不要报成"不存在"——后者会让人去手工建列，方向完全错（2026-12-11 实测踩过）
                    issues.add(new Problem(TARGET_MISMATCH, column.sinkColumn(),
                            label + " 的计算列 " + column.sinkColumn() + " 在目标表 " + sinkTable
                                    + " 里存在，但类型不能用于表达式：" + unsupported,
                            "把该目标列改成 INT/BIGINT/DECIMAL/VARCHAR，或改用其它目标列"));
                    continue;
                }
                issues.add(new Problem(TARGET_MISMATCH, column.sinkColumn(),
                        label + " 的计算列 " + column.sinkColumn() + " 在目标表 " + sinkTable
                                + " 里不存在（平台不会自动建列/改列）；建议的目标类型 "
                                + column.type().sqlName(),
                        suggestionFor(TARGET_MISMATCH)));
                continue;
            }
            if (!SqlType.canHold(target.type(), column.type())) {
                issues.add(new Problem(TARGET_MISMATCH, column.sinkColumn(),
                        label + " 的计算列 " + column.sinkColumn() + " 推断类型 " + column.type().sqlName()
                                + " 放不进目标列类型 " + target.type().sqlName(),
                        suggestionFor(TARGET_MISMATCH)));
            }
        }

        // 批次 S：SQL 的裸列映射同样要校验目标列存在与容量（不能只校验计算列）
        if (sqlMode) {
            Map<String, EtlColumn> sourceByName = new LinkedHashMap<>();
            sourceSchema.usable().forEach(column -> sourceByName.put(column.name(), column));
            for (ColumnMapping mapping : route.columns()) {
                EtlColumn source = sourceByName.get(mapping.sourceColumn());
                EtlColumn target = byName.get(mapping.sinkColumn());
                if (target == null) {
                    String unsupported = targetSchema.unsupported().get(mapping.sinkColumn());
                    if (unsupported != null) {
                        issues.add(new Problem(TARGET_MISMATCH, mapping.sinkColumn(),
                                label + " 的 SQL 映射目标列 " + mapping.sinkColumn() + " 在目标表 " + sinkTable
                                        + " 里存在，但类型不能用于表达式：" + unsupported,
                                "把该目标列改成 INT/BIGINT/DECIMAL/VARCHAR，或改用其它目标列"));
                    } else {
                        issues.add(new Problem(TARGET_MISMATCH, mapping.sinkColumn(),
                                label + " 的 SQL 映射目标列 " + mapping.sinkColumn() + " 在目标表 " + sinkTable
                                        + " 里不存在（平台不会自动建列/改列）",
                                suggestionFor(TARGET_MISMATCH)));
                    }
                    continue;
                }
                if (source == null) {
                    continue; // 源列问题由 SQL 编译门面报告
                }
                if (!SqlType.canHold(target.type(), source.type())) {
                    issues.add(new Problem(TARGET_MISMATCH, mapping.sinkColumn(),
                            label + " 的 SQL 映射列 " + mapping.sourceColumn() + "→" + mapping.sinkColumn()
                                    + " 源类型 " + source.type().sqlName() + " 放不进目标列类型 "
                                    + target.type().sqlName(),
                            suggestionFor(TARGET_MISMATCH)));
                }
            }
        }
    }

    /** 计算列不能是主键：改写主键会让 upsert 语义错乱。 */
    public void checkNotKeyColumns(String sinkDatasourceId, String sinkTable, List<String> sinkColumns,
                                   String label, List<String> problems) {
        List<Problem> issues = new ArrayList<>();
        checkNotKeyColumnsDetailed(sinkDatasourceId, sinkTable, sinkColumns, label, issues);
        issues.forEach(issue -> problems.add(issue.toMessage()));
    }

    /** 结构化版本（试算接口使用）。 */
    public void checkNotKeyColumnsDetailed(String sinkDatasourceId, String sinkTable, List<String> sinkColumns,
                                           String label, List<Problem> issues) {
        if (sinkColumns.isEmpty()) {
            return;
        }
        TableSchema schema;
        try {
            schema = metadataService.readTable(sinkDatasourceId, bareTable(sinkTable));
        } catch (RuntimeException e) {
            issues.add(new Problem(TARGET_MISMATCH, null,
                    label + " 读取目标表结构失败：" + e.getMessage(), "确认目标数据源可连通、表名正确"));
            return;
        }
        Set<String> keyColumns = new HashSet<>();
        for (ColumnInfo column : schema.columns()) {
            if (column.columnKey() != null && !column.columnKey().isBlank()) {
                keyColumns.add(column.name());
            }
        }
        if (schema.keyModel() != null) {
            keyColumns.addAll(schema.keyModel().keyColumns());
        }
        for (String column : sinkColumns) {
            if (keyColumns.contains(column)) {
                issues.add(new Problem(COMPUTED_ON_KEY, column,
                        label + " 的计算列不能是主键/键列 " + column + "：改写键列会破坏 Doris 的 upsert 语义",
                        suggestionFor(COMPUTED_ON_KEY)));
            }
        }
    }

    /**
     * 读取表结构：返回**可用列**与**不可用列的原因**。
     *
     * <p>为什么不支持类型的列不直接拒整表：真实表里常有 {@code text}/{@code json} 列，
     * 但表达式可能完全用不到它们。只有**被引用**时才拒绝。
     */
    private ReadColumns readColumns(String datasourceId, String table, String what, List<Problem> issues) {
        TableSchema schema;
        try {
            schema = metadataService.readTable(datasourceId, bareTable(table));
        } catch (RuntimeException e) {
            issues.add(new Problem(TARGET_MISMATCH, null,
                    "读取" + what + " " + table + " 的结构失败：" + e.getMessage(),
                    "确认数据源可连通、库表名正确"));
            return null;
        }
        List<EtlColumn> columns = new ArrayList<>();
        Map<String, String> unsupported = new LinkedHashMap<>();
        for (ColumnInfo column : schema.columns()) {
            try {
                columns.add(SqlTypeMapper.toEtlColumn(column));
            } catch (SqlTypeMapper.UnsupportedTypeException e) {
                unsupported.put(column.name(), e.getMessage());
            }
        }
        return new ReadColumns(columns, unsupported, what + " " + table);
    }

    private record ReadColumns(List<EtlColumn> usable, Map<String, String> unsupported, String label) {
    }

    /** 表达式引用了不支持的列时给出该列的具体原因。 */
    private boolean rejectUnsupportedRefs(Expression expression, ReadColumns columns, String field,
                                          String label, List<Problem> issues) {
        for (String name : referencedColumns(expression)) {
            String reason = columns.unsupported().get(name);
            if (reason != null) {
                issues.add(new Problem(TypeIssue.Issues.ARGUMENT_TYPE, field,
                        label + "：列 `" + name + "` 不能参与表达式——" + reason,
                        "改用受支持的类型（INT/BIGINT/DECIMAL/VARCHAR），或先在下游处理该列"));
                return true;
            }
        }
        return false;
    }

    private static void checkDuplicateSinkColumns(List<TableRouteSpec> routes, List<Problem> issues) {
        for (TableRouteSpec route : routes) {
            if (!route.hasEtl()) {
                continue;
            }
            Set<String> seen = new HashSet<>();
            route.columns().forEach(column -> seen.add(column.sinkColumn()));
            for (ComputedColumnSpec column : route.etl().computedColumns()) {
                if (!seen.add(column.sinkColumn())) {
                    issues.add(new Problem(DUPLICATE_TARGET, column.sinkColumn(),
                            "表 " + route.sourceTable() + " 的目标列 " + column.sinkColumn()
                                    + " 同时出现在字段映射与计算列中：同一列只能有一种来源",
                            suggestionFor(DUPLICATE_TARGET)));
                }
            }
        }
    }

    /** 取表达式里引用到的源列名（用于"过滤条件引用计算列"的专门判定）。 */
    public static List<String> referencedColumns(Expression expression) {
        List<String> names = new ArrayList<>();
        collect(expression, names);
        return names;
    }

    private static void collect(Expression expression, List<String> names) {
        if (expression instanceof Expression.ColumnRef column) {
            names.add(column.name());
            return;
        }
        if (expression instanceof Expression.Cast cast) {
            collect(cast.operand(), names);
            return;
        }
        if (expression instanceof Expression.Call call) {
            call.arguments().forEach(argument -> collect(argument, names));
            return;
        }
        if (expression instanceof Expression.BinaryExpr binary) {
            collect(binary.left(), names);
            collect(binary.right(), names);
            return;
        }
        if (expression instanceof Expression.CaseWhen caseWhen) {
            caseWhen.branches().forEach(branch -> {
                collect(branch.condition(), names);
                collect(branch.result(), names);
            });
            if (caseWhen.otherwise() != null) {
                collect(caseWhen.otherwise(), names);
            }
        }
    }

    /**
     * 校验选项：**可空列相关一律保持严格**（不允许仅凭用户确认绕过）。
     *
     * <p>列除数（可能为 0）由"保存动作"承担确认，其余保持 strict。
     */
    private ValidationOptions validationOptions() {
        return ValidationOptions.strict().withAllowNonLiteralDivisor(true);
    }

    private static String bareTable(String qualified) {
        int dot = qualified.indexOf('.');
        return dot >= 0 ? qualified.substring(dot + 1) : qualified;
    }

    /** 供日志使用的概要（不含任何表达式细节，避免把配置写进日志）。 */
    public void logSummary(String taskName, Result result) {
        if (!result.ok()) {
            log.info("ETL 校验未通过：task={}, problems={}", taskName, result.issues().size());
            return;
        }
        int columns = result.routes().stream().mapToInt(route -> route.columns().size()).sum();
        log.info("ETL 校验通过：task={}, routes={}, computedColumns={}",
                taskName, result.routes().size(), columns);
    }
}
