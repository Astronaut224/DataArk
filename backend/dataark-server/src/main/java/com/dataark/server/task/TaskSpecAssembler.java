package com.dataark.server.task;

import com.dataark.engine.spec.ColumnProjection;
import com.dataark.engine.spec.DorisSink;
import com.dataark.engine.spec.MySqlSource;
import com.dataark.engine.spec.TableRoute;
import com.dataark.engine.spec.TableTransform;
import com.dataark.engine.spec.TaskSpec;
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
        return Map.of(
                "sink.properties.partial_columns", "true",
                "sink.properties.columns", columns);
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
        for (TableRouteSpec route : document.routes()) {
            routes.add(new TableRoute(route.sourceTable(), route.sinkTable()));
            if (!route.columns().isEmpty()) {
                transforms.add(new TableTransform(
                        route.sourceTable(),
                        route.columns().stream()
                                .map(column -> new ColumnProjection(column.sourceColumn(), column.sinkColumn()))
                                .toList()));
            }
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
