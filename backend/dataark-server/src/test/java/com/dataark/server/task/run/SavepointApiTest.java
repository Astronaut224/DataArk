package com.dataark.server.task.run;

import com.dataark.server.testsupport.TestServerIds;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.dataark.engine.flink.ClusterOverview;
import com.dataark.engine.flink.FlinkRestClient;
import com.dataark.engine.flink.JobStatus;
import com.dataark.server.task.engine.CdcEngineClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * 保存点登记与删除（B03，ADR-0028）。
 *
 * <p>要守住的界线：
 * <ol>
 *   <li><b>登记解决"保存点消失"</b>：以前保存点只是 run 的一个字段，下一次运行覆盖它，
 *       文件还在却没人知道；现在按 path 登记，能列出来；</li>
 *   <li><b>删除必须真删</b>：由 Flink 的 `/savepoint-disposal` 执行，成功后本地路径还要
 *       复查目录确实没了；Flink 说成功但目录还在 → 报冲突，不谎报；</li>
 *   <li><b>不删正在用的</b>：正被活跃运行引用的保存点删掉，可能让下次升级无法回滚。</li>
 * </ol>
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class SavepointApiTest {

    private static final String JOB_ID = "b".repeat(32);

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @MockitoBean
    private CdcEngineClient engineClient;

    @BeforeEach
    void stubEngine() {
        when(engineClient.configured()).thenReturn(true);
        when(engineClient.clusterOverview())
                .thenReturn(new ClusterOverview(8, 16, 16, 0, "1.20.1"));
        when(engineClient.submit(any(Path.class), any())).thenReturn(
                new CdcEngineClient.SubmittedJob(JOB_ID, "submitted"));
        when(engineClient.disposalOperation(anyString())).thenReturn(
                new FlinkRestClient.SavepointOperation("COMPLETED", null, null));
    }

    @Test
    @DisplayName("停止成功后保存点被登记，可在任务下列出")
    void registersOnStop() throws Exception {
        String taskId = createTask();
        String runId = submit(taskId);
        String path = "s3://bucket/flink/savepoint-1";
        when(engineClient.stop(JOB_ID)).thenReturn(
                new CdcEngineClient.StopResult("c".repeat(32), path, null, false));

        mockMvc.perform(post("/api/v1/runs/" + runId + "/stop")).andExpect(status().isOk());

        mockMvc.perform(get("/api/v1/tasks/" + taskId + "/savepoints"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].path").value(path))
                .andExpect(jsonPath("$.data[0].status").value("ACTIVE"))
                // 停止后 run 已是 STOPPING，仍被它引用 → 不能删
                .andExpect(jsonPath("$.data[0].inUse").value(true));
    }

    @Test
    @DisplayName("重复登记同一路径只保留一条（否则删除会删一条留一条）")
    void registerIsIdempotent() throws Exception {
        String taskId = createTask();
        String path = "hdfs://nn:8020/flink/sp/savepoint-dup";
        when(engineClient.stop(JOB_ID))
                .thenReturn(new CdcEngineClient.StopResult("1".repeat(32), path, null, false));
        when(engineClient.status(JOB_ID))
                .thenReturn(new JobStatus(JOB_ID, "订单同步", "FINISHED", Instant.now(), Instant.now()));

        // 两次停止会产生两条 run，但路径只有一份 → 登记表仍应只有 1 行
        for (int i = 0; i < 2; i++) {
            String runId = submit(taskId);
            mockMvc.perform(post("/api/v1/runs/" + runId + "/stop")).andExpect(status().isOk());
            mockMvc.perform(post("/api/v1/runs/" + runId + "/refresh")).andExpect(status().isOk());
        }

        Integer rows = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM sync_task_savepoint WHERE path = ?", Integer.class, path);
        assertThat(rows).isEqualTo(1);
    }

    @Test
    @DisplayName("删除保存点：调用 Flink disposal，成功后标记 DELETED 并记录复查结果")
    void deletesViaDisposal() throws Exception {
        String taskId = createTask();
        long id = register(taskId, "s3://bucket/flink/savepoint-del");
        when(engineClient.disposeSavepoint(anyString(), anyString())).thenReturn("2".repeat(32));

        mockMvc.perform(delete("/api/v1/savepoints/" + id))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("DELETED"))
                // 分布式路径平台读不了，只能如实说明"无法复查"
                .andExpect(jsonPath("$.data.message").value(
                        org.hamcrest.Matchers.containsString("无法复查")));
    }

    @Test
    @DisplayName("本地保存点删除后**真的复查目录**：还在就报冲突，不谎报成功")
    void verifiesLocalRelease(@TempDir Path tempDir) throws Exception {
        String taskId = createTask();
        Path dir = Files.createDirectory(tempDir.resolve("savepoint-local"));
        Files.writeString(dir.resolve("_metadata"), "{}");
        long id = register(taskId, dir.toUri().toString());
        when(engineClient.disposeSavepoint(anyString(), anyString())).thenReturn("3".repeat(32));

        // Flink 说完成了，但目录还在（模拟 Flink 只删了部分 / 平台目录被别的东西重建）
        mockMvc.perform(delete("/api/v1/savepoints/" + id))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("目录仍然存在")));
        // 状态必须如实反映：不能标 DELETED
        String state = jdbcTemplate.queryForObject(
                "SELECT status FROM sync_task_savepoint WHERE id = ?", String.class, id);
        assertThat(state).isEqualTo("DELETING");
    }

    @Test
    @DisplayName("删除失败：状态 FAILED 且原因可见，不假装删除")
    void reportsDisposalFailure() throws Exception {
        String taskId = createTask();
        long id = register(taskId, "s3://bucket/flink/savepoint-bad");
        when(engineClient.disposeSavepoint(anyString(), anyString())).thenReturn("4".repeat(32));
        when(engineClient.disposalOperation(anyString())).thenReturn(
                new FlinkRestClient.SavepointOperation("COMPLETED", null, "存储桶不可写"));

        mockMvc.perform(delete("/api/v1/savepoints/" + id))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("存储桶不可写")));
        String state = jdbcTemplate.queryForObject(
                "SELECT status FROM sync_task_savepoint WHERE id = ?", String.class, id);
        assertThat(state).isEqualTo("FAILED");
    }

    @Test
    @DisplayName("正被活跃运行使用的保存点不能删（否则下次升级可能无法回滚）")
    void refusesWhenInUse() throws Exception {
        String taskId = createTask();
        String path = "hdfs://nn:8020/flink/sp/savepoint-inuse";
        // 制造一个从该保存点恢复、仍活跃的 run
        when(engineClient.submit(any(Path.class), eq(path))).thenReturn(
                new CdcEngineClient.SubmittedJob(JOB_ID, "resumed"));
        mockMvc.perform(post("/api/v1/tasks/" + taskId + "/resume")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("savepointPath", path))))
                .andExpect(status().isCreated());
        long id = register(taskId, path);

        mockMvc.perform(delete("/api/v1/savepoints/" + id))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("活跃运行使用")));
    }

    @Test
    @DisplayName("未知保存点 404；已删除的再删返回 409")
    void rejectsUnknownAndDeleted() throws Exception {
        mockMvc.perform(delete("/api/v1/savepoints/999999")).andExpect(status().isNotFound());

        String taskId = createTask();
        long id = register(taskId, "s3://bucket/flink/savepoint-twice");
        when(engineClient.disposeSavepoint(anyString(), anyString())).thenReturn("5".repeat(32));
        mockMvc.perform(delete("/api/v1/savepoints/" + id)).andExpect(status().isOk());
        mockMvc.perform(delete("/api/v1/savepoints/" + id))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("已删除")));
    }

    // ------------------------------------------------------------------ 工具

    private long register(String taskId, String path) {
        jdbcTemplate.update("""
                        INSERT INTO sync_task_savepoint (task_id, run_id, path, status, created_at)
                        VALUES (?, NULL, ?, 'ACTIVE', ?)
                        """,
                taskId, path, com.dataark.server.common.audit.AuditTimestamps.now());
        return jdbcTemplate.queryForObject(
                "SELECT id FROM sync_task_savepoint WHERE path = ?", Long.class, path);
    }

    private String submit(String taskId) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/tasks/" + taskId + "/submit"))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString())
                .path("data").path("id").asText();
    }

    private String createTask() throws Exception {
        String sourceId = datasource("mysql", "MYSQL", "demo");
        String sinkId = datasource("doris", "DORIS", "ods");

        Map<String, Object> table = new LinkedHashMap<>();
        table.put("sourceTable", "demo.orders");
        table.put("sinkTable", "ods.orders");
        table.put("columns", List.of(
                Map.of("sourceColumn", "id", "sinkColumn", "id"),
                Map.of("sourceColumn", "name", "sinkColumn", "name")));

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", "保存点登记-" + UUID.randomUUID());
        payload.put("sourceDatasourceId", sourceId);
        payload.put("sinkDatasourceId", sinkId);
        payload.put("parallelism", 1);
        payload.put("serverId", TestServerIds.next());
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

    private String datasource(String name, String type, String database) throws Exception {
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
