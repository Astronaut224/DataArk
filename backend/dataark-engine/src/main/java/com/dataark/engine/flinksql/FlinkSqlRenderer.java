package com.dataark.engine.flinksql;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 平台生成 Flink SQL 的唯一渲染器。
 *
 * <p>表名、DDL、INSERT 外壳与类型均由平台按元数据生成，用户只提供受控 SELECT；
 * 预览和 L4 使用的口令永远是固定掩码。
 */
public final class FlinkSqlRenderer {

    public static final String PASSWORD_MASK = "******";

    /**
     * 目标表绑定模式。连接器语义选项不随模式切换；L4 只把目标表绑定替换为离线占位值，
     * 避免 Doris connector 在 {@code sink.enable-delete=true} 时访问 FE。
     */
    public enum SinkBinding {
        ACTUAL,
        L4_PLACEHOLDER
    }

    private static final String LEFT_TABLE = "dataark_src_left";
    private static final String RIGHT_TABLE = "dataark_src_right";
    private static final String SINK_TABLE = "dataark_sink";

    private FlinkSqlRenderer() {
    }

    public static FlinkSqlRendered render(FlinkSqlQuery query, FlinkSqlDraftInput input,
                                          SinkBinding binding) {
        List<String> statements = statements(query, input, PASSWORD_MASK, PASSWORD_MASK, binding);
        String preview = String.join(";\n\n", statements) + ";\n";
        return new FlinkSqlRendered(List.copyOf(statements), preview);
    }

    /**
     * 运行期渲染：返回含真实凭据的 DDL + INSERT 语句列表。
     *
     * <p><b>返回值含明文口令</b>，只允许提交路径在内存与仅属主可读写的临时文件中使用；
     * 不得写入版本/API/UI/审计/日志/异常消息。预览与 L4 继续使用 {@link #render} 的固定掩码。
     *
     * @param sourcePassword 源 MySQL 口令（仅在提交时解密）
     * @param sinkPassword   目标 Doris 口令（仅在提交时解密）
     * @return 三条 DDL + 一条 INSERT（sink.enable-delete=true，非离线覆盖）
     */
    public static List<String> renderExecutableStatements(FlinkSqlQuery query,
                                                          FlinkSqlDraftInput input,
                                                          String sourcePassword,
                                                          String sinkPassword) {
        if (sourcePassword == null || sinkPassword == null) {
            throw new IllegalArgumentException("运行期渲染缺少数据源凭据");
        }
        return List.copyOf(statements(query, input, sourcePassword, sinkPassword,
                SinkBinding.ACTUAL));
    }

    private static List<String> statements(FlinkSqlQuery query, FlinkSqlDraftInput input,
                                           String sourcePassword, String sinkPassword,
                                           SinkBinding binding) {
        if (query == null || input == null) {
            throw new IllegalArgumentException("查询模型或输入不能为空");
        }
        if (input.sourceDatasource() == null || input.sinkDatasource() == null) {
            throw new IllegalArgumentException("缺少数据源连接信息");
        }
        List<String> statements = new ArrayList<>();
        statements.add(sourceDdl(LEFT_TABLE, input.left(), input.sourceDatasource(),
                input.leftServerId(), sourcePassword));
        statements.add(sourceDdl(RIGHT_TABLE, input.right(), input.sourceDatasource(),
                input.rightServerId(), sourcePassword));
        statements.add(sinkDdl(input.target(), input.sinkDatasource(), input.labelPrefix(),
                sinkPassword, binding == SinkBinding.L4_PLACEHOLDER
                        ? "" : input.target().database() + "." + input.target().table()));
        statements.add(insert(query));
        return statements;
    }

