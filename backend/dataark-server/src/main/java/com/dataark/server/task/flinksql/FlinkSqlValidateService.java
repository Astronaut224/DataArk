package com.dataark.server.task.flinksql;

import com.dataark.engine.flinksql.FlinkSqlCapabilities;
import com.dataark.engine.flinksql.FlinkSqlColumnSpec;
import com.dataark.engine.flinksql.FlinkSqlCompileResult;
import com.dataark.engine.flinksql.FlinkSqlDatasource;
import com.dataark.engine.flinksql.FlinkSqlDraftCompiler;
import com.dataark.engine.flinksql.FlinkSqlDraftInput;
import com.dataark.engine.flinksql.FlinkSqlOfflineCompiler;
import com.dataark.engine.flinksql.FlinkSqlProblem;
import com.dataark.engine.flinksql.FlinkSqlProblemCodes;
import com.dataark.engine.flinksql.FlinkSqlRuntimeSettings;
import com.dataark.engine.flinksql.FlinkSqlSourceTable;
import com.dataark.engine.flinksql.FlinkSqlStatus;
import com.dataark.engine.flinksql.FlinkSqlTargetTable;
import com.dataark.engine.flinksql.FlinkSqlValidationResult;
import com.dataark.server.common.audit.AuditLogRepository;
import com.dataark.server.config.EngineProperties;
import com.dataark.server.datasource.DataSourceRecord;
import com.dataark.server.datasource.DataSourceRepository;
import com.dataark.server.datasource.DataSourceType;
import com.dataark.server.metadata.ColumnInfo;
import com.dataark.server.metadata.DorisKeyModel;
import com.dataark.server.metadata.IndexInfo;
import com.dataark.server.metadata.MetadataService;
import com.dataark.server.metadata.TableSchema;
import com.dataark.server.task.flinksql.dto.FlinkSqlCapabilitiesView;
import com.dataark.server.task.flinksql.dto.FlinkSqlValidateRequest;
import com.dataark.server.task.flinksql.dto.FlinkSqlValidateResponse;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Flink SQL 校验编排：只读元数据 → 引擎校验（静态 + L4）→ 四态响应 + 审计。
 *
 * <p>本服务**不保存任务、不提交作业、不读取真实口令**：元数据服务内部只读解密，
 * 引擎输入只接收数据源展示信息；预览与 L4 都固定使用掩码口令。
 *
 * <p>R3-T02 起把一次校验的元数据、引擎结果与结构指纹封装为 {@link Evaluation}，
 * 供任务保存与已保存版本复验复用——保存时服务端必须重新解析、校验、派生，不信任客户端。
 */
@Service
public class FlinkSqlValidateService {

    private static final Logger log = LoggerFactory.getLogger(FlinkSqlValidateService.class);

    /** 草稿预览使用固定占位区间；保存时由任务服务传入真实分配区间。 */
    private static final String PREVIEW_LEFT_SERVER_ID = "5401-5402";
    private static final String PREVIEW_RIGHT_SERVER_ID = "5403-5404";
    private static final String PREVIEW_LABEL_PREFIX = "dataark-flink-sql-preview";

    private final MetadataService metadataService;
    private final DataSourceRepository dataSourceRepository;
    private final FlinkSqlOfflineCompiler offlineCompiler;
    private final AuditLogRepository auditLogRepository;
    private final EngineProperties engine;

    public FlinkSqlValidateService(MetadataService metadataService,
                                   DataSourceRepository dataSourceRepository,
                                   FlinkSqlOfflineCompiler offlineCompiler,
                                   AuditLogRepository auditLogRepository,
                                   EngineProperties engine) {
        this.metadataService = metadataService;
        this.dataSourceRepository = dataSourceRepository;
        this.offlineCompiler = offlineCompiler;
        this.auditLogRepository = auditLogRepository;
        this.engine = engine;
    }

    public FlinkSqlCapabilities capabilities() {
        return FlinkSqlCapabilities.current();
    }

    public FlinkSqlValidateResponse validate(FlinkSqlValidateRequest request) {
        Evaluation evaluation = evaluate(request, PREVIEW_LEFT_SERVER_ID, PREVIEW_RIGHT_SERVER_ID,
                PREVIEW_LABEL_PREFIX);
        FlinkSqlValidateResponse response = response(evaluation);
        audit(request, response);
        return response;
    }

