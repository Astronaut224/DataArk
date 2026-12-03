package com.dataark.server.reconcile;

import com.dataark.server.testsupport.TestServerIds;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.dataark.server.datasource.DataSourceType;
import com.dataark.server.datasource.probe.ConnectionTarget;
import com.dataark.server.metadata.ColumnInfo;
import com.dataark.server.metadata.MetadataReader;
import com.dataark.server.metadata.TableSchema;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * 核对前置 schema 对比的接口验收（B22）。
 *
 * <p>要证明的核心不是「能报差异」，而是三条容易做错的判断：
 * <ol>
 *   <li><b>结构性不兼容必须让结论变成"发现差异"</b>——数据再一致也不能说 SUCCEEDED，
 *       因为类型不同时"一致"没有意义；</li>
 *   <li><b>容量收窄只是提示</b>——源 {@code varchar(255)} 目标 {@code varchar(64)} 在真实项目里
 *       极常见，一律判失败会让这个功能被关掉；</li>
 *   <li><b>读不到表结构不等于结构一致</b>——必须明确标注"未做表结构检查"，
 *       不能让用户以为类型也验证过了。</li>
 * </ol>
 */
@SpringBootTest(properties = "spring.main.allow-bean-definition-overriding=true")
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ReconcileSchemaApiTest {

    @TestConfiguration
    static class SyncExecutorConfig {
        @Bean(name = "reconcileExecutor")
        Executor syncReconcileExecutor() {
            return Runnable::run;
        }
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @MockitoBean(name = "reconcileSourceReader")
    private ReconcileRowSource sourceReader;

    @MockitoBean(name = "reconcileSinkReader")
    private ReconcileRowSource sinkReader;

    @MockitoBean
    private MetadataReader metadataReader;

    @BeforeEach
    void stubData() {
        // 数据两侧完全一致：让"状态变化"只可能来自 schema 判断，避免互相干扰
        when(sourceReader.scan(any())).thenReturn(new ReconcileRowSource.ScanResult(
                List.of(row("1=1", "1", "abc")), false));
        when(sinkReader.scan(any())).thenReturn(new ReconcileRowSource.ScanResult(
                List.of(row("1=1", "1", "abc")), false));
    }

    @Test
    @DisplayName("结构一致：状态 SUCCEEDED，并明确写「表结构检查通过」")
    void compatibleSchemaIsClean() throws Exception {
        stubSchema(schema("orders", column("id", "bigint"), column("order_no", "varchar(64)")),
                schema("orders", column("id", "bigint"), column("name", "varchar(64)")));

        String jobId = createAndStart("orders");

        mockMvc.perform(get("/api/v1/reconciliations/" + jobId))
                .andExpect(jsonPath("$.data.schemaChecked").value(true))
                .andExpect(jsonPath("$.data.schemaErrors").value(0))
                .andExpect(jsonPath("$.data.schemaWarnings").value(0))
                .andExpect(jsonPath("$.data.status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.data.message").value(
                        org.hamcrest.Matchers.containsString("表结构检查通过")));
    }

    /**
     * 目标表缺列：结构性 ERROR 必须让结论离开 SUCCEEDED，且能定位到列。
     *
     * <p>注意这里的数据源是桩，所以扫描"成功"了，结论落在 DIFF_FOUND。
     * 真实环境（见 E2E）目标表缺列时扫描本身就会失败，结论是 FAILED ——
     * 两者都必须**不是 SUCCEEDED**，这才是本用例要守住的底线。
     */
    @Test
    @DisplayName("目标表缺列：结论离开 SUCCEEDED，错误可定位到列")
    void missingSinkColumnFails() throws Exception {
        stubSchema(schema("orders", column("id", "bigint"), column("order_no", "varchar(64)")),
                schema("orders", column("id", "bigint")));

        String jobId = createAndStart("orders");

        mockMvc.perform(get("/api/v1/reconciliations/" + jobId))
                .andExpect(jsonPath("$.data.schemaChecked").value(true))
                .andExpect(jsonPath("$.data.schemaErrors").value(1))
                // 数据本身一致，但结构不兼容 ⇒ 不能判 SUCCEEDED
                .andExpect(jsonPath("$.data.status").value("DIFF_FOUND"))
                .andExpect(jsonPath("$.data.message").value(
                        org.hamcrest.Matchers.containsString("表结构存在差异")));

        mockMvc.perform(get("/api/v1/reconciliations/" + jobId + "/schema-diffs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].severity").value("ERROR"))
                .andExpect(jsonPath("$.data[0].reason").value("MISSING_IN_SINK"))
                .andExpect(jsonPath("$.data[0].columnName").value("name"))
                .andExpect(jsonPath("$.data[0].message").value(
                        org.hamcrest.Matchers.containsString("目标表缺少列")));
    }

    @Test
    @DisplayName("类型族不兼容：判 DIFF_FOUND 并给出两侧类型原文")
    void typeMismatchFails() throws Exception {
        stubSchema(schema("orders", column("id", "bigint"), column("order_no", "varchar(64)")),
                schema("orders", column("id", "varchar(20)"), column("name", "varchar(64)")));

        String jobId = createAndStart("orders");

        mockMvc.perform(get("/api/v1/reconciliations/" + jobId + "/schema-diffs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].reason").value("TYPE_MISMATCH"))
                .andExpect(jsonPath("$.data[0].sourceType").value("bigint"))
                .andExpect(jsonPath("$.data[0].sinkType").value("varchar(20)"));

        mockMvc.perform(get("/api/v1/reconciliations/" + jobId))
                .andExpect(jsonPath("$.data.status").value("DIFF_FOUND"))
                .andExpect(jsonPath("$.data.schemaErrors").value(1));
    }

    @Test
    @DisplayName("容量收窄只是 WARNING：数据一致时仍判 SUCCEEDED，但消息里要说")
    void narrowingIsWarningOnly() throws Exception {
        stubSchema(schema("orders", column("id", "bigint"), column("order_no", "varchar(255)")),
                schema("orders", column("id", "bigint"), column("name", "varchar(64)")));

        String jobId = createAndStart("orders");

        mockMvc.perform(get("/api/v1/reconciliations/" + jobId))
                .andExpect(jsonPath("$.data.schemaChecked").value(true))
                .andExpect(jsonPath("$.data.schemaErrors").value(0))
                .andExpect(jsonPath("$.data.schemaWarnings").value(1))
                // 收窄不阻断：源 varchar(255) 目标 varchar(64) 太常见，判失败等于逼用户关掉功能
                .andExpect(jsonPath("$.data.status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.data.message").value(
                        org.hamcrest.Matchers.containsString("容量收窄")));

        mockMvc.perform(get("/api/v1/reconciliations/" + jobId + "/schema-diffs"))
                .andExpect(jsonPath("$.data[0].severity").value("WARNING"))
                .andExpect(jsonPath("$.data[0].reason").value("PRECISION_LOSS"))
                .andExpect(jsonPath("$.data[0].message").value(
                        org.hamcrest.Matchers.containsString("长度 255 → 64")));
    }

    @Test
    @DisplayName("读不到表结构：不阻断核对，但必须标注「未做表结构检查」")
    void unreadableSchemaIsNotClaimedAsClean() throws Exception {
        when(metadataReader.readTable(any(), eq("orders")))
                .thenThrow(new IllegalStateException("元数据权限不足"));

        String jobId = createAndStart("orders");

        mockMvc.perform(get("/api/v1/reconciliations/" + jobId))
                .andExpect(jsonPath("$.data.schemaChecked").value(false))
                .andExpect(jsonPath("$.data.schemaErrors").value(0))
                // 数据比对仍然完成
                .andExpect(jsonPath("$.data.status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.data.message").value(
                        org.hamcrest.Matchers.containsString("未做表结构检查")))
                // 绝不能出现"检查通过"字样（那是谎报）
                .andExpect(jsonPath("$.data.message").value(
                        org.hamcrest.Matchers.not(
                                org.hamcrest.Matchers.containsString("表结构检查通过"))));
    }

    @Test
    @DisplayName("重跑核对（start）会清掉上一次的 schema 差异")
    void restartClearsSchemaDiffs() throws Exception {
        stubSchema(schema("orders", column("id", "bigint"), column("order_no", "varchar(64)")),
                schema("orders", column("id", "bigint")));
        String jobId = createAndStart("orders");
        mockMvc.perform(get("/api/v1/reconciliations/" + jobId + "/schema-diffs"))
                .andExpect(jsonPath("$.data.length()").value(1));

        // 改回兼容结构后重跑：旧差异必须被清掉，不能残留成"历史结论"
        stubSchema(schema("orders", column("id", "bigint"), column("order_no", "varchar(64)")),
                schema("orders", column("id", "bigint"), column("name", "varchar(64)")));
        mockMvc.perform(post("/api/v1/reconciliations/" + jobId + "/start"))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/v1/reconciliations/" + jobId + "/schema-diffs"))
                .andExpect(jsonPath("$.data.length()").value(0));
        mockMvc.perform(get("/api/v1/reconciliations/" + jobId))
                .andExpect(jsonPath("$.data.schemaErrors").value(0))
                .andExpect(jsonPath("$.data.status").value("SUCCEEDED"));
    }

    @Test
    @DisplayName("未知作业查 schema 差异返回 404")
    void unknownJob() throws Exception {
        mockMvc.perform(get("/api/v1/reconciliations/rec_missing/schema-diffs"))
                .andExpect(status().isNotFound());
    }

    // ------------------------------------------------------------------ 工具

    /** 按数据源类型分别返回源/目标结构（两者表名都叫 orders）。 */
    private void stubSchema(TableSchema sourceSchema, TableSchema sinkSchema) {
        when(metadataReader.readTable(any(), eq("orders"))).thenAnswer(invocation -> {
            ConnectionTarget target = invocation.getArgument(0);
            return target.type() == DataSourceType.DORIS ? sinkSchema : sourceSchema;
        });
    }

    private ReconcileRowSource.ScannedRow row(String keyText, String id, String name) {
        return new ReconcileRowSource.ScannedRow(keyText, "hash-" + id + name, List.of(id, name));
    }

    private static ColumnInfo column(String name, String dataType) {
        return new ColumnInfo(name, dataType, true, null, null, null, 1);
    }

    private static TableSchema schema(String table, ColumnInfo... columns) {
        return new TableSchema("demo", table, "BASE TABLE", null, "OLAP",
                List.of(columns), List.of(), null, "", false);
    }

    private String createAndStart(String table) throws Exception {
        String taskId = createTask();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("tableName", table);
        payload.put("keyColumns", List.of("id"));
        payload.put("comparedColumns", List.of("id", "name"));
        payload.put("maxKeys", 1000);
        payload.put("sampleLimit", 50);
        MvcResult created = mockMvc.perform(post("/api/v1/tasks/" + taskId + "/reconciliations")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload)))
                .andExpect(status().isCreated())
                .andReturn();
        String jobId = objectMapper.readTree(created.getResponse().getContentAsString())
                .path("data").path("id").asText();
        mockMvc.perform(post("/api/v1/reconciliations/" + jobId + "/start"))
                .andExpect(status().isOk());
        return jobId;
    }

    private String createTask() throws Exception {
        String sourceId = createDatasource("mysql", "MYSQL", "demo");
        String sinkId = createDatasource("doris", "DORIS", "ods");

        Map<String, Object> tableSpec = new LinkedHashMap<>();
        tableSpec.put("sourceTable", "demo.orders");
        tableSpec.put("sinkTable", "ods.orders");
        tableSpec.put("columns", List.of(
                Map.of("sourceColumn", "id", "sinkColumn", "id"),
                Map.of("sourceColumn", "order_no", "sinkColumn", "name")));

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", "schema核对-" + UUID.randomUUID());
        payload.put("sourceDatasourceId", sourceId);
        payload.put("sinkDatasourceId", sinkId);
        payload.put("parallelism", 1);
        payload.put("serverId", TestServerIds.next());
        payload.put("sharedTableWriteAcknowledged", true);
        payload.put("tables", List.of(tableSpec));

        MvcResult result = mockMvc.perform(post("/api/v1/tasks")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload)))
                .andReturn();
        String response = result.getResponse().getContentAsString();
        assertThat(result.getResponse().getStatus()).as("创建任务失败: %s", response).isEqualTo(201);
        return objectMapper.readTree(response).path("data").path("id").asText();
    }

    private String createDatasource(String name, String type, String database) throws Exception {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", name + "-" + UUID.randomUUID());
        payload.put("type", type);
        payload.put("host", "127.0.0.1");
        payload.put("port", type.equals("DORIS") ? 9030 : 3306);
        if (type.equals("DORIS")) {
            payload.put("httpPort", 8030);
        }
        payload.put("database", database);
        payload.put("username", "reader");
        payload.put("password", "Q#Mysql-1");
        MvcResult result = mockMvc.perform(post("/api/v1/datasources")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload)))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString())
                .path("data").path("id").asText();
    }
}
