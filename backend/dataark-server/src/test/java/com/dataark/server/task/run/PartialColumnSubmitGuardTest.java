package com.dataark.server.task.run;

import com.dataark.server.testsupport.TestServerIds;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.dataark.engine.flink.ClusterOverview;
import com.dataark.server.metadata.ColumnInfo;
import com.dataark.server.metadata.DorisKeyModel;
import com.dataark.server.metadata.MetadataReader;
import com.dataark.server.metadata.TableSchema;
import com.dataark.server.task.engine.CdcEngineClient;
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
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * 部分列写入守卫（ADR-0045）。
 *
 * <p>守的是"不会静默丢数"：只同步部分列却没开 {@code partial_columns} 时，Doris 会把未同步列
 * 写成默认值；开了但目标表不是 UNIQUE KEY 时，Doris 根本不支持。
 * 这两种情况都必须在**提交**这一步拦住，而不是等作业跑起来才发现数据不对。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class PartialColumnSubmitGuardTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @MockitoBean
    private CdcEngineClient engineClient;

    @MockitoBean
    private MetadataReader metadataReader;

    @BeforeEach
    void stubEngine() {
        when(engineClient.configured()).thenReturn(true);
        when(engineClient.clusterOverview()).thenReturn(new ClusterOverview(8, 8, 8, 0, "1.20.1"));
        when(engineClient.submit(any(Path.class), isNull()))
                .thenReturn(new CdcEngineClient.SubmittedJob("0123456789abcdef0123456789abcdef", "submitted"));
    }

    private static ColumnInfo column(String name) {
        return new ColumnInfo(name, "varchar(64)", true, null, null, null, 1);
    }

    /** 源表 3 列；目标表按给定 Key 模型返回。 */
    private void stubSchemas(String sinkModel) {
        TableSchema sourceSchema = new TableSchema("demo", "orders", "BASE TABLE", null, "InnoDB",
                List.of(column("id"), column("user_name"), column("amount")), List.of(), null, "", false);
        TableSchema sinkSchema = new TableSchema("ods", "orders", "BASE TABLE", null, "OLAP",
                List.of(column("id"), column("user_name"), column("amount")), List.of(),
                sinkModel == null ? null : new DorisKeyModel(sinkModel, List.of("id"), List.of("id"), 1, 1, true, false),
                "", false);
        when(metadataReader.readTable(any(), anyString())).thenReturn(sourceSchema);
        when(metadataReader.readTable(any(), eq("orders"))).thenReturn(sourceSchema);
        when(metadataReader.readTable(any(), anyString())).thenAnswer(invocation -> {
            Object target = invocation.getArgument(0);
            String type = target.getClass().getMethod("type").invoke(target).toString();
            return "DORIS".equals(type) ? sinkSchema : sourceSchema;
        });
    }

    private String createTask(String name, boolean partialColumnUpdate, List<String> sourceColumns)
            throws Exception {
        String sourceId = createDatasource("mysql", "MYSQL", "demo");
        String sinkId = createDatasource("doris", "DORIS", "ods");

        Map<String, Object> table = new LinkedHashMap<>();
        table.put("sourceTable", "demo.orders");
        table.put("sinkTable", "ods.orders");
        table.put("columns", sourceColumns.stream()
                .map(column -> Map.of("sourceColumn", column, "sinkColumn", column))
                .toList());

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", name);
        payload.put("sourceDatasourceId", sourceId);
        payload.put("sinkDatasourceId", sinkId);
        payload.put("serverId", TestServerIds.next());
        payload.put("sharedTableWriteAcknowledged", true);
        payload.put("tables", List.of(table));
        if (partialColumnUpdate) {
            payload.put("partialColumnUpdate", true);
            // 部分列更新本身不支持 DELETE（2026-12-11 实测）：这些用例验证的是"能不能提交"，
            // 因此显式接受该风险；护栏本身由 PartialColumnDeleteGuardTest 覆盖
            payload.put("partialColumnDeleteAccepted", true);
        }

        MvcResult result = mockMvc.perform(post("/api/v1/tasks")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload)))
                .andReturn();
        String body = result.getResponse().getContentAsString();
        assertThat(result.getResponse().getStatus()).as("创建任务失败: %s", body).isEqualTo(201);
        return objectMapper.readTree(body).path("data").path("id").asText();
    }

    @Test
    @DisplayName("只同步部分列却没开部分列更新：提交被拒（否则未同步列会被写空）")
    void refusesSubsetWithoutPartialUpdate() throws Exception {
        stubSchemas("UNIQUE");
        String taskId = createTask("子集未开开关-" + UUID.randomUUID(), false, List.of("id", "user_name"));

        mockMvc.perform(post("/api/v1/tasks/" + taskId + "/submit"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("只同步部分列")));
    }

    @Test
    @DisplayName("开启部分列更新且目标是 UNIQUE KEY：放行")
    void allowsSubsetOnUniqueKeyTable() throws Exception {
        stubSchemas("UNIQUE");
        String taskId = createTask("子集已开开关-" + UUID.randomUUID(), true, List.of("id", "user_name"));

        mockMvc.perform(post("/api/v1/tasks/" + taskId + "/submit"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.status").value("RUNNING"));
    }

    @Test
    @DisplayName("目标是 DUPLICATE 表：即使开了开关也拒绝（Doris 不支持）")
    void refusesSubsetOnNonUniqueTable() throws Exception {
        stubSchemas("DUPLICATE");
        String taskId = createTask("子集-DUP 表-" + UUID.randomUUID(), true, List.of("id", "user_name"));

        mockMvc.perform(post("/api/v1/tasks/" + taskId + "/submit"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("UNIQUE KEY")));
    }

    @Test
    @DisplayName("全列映射：不需要开关，直接放行")
    void allowsFullColumnMapping() throws Exception {
        stubSchemas("DUPLICATE");
        String taskId = createTask("全列-" + UUID.randomUUID(), false,
                List.of("id", "user_name", "amount"));

        mockMvc.perform(post("/api/v1/tasks/" + taskId + "/submit"))
                .andExpect(status().isCreated());
    }

    @Test
    @DisplayName("多表任务不能开部分列更新（columns 头是作业级单值，表达不了多表不同列）")
    void refusesMultiTablePartialUpdate() throws Exception {
        String sourceId = createDatasource("mysql", "MYSQL", "demo");
        String sinkId = createDatasource("doris", "DORIS", "ods");

        Map<String, Object> first = new LinkedHashMap<>();
        first.put("sourceTable", "demo.orders");
        first.put("sinkTable", "ods.orders");
        first.put("columns", List.of(Map.of("sourceColumn", "id", "sinkColumn", "id")));
        Map<String, Object> second = new LinkedHashMap<>();
        second.put("sourceTable", "demo.items");
        second.put("sinkTable", "ods.items");
        second.put("columns", List.of(Map.of("sourceColumn", "id", "sinkColumn", "id")));

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", "多表部分列-" + UUID.randomUUID());
        payload.put("sourceDatasourceId", sourceId);
        payload.put("sinkDatasourceId", sinkId);
        payload.put("partialColumnUpdate", true);
            // 部分列更新本身不支持 DELETE（2026-12-11 实测）：这些用例验证的是"能不能提交"，
            // 因此显式接受该风险；护栏本身由 PartialColumnDeleteGuardTest 覆盖
            payload.put("partialColumnDeleteAccepted", true);
        payload.put("sharedTableWriteAcknowledged", true);
        payload.put("tables", List.of(first, second));

        mockMvc.perform(post("/api/v1/tasks")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("只支持单表任务")));
    }

    @Test
    @DisplayName("读不到表结构时降级放行（元数据故障不该阻断提交），但仍要求开关一致")
    void degradesWhenSchemaUnreadable() throws Exception {
        when(metadataReader.readTable(any(), anyString()))
                .thenThrow(new IllegalStateException("Access denied"));
        String taskId = createTask("结构不可读-" + UUID.randomUUID(), false, List.of("id"));

        mockMvc.perform(post("/api/v1/tasks/" + taskId + "/submit"))
                .andExpect(status().isCreated());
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
                .andReturn();
        String body = result.getResponse().getContentAsString();
        assertThat(result.getResponse().getStatus()).as("创建数据源失败: %s", body).isEqualTo(201);
        return objectMapper.readTree(body).path("data").path("id").asText();
    }

    @Test
    @DisplayName("部分列更新默认拒绝：它会让源端 DELETE 静默失效（2026-12-11 真机实测）")
    void partialColumnUpdateRejectedWithoutDeleteAcknowledgement() throws Exception {
        Map<String, Object> payload = payloadWithoutDeleteAck("delete-guard-" + UUID.randomUUID());

        MvcResult result = mockMvc.perform(post("/api/v1/tasks")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload)))
                .andReturn();
        String body = result.getResponse().getContentAsString();

        assertThat(result.getResponse().getStatus()).as(body).isEqualTo(400);
        assertThat(body)
                .as("必须说清后果（删除永久丢失）并给出两条出路，而不是只说'不允许'")
                .contains("不支持 DELETE")
                .contains("partialColumnDeleteAccepted");
    }

    @Test
    @DisplayName("显式接受风险后允许提交部分列更新（源表确实不会删除时）")
    void partialColumnUpdateAllowedWithAcknowledgement() throws Exception {
        Map<String, Object> payload = payloadWithoutDeleteAck("delete-ok-" + UUID.randomUUID());
        payload.put("partialColumnDeleteAccepted", true);

        MvcResult result = mockMvc.perform(post("/api/v1/tasks")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload)))
                .andReturn();
        assertThat(result.getResponse().getStatus())
                .as(result.getResponse().getContentAsString()).isEqualTo(201);
    }

    /** 只映射部分列 + 开启部分列更新，但**不带**删除风险确认。 */
    private Map<String, Object> payloadWithoutDeleteAck(String name) throws Exception {
        String sourceId = createDatasource("mysql", "MYSQL", "demo");
        String sinkId = createDatasource("doris", "DORIS", "ods");
        Map<String, Object> table = new LinkedHashMap<>();
        table.put("sourceTable", "demo.orders");
        table.put("sinkTable", "ods.orders");
        table.put("columns", List.of(Map.of("sourceColumn", "id", "sinkColumn", "id")));
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", name);
        payload.put("sourceDatasourceId", sourceId);
        payload.put("sinkDatasourceId", sinkId);
        payload.put("serverId", TestServerIds.next());
        payload.put("sharedTableWriteAcknowledged", true);
        payload.put("tables", List.of(table));
        payload.put("partialColumnUpdate", true);
        return payload;
    }
}
