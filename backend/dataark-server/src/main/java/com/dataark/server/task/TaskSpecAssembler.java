package com.dataark.server.task;

import com.dataark.engine.pipeline.TransformRenderer;
import com.dataark.engine.spec.ColumnProjection;
import com.dataark.engine.spec.ComputedColumn;
import com.dataark.engine.spec.DorisSink;
import com.dataark.engine.spec.MySqlSource;
import com.dataark.engine.spec.TableRoute;
import com.dataark.engine.spec.TableTransform;
import com.dataark.engine.spec.TaskSpec;
import com.dataark.engine.spec.TaskSpecException;
import com.dataark.server.datasource.DataSourceRecord;
import com.dataark.server.task.spec.ColumnMapping;
import com.dataark.server.task.spec.TableRouteSpec;
import com.dataark.server.task.spec.TaskSpecDocument;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * 把持久化的 {@link TaskSpecDocument} + 数据源记录装配成引擎的 {@link TaskSpec}。
 *
 * <p>密码在这里显式传入：校验/预览用占位符，真正的提交（T006）才解密真实密码。
 * 因此**任何**用到本装配器的日志都不得打印返回值（TaskSpec.toString 已脱敏，但仍然不打印）。
 */
@Component
public class TaskSpecAssembler {

    private final com.dataark.server.task.etl.EtlConfigValidator etlConfigValidator;

    @org.springframework.beans.factory.annotation.Autowired
    public TaskSpecAssembler(com.dataark.server.task.etl.EtlConfigValidator etlConfigValidator) {
        this.etlConfigValidator = etlConfigValidator;
    }

    /**
     * 兼容构造：不含 ETL 校验器（仅用于**不启用 ETL** 的场景与既有测试）。
     *
     * <p>一旦文档启用 ETL 却没注入校验器，会立即抛错而不是静默跳过校验——
     * 静默跳过等于把未校验的表达式推给集群。
     */
    public TaskSpecAssembler() {
        this(null);
    }

    /** Doris 唯一键表内建的隐藏删除标记列。禁止用户声明（`Disable to create table...`）。 */
    public static final String DELETE_SIGN_COLUMN = "__DORIS_DELETE_SIGN__";

    /** 预览用占位密码：引擎要求非空，且最终会被 generateRedacted 再次替换。 */
    public static final String PREVIEW_PASSWORD = "******";

    /**
     * 部分列更新所需的 Stream Load 属性。
     *
     * <p><b>只写 {@code partial_columns=true} 是不够的</b>（2026-11-30 在真实 Doris 3.1.4 上实测）：
     * <ul>
     *   <li>只给 {@code partial_columns} 不给 {@code columns} 头：Doris 按整表列解释 payload，
     *       缺失列被当成 NULL——可空表会**静默把旧值写成 NULL**，非空表整批失败
     *       （{@code column(amount) values is null while columns is not nullable}）；</li>
     *   <li>同时给 {@code columns: id,user_name}：未列出的列**保留原值**，这才是部分列更新的语义。</li>
     * </ul>
     *
     * <p><b>GL5：删除标记必须进白名单（2026-12-11 真机实测）</b>——
     * {@code columns} 头是**白名单**：Flink CDC 的 Doris sink 把"删除"写进
     * {@code __DORIS_DELETE_SIGN__}，该列不在白名单里就会被直接丢掉，
     * 于是"删"退化成"什么都没做"（行永久留在目标端且不报错，这就是 GL5 的静默数据错误）。
     *
     * <p>修法依据的实测（{@code tests/etl-g-gate/gl5-partial-delete-sign.py}）：
     * <ul>
     *   <li>Doris <b>禁止</b>用户声明 {@code __DORIS_*} 列
     *       （{@code Disable to create table column with name start with __DORIS_}），
     *       但唯一键表**自带隐藏的删除标记列**，因此 <b>不需要任何 DDL</b>；</li>
     *   <li>部分列更新 + {@code columns: id,__DORIS_DELETE_SIGN__} 能把行删掉（3 行 → 2 行）；</li>
     *   <li>删除后重新插入同主键可以恢复（删除标记不会把主键"封死"）。</li>
     * </ul>
     *
     * <p>Stream Load 的 columns 头是作业级单一值，因此暂时只支持**单表**任务
     * （多表各有不同列无法用一个头表达，保存时已拦下）。
     */
    static Map<String, String> partialUpdateProperties(TaskSpecDocument document) {
        if (!document.partialColumnUpdate() || document.routes().isEmpty()) {
            return Map.of();
        }
        TableRouteSpec route = document.routes().get(0);
        if (route.columns().isEmpty()) {
            return Map.of();
        }
        String columns = route.columns().stream()
                .map(ColumnMapping::sinkColumn)
                .collect(java.util.stream.Collectors.joining(","));
        // 删除标记列必须跟着一起下发，否则 DELETE 会被白名单丢掉（见方法注释）。
        columns = columns + "," + DELETE_SIGN_COLUMN;
        Map<String, String> props = new java.util.LinkedHashMap<>();
        props.put("sink.properties.partial_columns", "true");
        props.put("sink.properties.columns", columns);
        // 删除传播：Flink CDC 的 Doris sink 默认"忽略 update-before"，即按 upsert 语义处理，
        // 主键变化/删除场景下下游删不掉。官方说明（连接器选项原文）：
        // "the update-before data needs to be passed to the downstream as deleted data,
        //  otherwise the data cannot be deleted. The default is to ignore"。
        // 部分列 + sequence 的组合下必须打开，否则 DELETE 会被静默吞掉（GL5）。
        props.put("sink.ignore.update-before", "false");
        return props;
    }

