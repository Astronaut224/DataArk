package com.dataark.engine.pipeline;

import com.dataark.engine.spec.DorisSink;
import com.dataark.engine.spec.ColumnProjection;
import com.dataark.engine.spec.MySqlSource;
import com.dataark.engine.spec.TableRoute;
import com.dataark.engine.spec.TableTransform;
import com.dataark.engine.spec.TaskSpec;
import com.dataark.engine.spec.TaskSpecValidator;
import java.util.ArrayList;
import java.util.List;

/**
 * 把 TaskSpec 渲染为 Flink CDC 3.x 的 pipeline YAML。
 *
 * <p>输出是**确定性的**（同一 TaskSpec 生成同一份文本），便于审计与复现；不写时间戳、不写随机量。
 *
 * <p>安全：生成的文本包含明文密码，只允许写入受限临时文件或直接交给 CLI；
 * 需要记录/展示时一律使用 {@link #generateRedacted(TaskSpec)}。
 */
public final class FlinkCdcYamlGenerator {

    /** 日志/界面可见的占位符，绝不写入真实密码。 */
    public static final String REDACTED = "******";

    private FlinkCdcYamlGenerator() {
    }

    public static String generate(TaskSpec spec) {
        TaskSpecValidator.validate(spec);

        StringBuilder yaml = new StringBuilder(512);
        MySqlSource source = spec.source();
        DorisSink sink = spec.sink();

        yaml.append("source:\n");
        yaml.append("  type: mysql\n");
        yaml.append("  hostname: ").append(quote(source.hostname())).append('\n');
        yaml.append("  port: ").append(source.port()).append('\n');
        yaml.append("  username: ").append(quote(source.username())).append('\n');
        yaml.append("  password: ").append(quote(source.password())).append('\n');
        yaml.append("  tables: ").append(quote(String.join(",", source.tables()))).append('\n');
        yaml.append("  server-id: ").append(quote(source.serverId())).append('\n');
        yaml.append("  server-time-zone: ").append(quote(source.serverTimeZone())).append('\n');
        // 现场 DBA 常常只卡 RELOAD（FLUSH TABLES WITH READ LOCK 需要它）。
        // 用 debezium.* 前缀透传给 Debezium：none = 快照阶段不取全局读锁，于是不再需要 RELOAD。
        if (source.snapshotLockingMode() != null && !source.snapshotLockingMode().isBlank()) {
            yaml.append("  debezium.snapshot.locking.mode: ")
                    .append(quote(source.snapshotLockingMode().trim())).append('\n');
        }
        source.jdbcProperties().forEach((key, value) ->
                yaml.append("  jdbc.properties.").append(key).append(": ").append(quote(value)).append('\n'));

        yaml.append("sink:\n");
        yaml.append("  type: doris\n");
        yaml.append("  fenodes: ").append(quote(String.join(",", sink.fenodes()))).append('\n');
        yaml.append("  username: ").append(quote(sink.username())).append('\n');
        yaml.append("  password: ").append(quote(sink.password())).append('\n');
        yaml.append("  table.create.properties.light_schema_change: ")
                .append(sink.lightSchemaChange()).append('\n');
        yaml.append("  table.create.properties.replication_num: ")
                .append(sink.replicationNum()).append('\n');
        // B05：配置了 sequence 列才输出，Doris 会按该列拒绝迟到的旧版本。
        //
        // **必须同时写两处**（2026-12-11 真机实测）：
        //   * table.create.properties.* 只在「sink 自己建表」时生效；
        //   * 平台的产品约定是「目标表预建、只加数据」，此时建表属性完全用不上，
        //     Doris 会在 Stream Load 阶段直接拒绝：
        //       [ANALYSIS_ERROR] Table xxx has sequence column, need to specify the sequence column
        //     表现是作业 RUNNING 但一行都写不进去（重试循环），平台侧看不到失败原因。
        //   * 因此真正生效的是 **Stream Load 属性** sink.properties.function_column.sequence_col。
        if (sink.sequenceColumn() != null && !sink.sequenceColumn().isBlank()) {
            String sequenceColumn = sink.sequenceColumn().trim();
            yaml.append("  table.create.properties.function_column.sequence_col: ")
                    .append(quote(sequenceColumn)).append('\n');
            yaml.append("  sink.properties.function_column.sequence_col: ")
                    .append(quote(sequenceColumn)).append('\n');
        }
        // 透传的 Stream Load 属性（如部分列更新）：键是完整选项名，与 table.create.properties.* 同一写法
        sink.sinkProperties().forEach((key, value) ->
                yaml.append("  ").append(key).append(": ").append(quote(value)).append('\n'));

        yaml.append("pipeline:\n");
        yaml.append("  name: ").append(quote(spec.name())).append('\n');
        yaml.append("  parallelism: ").append(spec.parallelism()).append('\n');
        yaml.append("  schema.change.behavior: ").append(quote(spec.schemaChangeBehavior())).append('\n');
        // 重启策略**不写在 pipeline 里**：实测（2026-12-11）在 `pipeline:` 下写
        // `restart-strategy: fixed-delay` 只会映射出类型、拿不到 attempts/delay
        // （Flink 的重启参数键是顶层 `restart-strategy.fixed-delay.*`，加 pipeline 前缀就变成未知键），
        // 结果作业仍以 NoRestartBackoffTimeStrategy 直接 FAILED。
        // 正确做法：在**集群配置**里设（deploy/compose/compose.loop.yml 的 FLINK_PROPERTIES，
        // 生产为 flink-conf/config.yaml 的 restart-strategy.*）。平台不覆盖用户的集群策略。

        yaml.append("route:\n");
        for (TableRoute route : effectiveRoutes(spec)) {
            yaml.append("  - source-table: ").append(quote(route.sourceTable())).append('\n');
            yaml.append("    sink-table: ").append(quote(route.sinkTable())).append('\n');
        }

        List<TableTransform> transforms = TransformRenderer.effective(spec.transforms());
        if (!transforms.isEmpty()) {
            yaml.append("transform:\n");
            for (TableTransform transform : transforms) {
                yaml.append("  - source-table: ").append(quote(transform.sourceTable())).append('\n');
                String projection = TransformRenderer.projection(transform);
                if (!projection.isEmpty()) {
                    yaml.append("    projection: ").append(quote(projection)).append('\n');
                }
                // 只输出 CDC 3.7 原生属性：filter 与 projection 同级，键名固定
                String filter = TransformRenderer.filter(transform);
                if (filter != null) {
                    yaml.append("    filter: ").append(quote(filter)).append('\n');
                }
            }
        }
        return yaml.toString();
    }