    private static String sourceDdl(String tableName, FlinkSqlSourceTable table,
                                    FlinkSqlDatasource datasource, String serverId,
                                    String password) {
        if (table == null) {
            throw new IllegalArgumentException("缺少源表结构");
        }
        Set<String> primaryKey = lowerSet(table.primaryKey());
        boolean hasPrimaryKey = !table.primaryKey().isEmpty();
        StringBuilder sql = new StringBuilder();
        sql.append("CREATE TABLE ").append(quote(tableName)).append(" (\n");
        for (int i = 0; i < table.columns().size(); i++) {
            FlinkSqlColumnSpec column = table.columns().get(i);
            sql.append("  ").append(columnDefinition(column,
                    primaryKey.contains(column.name().toLowerCase(Locale.ROOT))));
            if (i < table.columns().size() - 1 || hasPrimaryKey) {
                sql.append(',');
            }
            sql.append('\n');
        }
        if (hasPrimaryKey) {
            sql.append("  PRIMARY KEY (")
                    .append(table.primaryKey().stream().map(FlinkSqlRenderer::quote)
                            .collect(Collectors.joining(", ")))
                    .append(") NOT ENFORCED\n");
        }
        sql.append(") WITH (\n")
                .append("  'connector' = 'mysql-cdc',\n")
                .append("  'hostname' = ").append(literal(datasource.host())).append(",\n")
                .append("  'port' = ").append(literal(String.valueOf(datasource.port()))).append(",\n")
                .append("  'username' = ").append(literal(datasource.username())).append(",\n")
                .append("  'password' = ").append(literal(password)).append(",\n")
                .append("  'database-name' = ").append(literal(table.database())).append(",\n")
                .append("  'table-name' = ").append(literal(table.table())).append(",\n")
                .append("  'server-id' = ").append(literal(serverId)).append("\n")
                .append(")");
        return sql.toString();
    }

    private static String sinkDdl(FlinkSqlTargetTable target, FlinkSqlDatasource datasource,
                                  String labelPrefix, String password, String tableIdentifier) {
        if (target == null) {
            throw new IllegalArgumentException("缺少目标表结构");
        }
        Set<String> keyColumns = lowerSet(target.uniqueKeyColumns());
        boolean hasKeyColumns = !target.uniqueKeyColumns().isEmpty();
        StringBuilder sql = new StringBuilder();
        sql.append("CREATE TABLE ").append(quote(SINK_TABLE)).append(" (\n");
        for (int i = 0; i < target.columns().size(); i++) {
            FlinkSqlColumnSpec column = target.columns().get(i);
            sql.append("  ").append(columnDefinition(column,
                    keyColumns.contains(column.name().toLowerCase(Locale.ROOT))));
            if (i < target.columns().size() - 1 || hasKeyColumns) {
                sql.append(',');
            }
            sql.append('\n');
        }
        if (hasKeyColumns) {
            sql.append("  PRIMARY KEY (")
                    .append(target.uniqueKeyColumns().stream().map(FlinkSqlRenderer::quote)
                            .collect(Collectors.joining(", ")))
                    .append(") NOT ENFORCED\n");
        }
        sql.append(") WITH (\n")
                .append("  'connector' = 'doris',\n")
                .append("  'fenodes' = ").append(literal(fenodes(datasource))).append(",\n")
                .append("  'table.identifier' = ")
                .append(literal(tableIdentifier)).append(",\n")
                .append("  'username' = ").append(literal(datasource.username())).append(",\n")
                .append("  'password' = ").append(literal(password)).append(",\n")
                .append("  'sink.enable-delete' = 'true'")
                .append(",\n")
                .append("  'sink.enable-2pc' = 'false',\n")
                .append("  'sink.label-prefix' = ").append(literal(labelPrefix)).append("\n")
                .append(")");
        return sql.toString();
    }

    private static String insert(FlinkSqlQuery query) {
        StringBuilder sql = new StringBuilder();
        sql.append("INSERT INTO ").append(quote(SINK_TABLE)).append("\nSELECT\n");
        for (int i = 0; i < query.projections().size(); i++) {
            FlinkSqlQuery.Projection projection = query.projections().get(i);
            sql.append("  ");
            if (projection.expression() != null) {
                sql.append(renderExpression(projection.expression()));
            } else {
                sql.append(quote(projection.sourceAlias())).append('.')
                        .append(quote(projection.sourceColumn()));
            }
            sql.append(" AS ").append(quote(projection.targetColumn()));
            if (i < query.projections().size() - 1) {
                sql.append(',');
            }
            sql.append('\n');
        }
        sql.append("FROM ").append(quote(LEFT_TABLE)).append(" AS ")
                .append(quote(query.left().alias())).append('\n')
                .append("INNER JOIN ").append(quote(RIGHT_TABLE)).append(" AS ")
                .append(quote(query.right().alias())).append('\n')
                .append("  ON ");
        for (int i = 0; i < query.joinConditions().size(); i++) {
            if (i > 0) {
                sql.append("\n  AND ");
            }
            FlinkSqlQuery.JoinCondition condition = query.joinConditions().get(i);
            sql.append(quote(query.left().alias())).append('.')
                    .append(quote(condition.leftColumn()))
                    .append(" = ")
                    .append(quote(query.right().alias())).append('.')
                    .append(quote(condition.rightColumn()));
        }
        if (query.where() != null) {
            sql.append("\nWHERE ").append(renderExpression(query.where()));
        }
        sql.append('\n');
        return sql.toString();
    }

