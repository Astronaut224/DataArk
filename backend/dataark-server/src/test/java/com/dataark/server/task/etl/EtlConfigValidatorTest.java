package com.dataark.server.task.etl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.dataark.engine.etl.L4Result;
import com.dataark.engine.etl.L4Validator;
import com.dataark.server.metadata.ColumnInfo;
import com.dataark.server.metadata.DorisKeyModel;
import com.dataark.server.metadata.MetadataService;
import com.dataark.server.metadata.TableSchema;
import com.dataark.server.task.spec.ComputedColumnSpec;
import com.dataark.server.task.spec.EtlTableConfig;
import com.dataark.server.task.spec.FilterSpec;
import com.dataark.server.task.spec.TableRouteSpec;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * ETL 配置校验：所有"不该放行"的配置必须在这里被拦住。
 *
 * <p>重点覆盖三类真实风险：
 * <ol>
 *   <li>过滤条件引用计算列——**产品边界**，必须给专门文案（不是"未知列"）；</li>
 *   <li>目标列不存在/类型放不下——不自动建列改列（ADR-0061 决策 7）；</li>
 *   <li>可空列运算——**不允许靠"用户确认"绕过**（你的要求）。</li>
 * </ol>
 */
class EtlConfigValidatorTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final L4Validator L4_OK = (projection, columns) -> L4Result.passed();

    private MetadataService metadataService;
    private EtlConfigValidator validator;

    @BeforeEach
    void setUp() {
        metadataService = mock(MetadataService.class);
        validator = new EtlConfigValidator(metadataService, L4_OK);
    }

    private static TableSchema schema(String table, List<ColumnInfo> columns, DorisKeyModel keyModel) {
        return new TableSchema("db", table, "BASE TABLE", null, "OLAP", columns, List.of(), keyModel, null, false);
    }

    private void sourceTable() {
        when(metadataService.readTable("src", "orders")).thenReturn(schema("orders", List.of(
                new ColumnInfo("id", "bigint", false, null, "PRI", null, 1),
                new ColumnInfo("amount", "decimal(12,4)", false, null, null, null, 2),
                new ColumnInfo("rate", "decimal(12,4)", false, null, null, null, 3),
                new ColumnInfo("s1", "varchar(16)", false, null, null, null, 4),
                new ColumnInfo("nullable_qty", "int", true, null, null, null, 5),
                new ColumnInfo("blob_col", "text", true, null, null, null, 6)), null));
    }

    private void targetTable(List<ColumnInfo> columns, DorisKeyModel keyModel) {
        when(metadataService.readTable("sink", "orders_ods"))
                .thenReturn(schema("orders_ods", columns, keyModel));
    }

    private static List<ColumnInfo> targetColumns() {
        List<ColumnInfo> columns = new ArrayList<>();
        columns.add(new ColumnInfo("id", "bigint", false, null, null, null, 1));
        columns.add(new ColumnInfo("amount_yuan", "decimal(20,6)", true, null, null, null, 2));
        columns.add(new ColumnInfo("grp", "varchar(16)", true, null, null, null, 3));
        return columns;
    }

    private static ObjectNode roundDiv() {
        // ROUND(amount / 2, 2)：字面量除法，P1 已验证组合
        ObjectNode call = MAPPER.createObjectNode().put("type", "call").put("function", "ROUND");
        com.fasterxml.jackson.databind.node.ArrayNode args = call.putArray("arguments");
        ObjectNode div = args.addObject().put("type", "binary").put("operator", "DIVIDE");
        div.set("left", MAPPER.createObjectNode().put("type", "column").put("name", "amount"));
        div.set("right", MAPPER.createObjectNode().put("type", "literal").put("kind", "number").put("value", "2"));
        args.addObject().put("type", "literal").put("kind", "number").put("value", "2");
        return call;
    }

    private static ObjectNode columnNode(String name) {
        return MAPPER.createObjectNode().put("type", "column").put("name", name);
    }

    private static ObjectNode comparison(String column, String operator, String value) {
        ObjectNode node = MAPPER.createObjectNode().put("type", "binary").put("operator", operator);
        node.set("left", columnNode(column));
        node.set("right", MAPPER.createObjectNode().put("type", "literal").put("kind", "number").put("value", value));
        return node;
    }

    @Test
    @DisplayName("正常配置：渲染出 CDC 与 MySQL 两份文本，并带推断类型")
    void happyPath() {
        sourceTable();
        targetTable(targetColumns(), null);
        TableRouteSpec route = new TableRouteSpec("db.orders", "db.orders_ods", List.of(),
                new EtlTableConfig(List.of(new ComputedColumnSpec("amount_yuan", roundDiv())), null));

        List<String> problems = new ArrayList<>();
        EtlConfigValidator.RenderedRoute rendered = validator.validateRoute("src", "sink", route, problems);

        assertThat(problems).isEmpty();
        assertThat(rendered.columns()).hasSize(1);
        assertThat(rendered.columns().get(0).cdcText()).isEqualTo("ROUND((amount / CAST(2 AS DECIMAL(12,4))), 2)");
        assertThat(rendered.columns().get(0).mysqlText()).contains("ROUND((`amount` / CAST(2 AS DECIMAL(12,4))), 2)");
    }

    @Test
    @DisplayName("过滤条件引用计算列：给专门文案，说明是产品边界而不是引擎限制")
    void filterReferencingComputedColumnIsRejectedWithProductWording() {
        sourceTable();
        targetTable(targetColumns(), null);
        // 计算列叫 grp，过滤条件引用 grp
        ObjectNode caseNode = MAPPER.createObjectNode().put("type", "case");
        ObjectNode branch = caseNode.putArray("branches").addObject();
        branch.set("when", comparison("id", "GT", "0"));
        branch.set("then", MAPPER.createObjectNode().put("type", "literal").put("kind", "text").put("value", "pos"));
        caseNode.set("otherwise", MAPPER.createObjectNode().put("type", "literal").put("kind", "text").put("value", "neg"));

        TableRouteSpec route = new TableRouteSpec("db.orders", "db.orders_ods", List.of(),
                new EtlTableConfig(List.of(new ComputedColumnSpec("grp", caseNode)),
                        new FilterSpec(comparison("grp", "GT", "0"))));

        List<String> problems = new ArrayList<>();
        validator.validateRoute("src", "sink", route, problems);

        assertThat(problems).isNotEmpty();
        String message = String.join("\n", problems);
        assertThat(message).contains("仅支持引用源表字段", "不是 Flink CDC 引擎限制");
    }

    @Test
    @DisplayName("目标列不存在：拒绝，且说明平台不会自动建列")
    void missingTargetColumn() {
        sourceTable();
        targetTable(List.of(new ColumnInfo("id", "bigint", false, null, null, null, 1)), null);
        TableRouteSpec route = new TableRouteSpec("db.orders", "db.orders_ods", List.of(),
                new EtlTableConfig(List.of(new ComputedColumnSpec("amount_yuan", roundDiv())), null));

        List<String> problems = new ArrayList<>();
        validator.validateRoute("src", "sink", route, problems);

        assertThat(String.join("\n", problems)).contains("不存在", "不会自动建列");
    }

    @Test
    @DisplayName("目标列类型放不下：拒绝并给出两侧类型")
    void targetTypeTooNarrow() {
        sourceTable();
        targetTable(List.of(
                new ColumnInfo("id", "bigint", false, null, null, null, 1),
                new ColumnInfo("amount_yuan", "decimal(5,1)", true, null, null, null, 2)), null);
        TableRouteSpec route = new TableRouteSpec("db.orders", "db.orders_ods", List.of(),
                new EtlTableConfig(List.of(new ComputedColumnSpec("amount_yuan", roundDiv())), null));

        List<String> problems = new ArrayList<>();
        validator.validateRoute("src", "sink", route, problems);

        assertThat(String.join("\n", problems)).contains("DECIMAL(12,2)", "DECIMAL(5,1)");
    }

    @Test
    @DisplayName("可空列参与算术：拒绝（不允许靠用户确认绕过）")
    void nullableArithmeticRejected() {
        sourceTable();
        targetTable(targetColumns(), null);
        ObjectNode add = MAPPER.createObjectNode().put("type", "binary").put("operator", "ADD");
        add.set("left", columnNode("nullable_qty"));
        add.set("right", MAPPER.createObjectNode().put("type", "literal").put("kind", "number").put("value", "1"));

        TableRouteSpec route = new TableRouteSpec("db.orders", "db.orders_ods", List.of(),
                new EtlTableConfig(List.of(new ComputedColumnSpec("amount_yuan", add)), null));

        List<String> problems = new ArrayList<>();
        validator.validateRoute("src", "sink", route, problems);

        assertThat(String.join("\n", problems)).contains("E130", "可空列");
    }

    @Test
    @DisplayName("不支持类型的列参与表达式：拒绝且说明原因（不猜类型）")
    void unsupportedColumnType() {
        sourceTable();
        targetTable(targetColumns(), null);
        ObjectNode upper = MAPPER.createObjectNode().put("type", "call").put("function", "UPPER");
        upper.putArray("arguments").addObject().put("type", "column").put("name", "blob_col");

        TableRouteSpec route = new TableRouteSpec("db.orders", "db.orders_ods", List.of(),
                new EtlTableConfig(List.of(new ComputedColumnSpec("grp", upper)), null));

        List<String> problems = new ArrayList<>();
        validator.validateRoute("src", "sink", route, problems);

        assertThat(String.join("\n", problems)).contains("不能参与表达式", "长度不确定");
    }

    @Test
    @DisplayName("AST 结构版本不支持：拒绝，不猜新结构")
    void unsupportedAstVersion() {
        sourceTable();
        TableRouteSpec route = new TableRouteSpec("db.orders", "db.orders_ods", List.of(),
                new EtlTableConfig(List.of(new ComputedColumnSpec("amount_yuan", roundDiv())), null, 99));

        List<String> problems = new ArrayList<>();
        validator.validateRoute("src", "sink", route, problems);

        assertThat(String.join("\n", problems)).contains("99", "不受支持");
    }

    @Test
    @DisplayName("计算列是主键：拒绝（会破坏 upsert 语义）")
    void computedColumnAsKeyRejected() {
        sourceTable();
        targetTable(targetColumns(), new DorisKeyModel("UNIQUE", List.of("id"), List.of("id"), 1, 1, true, false));
        List<String> problems = new ArrayList<>();
        validator.checkNotKeyColumns("sink", "db.orders_ods", List.of("id"), "表 db.orders", problems);

        assertThat(String.join("\n", problems)).contains("主键", "upsert");
    }

    @Test
    @DisplayName("过滤条件必须是布尔")
    void filterMustBeBoolean() {
        sourceTable();
        targetTable(targetColumns(), null);
        TableRouteSpec route = new TableRouteSpec("db.orders", "db.orders_ods", List.of(),
                new EtlTableConfig(List.of(), new FilterSpec(columnNode("amount"))));

        List<String> problems = new ArrayList<>();
        validator.validateRoute("src", "sink", route, problems);

        assertThat(String.join("\n", problems)).contains("布尔");
    }

    @Test
    @DisplayName("未配置 ETL 的表：直接跳过，不读元数据")
    void emptyEtlSkipsMetadata() {
        TableRouteSpec route = new TableRouteSpec("db.orders", "db.orders_ods", List.of());
        List<String> problems = new ArrayList<>();
        assertThat(validator.validateRoute("src", "sink", route, problems)).isNull();
        assertThat(problems).isEmpty();
        org.mockito.Mockito.verifyNoInteractions(metadataService);
    }
}