    public TaskSpec assemble(
            String pipelineName,
            String serverId,
            TaskSpecDocument document,
            DataSourceRecord source,
            DataSourceRecord sink,
            String sourcePassword,
            String sinkPassword) {
        return assemble(pipelineName, serverId, document, source, sink,
                sourcePassword, sinkPassword, null);
    }

    /**
     * @param sourceTimeZone 源库服务器时区；{@code null}/空表示按 UTC（历史行为）。
     *                       必须与源库真实偏移一致，否则 Debezium 强校验失败、作业启动即崩溃：
     *                       {@code The MySQL server has a timezone offset (28800 seconds ahead of UTC)
     *                       which does not match the configured timezone UTC}。
     *                       正常提交路径会从源库探测后传入，见 {@code SourceTimeZones}
     */
    public TaskSpec assemble(
            String pipelineName,
            String serverId,
            TaskSpecDocument document,
            DataSourceRecord source,
            DataSourceRecord sink,
            String sourcePassword,
            String sinkPassword,
            String sourceTimeZone) {

        MySqlSource mySqlSource = new MySqlSource(
                source.host(),
                source.port(),
                source.database(),
                source.username(),
                sourcePassword,
                document.sourceTables(),
                serverId == null || serverId.isBlank() ? document.serverId() : serverId,
                normalizeTimeZone(sourceTimeZone),
                // MySQL 8 默认 caching_sha2_password；无 TLS 时必须允许取公钥（实测 CDC 3.7 行为）
                Map.of("allowPublicKeyRetrieval", "true"),
                // 数据源上开启「快照不加锁」时输出 debezium.snapshot.locking.mode: none，
                // 让初始快照不取全局读锁（现场 DBA 常只卡 RELOAD 这一条）
                source.snapshotLockingMode());

        String fenode = sink.host() + ":" + (sink.httpPort() == null ? 8030 : sink.httpPort());
        DorisSink dorisSink = new DorisSink(
                List.of(fenode),
                sink.username(),
                sinkPassword,
                sink.database(),
                1,
                true,
                document.sequenceColumn(),
                partialUpdateProperties(document));

        List<TableRoute> routes = new ArrayList<>();
        List<TableTransform> transforms = new ArrayList<>();
        // ETL 关闭（含所有旧任务）：走与 P2 之前完全相同的分支，不读元数据、不渲染表达式
        boolean etlEnabled = document.etlEnabled();
        List<String> etlProblems = new ArrayList<>();
        for (TableRouteSpec route : document.routes()) {
            routes.add(new TableRoute(route.sourceTable(), route.sinkTable()));
            List<ColumnProjection> columnProjections = route.columns().stream()
                    .map(column -> new ColumnProjection(column.sourceColumn(), column.sinkColumn()))
                    .toList();
            if (!etlEnabled || !route.hasEtl()) {
                if (!columnProjections.isEmpty()) {
                    transforms.add(new TableTransform(route.sourceTable(), columnProjections));
                }
                continue;
            }
            // 启用 ETL：用**同一份 AST**在装配期渲染出 CDC/MySQL 两份文本
            if (etlConfigValidator == null) {
                throw new IllegalStateException("装配 ETL 配置需要 EtlConfigValidator，请通过 Spring 注入");
            }
            com.dataark.server.task.etl.EtlConfigValidator.RenderedRoute rendered =
                    etlConfigValidator.validateRoute(document.sourceDatasourceId(), document.sinkDatasourceId(),
                            route, etlProblems);
            if (rendered == null) {
                continue;
            }
            List<ComputedColumn> computed = new ArrayList<>();
            rendered.columns().forEach(column -> computed.add(
                    new ComputedColumn(column.sinkColumn(), column.cdcText(), column.mysqlText())));
            TableTransform transform =
                    new TableTransform(route.sourceTable(), columnProjections, computed, rendered.filterCdcText());
            if (!TransformRenderer.isEmpty(transform)) {
                transforms.add(transform);
            }
        }
        if (!etlProblems.isEmpty()) {
            // 提交前拦截：表达式/目标列不合格时不允许生成 YAML，更不允许提交
            throw new TaskSpecException(etlProblems);
        }

        return new TaskSpec(
                pipelineName,
                document.parallelism(),
                document.schemaChangeBehavior(),
                mySqlSource,
                dorisSink,
                routes,
                transforms);
    }

    /** 空值按 UTC（历史行为），非空去掉首尾空白。 */
    private static String normalizeTimeZone(String value) {
        return value == null || value.isBlank() ? "UTC" : value.trim();
    }
}
