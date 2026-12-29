package com.dataark.server.task.etl;

import com.dataark.engine.etl.CdcRenderer;
import com.dataark.engine.etl.EtlColumn;
import com.dataark.engine.etl.Expression;
import com.dataark.engine.etl.ExpressionJson;
import com.dataark.engine.etl.SqlTableInputCompiler;
import com.dataark.engine.etl.SqlType;
import com.dataark.engine.etl.ValidationOptions;
import com.dataark.server.metadata.ColumnInfo;
import com.dataark.server.metadata.MetadataService;
import com.dataark.server.metadata.TableSchema;
import com.dataark.server.task.spec.ColumnMapping;
import com.dataark.server.task.spec.ComputedColumnSpec;
import com.dataark.server.task.spec.EtlTableConfig;
import com.dataark.server.task.spec.FilterSpec;
import com.dataark.server.task.spec.TableRouteSpec;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * 服务端 SQL 表输入派生门面：读元数据 → 调用引擎编译门面 → 转成既有持久化执行结构。
 *
 * <p>**派生结果才落库/执行**：columns 进入路由列映射，表达式进入计算列 AST，WHERE 进入过滤 AST；
 * 原始 SQL 原文只用于回显、审计与下次重新编译。任何客户端传来的派生字段都不会经过这里。
 */
@Component
public class EtlSqlCompiler {

    private final MetadataService metadataService;

    public EtlSqlCompiler(MetadataService metadataService) {
        this.metadataService = metadataService;
    }

    /** 一条输出列预览（映射或计算列）。 */
    public record Output(String sinkColumn, String sourceColumn, String cdcText, String mysqlText,
                         String type, boolean nullable, boolean computed) {
    }

    /**
     * 派生结果。
     *
     * @param route       派生后的路由（列映射 + 计算列 AST + 过滤 AST + SQL 原始元数据）
     * @param problems    编译问题（为空表示引擎层通过）
     * @param normalized  规范化 SQL（失败时可能为 null）
     * @param outputs     全部输出列（映射在前、计算列按投影顺序穿插的实际顺序）
     */
    public record Derivation(TableRouteSpec route, List<EtlConfigValidator.Problem> problems,
                             String normalizedSql, List<Output> outputs) {

        public boolean ok() {
            return problems.isEmpty();
        }
    }

    /** 编辑方式转换结果；{@code problems} 非空时调用方不得应用 {@code route}。 */
    public record Conversion(TableRouteSpec route, String normalizedSql,
                             List<EtlConfigValidator.Problem> problems) {
    }

