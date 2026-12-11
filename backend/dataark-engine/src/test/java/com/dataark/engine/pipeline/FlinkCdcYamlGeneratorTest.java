package com.dataark.engine.pipeline;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.dataark.engine.spec.DorisSink;
import com.dataark.engine.spec.MySqlSource;
import com.dataark.engine.spec.TableRoute;
import com.dataark.engine.spec.TaskSpec;
import com.dataark.engine.spec.TaskSpecException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class FlinkCdcYamlGeneratorTest {

    private static final ObjectMapper YAML = new ObjectMapper(new YAMLFactory());

    private static TaskSpec specWithTransform() {
        TaskSpec base = spec(null);
        return new TaskSpec(
                base.name(),
                base.parallelism(),
                base.schemaChangeBehavior(),
                base.source(),
                base.sink(),
                base.routes(),
                List.of(new com.dataark.engine.spec.TableTransform(
                        "demo.orders",
                        List.of(
                                new com.dataark.engine.spec.ColumnProjection("id", "id"),
                                new com.dataark.engine.spec.ColumnProjection("order_no", "order_code"),
                                new com.dataark.engine.spec.ColumnProjection("amount", "amount")))));
    }

    @Test
    @DisplayName("部分列更新：开启后输出 sink.properties.partial_columns=true")
    void rendersPartialColumnProperty() throws Exception {
        TaskSpec base = spec(null);
        DorisSink sink = new DorisSink(base.sink().fenodes(), base.sink().username(),
                base.sink().password(), base.sink().database(), base.sink().replicationNum(),
                base.sink().lightSchemaChange(), base.sink().sequenceColumn(),
                java.util.Map.of("sink.properties.partial_columns", "true"));
        TaskSpec spec = new TaskSpec(base.name(), base.parallelism(), base.schemaChangeBehavior(),
                base.source(), sink, base.routes(), specWithTransform().transforms());

        JsonNode node = YAML.readTree(FlinkCdcYamlGenerator.generate(spec)).path("sink");
        assertThat(node.path("sink.properties.partial_columns").asText())
                .as("只同步部分列时必须让 Doris 走部分列更新，否则未同步列会被写空")
                .isEqualTo("true");
    }

    @Test
    @DisplayName("partial_columns 必须与 columns 头成对出现（只给前者会把缺失列写成 NULL）")
    void rendersColumnsHeaderWithPartialColumns() throws Exception {
        TaskSpec base = spec(null);
        DorisSink sink = new DorisSink(base.sink().fenodes(), base.sink().username(),
                base.sink().password(), base.sink().database(), base.sink().replicationNum(),
                base.sink().lightSchemaChange(), base.sink().sequenceColumn(),
                java.util.Map.of("sink.properties.partial_columns", "true",
                        "sink.properties.columns", "id,user_name"));
        TaskSpec spec = new TaskSpec(base.name(), base.parallelism(), base.schemaChangeBehavior(),
                base.source(), sink, base.routes(), specWithTransform().transforms());

        JsonNode node = YAML.readTree(FlinkCdcYamlGenerator.generate(spec)).path("sink");
        assertThat(node.path("sink.properties.columns").asText()).isEqualTo("id,user_name");
    }

    @Test
    @DisplayName("默认不输出 partial_columns（不能把平台默认行为变成隐式契约）")
    void doesNotRenderPartialColumnPropertyByDefault() throws Exception {
        JsonNode node = YAML.readTree(FlinkCdcYamlGenerator.generate(specWithTransform())).path("sink");

        assertThat(node.has("sink.properties.partial_columns")).isFalse();
    }

    @Test
    @DisplayName("字段映射渲染为 transform.projection，只有改名列带 AS")
    void rendersTransformProjection() throws Exception {
        JsonNode transform = YAML.readTree(FlinkCdcYamlGenerator.generate(specWithTransform())).path("transform");

        assertThat(transform.isArray()).isTrue();
        assertThat(transform.get(0).path("source-table").asText()).isEqualTo("demo.orders");
        assertThat(transform.get(0).path("projection").asText())
                .isEqualTo("id, order_no AS order_code, amount");
    }

    @Test
    @DisplayName("未提供字段映射时不输出 transform（保持全列直通）")
    void omitsTransformWhenAbsent() throws Exception {
        JsonNode root = YAML.readTree(FlinkCdcYamlGenerator.generate(spec(null)));

        assertThat(root.has("transform")).isFalse();
    }

    @Test
    @DisplayName("配置 sequence 列时输出 function_column.sequence_col（B05：防乱序覆盖）")
    void rendersSequenceColumn() throws Exception {
        TaskSpec base = spec(null);
        TaskSpec withSequence = new TaskSpec(
                base.name(), base.parallelism(), base.schemaChangeBehavior(), base.source(),
                new DorisSink(List.of("127.0.0.1:8030"), "root", "doris-pwd", "ods", 1, true, "ver"),
                base.routes(),
                // sequence 列必须真的被映射进目标表，否则校验会拒绝（保护会静默失效）
                List.of(new com.dataark.engine.spec.TableTransform("demo.orders",
                        List.of(new com.dataark.engine.spec.ColumnProjection("id", "id"),
                                new com.dataark.engine.spec.ColumnProjection("updated_at", "ver")))));

        JsonNode sink = YAML.readTree(FlinkCdcYamlGenerator.generate(withSequence)).path("sink");

        assertThat(sink.path("table.create.properties.function_column.sequence_col").asText())
                .isEqualTo("ver");
        // 目标表是预建的（平台不改表结构），建表属性不生效：
        // 真正让 Doris 认 sequence 的是 Stream Load 属性，缺了会导致
        // [ANALYSIS_ERROR] ... need to specify the sequence column —— 作业 RUNNING 但一行写不进去
        assertThat(sink.path("sink.properties.function_column.sequence_col").asText())
                .as("预建表场景必须在 Stream Load 属性里指定 sequence 列（2026-12-11 真机实测）")
                .isEqualTo("ver");
    }

    @Test
    @DisplayName("未配置 sequence 列时不输出该属性（默认按到达顺序覆盖）")
    void omitsSequenceColumnWhenAbsent() throws Exception {
        JsonNode sink = YAML.readTree(FlinkCdcYamlGenerator.generate(spec(null))).path("sink");

        assertThat(sink.has("table.create.properties.function_column.sequence_col")).isFalse();
        assertThat(sink.has("sink.properties.function_column.sequence_col")).isFalse();
    }

    @Test
    @DisplayName("开启「快照不加锁」时输出 debezium.snapshot.locking.mode: none（现场 DBA 拒绝 RELOAD 的关键选项）")
    void rendersSnapshotLockingMode() throws Exception {
        TaskSpec base = spec(null);
        MySqlSource original = base.source();
        MySqlSource unlocked = new MySqlSource(
                original.hostname(), original.port(), original.database(), original.username(),
                original.password(), original.tables(), original.serverId(), original.serverTimeZone(),
                original.jdbcProperties(), "none");
        TaskSpec spec = new TaskSpec(base.name(), base.parallelism(), base.schemaChangeBehavior(),
                unlocked, base.sink(), base.routes(), base.transforms());

        JsonNode source = YAML.readTree(FlinkCdcYamlGenerator.generate(spec)).path("source");

        assertThat(source.path("debezium.snapshot.locking.mode").asText()).isEqualTo("none");
    }

    @Test
    @DisplayName("未开启时不输出该选项，避免把默认行为写死进 YAML")
    void omitsSnapshotLockingModeByDefault() throws Exception {
        JsonNode source = YAML.readTree(FlinkCdcYamlGenerator.generate(spec(null))).path("source");

        assertThat(source.has("debezium.snapshot.locking.mode")).isFalse();
    }

    @Test
    @DisplayName("数据源存的是大写 NONE 时，YAML 仍写 Debezium 的规范小写 none")
    void normalizesUppercaseSnapshotLockingMode() throws Exception {
        TaskSpec base = spec(null);
        MySqlSource original = base.source();
        MySqlSource unlocked = new MySqlSource(
                original.hostname(), original.port(), original.database(), original.username(),
                original.password(), original.tables(), original.serverId(), original.serverTimeZone(),
                original.jdbcProperties(), " NONE ");
        TaskSpec spec = new TaskSpec(base.name(), base.parallelism(), base.schemaChangeBehavior(),
                unlocked, base.sink(), base.routes(), base.transforms());

        JsonNode source = YAML.readTree(FlinkCdcYamlGenerator.generate(spec)).path("source");

        assertThat(source.path("debezium.snapshot.locking.mode").asText()).isEqualTo("none");
    }

    private static TaskSpec spec(List<TableRoute> routes) {
        return new TaskSpec(
                "demo-sync",
                2,
                "evolve",
                new MySqlSource("127.0.0.1", 3306, "demo", "reader", "sec\"ret\\1",
                        List.of("demo.orders", "demo.users"), "5400-5404", "Asia/Shanghai",
                        java.util.Map.of("allowPublicKeyRetrieval", "true")),
                new DorisSink(List.of("127.0.0.1:8030"), "root", "doris-pwd", "ods", 1, true),
                routes);
    }

    @Test
    @DisplayName("生成的 YAML 可被解析，且包含 Flink CDC 3.x 的 source/sink/pipeline/route 结构")
    void generatesParsablePipeline() throws Exception {
        String yaml = FlinkCdcYamlGenerator.generate(spec(null));
        JsonNode root = YAML.readTree(yaml);

        assertThat(root.path("source").path("type").asText()).isEqualTo("mysql");
        assertThat(root.path("source").path("port").asInt()).isEqualTo(3306);
        assertThat(root.path("source").path("tables").asText()).isEqualTo("demo.orders,demo.users");
        assertThat(root.path("source").path("server-id").asText()).isEqualTo("5400-5404");

        assertThat(root.path("sink").path("type").asText()).isEqualTo("doris");
        assertThat(root.path("sink").path("fenodes").asText()).isEqualTo("127.0.0.1:8030");
        assertThat(root.path("sink").path("table.create.properties.replication_num").asInt()).isEqualTo(1);

        assertThat(root.path("pipeline").path("name").asText()).isEqualTo("demo-sync");
        assertThat(root.path("pipeline").path("parallelism").asInt()).isEqualTo(2);
        assertThat(root.path("pipeline").path("schema.change.behavior").asText()).isEqualTo("evolve");
    }

    @Test
    @DisplayName("未显式给出 route 时按目标库推导 db.table → ods.table")
    void derivesRoutesFromSinkDatabase() throws Exception {
        JsonNode route = YAML.readTree(FlinkCdcYamlGenerator.generate(spec(null))).path("route");

        assertThat(route.isArray()).isTrue();
        assertThat(route).hasSize(2);
        assertThat(route.get(0).path("source-table").asText()).isEqualTo("demo.orders");
        assertThat(route.get(0).path("sink-table").asText()).isEqualTo("ods.orders");
        assertThat(route.get(1).path("sink-table").asText()).isEqualTo("ods.users");
    }

    @Test
    @DisplayName("显式 route 生效，可改写目标表名")
    void usesExplicitRoutes() throws Exception {
        TaskSpec withRoutes = spec(List.of(
                new TableRoute("demo.orders", "ods.dwd_orders"),
                new TableRoute("demo.users", "ods.dwd_users")));

        JsonNode route = YAML.readTree(FlinkCdcYamlGenerator.generate(withRoutes)).path("route");

        assertThat(route.get(0).path("sink-table").asText()).isEqualTo("ods.dwd_orders");
    }

    @Test
    @DisplayName("密码中的引号与反斜杠被正确转义，解析后与原值一致")
    void escapesSpecialCharacters() throws Exception {
        JsonNode source = YAML.readTree(FlinkCdcYamlGenerator.generate(spec(null))).path("source");

        assertThat(source.path("password").asText()).isEqualTo("sec\"ret\\1");
    }

    @Test
    @DisplayName("脱敏版本保留结构但替换全部密码")
    void redactsPasswords() throws Exception {
        String redacted = FlinkCdcYamlGenerator.generateRedacted(spec(null));
        JsonNode root = YAML.readTree(redacted);

        assertThat(root.path("source").path("password").asText()).isEqualTo(FlinkCdcYamlGenerator.REDACTED);
        assertThat(root.path("sink").path("password").asText()).isEqualTo(FlinkCdcYamlGenerator.REDACTED);
        assertThat(redacted).doesNotContain("sec\"ret\\1").doesNotContain("doris-pwd");
        // 非密码字段保持可读，便于排障
        assertThat(root.path("source").path("hostname").asText()).isEqualTo("127.0.0.1");
        assertThat(root.path("route")).hasSize(2);
    }


    @Test
    @DisplayName("JDBC 属性渲染为 jdbc.properties.*（MySQL 8 非 TLS 需要 allowPublicKeyRetrieval）")
    void rendersJdbcProperties() throws Exception {
        JsonNode source = YAML.readTree(FlinkCdcYamlGenerator.generate(spec(null))).path("source");

        assertThat(source.path("jdbc.properties.allowPublicKeyRetrieval").asText()).isEqualTo("true");
    }

    @Test
    @DisplayName("输出确定：同一 TaskSpec 两次生成完全一致（可审计复现）")
    void isDeterministic() {
        assertThat(FlinkCdcYamlGenerator.generate(spec(null)))
                .isEqualTo(FlinkCdcYamlGenerator.generate(spec(null)));
    }

    @Test
    @DisplayName("非法 TaskSpec 在生成前被拦截，不产出半成品 YAML")
    void rejectsInvalidSpec() {
        TaskSpec invalid = new TaskSpec(
                " ",
                0,
                "evolve",
                new MySqlSource("127.0.0.1", 99999, "demo", "reader", null,
                        List.of("orders"), "abc", "UTC", java.util.Map.of()),
                new DorisSink(List.of("127.0.0.1"), "root", null, "ods", 0, true),
                null);

        assertThatThrownBy(() -> FlinkCdcYamlGenerator.generate(invalid))
                .isInstanceOf(TaskSpecException.class)
                .satisfies(error -> assertThat(((TaskSpecException) error).problems()).isNotEmpty());
    }

    @Test
    @DisplayName("重启策略必须来自集群配置，pipeline 里不能写（写了也拿不到 attempts）")
    void doesNotEmitRestartStrategyInPipeline() {
        String yaml = FlinkCdcYamlGenerator.generate(spec(null));

        // 2026-12-11 真机：在 pipeline 下写 restart-strategy 只映射出类型，
        // attempts/delay 变成未知键 → 作业仍以 NoRestartBackoffTimeStrategy 直接 FAILED。
        // 所以生成器**故意不写**，由集群配置（restart-strategy.*）承担；这条断言防止有人又加回去。
        assertThat(yaml).doesNotContain("restart-strategy");
    }
}
