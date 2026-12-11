package com.dataark.server.backfill;

import com.dataark.engine.etl.EtlColumn;
import com.dataark.engine.etl.Expression;
import com.dataark.engine.etl.ExpressionCompiler;
import com.dataark.engine.etl.ExpressionJson;
import com.dataark.engine.etl.L4Validator;
import com.dataark.engine.etl.SqlType;
import com.dataark.engine.etl.ValidationOptions;
import com.dataark.server.metadata.ColumnInfo;
import com.dataark.server.metadata.MetadataService;
import com.dataark.server.metadata.TableSchema;
import com.dataark.server.task.etl.SqlTypeMapper;
import com.dataark.server.task.spec.ComputedColumnSpec;
import com.dataark.server.task.spec.EtlTableConfig;
import com.dataark.server.task.spec.TableRouteSpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 把一张表的 ETL 配置渲染成**补数可执行**的形态（P3）。
 *
 * <p>同源要求：这里**不实现第二套转换逻辑**——表达式一律走
 * {@link ExpressionCompiler}（与实时链路同一个类），补数只用它的 {@code mysqlText}。
 *
 * <p>不可变要求：渲染结果在作业创建时固化成 {@link BackfillEtlBinding}，
 * 执行与续跑都只读它，不再回读任务配置，因此"运行中改配置"不会改变在跑的补数语义。
 */
@Component
public class EtlBackfillRenderer {

    private static final Logger log = LoggerFactory.getLogger(EtlBackfillRenderer.class);

    private final MetadataService metadataService;
    private final L4Validator l4Validator;

    public EtlBackfillRenderer(MetadataService metadataService, L4Validator l4Validator) {
        this.metadataService = metadataService;
        this.l4Validator = l4Validator;
    }

    /**
     * 只渲染「计算列表达式 + 过滤条件」的 MySQL 文本（**供核对复用**，P4）。
     *
     * <p>为什么要抽出来：核对的期望值必须与补数/实时用**同一份 AST 快照、同一套渲染**算出来，
     * 才能在源库侧重现目标端应有的值。若核对另写一套渲染，就会出现"两边各自算、差异无法归因"。
     *
     * @return 该表没有 ETL 时返回 {@code null}
     * @throws IllegalStateException 渲染失败（调用方转成 400，不允许"跳过该列继续核"）
     */
    public ComputedTexts renderComputedTexts(String sourceDatasourceId, TableRouteSpec route) {
        EtlTableConfig etl = route.etl();
        if (etl == null || etl.isEmpty()) {
            return null;
        }
        List<EtlColumn> columns = sourceColumns(sourceDatasourceId, route);
        int astVersion = etl.expressionAstVersion();
        Map<String, String> expressions = new LinkedHashMap<>();
        for (ComputedColumnSpec computed : etl.computedColumns()) {
            Expression expression = ExpressionJson.fromJson(computed.expression(), astVersion);
            ExpressionCompiler.CompileResult result =
                    ExpressionCompiler.compileExpression(expression, columns, validationOptions(), l4Validator);
            if (!result.ok()) {
                throw new IllegalStateException("计算列 " + computed.sinkColumn() + " 无法渲染（补数与核对共用同一套规则）："
                        + issuesText(result));
            }
            expressions.put(computed.sinkColumn(), result.mysqlText());
        }
        String filterSql = null;
        if (etl.filter() != null) {
            Expression expression = ExpressionJson.fromJson(etl.filter().expression(), astVersion);
            ExpressionCompiler.CompileResult result =
                    ExpressionCompiler.compileExpression(expression, columns, validationOptions(), l4Validator);
            if (!result.ok()) {
                throw new IllegalStateException("过滤条件无法渲染（补数与核对共用同一套规则）：" + issuesText(result));
            }
            if (result.type().kind() != SqlType.Kind.BOOLEAN || result.nullable()) {
                throw new IllegalStateException("过滤条件必须是确定性的非空布尔表达式");
            }
            filterSql = result.mysqlText();
        }
        return new ComputedTexts(expressions, filterSql);
    }

    /**
     * @param expressions 目标列名 → 已编译的 MySQL 表达式
     * @param filterSql   过滤条件的 MySQL 文本（无过滤为 null）
     */
    public record ComputedTexts(Map<String, String> expressions, String filterSql) {
        public ComputedTexts {
            expressions = expressions == null ? Map.of() : Map.copyOf(expressions);
        }
    }

