package com.dataark.server.task.etl;

import com.dataark.engine.etl.EtlColumn;
import com.dataark.engine.etl.Expression;
import com.dataark.engine.etl.ExpressionCompiler;
import com.dataark.engine.etl.ExpressionJson;
import com.dataark.engine.etl.L4Result;
import com.dataark.engine.etl.L4Validator;
import com.dataark.engine.etl.MysqlRenderer;
import com.dataark.engine.etl.SqlType;
import com.dataark.server.metadata.ColumnInfo;
import com.dataark.server.metadata.MetadataService;
import com.dataark.server.metadata.TableSchema;
import com.dataark.server.query.QueryExecutionService;
import com.dataark.server.query.dto.QueryResult;
import com.dataark.server.task.dto.ComputedColumnRequest;
import com.dataark.server.task.dto.EtlTableRequest;
import com.dataark.server.task.dto.FilterRequest;
import com.dataark.server.task.etl.dto.EtlConvertRequest;
import com.dataark.server.task.etl.dto.EtlConvertResponse;
import com.dataark.server.task.etl.dto.EtlValidateRequest;
import com.dataark.server.task.etl.dto.EtlValidateResponse;
import com.dataark.server.task.spec.ComputedColumnSpec;
import com.dataark.server.task.spec.EtlTableConfig;
import com.dataark.server.task.spec.FilterSpec;
import com.dataark.server.task.spec.TableRouteSpec;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * ETL 校验与**样本试算**编排。
 *
 * <p>三段式，界面必须分开显示（你的要求）：
 * <ol>
 *   <li><b>静态</b>：类型/白名单/禁止项 —— 走 P1 的 {@link ExpressionCompiler}，不另写一套；</li>
 *   <li><b>编译</b>：L4 用 CDC 自己的编译器离线校验 —— **不提交任何 Flink 作业**，
 *       所以前端反复校验不会在集群上堆作业（这是"频繁校验"要求的实现前提）；</li>
 *   <li><b>数据</b>：可选的真实样本试算 —— 复用只读查询通道（同一套超时/限行/审计）。</li>
 * </ol>
 *
 * <p>结果缓存：同一份（表达式 + 源表结构）的 L4 结论在进程内缓存，
 * 避免用户每改一个字符就把整个 CDC jar 的编译流程跑一遍。
 */
@Service
public class EtlValidateService {

    private static final Logger log = LoggerFactory.getLogger(EtlValidateService.class);

    /** 试算默认行数与硬上限（防止有人把试算当导表用）。 */
    private static final int DEFAULT_SAMPLE_ROWS = 20;
    private static final int MAX_SAMPLE_ROWS = 50;

    /** 试算里过滤结果的列别名（内部使用，不会出现在生产 YAML）。 */
    private static final String FILTER_ALIAS = "__etl_filter_passed";

    private final MetadataService metadataService;
    private final EtlConfigValidator etlConfigValidator;
    private final EtlSqlCompiler sqlCompiler;
    private final L4Validator l4Validator;
    private final QueryExecutionService queryExecutionService;
    /** L4 结论缓存：key = 表达式文本 + 源列签名。 */
    private final Map<String, L4Result> l4Cache = new ConcurrentHashMap<>();

    public EtlValidateService(MetadataService metadataService,
                              EtlConfigValidator etlConfigValidator,
                              EtlSqlCompiler sqlCompiler,
                              L4Validator l4Validator,
                              QueryExecutionService queryExecutionService) {
        this.metadataService = metadataService;
        this.etlConfigValidator = etlConfigValidator;
        this.sqlCompiler = sqlCompiler;
        this.l4Validator = l4Validator;
        this.queryExecutionService = queryExecutionService;
    }

