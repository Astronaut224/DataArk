package com.dataark.server.task.run;

import com.dataark.server.testsupport.TestServerIds;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.dataark.server.task.engine.CdcEngineClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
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
 * 保存点路径校验与恢复预检的接口验收（B14）。
 *
 * <p>重点是**平台的边界感**：
 * <ul>
 *   <li>scheme 写错、裸路径这类永远是错的输入 → 立刻 400，而不是交给 Flink 在半夜报错；</li>
 *   <li>平台读不到的文件系统（hdfs/s3）→ 放行，但把「未预检」写进消息，
 *       不能让人以为平台验证过内容；</li>
 *   <li>本机确认存在且合法的保存点 → 放行且不加噪音提示。</li>
 * </ul>
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class SavepointResumeApiTest {

    private static final String JOB_ID = "f".repeat(32);

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @MockitoBean
    private CdcEngineClient engineClient;

    @org.junit.jupiter.api.BeforeEach
    void stubEngine() {
        when(engineClient.configured()).thenReturn(true);
        when(engineClient.clusterOverview())
                .thenReturn(new com.dataark.engine.flink.ClusterOverview(4, 8, 8, 0, "1.20.1"));
    }

    @Test
    @DisplayName("裸路径被拒绝：必须显式写 scheme（不同机器/容器下含义不同）")
    void rejectsBarePath() throws Exception {
        String taskId = createTask();
        mockMvc.perform(post("/api/v1/tasks/" + taskId + "/resume")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                Map.of("savepointPath", "/tmp/savepoints/sp-1"))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("scheme")));
    }

    @Test
    @DisplayName("未知 scheme 被拒绝，并列出支持的取值")
    void rejectsUnknownScheme() throws Exception {
        String taskId = createTask();
        mockMvc.perform(post("/api/v1/tasks/" + taskId + "/resume")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                Map.of("savepointPath", "ftp://host/sp-1"))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("不支持的保存点 scheme")))
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("hdfs")));
    }

    @Test
    @DisplayName("HDFS/S3 路径放行，但消息里明确写「未预检」，且路径原样传给引擎")
    void acceptsDistributedPathWithHonestNote() throws Exception {
        String taskId = createTask();
        String savepoint = "hdfs://nn:8020/flink/savepoints/savepoint-3022b9-a5a72ba11b5b";
        when(engineClient.submit(any(Path.class), anyString()))
                .thenReturn(new CdcEngineClient.SubmittedJob(JOB_ID, "restored"));

        mockMvc.perform(post("/api/v1/tasks/" + taskId + "/resume")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("savepointPath", savepoint))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.trigger").value("RESUME"))
                .andExpect(jsonPath("$.data.savepointPath").value(savepoint))
                .andExpect(jsonPath("$.data.message").value(
                        org.hamcrest.Matchers.containsString("保存点预检")));
    }

    @Test
    @DisplayName("S3 路径同样接受（生产主用对象存储）")
    void acceptsS3() throws Exception {
        String taskId = createTask();
        String savepoint = "s3://dataark-state/flink/sp/savepoint-1";
        when(engineClient.submit(any(Path.class), anyString()))
                .thenReturn(new CdcEngineClient.SubmittedJob(JOB_ID, "restored"));

        mockMvc.perform(post("/api/v1/tasks/" + taskId + "/resume")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("savepointPath", savepoint))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.savepointPath").value(savepoint));
    }

    @Test
    @DisplayName("停止时把 Flink 返回的保存点路径落库，可在运行详情里看到")
    void stopRecordsSavepointPath() throws Exception {
        String taskId = createTask();
        String produced = "s3://dataark-state/flink/sp/savepoint-9f2c";
        when(engineClient.submit(any(Path.class), any())).thenReturn(
                new CdcEngineClient.SubmittedJob(JOB_ID, "submitted"));
        when(engineClient.stop(JOB_ID)).thenReturn(
                new CdcEngineClient.StopResult("b".repeat(32), produced, null, false));

        String runId = submit(taskId);
        mockMvc.perform(post("/api/v1/runs/" + runId + "/stop"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.savepointPath").value(produced))
                .andExpect(jsonPath("$.data.status").value("STOPPING"));

        // 再查一次：路径是**持久化**的，不是只存在于这次响应里
        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .get("/api/v1/runs/" + runId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.savepointPath").value(produced));
    }

    @Test
    @DisplayName("保存点仍在生成（超时）：如实说「仍在生成」，不谎报成功也不判失败")
    void pendingSavepointIsNotReportedAsSuccess() throws Exception {
        String taskId = createTask();
        when(engineClient.submit(any(Path.class), any())).thenReturn(
                new CdcEngineClient.SubmittedJob(JOB_ID, "submitted"));
        when(engineClient.stop(JOB_ID)).thenReturn(
                new CdcEngineClient.StopResult("c".repeat(32), null, null, true));

        String runId = submit(taskId);
        mockMvc.perform(post("/api/v1/runs/" + runId + "/stop"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.savepointPath").doesNotExist())
                .andExpect(jsonPath("$.data.message").value(
                        org.hamcrest.Matchers.containsString("仍在生成")));
    }

    // ------------------------------------------------------------------ 工具

    private String submit(String taskId) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/tasks/" + taskId + "/submit"))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString())
                .path("data").path("id").asText();
    }

    /** createTask 用到的数据源（"改配置"类用例需要原值回填）。 */
    private String lastSourceId;
    private String lastSinkId;

    private String createTask() throws Exception {
        String sourceId = datasource("mysql", "MYSQL", "demo");
        String sinkId = datasource("doris", "DORIS", "ods");
        this.lastSourceId = sourceId;
        this.lastSinkId = sinkId;

        Map<String, Object> table = new LinkedHashMap<>();
        table.put("sourceTable", "demo.orders");
        table.put("sinkTable", "ods.orders");
        table.put("columns", List.of(
                Map.of("sourceColumn", "id", "sinkColumn", "id"),
                Map.of("sourceColumn", "name", "sinkColumn", "name")));

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", "保存点-" + UUID.randomUUID());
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

    @Test
    @DisplayName("§6.3.5 结构变更后禁止用旧保存点恢复（列映射变化 = 结构变更）")
    void refusesResumeAfterStructuralChange() throws Exception {
        String taskId = createTask();
        // 先正常提交一次：产生一条 v1 的 run，恢复时的"上一版"就是它
        mockMvc.perform(post("/api/v1/tasks/" + taskId + "/submit"))
                .andExpect(status().isCreated());

        // 改字段映射（删一列）→ 结构变更（v2）。不需要 ETL，因此不依赖 L4 桩。
        JsonNode current = objectMapper.readTree(
                mockMvc.perform(get("/api/v1/tasks/" + taskId)).andReturn()
                        .getResponse().getContentAsString()).path("data");
        Map<String, Object> table = new LinkedHashMap<>();
        table.put("sourceTable", "demo.orders");
        table.put("sinkTable", "ods.orders");
        table.put("columns", List.of(Map.of("sourceColumn", "id", "sinkColumn", "id")));
        Map<String, Object> update = new LinkedHashMap<>();
        update.put("name", current.path("name").asText());
        update.put("sourceDatasourceId", lastSourceId);
        update.put("sinkDatasourceId", lastSinkId);
        update.put("parallelism", 1);
        update.put("serverId", current.path("serverId").asText());
        update.put("sharedTableWriteAcknowledged", true);
        update.put("tables", List.of(table));
        MvcResult updated = mockMvc.perform(put("/api/v1/tasks/" + taskId)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(update))).andReturn();
        assertThat(updated.getResponse().getStatus())
                .as("改配置失败就没法验证拦截：%s", updated.getResponse().getContentAsString())
                .isEqualTo(200);

        mockMvc.perform(post("/api/v1/tasks/" + taskId + "/resume")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "savepointPath", "file:///tmp/savepoints/sp-structural"))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("结构")))
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("新建作业")))
                // 必须给出可执行的下一步，而不是只说"不能恢复"
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("不带 -s")));
    }
}
