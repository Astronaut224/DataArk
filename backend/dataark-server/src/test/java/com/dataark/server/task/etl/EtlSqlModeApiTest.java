package com.dataark.server.task.etl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.dataark.engine.etl.L4Result;
import com.dataark.engine.etl.L4Validator;
import com.dataark.engine.flink.ClusterOverview;
import com.dataark.server.metadata.ColumnInfo;
import com.dataark.server.metadata.MetadataService;
import com.dataark.server.metadata.TableSchema;
import com.dataark.server.task.engine.CdcEngineClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * 批次 S：SQL 模式经任务保存/读取 API 的闭环。
 *
 * <p>保存路径必须重新解析 SQL（忽略客户端派生字段），把列映射与 AST 写入不可变版本；
 * 修改 SQL 生成新版本，旧版本保持不变。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@TestPropertySource(properties = {"dataark.etl.enabled=true", "dataark.etl.l4-mode=required"})
class EtlSqlModeApiTest {

    private static final String ROUND_DIV = """
            {"type":"call","function":"ROUND","arguments":[
              {"type":"binary","operator":"DIVIDE",
               "left":{"type":"column","name":"amount"},
               "right":{"type":"literal","kind":"number","value":"2"}},
              {"type":"literal","kind":"number","value":"2"}]}""";

    private static final String QTY_GT_ZERO = """
            {"type":"binary","operator":"GT",
             "left":{"type":"column","name":"qty"},
             "right":{"type":"literal","kind":"number","value":"0"}}""";

    @Autowired
    private MockMvc mvc;

    @Autowired
    private ObjectMapper objectMapper;

    @MockitoBean
    private MetadataService metadataService;

    @MockitoBean
    private L4Validator l4Validator;

    @MockitoBean
    private CdcEngineClient engineClient;

    private static TableSchema sourceSchema() {
        return new TableSchema("demo", "orders", "BASE TABLE", null, "InnoDB", List.of(
                column("id", "bigint", false, "PRI", 1),
                column("qty", "int", false, null, 2),
                column("amount", "decimal(12,4)", false, null, 3),
                column("name", "varchar(16)", false, null, 4)), List.of(),
                null, null, false);
    }

    private static TableSchema targetSchema() {
        return new TableSchema("ods", "orders", "BASE TABLE", null, "OLAP", List.of(
                column("id", "bigint", false, null, 1),
                column("qty", "int", false, null, 2),
                column("c_out", "decimal(20,6)", true, null, 3)), List.of(),
                null, null, false);
    }

    private static ColumnInfo column(String name, String type, boolean nullable, String key, int position) {
        return new ColumnInfo(name, type, nullable, null, key, null, position);
    }

    @BeforeEach
    void setUp() {
        when(l4Validator.validateProjection(any(), any())).thenReturn(L4Result.passed());
    }