    /** 校验 + 可选试算。 */
    public EtlValidateResponse validate(EtlValidateRequest request) {
        EtlTableConfig etl = toEtlConfig(request);
        TableRouteSpec route = new TableRouteSpec(request.sourceTable(), request.sinkTable(), List.of(), etl);

        List<EtlConfigValidator.Problem> problems = new ArrayList<>();
        EtlSqlCompiler.Derivation derivation = null;
        if (etl.sqlMode()) {
            if (sqlCompiler == null) {
                problems.add(new EtlConfigValidator.Problem("E401", "SQL",
                        "服务端未装配 SQL 编译器，无法校验 SQL 模式",
                        "启用批次 S 的 SQL 编译组件后再试"));
            } else {
                derivation = sqlCompiler.derive(request.sourceDatasourceId(), request.sinkDatasourceId(),
                        request.sourceTable(), request.sinkTable(), etl);
                problems.addAll(derivation.problems());
                route = derivation.route();
            }
        }
        EtlConfigValidator.RenderedRoute rendered =
                etlConfigValidator.validateRouteDetailed(
                        request.sourceDatasourceId(), request.sinkDatasourceId(), route, problems);

        // 计算列落在键列上也要拦（与保存路径同一判定）
        if (rendered != null && !rendered.columns().isEmpty()) {
            etlConfigValidator.checkNotKeyColumnsDetailed(request.sinkDatasourceId(), request.sinkTable(),
                    rendered.columns().stream().map(EtlConfigValidator.RenderedColumn::sinkColumn).toList(),
                    "表 " + request.sourceTable(), problems);
        }

        List<EtlValidateResponse.ColumnPreview> columns;
        if (etl.sqlMode() && derivation != null) {
            // SQL 模式展示全部输出列（基础映射 + 计算列），不只是计算列
            columns = derivation.outputs().stream()
                    .map(column -> new EtlValidateResponse.ColumnPreview(column.sinkColumn(),
                            column.cdcText(), column.mysqlText(), column.type(), column.nullable()))
                    .toList();
        } else {
            columns = rendered == null ? List.of()
                    : rendered.columns().stream()
                            .map(column -> new EtlValidateResponse.ColumnPreview(column.sinkColumn(),
                                    column.cdcText(), column.mysqlText(), column.type().sqlName(), false))
                            .toList();
        }
        EtlValidateResponse.FilterPreview filter = rendered == null || rendered.filterCdcText() == null
                ? null
                : new EtlValidateResponse.FilterPreview(rendered.filterCdcText(), rendered.filterMysqlText());
        EtlValidateResponse.SqlView sql = null;
        if (etl.sqlMode() && derivation != null) {
            sql = new EtlValidateResponse.SqlView(derivation.normalizedSql(),
                    derivation.outputs().stream()
                            .map(column -> new EtlValidateResponse.SqlOutput(column.sinkColumn(),
                                    column.sourceColumn(), column.cdcText(), column.mysqlText(),
                                    column.type(), column.nullable(), column.computed()))
                            .toList(),
                    filter);
        }

        L4Result l4 = rendered == null ? null : rendered.l4();
        boolean staticFailed = problems.stream()
                .anyMatch(problem -> !problem.code().startsWith("E2"));

        List<EtlValidateResponse.Stage> stages = new ArrayList<>();
        stages.add(new EtlValidateResponse.Stage(EtlValidateResponse.Stage.STATIC, true, !staticFailed,
                staticFailed ? "存在 " + problems.size() + " 个静态校验问题" : "类型与白名单校验通过"));
        stages.add(new EtlValidateResponse.Stage(EtlValidateResponse.Stage.COMPILE,
                l4 != null && l4.available(), l4 != null && l4.verifiedOk(),
                l4 == null ? "未执行" : (l4.available()
                        ? (l4.compiled() ? "CDC 编译校验通过" : "CDC 编译校验未通过")
                        : "L4 不可用：" + l4.detail())));

        // 只有静态通过才值得跑样本（否则 SQL 都拼不出来）
        EtlValidateResponse.TrialView trial = null;
        if (Boolean.TRUE.equals(request.sampleTrial()) && rendered != null && !staticFailed) {
            trial = runTrial(request, route, rendered, stages,
                    etl.sqlMode() && derivation != null ? derivation.outputs() : null);
        } else if (Boolean.TRUE.equals(request.sampleTrial())) {
            stages.add(new EtlValidateResponse.Stage(EtlValidateResponse.Stage.TRIAL, false, false,
                    "静态校验未通过，已跳过样本试算"));
        }

        String status = decideStatus(problems, l4);
        return new EtlValidateResponse(status, stages, List.copyOf(problems), columns, filter,
                l4 == null ? new EtlValidateResponse.L4View(false, false, "未执行")
                        : new EtlValidateResponse.L4View(l4.available(), l4.compiled(), l4.detail()),
                trial, sql);
    }

    /**
     * T07 表级编辑方式转换：只读生成候选路由，不保存、不执行、不触发治理。
     *
     * <p>SQL → 构建器与构建器 → SQL 都以服务端重新编译的结果为准；失败时返回问题，
     * 前端不得应用候选路由。
     */
    public EtlConvertResponse convert(EtlConvertRequest request) {
        EtlTableConfig etl = request.etl() == null ? null : toEtlConfig(request.etl());
        EtlSqlCompiler.Conversion conversion = sqlCompiler.convert(
                request.sourceDatasourceId(), request.sinkDatasourceId(),
                request.sourceTable(), request.sinkTable(), request.targetMode(),
                request.columns(), etl);
        return new EtlConvertResponse(conversion.route(), conversion.normalizedSql(),
                conversion.problems());
    }