    /**
     * 用指定 server-id / label-prefix 执行一次校验，不写审计。
     *
     * <p>草稿校验、任务保存前重验与已保存版本复验都走这条路径；调用方决定 server-id。
     *
     * @return 包含数据源、三张表结构、引擎结果与结构指纹的完整评估
     */
    public Evaluation evaluate(FlinkSqlValidateRequest request, String leftServerId,
                               String rightServerId, String labelPrefix) {
        FlinkSqlCapabilities capabilities = capabilities();
        FlinkSqlRuntimeSettings runtimeSettings = FlinkSqlRuntimeSettings.preview(
                engine.checkpointIntervalOrNull(), engine.checkpointsRetained());
        List<FlinkSqlProblem> problems = new ArrayList<>();
        FlinkSqlValidationResult result;
        boolean metadataComplete = false;
        Optional<DataSourceRecord> source = dataSourceRepository.findById(request.sourceDatasourceId());
        Optional<DataSourceRecord> sink = dataSourceRepository.findById(request.sinkDatasourceId());
        TableSchema leftSchema = null;
        TableSchema rightSchema = null;
        TableSchema sinkSchema = null;
        FlinkSqlDraftInput draftInput = null;
        String leftTable = bareTable(request.leftTable());
        String rightTable = bareTable(request.rightTable());
        String sinkTable = bareTable(request.sinkTable());

        if (source.isEmpty() || sink.isEmpty()) {
            add(problems, FlinkSqlProblemCodes.METADATA_UNAVAILABLE,
                    source.isEmpty() ? "sourceDatasourceId" : "sinkDatasourceId",
                    source.isEmpty() ? "源数据源不存在或不可读取" : "目标数据源不存在或不可读取",
                    "确认数据源仍在且当前账号有权限读取元数据");
            result = new FlinkSqlValidationResult(FlinkSqlStatus.UNVERIFIED,
                    List.copyOf(problems), null, null, null);
        } else if (source.get().type() != DataSourceType.MYSQL) {
            add(problems, FlinkSqlProblemCodes.SOURCE_DATASOURCE_UNSUPPORTED, "sourceDatasourceId",
                    "源数据源必须是 MySQL 类型", "首期只支持同一个 MySQL 数据源下的两张表");
            result = new FlinkSqlValidationResult(FlinkSqlStatus.FAILED,
                    List.copyOf(problems), null, null, null);
        } else if (sink.get().type() != DataSourceType.DORIS) {
            add(problems, FlinkSqlProblemCodes.SINK_DATASOURCE_UNSUPPORTED, "sinkDatasourceId",
                    "目标数据源必须是 Doris 类型", "首期目标只支持人工预建的 Doris UNIQUE KEY 表");
            result = new FlinkSqlValidationResult(FlinkSqlStatus.FAILED,
                    List.copyOf(problems), null, null, null);
        } else {
            leftSchema = readSchema(request.sourceDatasourceId(), leftTable,
                    "leftTable", problems);
            rightSchema = readSchema(request.sourceDatasourceId(), rightTable,
                    "rightTable", problems);
            sinkSchema = readSchema(request.sinkDatasourceId(), sinkTable,
                    "sinkTable", problems);
            if (leftSchema == null || rightSchema == null || sinkSchema == null) {
                result = new FlinkSqlValidationResult(FlinkSqlStatus.UNVERIFIED,
                        List.copyOf(problems), null, null, null);
            } else {
                metadataComplete = true;
                leftTable = effectiveTable(leftSchema, leftTable);
                rightTable = effectiveTable(rightSchema, rightTable);
                sinkTable = effectiveTable(sinkSchema, sinkTable);
                draftInput = new FlinkSqlDraftInput(
                        request.sqlText(),
                        sourceTable(leftSchema, leftTable, source.get()),
                        sourceTable(rightSchema, rightTable, source.get()),
                        targetTable(sinkSchema, sinkTable, sink.get()),
                        new FlinkSqlDatasource(source.get().host(), source.get().port(),
                                source.get().httpPort(), source.get().database(),
                                source.get().username()),
                        new FlinkSqlDatasource(sink.get().host(), sink.get().port(),
                                sink.get().httpPort(), sink.get().database(),
                                sink.get().username()),
                        leftServerId, rightServerId, labelPrefix);
                result = new FlinkSqlDraftCompiler(offlineCompiler, capabilities)
                        .validate(draftInput, runtimeSettings);
            }
        }

        String leftFingerprint = leftSchema == null ? null
                : FlinkSqlStructureFingerprint.source(leftSchema,
                source.map(DataSourceRecord::database).orElse(""));
        String rightFingerprint = rightSchema == null ? null
                : FlinkSqlStructureFingerprint.source(rightSchema,
                source.map(DataSourceRecord::database).orElse(""));
        String targetFingerprint = sinkSchema == null ? null
                : FlinkSqlStructureFingerprint.target(sinkSchema,
                sink.map(DataSourceRecord::database).orElse(""));
        return new Evaluation(request, draftInput, source.orElse(null), sink.orElse(null),
                leftSchema, rightSchema, sinkSchema, leftTable, rightTable, sinkTable,
                result, metadataComplete, leftFingerprint, rightFingerprint, targetFingerprint);
    }

