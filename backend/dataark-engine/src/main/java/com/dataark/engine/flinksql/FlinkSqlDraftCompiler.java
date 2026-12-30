package com.dataark.engine.flinksql;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Flink SQL 草稿校验的公开门面：解析 → 静态校验 → 渲染 → L4 离线编译。
 *
 * <p>本类不连接数据库、不提交作业；元数据由调用方（服务端）只读获取后转换进来。
 */
public final class FlinkSqlDraftCompiler {

    private final FlinkSqlOfflineCompiler l4;
    private final FlinkSqlCapabilities capabilities;

    public FlinkSqlDraftCompiler(FlinkSqlOfflineCompiler l4) {
        this(l4, FlinkSqlCapabilities.current());
    }

    public FlinkSqlDraftCompiler(FlinkSqlOfflineCompiler l4, FlinkSqlCapabilities capabilities) {
        this.l4 = l4 == null
                ? FlinkSqlOfflineCompiler.unavailable("未配置 L4 离线编译器")
                : l4;
        this.capabilities = capabilities == null ? FlinkSqlCapabilities.current() : capabilities;
    }

    /** 使用部署目录环境变量（DATAARK_ENGINE_FLINK_HOME / DATAARK_ENGINE_FLINK_CDC_HOME）。 */
    public static FlinkSqlDraftCompiler fromEnvironment() {
        return new FlinkSqlDraftCompiler(FlinkSqlL4Validator.fromEnvironment());
    }

    public FlinkSqlCapabilities capabilities() {
        return capabilities;
    }

    public FlinkSqlValidationResult validate(FlinkSqlDraftInput input) {
        return validate(input, FlinkSqlRuntimeSettings.preview());
    }

    public FlinkSqlValidationResult validate(FlinkSqlDraftInput input,
                                             FlinkSqlRuntimeSettings runtimeSettings) {
        List<FlinkSqlProblem> problems = new ArrayList<>();
        if (input == null) {
            problems.add(problem(FlinkSqlProblemCodes.SQL_EMPTY, "request",
                    "校验请求不能为空", "提交源/目标表、数据源与 SQL", null));
            return new FlinkSqlValidationResult(FlinkSqlStatus.FAILED, List.copyOf(problems),
                    null, null, null);
        }
        if (input.left() == null || input.right() == null || input.target() == null) {
            problems.add(problem(FlinkSqlProblemCodes.METADATA_UNAVAILABLE, "metadata",
                    "源表或目标表元数据缺失，无法完成校验",
                    "确认数据源连接成功、表存在且当前账号可读取元数据后重试", null));
            return new FlinkSqlValidationResult(FlinkSqlStatus.UNVERIFIED, List.copyOf(problems),
                    null, null, null);
        }

        FlinkSqlParser.Result parsed = FlinkSqlParser.parse(input.sqlText());
        problems.addAll(parsed.problems());
        if (!problems.isEmpty()) {
            return new FlinkSqlValidationResult(FlinkSqlStatus.FAILED, List.copyOf(problems),
                    null, null, null);
        }

        if (input.left().truncated() || input.right().truncated() || input.target().truncated()) {
            problems.add(problem(FlinkSqlProblemCodes.METADATA_UNAVAILABLE, "metadata",
                    "源/目标表元数据被截断，无法确认全部列或键",
                    "确认表列数/索引数未超过平台元数据读取上限；或减少无关列后重试", null));
            return new FlinkSqlValidationResult(FlinkSqlStatus.UNVERIFIED, List.copyOf(problems),
                    null, null, null);
        }

        FlinkSqlQuery query = analyze(input, parsed.query(), problems);
        if (!problems.isEmpty() || query == null) {
            return new FlinkSqlValidationResult(FlinkSqlStatus.FAILED, List.copyOf(problems),
                    null, null, null);
        }

        FlinkSqlRuntimeSettings settings = runtimeSettings == null
                ? FlinkSqlRuntimeSettings.preview() : runtimeSettings;
        FlinkSqlExecutionPlan plan;
        String previewSql;
        try {
            plan = FlinkSqlExecutionPlan.of(query, input, settings);
            previewSql = plan.previewSql();
        } catch (RuntimeException e) {
            problems.add(problem(FlinkSqlProblemCodes.RENDER_FAILED, "sqlText",
                    "生成 SQL 预览失败：" + safeMessage(e),
                    "检查表结构与列类型后重试", null));
            return new FlinkSqlValidationResult(FlinkSqlStatus.FAILED, List.copyOf(problems),
                    null, null, null);
        }

        FlinkSqlCompileResult l4Result;
        try {
            l4Result = l4.compile(plan.compileStatements());
        } catch (RuntimeException e) {
            l4Result = FlinkSqlCompileResult.unavailable("L4 执行失败：" + safeMessage(e));
        }
        if (!l4Result.available()) {
            List<FlinkSqlProblem> all = new ArrayList<>(problems);
            all.add(problem(FlinkSqlProblemCodes.L4_UNAVAILABLE, "l4",
                    "L4 离线编译不可用：" + safeDetail(l4Result.detail()),
                    "配置 Flink 1.20.1 与 Flink CDC 3.7.0-1.20 依赖目录后重试；未验证不能保存或启动",
                    null));
            return new FlinkSqlValidationResult(FlinkSqlStatus.L4_UNAVAILABLE, List.copyOf(all),
                    query, previewSql, l4Result);
        }
        if (!l4Result.compiled()) {
            List<FlinkSqlProblem> all = new ArrayList<>(problems);
            all.add(problem(FlinkSqlProblemCodes.L4_COMPILE_FAILED, "l4",
                    "Flink SQL 离线编译失败：" + safeDetail(l4Result.detail()),
                    "按诊断修正 SQL/表结构后重试；未通过 L4 不能保存或启动", null));
            return new FlinkSqlValidationResult(FlinkSqlStatus.FAILED, List.copyOf(all),
                    query, previewSql, l4Result);
        }
        return new FlinkSqlValidationResult(FlinkSqlStatus.PASSED, List.of(), query,
                previewSql, l4Result);
    }