    /**
     * 编译 SQL 模式路由。
     */
    public Derivation derive(String sourceDatasourceId, String sinkDatasourceId,
                             String sourceTable, String sinkTable, EtlTableConfig etl) {
        List<EtlConfigValidator.Problem> problems = new ArrayList<>();
        if (etl == null || !etl.sqlMode()) {
            return new Derivation(new TableRouteSpec(sourceTable, sinkTable, List.of(), etl),
                    problems, null, List.of());
        }

        TableSchema sourceSchema;
        try {
            sourceSchema = metadataService.readTable(sourceDatasourceId, bareTable(sourceTable));
        } catch (RuntimeException e) {
            problems.add(new EtlConfigValidator.Problem("E320", null,
                    "读取源表 " + sourceTable + " 的结构失败：" + e.getMessage(),
                    "确认数据源可连通、库表名正确"));
            return new Derivation(new TableRouteSpec(sourceTable, sinkTable, List.of(), etl),
                    problems, null, List.of());
        }

        List<EtlColumn> sourceColumns = new ArrayList<>();
        Map<String, String> unsupportedSource = new LinkedHashMap<>();
        for (ColumnInfo column : sourceSchema.columns()) {
            try {
                sourceColumns.add(SqlTypeMapper.toEtlColumn(column));
            } catch (SqlTypeMapper.UnsupportedTypeException e) {
                unsupportedSource.put(column.name(), e.getMessage());
            }
        }

        TableSchema targetSchema = null;
        List<String> targetColumns = new ArrayList<>();
        try {
            targetSchema = metadataService.readTable(sinkDatasourceId, bareTable(sinkTable));
            targetSchema.columns().forEach(column -> targetColumns.add(column.name()));
        } catch (RuntimeException e) {
            problems.add(new EtlConfigValidator.Problem("E320", null,
                    "读取目标表 " + sinkTable + " 的结构失败：" + e.getMessage(),
                    "确认目标数据源可连通、表名正确"));
        }

        SqlTableInputCompiler.Result compiled = SqlTableInputCompiler.compile(
                new SqlTableInputCompiler.Request(
                        etl.sqlText(), sourceTable, sourceColumns, targetColumns,
                        ValidationOptions.strict().withAllowNonLiteralDivisor(true), null));

        // 源表存在但类型不在白名单：若 SQL 确实引用了它，给出该列的具体原因（不是模糊的缺列）
        for (String name : unsupportedSource.keySet()) {
            if (compiled.issues().stream().anyMatch(issue ->
                    name.equals(issue.field())
                            || (issue.code().equals(SqlTableInputCompiler.Codes.MISSING_TARGET_COLUMNS)
                                && issue.message().contains(name)))) {
                problems.add(new EtlConfigValidator.Problem(
                        com.dataark.engine.etl.TypeIssue.Issues.ARGUMENT_TYPE, name,
                        "SQL 引用的源列 `" + name + "` 不能参与表达式：" + unsupportedSource.get(name),
                        "改用受支持的类型（INT/BIGINT/DECIMAL/VARCHAR），或先在下游处理该列"));
            }
        }
        problems.addAll(toProblems(compiled));

        List<ColumnMapping> mappings = compiled.mappings().stream()
                .map(mapping -> new ColumnMapping(mapping.sourceColumn(), mapping.sinkColumn()))
                .toList();
        List<ComputedColumnSpec> computed = compiled.computedColumns().stream()
                .map(column -> new ComputedColumnSpec(column.sinkColumn(),
                        ExpressionJson.toJson(column.expression()), null, null))
                .toList();
        FilterSpec filter = compiled.filter() == null ? null
                : new FilterSpec(ExpressionJson.toJson(compiled.filter()), null);
        EtlTableConfig derivedEtl = new EtlTableConfig(computed, filter,
                EtlTableConfig.CURRENT_EXPRESSION_AST_VERSION,
                EtlTableConfig.MODE_SQL, etl.sqlText());
        TableRouteSpec derivedRoute = new TableRouteSpec(sourceTable, sinkTable, mappings, derivedEtl);

        List<Output> outputs = compiled.columns().stream()
                .map(column -> {
                    SqlType type = column.type();
                    return new Output(column.sinkColumn(), column.sourceColumn(),
                            column.cdcText(), column.mysqlText(),
                            type == null ? null : type.sqlName(),
                            column.nullable(), column.expression() != null);
                })
                .toList();
        return new Derivation(derivedRoute, List.copyOf(problems), compiled.normalizedSql(), outputs);
    }

    /**
     * 表级编辑方式转换（T07）。
     *
     * <p>只生成候选结果，不落库、不校验 L4、不改变任何任务版本。转换后仍必须走既有校验与保存治理；
     * 其中 SQL 目标会重新编译，构建器目标只接受已经成功派生的 SQL。
     */
    public Conversion convert(String sourceDatasourceId, String sinkDatasourceId,
                              String sourceTable, String sinkTable, String targetMode,
                              List<ColumnMapping> columns, EtlTableConfig etl) {
        String mode = targetMode == null ? "" : targetMode.trim().toUpperCase(Locale.ROOT);
        if (EtlTableConfig.MODE_SQL.equals(mode)) {
            return builderToSql(sourceDatasourceId, sinkDatasourceId, sourceTable, sinkTable,
                    columns, etl);
        }
        if (EtlTableConfig.MODE_BUILDER.equals(mode)) {
            return sqlToBuilder(sourceDatasourceId, sinkDatasourceId, sourceTable, sinkTable,
                    columns, etl);
        }
        return new Conversion(null, null, List.of(new EtlConfigValidator.Problem(
                "E407", null,
                "不支持的目标编辑方式：" + targetMode + "（只支持 BUILDER / SQL）",
                "传入 BUILDER 或 SQL")));
    }