    /** 把一次评估转换为与 T01 完全一致的四态响应。 */
    public FlinkSqlValidateResponse response(Evaluation evaluation) {
        return toResponse(evaluation.result(), capabilities(), evaluation.metadataComplete());
    }

    private TableSchema readSchema(String datasourceId, String table, String field,
                                   List<FlinkSqlProblem> problems) {
        try {
            TableSchema schema = metadataService.readTable(datasourceId, table);
            if (schema == null) {
                add(problems, FlinkSqlProblemCodes.METADATA_UNAVAILABLE, field,
                        "未读取到表元数据：" + table,
                        "确认表存在、数据源连接正常且当前账号可读取元数据");
            }
            return schema;
        } catch (RuntimeException e) {
            // 只记录异常类型，避免把连接信息或底层 SQL 错误带到接口/日志
            log.warn("Flink SQL 草稿元数据读取失败：datasourceId={} table={} error={}",
                    datasourceId, table, e.getClass().getSimpleName());
            add(problems, FlinkSqlProblemCodes.METADATA_UNAVAILABLE, field,
                    "无法读取表元数据：" + table,
                    "确认数据源连接成功、表存在且当前账号可读取元数据后重试");
            return null;
        }
    }

    private static FlinkSqlSourceTable sourceTable(TableSchema schema, String fallbackTable,
                                                   DataSourceRecord record) {
        List<ColumnInfo> columns = schema.columns() == null ? List.of() : schema.columns();
        return new FlinkSqlSourceTable(
                record.database(),
                schema.table() == null ? fallbackTable : schema.table(),
                columns.stream()
                        .map(column -> new FlinkSqlColumnSpec(column.name(), column.dataType(),
                                column.nullable()))
                        .toList(),
                primaryKey(schema, columns),
                uniqueKeys(schema),
                schema.truncated());
    }

    private static FlinkSqlTargetTable targetTable(TableSchema schema, String fallbackTable,
                                                   DataSourceRecord record) {
        List<ColumnInfo> columns = schema.columns() == null ? List.of() : schema.columns();
        DorisKeyModel keyModel = schema.keyModel();
        return new FlinkSqlTargetTable(
                record.database(),
                schema.table() == null ? fallbackTable : schema.table(),
                keyModel == null ? null : keyModel.type(),
                keyModel == null || keyModel.keyColumns() == null ? List.of() : keyModel.keyColumns(),
                columns.stream()
                        .map(column -> new FlinkSqlColumnSpec(column.name(), column.dataType(),
                                column.nullable()))
                        .toList(),
                schema.truncated());
    }

    private static List<String> primaryKey(TableSchema schema, List<ColumnInfo> columns) {
        if (schema.indexes() != null) {
            Optional<IndexInfo> primary = schema.indexes().stream()
                    .filter(index -> "PRIMARY".equalsIgnoreCase(index.name()))
                    .findFirst();
            if (primary.isPresent()) {
                return primary.get().columns() == null ? List.of() : primary.get().columns();
            }
        }
        return columns.stream()
                .filter(column -> "PRI".equalsIgnoreCase(column.columnKey()))
                .sorted(Comparator.comparingInt(ColumnInfo::position))
                .map(ColumnInfo::name)
                .toList();
    }

    private static List<List<String>> uniqueKeys(TableSchema schema) {
        if (schema.indexes() == null) {
            return List.of();
        }
        return schema.indexes().stream()
                .filter(IndexInfo::unique)
                .map(index -> index.columns() == null ? List.<String>of() : index.columns())
                .toList();
    }