    // ------------------------------------------------------------ static analysis

    private enum Side {
        LEFT, RIGHT, NONE
    }

    private record ResolvedProjection(FlinkSqlExpression expression, Side side,
                                      String sourceAlias, FlinkSqlColumnSpec sourceColumn,
                                      String targetName, int position,
                                      FlinkSqlExpressionAnalyzer.Inferred inferred) {
    }

    private FlinkSqlQuery analyze(FlinkSqlDraftInput input, FlinkSqlParser.RawQuery raw,
                                  List<FlinkSqlProblem> problems) {
        if (raw == null) {
            problems.add(problem(FlinkSqlProblemCodes.SQL_SYNTAX, "sqlText",
                    "SQL 解析失败", "按能力清单给出的语法骨架填写", null));
            return null;
        }
        FlinkSqlSourceTable left = input.left();
        FlinkSqlSourceTable right = input.right();
        FlinkSqlTargetTable target = input.target();
        String leftAlias = raw.left().alias();
        String rightAlias = raw.right().alias();
        if (leftAlias == null || rightAlias == null) {
            problems.add(problem(FlinkSqlProblemCodes.ALIAS_REQUIRED, "FROM/JOIN",
                    "源表必须起别名", "写成 表名 a 与 表名 b", null));
            return null;
        }

        checkTableRefs(raw, left, right, problems);
        if (sameIgnoreCase(leftAlias, rightAlias)) {
            problems.add(problem(FlinkSqlProblemCodes.ALIAS_CONFLICT, "FROM/JOIN",
                    "两张表的别名不能相同：" + leftAlias, "为两张表使用不同的别名", null));
        }
        if (sameIgnoreCase(leftAlias, right.table())) {
            problems.add(problem(FlinkSqlProblemCodes.ALIAS_CONFLICT, "FROM",
                    "左表别名不能与右表表名冲突：" + leftAlias, "换一个别名", null));
        }
        if (sameIgnoreCase(rightAlias, left.table())) {
            problems.add(problem(FlinkSqlProblemCodes.ALIAS_CONFLICT, "JOIN",
                    "右表别名不能与左表表名冲突：" + rightAlias, "换一个别名", null));
        }

        Map<String, FlinkSqlColumnSpec> leftColumns = columns(left.columns());
        Map<String, FlinkSqlColumnSpec> rightColumns = columns(right.columns());
        Map<String, FlinkSqlColumnSpec> targetColumns = columns(target.columns());
        Map<String, FlinkSqlType> leftTypes = verifyTypes(left.columns(), left.table(), "左表",
                FlinkSqlProblemCodes.SOURCE_TYPE_UNSUPPORTED, problems);
        Map<String, FlinkSqlType> rightTypes = verifyTypes(right.columns(), right.table(), "右表",
                FlinkSqlProblemCodes.SOURCE_TYPE_UNSUPPORTED, problems);
        Map<String, FlinkSqlType> targetTypes = verifyTypes(target.columns(), target.table(), "目标表",
                FlinkSqlProblemCodes.TARGET_TYPE_UNSUPPORTED, problems);
        FlinkSqlExpressionAnalyzer expressionAnalyzer = new FlinkSqlExpressionAnalyzer(
                capabilities, leftAlias, rightAlias, leftColumns, leftTypes,
                rightColumns, rightTypes, problems);

        List<ResolvedProjection> resolved = new ArrayList<>();
        for (FlinkSqlParser.RawProjection projection : raw.projections()) {
            FlinkSqlExpression expression = projection.expression();
            FlinkSqlExpressionAnalyzer.Inferred inferred = expressionAnalyzer.analyze(
                    expression, "SELECT");
            if (inferred == null) {
                continue;
            }
            Side side = Side.NONE;
            String sourceAlias = null;
            String sourceColumnName = null;
            FlinkSqlColumnSpec source = null;
            if (expression.kind() == FlinkSqlExpression.Kind.COLUMN) {
                sourceAlias = expression.alias();
                sourceColumnName = expression.column();
                side = sideOf(sourceAlias, leftAlias, rightAlias);
                Map<String, FlinkSqlColumnSpec> sourceColumns =
                        side == Side.LEFT ? leftColumns : rightColumns;
                source = sourceColumns.get(lower(sourceColumnName));
            }
            String targetName = projection.targetAlias() != null
                    ? projection.targetAlias() : sourceColumnName;
            if (targetName == null) {
                continue;
            }
            resolved.add(new ResolvedProjection(expression, side,
                    side == Side.NONE ? null : sourceAlias, source, targetName,
                    projection.position(), inferred));
        }

        // 输出列重名/目标覆盖
        Map<String, List<ResolvedProjection>> byTarget = new LinkedHashMap<>();
        for (ResolvedProjection projection : resolved) {
            byTarget.computeIfAbsent(lower(projection.targetName()), key -> new ArrayList<>())
                    .add(projection);
        }
        for (Map.Entry<String, List<ResolvedProjection>> entry : byTarget.entrySet()) {
            if (entry.getValue().size() > 1) {
                String name = entry.getValue().get(0).targetName();
                problems.add(problem(FlinkSqlProblemCodes.DUPLICATE_TARGET, name,
                        "输出列名重复：" + name, "每个目标列只保留一个投影", entry.getValue().get(0).position()));
            }
        }
        Map<String, ResolvedProjection> byTargetFirst = new LinkedHashMap<>();
        for (ResolvedProjection projection : resolved) {
            byTargetFirst.putIfAbsent(lower(projection.targetName()), projection);
        }
        for (FlinkSqlColumnSpec targetColumn : target.columns()) {
            if (!byTarget.containsKey(lower(targetColumn.name()))) {
                problems.add(problem(FlinkSqlProblemCodes.TARGET_COLUMN_MISSING,
                        targetColumn.name(),
                        "目标列未被投影覆盖：" + targetColumn.name(),
                        "输出列按名称必须覆盖目标表全部列；首期不允许省略列", null));
            }
        }
        for (ResolvedProjection projection : resolved) {
            if (!targetColumns.containsKey(lower(projection.targetName()))) {
                problems.add(problem(FlinkSqlProblemCodes.OUTPUT_NOT_IN_TARGET,
                        projection.targetName(),
                        "输出列不在目标表中：" + projection.targetName(),
                        "使用目标表现有列名（可用 AS 改名）", projection.position()));
            }
        }

        // 类型兼容性
        for (ResolvedProjection projection : resolved) {
            FlinkSqlColumnSpec targetColumn = targetColumns.get(lower(projection.targetName()));
            if (targetColumn == null) {
                continue;
            }
            FlinkSqlType targetType = targetTypes.get(lower(targetColumn.name()));
            if (targetType == null
                    || !targetType.inCapabilityList(capabilities)) {
                continue;
            }
            if (!projection.inferred().canAssignTo(targetType)) {
                String field = projection.expression().kind() == FlinkSqlExpression.Kind.COLUMN
                        ? projection.sourceAlias() + "." + projection.sourceColumn().name()
                        : projection.targetName();
                problems.add(problem(FlinkSqlProblemCodes.TYPE_INCOMPATIBLE,
                        field + " -> " + targetColumn.name(),
                        "表达式类型 " + projection.inferred().sqlType()
                                + " 不能直接写入目标列类型 " + targetType.sqlType(),
                        "选择类型兼容的目标列，或用 CAST 显式转换到目标列范围内（不静默截断）",
                        projection.position()));
            }
        }

        // JOIN 安全约束
        List<FlinkSqlQuery.JoinCondition> joins = new ArrayList<>();
        Set<String> rightOnColumns = new LinkedHashSet<>();
        for (FlinkSqlParser.RawJoin join : raw.joins()) {
            Side first = sideOf(join.left().alias(), leftAlias, rightAlias);
            Side second = sideOf(join.right().alias(), leftAlias, rightAlias);
            if (first == Side.NONE) {
                problems.add(problem(FlinkSqlProblemCodes.UNKNOWN_ALIAS, "ON",
                        "ON 中未知的表别名：" + join.left().alias(),
                        "只使用 FROM/JOIN 声明的表别名", join.position()));
                continue;
            }
            if (second == Side.NONE) {
                problems.add(problem(FlinkSqlProblemCodes.UNKNOWN_ALIAS, "ON",
                        "ON 中未知的表别名：" + join.right().alias(),
                        "只使用 FROM/JOIN 声明的表别名", join.position()));
                continue;
            }
            if (first == second) {
                problems.add(problem(FlinkSqlProblemCodes.JOIN_CONDITION_UNSUPPORTED, "ON",
                        "ON 条件必须连接左右两张表，不能比较同一张表的列",
                        "写成 左表别名.列 = 右表别名.列", join.position()));
                continue;
            }
            Map<String, FlinkSqlColumnSpec> firstColumns = first == Side.LEFT ? leftColumns : rightColumns;
            Map<String, FlinkSqlColumnSpec> secondColumns = second == Side.LEFT ? leftColumns : rightColumns;
            FlinkSqlColumnSpec firstColumn = firstColumns.get(lower(join.left().column()));
            FlinkSqlColumnSpec secondColumn = secondColumns.get(lower(join.right().column()));
            boolean missing = false;
            if (firstColumn == null) {
                problems.add(problem(FlinkSqlProblemCodes.UNKNOWN_COLUMN,
                        join.left().alias() + "." + join.left().column(),
                        "ON 中的列不存在：" + join.left().alias() + "." + join.left().column(),
                        "从该源表现有列中选择", join.position()));
                missing = true;
            }
            if (secondColumn == null) {
                problems.add(problem(FlinkSqlProblemCodes.UNKNOWN_COLUMN,
                        join.right().alias() + "." + join.right().column(),
                        "ON 中的列不存在：" + join.right().alias() + "." + join.right().column(),
                        "从该源表现有列中选择", join.position()));
                missing = true;
            }
            if (missing) {
                continue;
            }
            if (first == Side.LEFT) {
                joins.add(new FlinkSqlQuery.JoinCondition(firstColumn.name(), secondColumn.name()));
                rightOnColumns.add(lower(secondColumn.name()));
            } else {
                joins.add(new FlinkSqlQuery.JoinCondition(secondColumn.name(), firstColumn.name()));
                rightOnColumns.add(lower(firstColumn.name()));
            }
        }

        if (left.primaryKey() == null || left.primaryKey().isEmpty()) {
            problems.add(problem(FlinkSqlProblemCodes.PRIMARY_KEY_MISSING, left.table(),
                    "左表缺少 PRIMARY KEY：" + left.table(),
                    "首期要求两张源表都有主键；请更换源表或先补齐主键", null));
        }
        List<String> rightPrimaryKey = right.primaryKey() == null ? List.of() : right.primaryKey();
        if (rightPrimaryKey.isEmpty()) {
            problems.add(problem(FlinkSqlProblemCodes.PRIMARY_KEY_MISSING, right.table(),
                    "右表缺少 PRIMARY KEY：" + right.table(),
                    "首期要求两张源表都有主键；请更换右表或先补齐主键", null));
        } else if (!keyCovered(rightPrimaryKey, rightOnColumns)
                && !anyKeyCovered(right.uniqueKeys(), rightOnColumns)) {
            problems.add(problem(FlinkSqlProblemCodes.RIGHT_KEY_NOT_UNIQUE, "ON",
                    "ON 中右表的列集合必须包含右表 PRIMARY KEY 或某个 UNIQUE KEY 的全部列",
                    "首期只支持主表 × 唯一维表；请把右表的主键/唯一键全部列放入 ON 的等值条件",
                    null));
        }

        // 目标表必须是 UNIQUE KEY 且目标键来自左表主键
        List<String> targetKeys = target.uniqueKeyColumns() == null
                ? List.of() : target.uniqueKeyColumns();
        if (!"UNIQUE".equalsIgnoreCase(target.keyModelType()) || targetKeys.isEmpty()) {
            problems.add(problem(FlinkSqlProblemCodes.TARGET_NOT_UNIQUE_KEY, "TARGET",
                    "目标表必须是已存在的 Doris UNIQUE KEY 表",
                    "人工预建一个 UNIQUE KEY 表并选择它；平台不会自动建表或改键", null));
        } else {
            for (String keyColumn : targetKeys) {
                if (!targetColumns.containsKey(lower(keyColumn))) {
                    problems.add(problem(FlinkSqlProblemCodes.TARGET_NOT_UNIQUE_KEY, "TARGET",
                            "目标 UNIQUE KEY 列不存在于目标表列中：" + keyColumn,
                            "检查 Doris 表结构与 Key 模型元数据", null));
                }
            }
            if (left.primaryKey() != null && !left.primaryKey().isEmpty()) {
                verifyTargetKey(target, left, byTargetFirst, problems);
            }
        }

        if (raw.where() != null) {
            FlinkSqlExpressionAnalyzer.Inferred whereType = expressionAnalyzer.analyze(
                    raw.where(), "WHERE");
            if (whereType != null && !whereType.isBoolean()) {
                problems.add(problem(FlinkSqlProblemCodes.BOOLEAN_EXPRESSION_REQUIRED, "WHERE",
                        "WHERE 必须是布尔表达式，当前类型为 " + whereType.sqlType(),
                        "使用比较/IS NULL/逻辑组合；不能直接放数值或字符串列",
                        raw.where().position()));
            }
        }

        List<FlinkSqlQuery.Projection> projections = new ArrayList<>();
        for (FlinkSqlColumnSpec targetColumn : target.columns()) {
            ResolvedProjection projection = byTargetFirst.get(lower(targetColumn.name()));
            if (projection != null) {
                boolean direct = projection.expression().kind() == FlinkSqlExpression.Kind.COLUMN;
                projections.add(new FlinkSqlQuery.Projection(
                        direct ? projection.sourceAlias() : null,
                        direct && projection.sourceColumn() != null
                                ? projection.sourceColumn().name() : null,
                        targetColumn.name(),
                        direct ? null : projection.expression()));
            }
        }
        return new FlinkSqlQuery(
                new FlinkSqlQuery.TableRef(left.database(), left.table(), leftAlias),
                new FlinkSqlQuery.TableRef(right.database(), right.table(), rightAlias),
                List.copyOf(joins),
                List.copyOf(projections),
                raw.where());
    }