    private String createDatasource(String prefix, String type, String database, Integer httpPort) throws Exception {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", prefix + "-" + UUID.randomUUID());
        payload.put("type", type);
        payload.put("host", "127.0.0.1");
        payload.put("port", type.equals("DORIS") ? 9030 : 3306);
        if (httpPort != null) {
            payload.put("httpPort", httpPort);
        }
        payload.put("database", database);
        payload.put("username", "reader");
        payload.put("password", "Test#Password-2026");
        MvcResult result = mvc.perform(post("/api/v1/datasources")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload)))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString())
                .path("data").path("id").asText();
    }

    private Map<String, Object> payload(String name, String sourceId, String sinkId,
                                        String sinkDatabase, String sql) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", name);
        payload.put("sourceDatasourceId", sourceId);
        payload.put("sinkDatasourceId", sinkId);
        payload.put("parallelism", 1);
        payload.put("schemaChangeBehavior", "lenient");
        payload.put("etlEnabled", true);
        payload.put("sharedTableWriteAcknowledged", true);

        Map<String, Object> etl = new LinkedHashMap<>();
        etl.put("inputMode", "SQL");
        etl.put("sqlText", sql);
        // 故意塞入与 SQL 不一致的派生字段：服务端必须忽略并由 SQL 重新派生
        etl.put("computedColumns", List.of(Map.of(
                "sinkColumn", "c_out",
                "expression", Map.of("type", "column", "name", "amount"))));

        Map<String, Object> table = new LinkedHashMap<>();
        table.put("sourceTable", "demo.orders");
        table.put("sinkTable", sinkDatabase + ".orders");
        table.put("columns", List.of(Map.of("sourceColumn", "amount", "sinkColumn", "bogus")));
        table.put("etl", etl);
        payload.put("tables", List.of(table));
        return payload;
    }

    private String convertPayload(String sourceId, String sinkId, String sinkDatabase,
                                  String targetMode, String columnsJson, String etlJson) {
        return """
                {"sourceDatasourceId":"%s","sinkDatasourceId":"%s",
                 "sourceTable":"demo.orders","sinkTable":"%s.orders",
                 "targetMode":"%s","columns":%s,"etl":%s}
                """.formatted(sourceId, sinkId, sinkDatabase, targetMode, columnsJson, etlJson);
    }

    @Test
    @DisplayName("SQL 模式保存：服务端重新派生、写入版本、重开原样回显与 YAML 三路同源")
    void createsSqlModeTaskAndRoundTripsDerivedFields() throws Exception {
        String sourceId = createDatasource("mysql", "MYSQL", "demo", null);
        String sinkDatabase = "ods_" + UUID.randomUUID().toString().substring(0, 8);
        String sinkId = createDatasource("doris", "DORIS", sinkDatabase, 8030);
        when(metadataService.readTable(eq(sourceId), eq("orders"))).thenReturn(sourceSchema());
        when(metadataService.readTable(eq(sinkId), eq("orders"))).thenReturn(targetSchema());
        String sql = """
                SELECT id, qty, ROUND(amount / 2, 2) AS c_out
                FROM demo.orders
                WHERE qty > 0
                """;
        String name = "SQL模式-" + UUID.randomUUID();

        MvcResult created = mvc.perform(post("/api/v1/tasks")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload(name, sourceId, sinkId, sinkDatabase, sql))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.currentVersion").value(1))
                .andExpect(jsonPath("$.data.tables[0].columns.length()").value(2))
                .andExpect(jsonPath("$.data.tables[0].columns[0].sourceColumn").value("id"))
                .andExpect(jsonPath("$.data.tables[0].etl.inputMode").value("SQL"))
                .andExpect(jsonPath("$.data.tables[0].etl.sqlText").value(sql))
                .andExpect(jsonPath("$.data.tables[0].etl.computedColumns[0].sinkColumn").value("c_out"))
                .andExpect(jsonPath("$.data.tables[0].etl.computedColumns[0].expression.type").value("call"))
                .andExpect(jsonPath("$.data.tables[0].etl.computedColumns[0].expression.function").value("ROUND"))
                .andExpect(jsonPath("$.data.tables[0].etl.filter.expression").exists())
                .andReturn();
        String id = objectMapper.readTree(created.getResponse().getContentAsString())
                .path("data").path("id").asText();

        MvcResult version = mvc.perform(get("/api/v1/tasks/" + id + "/versions/1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.tables[0].etl.inputMode").value("SQL"))
                .andExpect(jsonPath("$.data.tables[0].etl.sqlText").value(sql))
                .andExpect(jsonPath("$.data.tables[0].columns.length()").value(2))
                .andReturn();
        JsonNode data = objectMapper.readTree(version.getResponse().getContentAsString()).path("data");
        String yaml = data.path("yamlPreview").asText();
        assertThat(yaml).contains("projection:").contains("c_out")
                .contains("ROUND(").contains("filter:");
    }

    @Test
    @DisplayName("修改 SQL 生成新版本：v1 保持不可变，重开各自回显原 SQL")
    void updateSqlCreatesNewImmutableVersion() throws Exception {
        String sourceId = createDatasource("mysql", "MYSQL", "demo", null);
        String sinkDatabase = "ods_" + UUID.randomUUID().toString().substring(0, 8);
        String sinkId = createDatasource("doris", "DORIS", sinkDatabase, 8030);
        when(metadataService.readTable(eq(sourceId), eq("orders"))).thenReturn(sourceSchema());
        when(metadataService.readTable(eq(sinkId), eq("orders"))).thenReturn(targetSchema());
        String name = "SQL版本-" + UUID.randomUUID();
        String sql1 = "SELECT id, qty, ROUND(amount / 2, 2) AS c_out FROM demo.orders WHERE qty > 0";
        String sql2 = "SELECT id, qty, ROUND(amount / 4, 2) AS c_out FROM demo.orders WHERE qty > 0";

        MvcResult created = mvc.perform(post("/api/v1/tasks")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload(name, sourceId, sinkId, sinkDatabase, sql1))))
                .andExpect(status().isCreated())
                .andReturn();
        String id = objectMapper.readTree(created.getResponse().getContentAsString())
                .path("data").path("id").asText();
        String v1Before = mvc.perform(get("/api/v1/tasks/" + id + "/versions/1"))
                .andReturn().getResponse().getContentAsString();

        mvc.perform(put("/api/v1/tasks/" + id)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload(name, sourceId, sinkId, sinkDatabase, sql2))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.currentVersion").value(2))
                .andExpect(jsonPath("$.data.tables[0].etl.sqlText").value(sql2));

        String v1After = mvc.perform(get("/api/v1/tasks/" + id + "/versions/1"))
                .andReturn().getResponse().getContentAsString();
        assertThat(objectMapper.readTree(v1After).path("data").path("checksum").asText())
                .isEqualTo(objectMapper.readTree(v1Before).path("data").path("checksum").asText());
        assertThat(objectMapper.readTree(v1After).path("data")
                .path("tables").get(0).path("etl").path("sqlText").asText()).isEqualTo(sql1);
        mvc.perform(get("/api/v1/tasks/" + id + "/versions/2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.tables[0].etl.sqlText").value(sql2));
    }

    @Test
    @DisplayName("T07 构建器 → SQL：生成规范 SQL，并重新编译为目标列全覆盖的 SQL 路由")
    void convertsBuilderToCanonicalSql() throws Exception {
        String sourceId = createDatasource("mysql", "MYSQL", "demo", null);
        String sinkDatabase = "ods_" + UUID.randomUUID().toString().substring(0, 8);
        String sinkId = createDatasource("doris", "DORIS", sinkDatabase, 8030);
        when(metadataService.readTable(eq(sourceId), eq("orders"))).thenReturn(sourceSchema());
        when(metadataService.readTable(eq(sinkId), eq("orders"))).thenReturn(targetSchema());
        String columns = """
                [{"sourceColumn":"id","sinkColumn":"id"},
                 {"sourceColumn":"qty","sinkColumn":"qty"}]""";
        String etl = """
                {"inputMode":"BUILDER",
                 "computedColumns":[{"sinkColumn":"c_out","expression":%s}],
                 "filter":{"expression":%s}}
                """.formatted(ROUND_DIV, QTY_GT_ZERO);

        MvcResult result = mvc.perform(post("/api/v1/etl/convert")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(convertPayload(sourceId, sinkId, sinkDatabase, "SQL", columns, etl)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.problems.length()").value(0))
                .andExpect(jsonPath("$.data.route.etl.inputMode").value("SQL"))
                .andExpect(jsonPath("$.data.route.columns.length()").value(2))
                .andExpect(jsonPath("$.data.route.etl.computedColumns[0].sinkColumn").value("c_out"))
                .andExpect(jsonPath("$.data.route.etl.filter.expression").exists())
                .andExpect(jsonPath("$.data.normalizedSql").exists())
                .andReturn();
        JsonNode data = objectMapper.readTree(result.getResponse().getContentAsString()).path("data");
        String sqlText = data.path("route").path("etl").path("sqlText").asText();
        assertThat(sqlText).startsWith("SELECT id, qty, ROUND(")
                .contains(" AS c_out FROM demo.orders")
                .contains(" WHERE ");
        assertThat(sqlText).isEqualTo(data.path("normalizedSql").asText());
    }

    @Test
    @DisplayName("T07 SQL → 构建器：复用 SQL 派生结果，清掉 SQL 原文且保留映射/AST/过滤")
    void convertsSqlToBuilder() throws Exception {
        String sourceId = createDatasource("mysql", "MYSQL", "demo", null);
        String sinkDatabase = "ods_" + UUID.randomUUID().toString().substring(0, 8);
        String sinkId = createDatasource("doris", "DORIS", sinkDatabase, 8030);
        when(metadataService.readTable(eq(sourceId), eq("orders"))).thenReturn(sourceSchema());
        when(metadataService.readTable(eq(sinkId), eq("orders"))).thenReturn(targetSchema());
        String sql = "SELECT id, qty, ROUND(amount / 2, 2) AS c_out FROM demo.orders WHERE qty > 0";
        String etl = """
                {"inputMode":"SQL","sqlText":"%s"}""".formatted(sql);

        mvc.perform(post("/api/v1/etl/convert")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(convertPayload(sourceId, sinkId, sinkDatabase, "BUILDER", "[]", etl)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.problems.length()").value(0))
                .andExpect(jsonPath("$.data.route.etl.inputMode").value("BUILDER"))
                .andExpect(jsonPath("$.data.route.etl.sqlText").doesNotExist())
                .andExpect(jsonPath("$.data.route.columns.length()").value(2))
                .andExpect(jsonPath("$.data.route.etl.computedColumns[0].sinkColumn").value("c_out"))
                .andExpect(jsonPath("$.data.route.etl.computedColumns[0].expression.type").value("call"))
                .andExpect(jsonPath("$.data.route.etl.filter.expression.type").value("binary"))
                .andExpect(jsonPath("$.data.normalizedSql").exists());
    }

    @Test
    @DisplayName("T07 不可表达的构建器 → SQL 被阻止：缺目标列时列出问题，不返回可应用的转换结果")
    void blocksBuilderToSqlWhenTargetColumnsMissing() throws Exception {
        String sourceId = createDatasource("mysql", "MYSQL", "demo", null);
        String sinkDatabase = "ods_" + UUID.randomUUID().toString().substring(0, 8);
        String sinkId = createDatasource("doris", "DORIS", sinkDatabase, 8030);
        when(metadataService.readTable(eq(sourceId), eq("orders"))).thenReturn(sourceSchema());
        when(metadataService.readTable(eq(sinkId), eq("orders"))).thenReturn(targetSchema());

        mvc.perform(post("/api/v1/etl/convert")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(convertPayload(sourceId, sinkId, sinkDatabase, "SQL",
                                "[{\"sourceColumn\":\"id\",\"sinkColumn\":\"id\"}]",
                                "{\"inputMode\":\"BUILDER\"}")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.problems[0].code").value("E405"))
                .andExpect(jsonPath("$.data.problems[0].message").value(
                        org.hamcrest.Matchers.containsString("qty")))
                .andExpect(jsonPath("$.data.problems[0].message").value(
                        org.hamcrest.Matchers.containsString("c_out")));
    }

    @Test
    @DisplayName("保存 SQL 模式时 L4 不可用：返回 400 结构化问题，不返回 500")
    void saveRejectsL4UnavailableWithStructuredError() throws Exception {
        String sourceId = createDatasource("mysql", "MYSQL", "demo", null);
        String sinkDatabase = "ods_" + UUID.randomUUID().toString().substring(0, 8);
        String sinkId = createDatasource("doris", "DORIS", sinkDatabase, 8030);
        when(metadataService.readTable(eq(sourceId), eq("orders"))).thenReturn(sourceSchema());
        when(metadataService.readTable(eq(sinkId), eq("orders"))).thenReturn(targetSchema());
        when(l4Validator.validateProjection(any(), any()))
                .thenReturn(L4Result.unavailable("CDC 依赖缺失（测试注入）"));
        String sql = "SELECT id, qty, ROUND(amount / 2, 2) AS c_out FROM demo.orders WHERE qty > 0";
        String name = "SQL-L4不可用-" + UUID.randomUUID();

        mvc.perform(post("/api/v1/tasks")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                payload(name, sourceId, sinkId, sinkDatabase, sql))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("E200")));
    }

    @Test
    @DisplayName("SQL 模式映射列少于源列不算部分列写入：计算列替代源列时提交不被误拦")
    void sqlModeComputedReplacementIsNotTreatedAsPartialColumnWrite() throws Exception {
        String sourceId = createDatasource("mysql", "MYSQL", "demo", null);
        String sinkDatabase = "ods_" + UUID.randomUUID().toString().substring(0, 8);
        String sinkId = createDatasource("doris", "DORIS", sinkDatabase, 8030);
        when(metadataService.readTable(eq(sourceId), eq("orders"))).thenReturn(sourceSchema());
        when(metadataService.readTable(eq(sinkId), eq("orders"))).thenReturn(targetSchema());
        when(metadataService.readTableFor(any(), any(), eq("orders"))).thenReturn(sourceSchema());
        when(engineClient.configured()).thenReturn(true);
        when(engineClient.clusterOverview()).thenReturn(new ClusterOverview(8, 8, 8, 0, "1.20.1"));
        when(engineClient.submit(any(Path.class), isNull())).thenReturn(
                new CdcEngineClient.SubmittedJob("0123456789abcdef0123456789abcdef", "submitted"));
        String sql = "SELECT id, qty, ROUND(amount / 2, 2) AS c_out FROM demo.orders WHERE qty > 0";
        String name = "SQL-计算列替代-" + UUID.randomUUID();

        MvcResult created = mvc.perform(post("/api/v1/tasks")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                payload(name, sourceId, sinkId, sinkDatabase, sql))))
                .andExpect(status().isCreated())
                .andReturn();
        String id = objectMapper.readTree(created.getResponse().getContentAsString())
                .path("data").path("id").asText();

        // 若仍按“源列数 > 映射列数”判断，这里会 409「只同步部分列」。
        mvc.perform(post("/api/v1/tasks/" + id + "/submit"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.status").value("RUNNING"));
    }
}