    /**
     * 状态判定（四态，**不允许把"未验证"折叠成"通过"**）。
     *
     * @return PASSED / FAILED / L4_UNAVAILABLE / UNVERIFIED
     */
    private static String decideStatus(List<EtlConfigValidator.Problem> problems, L4Result l4) {
        // E200/E201 是"编译阶段"的结论，不能算静态校验失败——否则 L4 不可用会被误报成"表达式错误"
        boolean hardFailure = problems.stream()
                .anyMatch(problem -> !com.dataark.engine.etl.TypeIssue.Issues.L4_UNAVAILABLE.equals(problem.code())
                        && !com.dataark.engine.etl.TypeIssue.Issues.L4_COMPILE_FAILED.equals(problem.code()));
        if (l4 != null && !l4.available()) {
            // L4 不可用是**独立状态**：既不是通过，也不是表达式写错
            return hardFailure ? "FAILED" : "L4_UNAVAILABLE";
        }
        if (hardFailure) {
            return "FAILED";
        }
        if (l4 == null) {
            return "UNVERIFIED";
        }
        return l4.compiled() ? "PASSED" : "FAILED";
    }

    // ---------------------------------------------------------------- 试算

    /**
     * 真实样本试算：只读、限行、只回显**被引用的源列**。
     *
     * <p>SQL 由平台拼：源列与目标列来自已校验的标识符白名单，表达式来自 {@link MysqlRenderer}，
     * 不接受任何用户 SQL 片段。
     */
    private EtlValidateResponse.TrialView runTrial(EtlValidateRequest request,
                                                   TableRouteSpec route,
                                                   EtlConfigValidator.RenderedRoute rendered,
                                                   List<EtlValidateResponse.Stage> stages,
                                                   List<EtlSqlCompiler.Output> sqlOutputs) {
        List<String> warnings = new ArrayList<>();
        try {
            TableSchema schema = metadataService.readTable(
                    request.sourceDatasourceId(), bareTable(request.sourceTable()));
            Set<String> referenced = new LinkedHashSet<>();
            for (ComputedColumnSpec column : route.etl().computedColumns()) {
                Expression expression = ExpressionJson.fromJson(column.expression(),
                        route.etl().expressionAstVersion());
                referenced.addAll(EtlConfigValidator.referencedColumns(expression));
            }
            if (route.etl().filter() != null) {
                Expression filterExpression = ExpressionJson.fromJson(route.etl().filter().expression(),
                        route.etl().expressionAstVersion());
                referenced.addAll(EtlConfigValidator.referencedColumns(filterExpression));
            }

            StringBuilder sql = new StringBuilder("SELECT ");
            List<String> selectParts = new ArrayList<>();
            for (String column : referenced) {
                selectParts.add("`" + column + "`");
            }
            for (EtlSqlCompiler.Output column : sqlOutputs == null ? List.<EtlSqlCompiler.Output>of() : sqlOutputs) {
                if (column.computed()) {
                    selectParts.add(column.mysqlText() + " AS `" + column.sinkColumn() + "`");
                } else {
                    selectParts.add("`" + column.sourceColumn() + "` AS `" + column.sinkColumn() + "`");
                }
            }
            if (sqlOutputs == null) {
                for (EtlConfigValidator.RenderedColumn column : rendered.columns()) {
                    selectParts.add(column.mysqlText() + " AS `" + column.sinkColumn() + "`");
                }
            }
            if (rendered.filterMysqlText() != null) {
                selectParts.add("(" + rendered.filterMysqlText() + ") AS `" + FILTER_ALIAS + "`");
            }
            sql.append(String.join(", ", selectParts))
                    .append(" FROM `").append(schema.database()).append("`.`").append(schema.table()).append('`');

            List<String> keys = new ArrayList<>();
            schema.columns().stream()
                    .filter(column -> column.columnKey() != null && "PRI".equalsIgnoreCase(column.columnKey()))
                    .forEach(column -> keys.add(column.name()));
            if (!keys.isEmpty()) {
                // 固定按主键排序：样本可复现，避免每次试算看到不同的行
                sql.append(" ORDER BY ");
                List<String> quoted = new ArrayList<>();
                keys.forEach(key -> quoted.add("`" + key + "`"));
                sql.append(String.join(", ", quoted));
            } else {
                warnings.add("源表没有主键：样本顺序由存储引擎决定，两次试算可能不同");
            }

            int limit = request.sampleLimit() == null ? DEFAULT_SAMPLE_ROWS
                    : Math.max(1, Math.min(MAX_SAMPLE_ROWS, request.sampleLimit()));
            QueryResult result = queryExecutionService.preview(request.sourceDatasourceId(),
                    "etl-preview:" + request.sourceTable(), sql.toString(), limit);
            warnings.addAll(result.warnings());

            List<String> sourceColumns = new ArrayList<>(referenced);
            List<String> computedColumns = sqlOutputs != null
                    ? sqlOutputs.stream().map(EtlSqlCompiler.Output::sinkColumn).toList()
                    : rendered.columns().stream()
                            .map(EtlConfigValidator.RenderedColumn::sinkColumn).toList();
            List<EtlValidateResponse.TrialRow> rows = new ArrayList<>();
            int filteredOut = 0;
            for (List<Object> row : result.rows()) {
                Map<String, Object> source = new LinkedHashMap<>();
                Map<String, Object> computed = new LinkedHashMap<>();
                Boolean passed = null;
                int index = 0;
                for (String column : sourceColumns) {
                    source.put(column, row.get(index++));
                }
                for (String column : computedColumns) {
                    computed.put(column, row.get(index++));
                }
                if (rendered.filterMysqlText() != null && index < row.size()) {
                    Object flag = row.get(index);
                    passed = flag != null && !"0".equals(String.valueOf(flag))
                            && !"false".equalsIgnoreCase(String.valueOf(flag));
                    if (!Boolean.TRUE.equals(passed)) {
                        filteredOut++;
                    }
                }
                rows.add(new EtlValidateResponse.TrialRow(source, computed, passed));
            }
            if (filteredOut > 0) {
                warnings.add("样本中有 " + filteredOut + " 行不会通过过滤条件：它们不会写入目标表");
            }
            stages.add(new EtlValidateResponse.Stage(EtlValidateResponse.Stage.TRIAL, true, true,
                    "已执行样本试算（" + rows.size() + " 行）"));
            return new EtlValidateResponse.TrialView(sourceColumns, computedColumns, rows,
                    result.truncated(), warnings);
        } catch (RuntimeException e) {
            // 试算失败不影响静态/编译结论，但必须如实说明"没试算成功"
            stages.add(new EtlValidateResponse.Stage(EtlValidateResponse.Stage.TRIAL, true, false,
                    "样本试算失败：" + e.getMessage()));
            warnings.add("样本试算失败：" + e.getMessage());
            return new EtlValidateResponse.TrialView(List.of(), List.of(), List.of(), false, warnings);
        }
    }