    private void verifyTargetKey(FlinkSqlTargetTable target, FlinkSqlSourceTable left,
                                 Map<String, ResolvedProjection> byTarget,
                                 List<FlinkSqlProblem> problems) {
        Set<String> leftPk = new HashSet<>();
        for (String column : left.primaryKey()) {
            leftPk.add(lower(column));
        }
        Set<String> mapped = new HashSet<>();
        for (String targetKey : target.uniqueKeyColumns()) {
            ResolvedProjection projection = byTarget.get(lower(targetKey));
            if (projection == null) {
                problems.add(problem(FlinkSqlProblemCodes.TARGET_KEY_NOT_FROM_LEFT_PK, targetKey,
                        "目标键列未在投影中映射：" + targetKey,
                        "目标 Unique Key 列必须直接来自左表主键列（可用 AS 改名）", null));
                continue;
            }
            if (projection.side() != Side.LEFT || projection.sourceColumn() == null
                    || !leftPk.contains(lower(projection.sourceColumn().name()))) {
                problems.add(problem(FlinkSqlProblemCodes.TARGET_KEY_NOT_FROM_LEFT_PK, targetKey,
                        "目标键列必须来自左表主键：" + targetKey,
                        "用 左表别名.主键列 AS " + targetKey + " 直接映射；不允许用右表列或表达式",
                        projection.position()));
                continue;
            }
            mapped.add(lower(projection.sourceColumn().name()));
        }
        boolean sameCardinality = target.uniqueKeyColumns().size() == left.primaryKey().size();
        boolean distinct = mapped.size() == target.uniqueKeyColumns().size();
        boolean complete = mapped.equals(leftPk);
        if (!sameCardinality || !distinct || !complete) {
            problems.add(problem(FlinkSqlProblemCodes.TARGET_KEY_NOT_FROM_LEFT_PK, "TARGET UNIQUE KEY",
                    "目标 UNIQUE KEY 列集合必须与左表 PRIMARY KEY 列集合一一对应",
                    "用 左表别名.主键列 AS 目标键列 一一映射；允许改名，不允许增减或变换", null));
        }
    }