    private static FlinkSqlValidateResponse toResponse(FlinkSqlValidationResult result,
                                                       FlinkSqlCapabilities capabilities,
                                                       boolean metadataComplete) {
        boolean metadataProblem = result.problems().stream()
                .anyMatch(problem -> FlinkSqlProblemCodes.METADATA_UNAVAILABLE.equals(problem.code()));
        boolean staticExecuted = metadataComplete && !metadataProblem;
        boolean staticFailed = result.problems().stream()
                .anyMatch(problem -> !isL4Code(problem.code())
                        && !FlinkSqlProblemCodes.METADATA_UNAVAILABLE.equals(problem.code()));
        boolean staticPassed = staticExecuted && !staticFailed;
        String staticDetail;
        if (!staticExecuted) {
            staticDetail = "元数据不完整，未完成静态校验";
        } else if (staticPassed) {
            staticDetail = "静态校验通过";
        } else {
            staticDetail = "静态校验未通过";
        }

        FlinkSqlCompileResult l4 = result.l4();
        boolean l4Executed = l4 != null;
        boolean l4Passed = l4Executed && l4.available() && l4.compiled();
        String l4Detail;
        if (!l4Executed) {
            l4Detail = "静态校验未通过/未执行，已跳过 L4";
        } else if (!l4.available()) {
            l4Detail = "L4 依赖不可用，未验证";
        } else if (!l4.compiled()) {
            l4Detail = "L4 离线编译失败";
        } else {
            l4Detail = "L4 离线编译通过";
        }

        return new FlinkSqlValidateResponse(
                result.status().name(),
                List.of(
                        new FlinkSqlValidateResponse.Stage(FlinkSqlValidateResponse.Stage.STATIC,
                                staticExecuted, staticPassed, staticDetail),
                        new FlinkSqlValidateResponse.Stage(FlinkSqlValidateResponse.Stage.L4,
                                l4Executed, l4Passed, l4Detail)),
                result.problems().stream().map(FlinkSqlValidateService::problem).toList(),
                FlinkSqlCapabilitiesView.from(capabilities),
                result.previewSql(),
                l4 == null
                        ? new FlinkSqlValidateResponse.L4View(false, false, "未执行")
                        : new FlinkSqlValidateResponse.L4View(l4.available(), l4.compiled(),
                        sanitize(l4.detail())));
    }

    private static FlinkSqlValidateResponse.Problem problem(FlinkSqlProblem problem) {
        return new FlinkSqlValidateResponse.Problem(problem.code(), problem.field(),
                problem.message(), problem.suggestion(), problem.position());
    }

    private static boolean isL4Code(String code) {
        return FlinkSqlProblemCodes.L4_UNAVAILABLE.equals(code)
                || FlinkSqlProblemCodes.L4_COMPILE_FAILED.equals(code);
    }

    private void audit(FlinkSqlValidateRequest request, FlinkSqlValidateResponse response) {
        String codes = response.problems().stream()
                .map(FlinkSqlValidateResponse.Problem::code)
                .distinct()
                .limit(12)
                .collect(Collectors.joining(","));
        auditLogRepository.record("FLINK_SQL_VALIDATE", "flink_sql_draft", null,
                "status=" + response.status()
                        + ",leftTable=" + request.leftTable()
                        + ",rightTable=" + request.rightTable()
                        + ",sinkTable=" + request.sinkTable()
                        + (codes.isEmpty() ? "" : ",problems=" + codes));
    }

    private static void add(List<FlinkSqlProblem> problems, String code, String field,
                            String message, String suggestion) {
        problems.add(new FlinkSqlProblem(code, field, message, suggestion));
    }

    private static String bareTable(String table) {
        if (table == null) {
            return "";
        }
        String text = table.trim();
        int dot = text.lastIndexOf('.');
        return dot >= 0 && dot < text.length() - 1 ? text.substring(dot + 1) : text;
    }

    private static String effectiveTable(TableSchema schema, String fallback) {
        return schema.table() == null || schema.table().isBlank() ? fallback : schema.table();
    }

    private static String sanitize(String detail) {
        if (detail == null || detail.isBlank()) {
            return "";
        }
        String text = detail.replace('\n', ' ').replace('\r', ' ').trim();
        return text.length() > 500 ? text.substring(0, 500) + "…" : text;
    }

    /**
     * 一次完整评估的中间结果（不直接序列化给客户端）。
     *
     * @param request         校验输入（保存时来自服务端请求 / 已保存快照）
     * @param input           引擎渲染输入（元数据不完整时为 null；不含凭据）
     * @param source          源数据源非敏感记录（不存在为 null）
     * @param sink            目标数据源非敏感记录
     * @param leftSchema      左表结构（未读到为 null）
     * @param rightSchema     右表结构
     * @param sinkSchema      目标表结构
     * @param leftTable       生效左表名
     * @param rightTable      生效右表名
     * @param sinkTable       生效目标表名
     * @param result          引擎四态结果
     * @param metadataComplete 三张表元数据是否齐全
     * @param leftFingerprint 左表结构指纹（无元数据为 null）
     * @param rightFingerprint 右表结构指纹
     * @param targetFingerprint 目标表结构指纹
     */
    public record Evaluation(
            FlinkSqlValidateRequest request,
            FlinkSqlDraftInput input,
            DataSourceRecord source,
            DataSourceRecord sink,
            TableSchema leftSchema,
            TableSchema rightSchema,
            TableSchema sinkSchema,
            String leftTable,
            String rightTable,
            String sinkTable,
            FlinkSqlValidationResult result,
            boolean metadataComplete,
            String leftFingerprint,
            String rightFingerprint,
            String targetFingerprint) {

        public boolean passed() {
            return result != null && result.status() == FlinkSqlStatus.PASSED
                    && metadataComplete;
        }
    }
}