    private List<EtlColumn> sourceColumns(String sourceDatasourceId, TableRouteSpec route) {
        TableSchema schema = metadataService.readTable(sourceDatasourceId, bareTable(route.sourceTable()));
        List<EtlColumn> columns = new ArrayList<>();
        for (ColumnInfo column : schema.columns()) {
            try {
                columns.add(SqlTypeMapper.toEtlColumn(column));
            } catch (SqlTypeMapper.UnsupportedTypeException ignored) {
                // 不支持的列只要不被引用就不影响；被引用时编译器会报未知列
            }
        }
        return columns;
    }

    private static String issuesText(ExpressionCompiler.CompileResult result) {
        return result.issues().stream().map(issue -> "[" + issue.code() + "] " + issue.message())
                .reduce((left, right) -> left + "；" + right).orElse("未知问题");
    }

    /**
     * 渲染某张表的 ETL 配置。
     *
     * @param sourceDatasourceId 源数据源（读源表结构做类型校验）
     * @param route              该表的映射与 ETL 配置（来自**绑定版本**的快照）
     * @param snapshotJson       该版本 spec_json（用于算 hash）
     * @return 绑定；该表没有 ETL 时返回 {@code null}（走既有补数路径）
     * @throws IllegalStateException 渲染失败（列不存在、类型不兼容等）；调用方转成 400
     */
    public BackfillEtlBinding render(String jobId, int taskVersion, int rulesVersion,
                                     String sourceDatasourceId, TableRouteSpec route,
                                     String snapshotJson) {
        ComputedTexts texts = renderComputedTexts(sourceDatasourceId, route);
        if (texts == null) {
            return null;
        }
        List<String> projection = new ArrayList<>();
        for (Map.Entry<String, String> entry : texts.expressions().entrySet()) {
            projection.add(jsonString(entry.getKey()) + ":" + jsonString(entry.getValue()));
        }
        log.info("补数 ETL 绑定：job={} version={} rules={} computed={} filter={}",
                jobId, taskVersion, rulesVersion, projection.size(), texts.filterSql() != null);
        return new BackfillEtlBinding(jobId, taskVersion, rulesVersion, hash(snapshotJson),
                "[" + String.join(",", projection) + "]", texts.filterSql());
    }

    /** 取源列集合（非 ETL 任务保持原有列映射行为，此方法只用于护栏判断）。 */
    public static List<String> sourceColumnsOf(TableRouteSpec route) {
        return route.columns().stream().map(column -> column.sourceColumn()).toList();
    }

    /**
     * 校验选项与保存路径一致：**可空列相关一律严格**，列除数按"保存即确认"放行。
     *
     * <p>补数不得比实时更宽松——否则会出现"实时拒绝、补数放行"的口径分裂。
     */
    private static ValidationOptions validationOptions() {
        return ValidationOptions.strict().withAllowNonLiteralDivisor(true);
    }

    static String hash(String json) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] value = digest.digest((json == null ? "" : json).getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (int i = 0; i < 8; i++) {
                hex.append(String.format("%02x", value[i]));
            }
            return hex.toString();
        } catch (Exception e) {
            throw new IllegalStateException("无法计算配置快照指纹", e);
        }
    }

    private static String jsonString(String value) {
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    private static String bareTable(String qualified) {
        int dot = qualified == null ? -1 : qualified.indexOf('.');
        return dot >= 0 ? qualified.substring(dot + 1) : qualified;
    }

    /** 供测试与日志：把 projectionJson 解析回键值对。 */
    public static List<Map.Entry<String, String>> parseProjection(String projectionJson) {
        List<Map.Entry<String, String>> parsed = new ArrayList<>();
        if (projectionJson == null || projectionJson.isBlank()) {
            return parsed;
        }
        String body = projectionJson.trim();
        body = body.substring(1, body.length() - 1);
        for (String pair : body.split(",(?=\\s*\")")) {
            String[] parts = pair.split(":(?=\\s*\")", 2);
            if (parts.length == 2) {
                parsed.add(Map.entry(unquote(parts[0]), unquote(parts[1])));
            }
        }
        return parsed;
    }

    private static String unquote(String value) {
        String trimmed = value.trim();
        if (trimmed.length() >= 2 && trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
            trimmed = trimmed.substring(1, trimmed.length() - 1);
        }
        return trimmed.replace("\\\"", "\"").replace("\\\\", "\\");
    }
}