    private void checkTableRefs(FlinkSqlParser.RawQuery raw, FlinkSqlSourceTable left,
                                FlinkSqlSourceTable right, List<FlinkSqlProblem> problems) {
        boolean swapped = sameIgnoreCase(raw.left().table(), right.table())
                && sameIgnoreCase(raw.right().table(), left.table())
                && !sameIgnoreCase(left.table(), right.table());
        if (swapped) {
            problems.add(problem(FlinkSqlProblemCodes.TABLE_MISMATCH, "FROM/JOIN",
                    "FROM 与 INNER JOIN 的表顺序与配置相反：FROM 必须是左表 " + left.table()
                            + "，INNER JOIN 必须是右表 " + right.table(),
                    "交换 SQL 中的两张表，使 FROM 为左表（目标键来源），INNER JOIN 为右表（唯一维表）",
                    raw.left().position()));
            return;
        }
        checkTableRef(raw.left(), left, "FROM", problems);
        checkTableRef(raw.right(), right, "JOIN", problems);
    }

    private void checkTableRef(FlinkSqlParser.RawTable ref, FlinkSqlSourceTable expected,
                               String field, List<FlinkSqlProblem> problems) {
        boolean databaseOk = ref.database() == null
                || sameIgnoreCase(ref.database(), expected.database());
        boolean tableOk = sameIgnoreCase(ref.table(), expected.table());
        if (!databaseOk || !tableOk) {
            String actual = ref.database() == null
                    ? ref.table() : ref.database() + "." + ref.table();
            problems.add(problem(FlinkSqlProblemCodes.TABLE_MISMATCH, field,
                    field + " 表 " + actual + " 不是配置的 " + expected.database() + "."
                            + expected.table(),
                    "SQL 只能引用所选的同一 MySQL 数据源下的" + (field.equals("FROM") ? "左表" : "右表"),
                    ref.position()));
        }
    }

