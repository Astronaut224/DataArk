package com.dataark.server.task;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.dataark.engine.flink.ClusterOverview;
import com.dataark.server.task.engine.CdcEngineClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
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
 * B07：补数与实时同步的并发写策略。
 *
 * <p>策略（实测依据见 ADR-0013）：
 * <ul>
 *   <li>没有 sequence 列 → 两个写入源按到达顺序互相覆盖 → <b>拒绝</b>并发，并给出两步出路；</li>
 *   <li>配置了 sequence 列 → Doris 按序列比较，收敛到较新版本 → <b>允许</b>并发。</li>
 * </ul>
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class WriteConcurrencyApiTest {

    private static final AtomicInteger SERVER_ID_SEQ = new AtomicInteger(24000);

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @MockitoBean
    private CdcEngineClient engineClient;

    @BeforeEach
    void stubEngine() {
        when(engineClient.configured()).thenReturn(true);
        when(engineClient.clusterOverview()).thenReturn(new ClusterOverview(4, 8, 8, 0, "1.20.1"));
        when(engineClient.submit(any(Path.class), isNull()))
                .thenReturn(new CdcEngineClient.SubmittedJob("a".repeat(32), "Pipeline has been submitted"));
    }

    @Test
    @DisplayName("实时同步在跑 + 未配 sequence：补数被拒，并给出「先停实时」或「配 sequence」两条出路")
    void blocksBackfillWhileRunActiveWithoutSequence() throws Exception {
        String taskId = createTask("b07-无保护-" + UUID.randomUUID(), null);
        startRun(taskId);

        mockMvc.perform(post("/api/v1/tasks/" + taskId + "/backfills")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(backfillBody()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.allOf(
                        org.hamcrest.Matchers.containsString("正在实时同步"),
                        org.hamcrest.Matchers.containsString("互相覆盖"),
                        org.hamcrest.Matchers.containsString("sequence 列"))));
    }

    @Test
    @DisplayName("实时同步在跑 + 已配 sequence：允许并发补数")
    void allowsBackfillWhileRunActiveWithSequence() throws Exception {
        String taskId = createTask("b07-有保护-" + UUID.randomUUID(), "ver");
        startRun(taskId);

        mockMvc.perform(post("/api/v1/tasks/" + taskId + "/backfills")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(backfillBody()))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.status").value("PLANNED"));
    }

    @Test
    @DisplayName("补数进行中 + 未配 sequence：提交实时同步被拒")
    void blocksRunWhileBackfillActiveWithoutSequence() throws Exception {
        String taskId = createTask("b07-补数中-" + UUID.randomUUID(), null);
        createBackfill(taskId);

        mockMvc.perform(post("/api/v1/tasks/" + taskId + "/submit"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.allOf(
                        org.hamcrest.Matchers.containsString("进行中的补数"),
                        org.hamcrest.Matchers.containsString("sequence 列"))));
    }

    @Test
    @DisplayName("补数进行中 + 已配 sequence：允许提交实时同步")
    void allowsRunWhileBackfillActiveWithSequence() throws Exception {
        String taskId = createTask("b07-补数中有保护-" + UUID.randomUUID(), "ver");
        createBackfill(taskId);

        mockMvc.perform(post("/api/v1/tasks/" + taskId + "/submit"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.status").value("RUNNING"));
    }

    @Test
    @DisplayName("没有另一侧写入时不受影响（避免过度拦截）")
    void allowsBothOperationsWhenIdle() throws Exception {
        String taskId = createTask("b07-空闲-" + UUID.randomUUID(), null);

        mockMvc.perform(post("/api/v1/tasks/" + taskId + "/backfills")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(backfillBody()))
                .andExpect(status().isCreated());
    }

    // ------------------------------------------------------------------ 工具

    private void startRun(String taskId) throws Exception {
        mockMvc.perform(post("/api/v1/tasks/" + taskId + "/submit"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.status").value("RUNNING"));
    }

    private void createBackfill(String taskId) throws Exception {
        mockMvc.perform(post("/api/v1/tasks/" + taskId + "/backfills")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(backfillBody()))
                .andExpect(status().isCreated());
    }

    private String backfillBody() throws Exception {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("tableName", "orders");
        payload.put("mode", "KEY");
        payload.put("rangeColumn", "id");
        payload.put("rangeStart", "1");
        payload.put("rangeEnd", "101");
        payload.put("shardCount", 2);
        payload.put("batchSize", 500);
        payload.put("maxAttempts", 1);
        return objectMapper.writeValueAsString(payload);
    }

    /**
     * @param sequenceColumn 非空时把该列映射进目标表（B05 的保护前提）
     */
    private String createTask(String name, String sequenceColumn) throws Exception {
        String sourceId = createDatasource("mysql", "MYSQL", "demo");
        String sinkId = createDatasource("doris", "DORIS", "ods");

        List<Map<String, Object>> columns = sequenceColumn == null
                ? List.of(Map.of("sourceColumn", "id", "sinkColumn", "id"))
                : List.of(Map.of("sourceColumn", "id", "sinkColumn", "id"),
                        Map.of("sourceColumn", "updated_at", "sinkColumn", sequenceColumn));

        Map<String, Object> table = new LinkedHashMap<>();
        table.put("sourceTable", "demo.orders");
        table.put("sinkTable", "ods.orders");
        table.put("columns", columns);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", name);
        payload.put("sourceDatasourceId", sourceId);
        payload.put("sinkDatasourceId", sinkId);
        payload.put("serverId", nextServerId());
        if (sequenceColumn != null) {
            payload.put("sequenceColumn", sequenceColumn);
        }
        payload.put("sharedTableWriteAcknowledged", true);
        payload.put("tables", List.of(table));

        MvcResult result = mockMvc.perform(post("/api/v1/tasks")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload)))
                .andReturn();
        String body = result.getResponse().getContentAsString();
        assertThat(result.getResponse().getStatus()).as("创建任务失败: %s", body).isEqualTo(201);
        return objectMapper.readTree(body).path("data").path("id").asText();
    }

    private String createDatasource(String prefix, String type, String database) throws Exception {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", prefix + "-" + UUID.randomUUID());
        payload.put("type", type);
        payload.put("host", "127.0.0.1");
        payload.put("port", type.equals("DORIS") ? 9030 : 3306);
        if (type.equals("DORIS")) {
            payload.put("httpPort", 8030);
        }
        payload.put("database", database);
        payload.put("username", "reader");
        payload.put("password", "B07#Test-1");

        MvcResult result = mockMvc.perform(post("/api/v1/datasources")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload)))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString())
                .path("data").path("id").asText();
    }

    private static String nextServerId() {
        int base = SERVER_ID_SEQ.addAndGet(10);
        return base + "-" + (base + 4);
    }
}
