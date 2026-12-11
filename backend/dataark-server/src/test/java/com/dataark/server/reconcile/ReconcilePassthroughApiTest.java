package com.dataark.server.reconcile;

import com.dataark.server.testsupport.TestServerIds;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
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
 * 「全列直通」任务的核对接口验收。
 *
 * <p>任务没配字段映射（{@code columns} 为空）时，平台按**目标表全部列**展开成同名映射。
 * 这里守住四条容易做错的地方：
 * <ol>
 *   <li>键列只要在目标表里就应被接受——以前空映射会让键列一律报"不在字段映射里"；</li>
 *   <li>键列真的不在目标表里时必须继续拒绝，不能因为"直通"就放过；</li>
 *   <li>目标表结构读不到时必须明确失败——直通没有列清单可退回，猜列名比报错更危险；</li>
 *   <li>结构检查不能因为映射为空就静默"检查通过"，那是虚报。</li>
 * </ol>
 */
@SpringBootTest(properties = "spring.main.allow-bean-definition-overriding=true")
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ReconcilePassthroughApiTest {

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

    @Autowired
    private com.dataark.server.task.run.RunRepository runRepository;

    @MockitoBean(name = "reconcileSourceReader")
    private ReconcileRowSource sourceReader;

    @MockitoBean(name = "reconcileSinkReader")
    private ReconcileRowSource sinkReader;

    @MockitoBean
    private MetadataReader metadataReader;

    @BeforeEach
    void stubData() {
        when(sourceReader.scan(any())).thenReturn(new ReconcileRowSource.ScanResult(
                List.of(new ReconcileRowSource.ScannedRow("1=1", "hash-1", List.of("1", "abc"))), false));
        when(sinkReader.scan(any())).thenReturn(new ReconcileRowSource.ScanResult(
                List.of(new ReconcileRowSource.ScannedRow("1=1", "hash-1", List.of("1", "abc"))), false));
    }

    @Test
    @DisplayName("全列直通：键列取自目标表全部列，任务里的空映射不再挡住核对")
    void passthroughExpandsAllSinkColumns() throws Exception {
        stubSchema(schema("orders", column("id", "bigint"), column("order_no", "varchar(64)")),
                schema("orders", column("id", "bigint"), column("order_no", "varchar(64)")));

        String taskId = createPassthroughTask();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("tableName", "orders");
        payload.put("keyColumns", List.of("id"));

        MvcResult created = mockMvc.perform(post("/api/v1/tasks/" + taskId + "/reconciliations")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.keyColumns[0]").value("id"))
                // 目标列清单被展开落库：报告才能说清「按哪些列比的」
                .andExpect(jsonPath("$.data.comparedColumns.length()").value(2))
                .andExpect(jsonPath("$.data.comparedColumns[0]").value("id"))
                .andExpect(jsonPath("$.data.comparedColumns[1]").value("order_no"))
                .andReturn();

        String jobId = objectMapper.readTree(created.getResponse().getContentAsString())
                .path("data").path("id").asText();
        mockMvc.perform(post("/api/v1/reconciliations/" + jobId + "/start"))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/reconciliations/" + jobId))
                .andExpect(jsonPath("$.data.status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.data.missingKeys").value(0));
    }

    @Test
    @DisplayName("全列直通：键列不在目标表里仍然拒绝（不能因为直通就放过）")
    void passthroughRejectsKeyColumnMissingInSink() throws Exception {
        stubSchema(schema("orders", column("id", "bigint"), column("order_no", "varchar(64)")),
                schema("orders", column("id", "bigint")));

        String taskId = createPassthroughTask();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("tableName", "orders");
        payload.put("keyColumns", List.of("order_no"));

        mockMvc.perform(post("/api/v1/tasks/" + taskId + "/reconciliations")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("不在该表的字段映射里")));
    }

    @Test
    @DisplayName("全列直通：读不到目标表结构就明确失败，不猜列名")
    void passthroughFailsClearlyWhenSchemaUnreadable() throws Exception {
        when(metadataReader.readTable(any(), eq("orders")))
                .thenThrow(new IllegalStateException("Access denied"));

        String taskId = createPassthroughTask();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("tableName", "orders");
        payload.put("keyColumns", List.of("id"));

        mockMvc.perform(post("/api/v1/tasks/" + taskId + "/reconciliations")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("全列直通")))
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("无法确定核对列")));
    }

    @Test
    @DisplayName("全列直通：结构检查真的会执行（不再因为空映射静默通过）")
    void passthroughStillRunsSchemaCheck() throws Exception {
        // 目标表多出一列 extra_col：源表没有 ⇒ 必须报 MISSING_IN_SOURCE，而不是"检查通过"
        stubSchema(schema("orders", column("id", "bigint"), column("order_no", "varchar(64)")),
                schema("orders", column("id", "bigint"), column("order_no", "varchar(64)"),
                        column("extra_col", "varchar(64)")));

        String taskId = createPassthroughTask();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("tableName", "orders");
        payload.put("keyColumns", List.of("id"));

        MvcResult created = mockMvc.perform(post("/api/v1/tasks/" + taskId + "/reconciliations")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload)))
                .andExpect(status().isCreated())
                .andReturn();
        String jobId = objectMapper.readTree(created.getResponse().getContentAsString())
                .path("data").path("id").asText();
        mockMvc.perform(post("/api/v1/reconciliations/" + jobId + "/start"))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/v1/reconciliations/" + jobId))
                .andExpect(jsonPath("$.data.schemaChecked").value(true))
                .andExpect(jsonPath("$.data.schemaErrors").value(1))
                .andExpect(jsonPath("$.data.status").value("DIFF_FOUND"));

        mockMvc.perform(get("/api/v1/reconciliations/" + jobId + "/schema-diffs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].reason").value("MISSING_IN_SOURCE"))
                .andExpect(jsonPath("$.data[0].columnName").value("extra_col"))
                .andExpect(jsonPath("$.data[0].message").value(
                        org.hamcrest.Matchers.containsString("源表缺少列")));
    }

    private void stubSchema(TableSchema sourceSchema, TableSchema sinkSchema) {
        when(metadataReader.readTable(any(), eq("orders"))).thenAnswer(invocation -> {
            ConnectionTarget target = invocation.getArgument(0);
            return target.type() == DataSourceType.DORIS ? sinkSchema : sourceSchema;
        });
    }

    /** 最近一次 createPassthroughTask 用到的数据源（"改配置后口径变更"用例要复用）。 */
    private String lastSourceId;
    private String lastSinkId;

    private static ColumnInfo column(String name, String dataType) {
        return new ColumnInfo(name, dataType, true, null, null, null, 1);
    }

    private static TableSchema schema(String table, ColumnInfo... columns) {
        return new TableSchema("demo", table, "BASE TABLE", null, "OLAP",
                List.of(columns), List.of(), null, "", false);
    }

    /** 关键差异：这张表**不给 columns**，走全列直通。 */
    private String createPassthroughTask() throws Exception {
        String sourceId = createDatasource("mysql", "MYSQL", "demo");
        String sinkId = createDatasource("doris", "DORIS", "ods");
        this.lastSourceId = sourceId;
        this.lastSinkId = sinkId;

        Map<String, Object> tableSpec = new LinkedHashMap<>();
        tableSpec.put("sourceTable", "demo.orders");
        tableSpec.put("sinkTable", "ods.orders");

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", "直通核对-" + UUID.randomUUID());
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
        String body = result.getResponse().getContentAsString();
        assertThat(result.getResponse().getStatus()).as("创建任务失败: %s", body).isEqualTo(201);
        return objectMapper.readTree(body).path("data").path("id").asText();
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

    @Test
    @DisplayName("报告必须写明口径出处：规则版本 + 快照 checksum（P4 §2.4）")
    void reportExposesProvenance() throws Exception {
        stubSchema(schema("orders", column("id", "bigint"), column("order_no", "varchar(64)")),
                schema("orders", column("id", "bigint"), column("order_no", "varchar(64)")));
        String taskId = createPassthroughTask();

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("tableName", "orders");
        payload.put("keyColumns", List.of("id"));
        String jobId = objectMapper.readTree(mockMvc.perform(
                        post("/api/v1/tasks/" + taskId + "/reconciliations")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(objectMapper.writeValueAsString(payload)))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString()).path("data").path("id").asText();

        mockMvc.perform(get("/api/v1/reconciliations/" + jobId))
                .andExpect(status().isOk())
                // 非 ETL 任务：不 pretend 有规则版本
                .andExpect(jsonPath("$.data.etlEnabled").value(false))
                .andExpect(jsonPath("$.data.etlRulesVersion").value(0))
                // checksum 必须有值：这是"结论依据哪一版快照"的唯一凭据
                .andExpect(jsonPath("$.data.specChecksum").isNotEmpty())
                .andExpect(jsonPath("$.data.rulesChanged").value(false));
    }

    @Test
    @DisplayName("任务改过之后，旧核对报告必须标注「口径已变更」（不能当成现在也一致）")
    void reportFlagsRulesChangedAfterTaskEdit() throws Exception {
        stubSchema(schema("orders", column("id", "bigint"), column("order_no", "varchar(64)")),
                schema("orders", column("id", "bigint"), column("order_no", "varchar(64)")));
        String taskId = createPassthroughTask();

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("tableName", "orders");
        payload.put("keyColumns", List.of("id"));
        String jobId = objectMapper.readTree(mockMvc.perform(
                        post("/api/v1/tasks/" + taskId + "/reconciliations")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(objectMapper.writeValueAsString(payload)))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString()).path("data").path("id").asText();

        // 改并行度 → 产生新版本（spec_json 变化 → checksum 变化）
        Map<String, Object> tableSpec = new LinkedHashMap<>();
        tableSpec.put("sourceTable", "demo.orders");
        tableSpec.put("sinkTable", "ods.orders");
        Map<String, Object> update = new LinkedHashMap<>();
        update.put("name", "直通核对-" + UUID.randomUUID());
        update.put("sourceDatasourceId", lastSourceId);
        update.put("sinkDatasourceId", lastSinkId);
        update.put("parallelism", 2);
        update.put("serverId", TestServerIds.next());
        update.put("sharedTableWriteAcknowledged", true);
        update.put("tables", List.of(tableSpec));
        mockMvc.perform(put("/api/v1/tasks/" + taskId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(update)))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/v1/reconciliations/" + jobId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.rulesChanged").value(true));
    }

    @Test
    @DisplayName("R-6：实时正在写入时默认拒绝核对（否则会把延迟判成差异），显式确认后放行并留痕")
    void settleGuardBlocksReconcileWhileWriting() throws Exception {
        stubSchema(schema("orders", column("id", "bigint"), column("order_no", "varchar(64)")),
                schema("orders", column("id", "bigint"), column("order_no", "varchar(64)")));
        String taskId = createPassthroughTask();

        // 造一条"正在运行"的记录：这正是 R-6 的危险窗口
        java.time.Instant now = java.time.Instant.now();
        runRepository.insert(new com.dataark.server.task.run.RunRecord(
                "run_settle_1", taskId, 1, "job_settle_1",
                com.dataark.server.task.run.RunStatus.RUNNING, "SUBMIT", 1, null, null, null,
                "测试：模拟实时同步运行中", now, now, null, now, null));

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("tableName", "orders");
        payload.put("keyColumns", List.of("id"));

        mockMvc.perform(post("/api/v1/tasks/" + taskId + "/reconciliations")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("正在写入")))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("allowWhileWriting")));

        // 显式确认后允许，但结论必须留痕
        payload.put("allowWhileWriting", true);
        mockMvc.perform(post("/api/v1/tasks/" + taskId + "/reconciliations")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.message")
                        .value(org.hamcrest.Matchers.containsString("存在写入活动")));
    }
}