    /**
     * 构建器 → 规范 SQL：列映射在前、计算列在后，过滤条件原样渲染，然后交给 SQL 门面反编译。
     *
     * <p>生成文本只使用既有 {@link CdcRenderer}，不另写一套表达式渲染规则；是否可切换以
     * SQL 门面的重新编译结果为准（目标列全覆盖、类型、白名单与原来构建器口径一致）。
     */
    private Conversion builderToSql(String sourceDatasourceId, String sinkDatasourceId,
                                    String sourceTable, String sinkTable,
                                    List<ColumnMapping> columns, EtlTableConfig etl) {
        EtlTableConfig builder = etl == null ? new EtlTableConfig(List.of(), null) : etl;
        if (builder.sqlMode()) {
            Derivation current = derive(sourceDatasourceId, sinkDatasourceId, sourceTable, sinkTable, builder);
            return new Conversion(current.route(), current.normalizedSql(), current.problems());
        }

        List<EtlConfigValidator.Problem> problems = new ArrayList<>();
        List<String> parts = new ArrayList<>();
        for (ColumnMapping mapping : columns == null ? List.<ColumnMapping>of() : columns) {
            try {
                String source = CdcRenderer.render(new Expression.ColumnRef(mapping.sourceColumn()));
                String sink = CdcRenderer.render(new Expression.ColumnRef(mapping.sinkColumn()));
                parts.add(source.equals(sink) ? source : source + " AS " + sink);
            } catch (RuntimeException e) {
                problems.add(new EtlConfigValidator.Problem(
                        "E407", mapping.sinkColumn(),
                        "列映射 " + mapping.sourceColumn() + "→" + mapping.sinkColumn()
                                + " 无法转换为 SQL：" + e.getMessage(),
                        "检查源列/目标列名是否满足 [A-Za-z0-9_$]{1,64}"));
            }
        }
        for (ComputedColumnSpec computed : builder.computedColumns()) {
            try {
                Expression expression = ExpressionJson.fromJson(computed.expression(),
                        builder.expressionAstVersion());
                String sink = CdcRenderer.render(new Expression.ColumnRef(computed.sinkColumn()));
                parts.add(CdcRenderer.render(expression) + " AS " + sink);
            } catch (ExpressionJson.ExpressionJsonException e) {
                problems.add(new EtlConfigValidator.Problem(
                        e.code(), computed.sinkColumn(),
                        "计算列 " + computed.sinkColumn() + " 的表达式无法转换为 SQL：" + e.getMessage(),
                        "在构建器中重新选择/补全表达式后再切换"));
            } catch (RuntimeException e) {
                problems.add(new EtlConfigValidator.Problem(
                        "E407", computed.sinkColumn(),
                        "计算列 " + computed.sinkColumn() + " 无法转换为 SQL：" + e.getMessage(),
                        "检查目标列名与表达式是否来自当前受限构建器"));
            }
        }
        if (!problems.isEmpty()) {
            return new Conversion(null, null, List.copyOf(problems));
        }
        if (parts.isEmpty()) {
            // 构建器的“空列映射”表示全列直通；SQL 用 * 可表达同一语义（之后仍由 SQL 门面做目标覆盖校验）。
            parts.add("*");
        }

        StringBuilder sql = new StringBuilder("SELECT ")
                .append(String.join(", ", parts))
                .append(" FROM ").append(sourceTable);
        FilterSpec filter = builder.filter();
        if (filter != null) {
            try {
                Expression filterAst = ExpressionJson.fromJson(filter.expression(),
                        builder.expressionAstVersion());
                sql.append(" WHERE ").append(CdcRenderer.render(filterAst));
            } catch (ExpressionJson.ExpressionJsonException e) {
                return new Conversion(null, null, List.of(new EtlConfigValidator.Problem(
                        e.code(), "filter",
                        "过滤条件无法转换为 SQL：" + e.getMessage(),
                        "在构建器中重新选择/补全过滤表达式后再切换")));
            } catch (RuntimeException e) {
                return new Conversion(null, null, List.of(new EtlConfigValidator.Problem(
                        "E407", "filter",
                        "过滤条件无法转换为 SQL：" + e.getMessage(),
                        "检查过滤表达式是否来自当前受限构建器")));
            }
        }

        EtlTableConfig sqlConfig = new EtlTableConfig(List.of(), null,
                builder.expressionAstVersion(), EtlTableConfig.MODE_SQL, sql.toString());
        Derivation derivation = derive(sourceDatasourceId, sinkDatasourceId,
                sourceTable, sinkTable, sqlConfig);
        if (!derivation.problems().isEmpty()) {
            return new Conversion(derivation.route(), derivation.normalizedSql(),
                    derivation.problems());
        }

        String normalized = derivation.normalizedSql() == null
                ? sql.toString() : derivation.normalizedSql();
        TableRouteSpec derived = derivation.route();
        EtlTableConfig canonicalEtl = new EtlTableConfig(
                derived.etl().computedColumns(), derived.etl().filter(),
                derived.etl().expressionAstVersion(), EtlTableConfig.MODE_SQL, normalized);
        return new Conversion(new TableRouteSpec(derived.sourceTable(), derived.sinkTable(),
                derived.columns(), canonicalEtl), normalized, List.of());
    }