    /** 表达式渲染：标识符全部转义、字面量按 SQL 规则转义，括号只增不减以保持优先级。 */
    static String renderExpression(FlinkSqlExpression expression) {
        if (expression == null || expression.kind() == null) {
            throw new IllegalArgumentException("表达式不能为空");
        }
        return switch (expression.kind()) {
            case COLUMN -> quote(expression.alias()) + "." + quote(expression.column());
            case LITERAL -> renderLiteral(expression);
            case UNARY -> "(" + (expression.unaryOp() == FlinkSqlExpression.UnaryOp.NOT
                    ? "NOT " : "-") + renderExpression(expression.left()) + ")";
            case BINARY -> "(" + renderExpression(expression.left()) + " "
                    + operator(expression.binaryOp()) + " "
                    + renderExpression(expression.right()) + ")";
            case IS_NULL -> "(" + renderExpression(expression.left())
                    + (expression.negated() ? " IS NOT NULL)" : " IS NULL)");
            case CASE -> renderCase(expression);
            case CAST -> "CAST(" + renderExpression(expression.left()) + " AS "
                    + (expression.castType() == null ? "UNKNOWN" : expression.castType().sqlType())
                    + ")";
        };
    }

    private static String renderLiteral(FlinkSqlExpression expression) {
        FlinkSqlExpression.LiteralKind kind = expression.literalKind();
        if (kind == null) {
            throw new IllegalArgumentException("字面量缺少类型");
        }
        return switch (kind) {
            case NULL -> "NULL";
            case NUMBER -> expression.literalValue();
            case STRING -> literal(expression.literalValue());
            case BOOLEAN -> "true".equalsIgnoreCase(expression.literalValue()) ? "TRUE" : "FALSE";
        };
    }

    private static String renderCase(FlinkSqlExpression expression) {
        StringBuilder sql = new StringBuilder("(CASE");
        for (FlinkSqlExpression.When when : expression.whens()) {
            sql.append(" WHEN ").append(renderExpression(when.condition()))
                    .append(" THEN ").append(renderExpression(when.result()));
        }
        if (expression.elseExpression() != null) {
            sql.append(" ELSE ").append(renderExpression(expression.elseExpression()));
        }
        return sql.append(" END)").toString();
    }

    private static String operator(FlinkSqlExpression.BinaryOp op) {
        if (op == null) {
            throw new IllegalArgumentException("二元运算缺少运算符");
        }
        return switch (op) {
            case ADD -> "+";
            case SUBTRACT -> "-";
            case MULTIPLY -> "*";
            case DIVIDE -> "/";
            case EQ -> "=";
            case NE -> "<>";
            case LT -> "<";
            case LTE -> "<=";
            case GT -> ">";
            case GTE -> ">=";
            case AND -> "AND";
            case OR -> "OR";
        };
    }

    private static String columnDefinition(FlinkSqlColumnSpec column, boolean forceNotNull) {
        FlinkSqlType type = FlinkSqlType.parse(column.dataType());
        if (type == null) {
            throw new IllegalArgumentException(
                    "列 " + column.name() + " 的类型 " + column.dataType() + " 不在首期支持范围");
        }
        return quote(column.name()) + " " + type.sqlType()
                + (forceNotNull || !column.nullable() ? " NOT NULL" : "");
    }

    private static String fenodes(FlinkSqlDatasource datasource) {
        int httpPort = datasource.httpPort() == null || datasource.httpPort() <= 0
                ? 8030 : datasource.httpPort();
        return datasource.host() + ":" + httpPort;
    }

    private static Set<String> lowerSet(List<String> values) {
        if (values == null) {
            return Set.of();
        }
        return values.stream()
                .map(value -> value.toLowerCase(Locale.ROOT))
                .collect(Collectors.toSet());
    }

    private static String quote(String identifier) {
        if (identifier == null) {
            throw new IllegalArgumentException("标识符不能为空");
        }
        return "`" + identifier.replace("`", "``") + "`";
    }

    private static String literal(String value) {
        if (value == null) {
            return "''";
        }
        return "'" + value.replace("'", "''") + "'";
    }
}