    private Map<String, FlinkSqlType> verifyTypes(List<FlinkSqlColumnSpec> columns,
                                                  String tableName, String scope, String unsupportedCode,
                                                  List<FlinkSqlProblem> problems) {
        Map<String, FlinkSqlType> types = new LinkedHashMap<>();
        for (FlinkSqlColumnSpec column : columns) {
            FlinkSqlType type = FlinkSqlType.parse(column.dataType());
            if (type == null) {
                problems.add(problem(unsupportedCode, tableName + "." + column.name(),
                        scope + "列 " + column.name() + " 的类型 " + column.dataType()
                                + " 不在首期支持范围",
                        "首期只支持 INT、BIGINT、DECIMAL(p,s)、VARCHAR(n)；不支持的类型请先剔除或更换表",
                        null));
                continue;
            }
            types.put(lower(column.name()), type);
            if (!type.inCapabilityList(capabilities)) {
                problems.add(problem(FlinkSqlProblemCodes.TYPE_NOT_AVAILABLE,
                        tableName + "." + column.name(),
                        scope + "列 " + column.name() + " 的类型 " + type.sqlType()
                                + " 尚未进入能力清单",
                        "等待该类型的类型矩阵与真机 E2E 证据后再开放；查看 /capabilities 的当前类型清单",
                        null));
            }
        }
        return types;
    }