    // ---------------------------------------------------------------- 内部

    /** 请求 DTO → 持久化形态（复用保存路径的映射规则：expressionText 不采信）。 */
    private static EtlTableConfig toEtlConfig(EtlValidateRequest request) {
        return toEtlConfig(request.inputMode(), request.sqlText(),
                request.expressionAstVersion(), request.computedColumns(), request.filter());
    }

    /** 转换请求里的 ETL 配置 → 持久化形态。 */
    private static EtlTableConfig toEtlConfig(EtlTableRequest request) {
        return toEtlConfig(request.inputMode(), request.sqlText(),
                request.expressionAstVersion(), request.computedColumns(), request.filter());
    }

    private static EtlTableConfig toEtlConfig(String inputMode, String sqlText,
                                              Integer expressionAstVersion,
                                              List<ComputedColumnRequest> computedRequests,
                                              FilterRequest filterRequest) {
        List<ComputedColumnSpec> computed = new ArrayList<>();
        String mode = inputMode == null || inputMode.isBlank()
                ? EtlTableConfig.MODE_BUILDER
                : inputMode.trim().toUpperCase(java.util.Locale.ROOT);
        int astVersion = expressionAstVersion == null
                ? EtlTableConfig.CURRENT_EXPRESSION_AST_VERSION : expressionAstVersion;
        if (EtlTableConfig.MODE_SQL.equals(mode)) {
            // SQL 模式不采信客户端提交的计算列/过滤/派生结果
            return new EtlTableConfig(List.of(), null, astVersion,
                    EtlTableConfig.MODE_SQL, sqlText);
        }
        if (computedRequests != null) {
            for (ComputedColumnRequest column : computedRequests) {
                computed.add(new ComputedColumnSpec(column.sinkColumn(), column.expression(), null,
                        column.comment()));
            }
        }
        FilterSpec filter = filterRequest == null ? null
                : new FilterSpec(filterRequest.expression(), null);
        return new EtlTableConfig(computed, filter, astVersion,
                EtlTableConfig.MODE_BUILDER, null);
    }

    private static String bareTable(String qualified) {
        int dot = qualified == null ? -1 : qualified.indexOf('.');
        return dot >= 0 ? qualified.substring(dot + 1) : qualified;
    }

    /** 供日志：只记结论，不记表达式与数据。 */
    void logResult(String sourceTable, String status, int problemCount) {
        log.info("ETL 试算：table={}, status={}, problems={}", sourceTable, status, problemCount);
    }
}
