package com.dataark.server.task.run;

import com.dataark.server.testsupport.TestServerIds;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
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
 * 并行度护栏（2026-12-12，临时安全网）。
 *
 * <p>守的是一个**静默丢数据**的缺陷：并行度 &gt; 1 时首轮快照能写入，但之后的
 * INSERT/UPDATE/DELETE 一条都不会到达目标端，而平台仍显示 RUNNING。
 * 5 组单变量实测（`tests/etl-g-gate/parallelism-matrix.py`）证明与表数量无关，
 * 只要 &gt; 1 就断供；根因是 Flink CDC 在并行度 &gt; 1 时不下发 binlog split。
 *
 * <p>本类覆盖**保存时**拦截（新建/修改任务）。**提交时**拦截（针对改造前已存在的历史任务）
 * 无法在这里构造——造一个"已存库且 parallel>1"的任务必须绕过本校验，
 * 那条路径由真机脚本 `tests/etl-s1-cluster/parallelism-guard.py` 覆盖（用"先放宽阈值建任务、
 * 再恢复 1 提交"复现真实升级场景）。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ParallelismGuardApiTest {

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
        stubSchemas();
    }

    private static ColumnInfo column(String name) {
        return new ColumnInfo(name, "varchar(64)", true, null, null, null, 1);
    }

    private void stubSchemas() {
        TableSchema sourceSchema = new TableSchema("demo", "orders", "BASE TABLE", null, "InnoDB",
                List.of(column("id"), column("user_name")), List.of(), null, "", false);
        TableSchema sinkSchema = new TableSchema("ods", "orders", "BASE TABLE", null, "OLAP",
                List.of(column("id"), column("user_name")), List.of(),
                new DorisKeyModel("UNIQUE", List.of("id"), List.of("id"), 1, 1, true, false), "", false);
        when(metadataReader.readTable(any(), anyString())).thenAnswer(invocation -> {
            Object target = invocation.getArgument(0);
            String type = target.getClass().getMethod("type").invoke(target).toString();
            return "DORIS".equals(type) ? sinkSchema : sourceSchema;
        });
    }

    private String datasourceId(String name, String type, String database) throws Exception {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", name + "-" + UUID.randomUUID());
        payload.put("type", type);
        payload.put("host", "127.0.0.1");
        payload.put("port", "DORIS".equals(type) ? 9030 : 3306);
        if ("DORIS".equals(type)) {
            payload.put("httpPort", 8030);
        }
        payload.put("database", database);
        payload.put("username", "reader");
        payload.put("password", "Reader-Pass-1");
        MvcResult result = mockMvc.perform(post("/api/v1/datasources")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload)))
                .andReturn();
        String body = result.getResponse().getContentAsString();
        assertThat(result.getResponse().getStatus()).as("建数据源失败: %s", body).isEqualTo(201);
        return objectMapper.readTree(body).path("data").path("id").asText();
    }

    private Map<String, Object> taskPayload(int parallelism) throws Exception {
        String sourceId = datasourceId("mysql-guard", "MYSQL", "demo");
        String sinkId = datasourceId("doris-guard", "DORIS", "ods");
        Map<String, Object> table = new LinkedHashMap<>();
        table.put("sourceTable", "demo.orders");
        table.put("sinkTable", "ods.orders");
        table.put("columns", List.of(
                Map.of("sourceColumn", "id", "sinkColumn", "id"),
                Map.of("sourceColumn", "user_name", "sinkColumn", "user_name")));
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", "并行度护栏-" + UUID.randomUUID());
        payload.put("sourceDatasourceId", sourceId);
        payload.put("sinkDatasourceId", sinkId);
        payload.put("serverId", TestServerIds.next());
        payload.put("parallelism", parallelism);
        payload.put("sharedTableWriteAcknowledged", true);
        payload.put("tables", List.of(table));
        return payload;
    }

    @Test
    @DisplayName("并行度 2：放行（根因已修复，1~4 已真机验证不再需要拒绝）")
    void allowsVerifiedParallelism() throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/tasks")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(taskPayload(2))))
                .andReturn();
        String body = result.getResponse().getContentAsString();
        assertThat(result.getResponse().getStatus()).as("并行度 2 应被放行: %s", body).isEqualTo(201);
    }

    @Test
    @DisplayName("超过上限（默认 6）：保存时被拒（400），文案说明上限与已验证范围")
    void refusesParallelismAboveCeiling() throws Exception {
        mockMvc.perform(post("/api/v1/tasks")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(taskPayload(7))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("并行度")))
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("上限")));
    }

    @Test
    @DisplayName("并行度 1：放行，且能正常提交（护栏不能误伤基本配置）")
    void allowsParallelismOne() throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/tasks")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(taskPayload(1))))
                .andReturn();
        String body = result.getResponse().getContentAsString();
        assertThat(result.getResponse().getStatus()).as("创建任务失败: %s", body).isEqualTo(201);
        String taskId = objectMapper.readTree(body).path("data").path("id").asText();

        mockMvc.perform(post("/api/v1/tasks/" + taskId + "/submit"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.status").value("RUNNING"));
    }
}