    private static Map<String, FlinkSqlColumnSpec> columns(List<FlinkSqlColumnSpec> columns) {
        Map<String, FlinkSqlColumnSpec> result = new LinkedHashMap<>();
        if (columns != null) {
            for (FlinkSqlColumnSpec column : columns) {
                result.put(lower(column.name()), column);
            }
        }
        return result;
    }

    private static boolean anyKeyCovered(List<List<String>> keys, Set<String> columns) {
        if (keys == null) {
            return false;
        }
        for (List<String> key : keys) {
            if (keyCovered(key, columns)) {
                return true;
            }
        }
        return false;
    }

    private static boolean keyCovered(List<String> key, Set<String> columns) {
        if (key == null || key.isEmpty()) {
            return false;
        }
        for (String column : key) {
            if (!columns.contains(lower(column))) {
                return false;
            }
        }
        return true;
    }

    private static Side sideOf(String alias, String leftAlias, String rightAlias) {
        if (alias == null) {
            return Side.NONE;
        }
        if (sameIgnoreCase(alias, leftAlias)) {
            return Side.LEFT;
        }
        if (sameIgnoreCase(alias, rightAlias)) {
            return Side.RIGHT;
        }
        return Side.NONE;
    }

    private static boolean sameIgnoreCase(String first, String second) {
        return first != null && second != null && first.equalsIgnoreCase(second);
    }

    private static String lower(String value) {
        return value == null ? null : value.toLowerCase(Locale.ROOT);
    }

    private static FlinkSqlProblem problem(String code, String field, String message,
                                           String suggestion, Integer position) {
        return new FlinkSqlProblem(code, field, message, suggestion, position);
    }

    private static String safeDetail(String detail) {
        if (detail == null || detail.isBlank()) {
            return "未提供原因";
        }
        String text = detail.replace('\n', ' ').replace('\r', ' ').trim();
        return text.length() > 500 ? text.substring(0, 500) + "…" : text;
    }

    private static String safeMessage(Throwable throwable) {
        if (throwable == null) {
            return "未知错误";
        }
        String message = throwable.getMessage();
        if (message == null || message.isBlank()) {
            message = throwable.getClass().getName();
        }
        return safeDetail(message);
    }
}