    /** 供日志与界面展示的脱敏版本（结构、表名、并行度保留，仅密码替换）。 */
    public static String generateRedacted(TaskSpec spec) {
        return generate(spec)
                .replaceAll("(?m)^(  password: ).*$", "$1" + quote(REDACTED));
    }

    /**
     * 未显式给定 route 时按「源库表 → 目标库.同名表」推导，保证 Doris sink 始终有明确的库名。
     */
    public static List<TableRoute> effectiveRoutes(TaskSpec spec) {
        if (spec.routes() != null && !spec.routes().isEmpty()) {
            return spec.routes();
        }
        List<TableRoute> derived = new ArrayList<>();
        String sinkDatabase = spec.sink().database();
        for (String table : spec.source().tables()) {
            String bareTable = table.substring(table.indexOf('.') + 1);
            derived.add(new TableRoute(table, sinkDatabase + "." + bareTable));
        }
        return derived;
    }

    /**
     * {@code id, order_no AS order_code, amount}：未改名的列不带 AS。
     *
     * <p>P2 起计算列也在这里拼装，实际逻辑已移到 {@link TransformRenderer}；
     * 本方法保留为兼容入口（既有测试与调用方无需改动）。
     */
    public static String projection(TableTransform transform) {
        return TransformRenderer.projection(transform);
    }

    /** 双引号包裹并转义，避免密码/名称中的引号、反斜杠破坏 YAML 结构。 */
    static String quote(String value) {
        String escaped = value.replace("\\", "\\\\").replace("\"", "\\\"");
        return "\"" + escaped + "\"";
    }
}