    /**
     * SQL → 构建器：只接受 SQL 门面成功派生的结果；构建器直接复用派生出的列映射、计算列 AST 与过滤 AST。
     *
     * <p>SQL 原文在构建器模式下无意义，转换后清掉；仅大小写/空白/尾分号差异不构成语义损失。
     */
    private Conversion sqlToBuilder(String sourceDatasourceId, String sinkDatasourceId,
                                    String sourceTable, String sinkTable,
                                    List<ColumnMapping> columns, EtlTableConfig etl) {
        if (etl == null || !etl.sqlMode()) {
            return new Conversion(new TableRouteSpec(sourceTable, sinkTable,
                    columns == null ? List.of() : List.copyOf(columns), etl), null, List.of());
        }
        Derivation derivation = derive(sourceDatasourceId, sinkDatasourceId,
                sourceTable, sinkTable, etl);
        if (!derivation.problems().isEmpty()) {
            return new Conversion(derivation.route(), derivation.normalizedSql(),
                    derivation.problems());
        }
        TableRouteSpec derived = derivation.route();
        EtlTableConfig builderEtl = new EtlTableConfig(
                derived.etl().computedColumns(), derived.etl().filter(),
                derived.etl().expressionAstVersion(), EtlTableConfig.MODE_BUILDER, null);
        return new Conversion(new TableRouteSpec(derived.sourceTable(), derived.sinkTable(),
                derived.columns(), builderEtl), derivation.normalizedSql(), List.of());
    }

    private static List<EtlConfigValidator.Problem> toProblems(SqlTableInputCompiler.Result compiled) {
        List<EtlConfigValidator.Problem> problems = new ArrayList<>();
        for (SqlTableInputCompiler.Diagnostic issue : compiled.issues()) {
            problems.add(new EtlConfigValidator.Problem(issue.code(), issue.field(),
                    issue.message(), issue.suggestion(), issue.position()));
        }
        return problems;
    }

    private static String bareTable(String qualified) {
        int dot = qualified == null ? -1 : qualified.indexOf('.');
        return dot >= 0 ? qualified.substring(dot + 1) : qualified;
    }

}
