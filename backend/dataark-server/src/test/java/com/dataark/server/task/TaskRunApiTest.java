package com.dataark.server.task;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.dataark.engine.flink.CheckpointStatus;
import com.dataark.engine.flink.EngineException;
import com.dataark.engine.flink.ClusterOverview;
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
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * 任务运行 API 测试：引擎用假实现，其余（SQLite、凭据解密、任务版本）都是真的。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class TaskRunApiTest {

    private static final String JOB_ID = "0123456789abcdef0123456789abcdef";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private org.springframework.jdbc.core.JdbcTemplate jdbcTemplate;

    @Autowired
    private com.dataark.server.task.run.TaskRunService runService;

    @MockitoBean
    private CdcEngineClient engineClient;

    @BeforeEach
    void stubEngine() {
        when(engineClient.configured()).thenReturn(true);
        // B01：提交前会查容量，给足 slot，避免既有用例被排队逻辑影响
        when(engineClient.clusterOverview()).thenReturn(new ClusterOverview(4, 8, 8, 0, "1.20.1"));
        when(engineClient.submit(any(Path.class), isNull()))
                .thenReturn(new CdcEngineClient.SubmittedJob(JOB_ID, "Pipeline has been submitted"));
    }

    @Test
    @DisplayName("提交成功：产生 RUNNING run 且带 jobId；重复提交被拒（409）")
    void submitsAndRejectsSecondSubmit() throws Exception {
        String taskId = createTask("run-提交-" + UUID.randomUUID(), null);

        mockMvc.perform(post("/api/v1/tasks/" + taskId + "/submit"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.status").value("RUNNING"))
                .andExpect(jsonPath("$.data.jobId").value(JOB_ID))
                .andExpect(jsonPath("$.data.trigger").value("SUBMIT"));

        mockMvc.perform(post("/api/v1/tasks/" + taskId + "/submit"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("已有活跃运行")));

        mockMvc.perform(get("/api/v1/tasks/" + taskId + "/runs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].jobId").value(JOB_ID));
    }

    @Test
    @DisplayName("提交时传给引擎的 YAML 含真实密码但只存在于临时文件，调用后即删除")
    void writesYamlToTempFileWithSecrets() throws Exception {
        String taskId = createTask("run-临时文件-" + UUID.randomUUID(), null);

        mockMvc.perform(post("/api/v1/tasks/" + taskId + "/submit")).andExpect(status().isCreated());

        ArgumentCaptor<Path> fileCaptor = ArgumentCaptor.forClass(Path.class);
        verify(engineClient).submit(fileCaptor.capture(), isNull());
        Path captured = fileCaptor.getValue();
        assertThat(Files.exists(captured)).as("提交后临时 YAML 必须被删除").isFalse();

        // 响应里不能出现密码
        MvcResult list = mockMvc.perform(get("/api/v1/tasks/" + taskId + "/runs")).andReturn();
        assertThat(list.getResponse().getContentAsString()).doesNotContain("Run#Mysql-1").doesNotContain("Run#Doris-1");
    }

    @Test
    @DisplayName("刷新状态：Flink FINISHED 落库为 FINISHED")
    void refreshesStatus() throws Exception {
        String taskId = createTask("run-刷新-" + UUID.randomUUID(), null);
        String runId = submitAndGetRunId(taskId);

        when(engineClient.status(JOB_ID)).thenReturn(
                new JobStatus(JOB_ID, "demo", "FINISHED", Instant.now(), Instant.now()));

        mockMvc.perform(post("/api/v1/runs/" + runId + "/refresh"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("FINISHED"));
    }

    @Test
    @DisplayName("优雅停止：进入 STOPPING，并把 Flink 实际写出的保存点路径落库（B14）")
    void stopsGracefully() throws Exception {
        String taskId = createTask("run-停止-" + UUID.randomUUID(), null);
        String runId = submitAndGetRunId(taskId);
        // B14：分布式保存点的实际路径只有 Flink 知道，必须由 stop 带回来落库，
        // 否则从 HDFS/S3 恢复就只能人工去集群侧抄路径
        String produced = "hdfs://nn:8020/flink/savepoints/savepoint-3022b9-a5a72ba11b5b";
        when(engineClient.stop(JOB_ID))
                .thenReturn(new CdcEngineClient.StopResult("a".repeat(32), produced, null, false));

        mockMvc.perform(post("/api/v1/runs/" + runId + "/stop"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("STOPPING"))
                .andExpect(jsonPath("$.data.savepointPath").value(produced))
                .andExpect(jsonPath("$.data.message").value(
                        org.hamcrest.Matchers.containsString(produced)));
        verify(engineClient).stop(JOB_ID);

        when(engineClient.status(JOB_ID)).thenReturn(
                new JobStatus(JOB_ID, "demo", "FINISHED", Instant.now(), Instant.now()));
        mockMvc.perform(post("/api/v1/runs/" + runId + "/refresh"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("STOPPED"));
    }

    @Test
    @DisplayName("取消：调用 cancel 并进入 STOPPING；再次停止被拒（已非活跃）")
    void cancels() throws Exception {
        String taskId = createTask("run-取消-" + UUID.randomUUID(), null);
        String runId = submitAndGetRunId(taskId);

        mockMvc.perform(post("/api/v1/runs/" + runId + "/cancel"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("STOPPING"));
        verify(engineClient).cancel(JOB_ID);

        mockMvc.perform(post("/api/v1/runs/" + runId + "/stop"))
                .andExpect(status().isConflict());
    }

    @Test
    @DisplayName("从保存点恢复：必须带 savepointPath，且原样传给 CLI")
    void resumesFromSavepoint() throws Exception {
        String taskId = createTask("run-恢复-" + UUID.randomUUID(), null);

        mockMvc.perform(post("/api/v1/tasks/" + taskId + "/resume")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("savepointPath")));

        String savepoint = "file:///tmp/savepoints/savepoint-3022b9-a5a72ba11b5b";
        when(engineClient.submit(any(Path.class), eq(savepoint)))
                .thenReturn(new CdcEngineClient.SubmittedJob(JOB_ID, "restored"));

        mockMvc.perform(post("/api/v1/tasks/" + taskId + "/resume")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("savepointPath", savepoint))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.trigger").value("RESUME"))
                .andExpect(jsonPath("$.data.savepointPath").value(savepoint))
                // B14：本机看不到该路径时要如实标注「预检未通过/无法预检」，
                // 不能让人以为平台已经验证过保存点内容
                .andExpect(jsonPath("$.data.message").value(
                        org.hamcrest.Matchers.containsString("保存点预检")));
    }

    @Test
    @DisplayName("server-id 冲突：B06 之后在**创建任务**阶段就被拒绝（不再等到提交）")
    void rejectsServerIdConflict() throws Exception {
        String shared = "21600-21604";
        createTask("run-冲突A-" + UUID.randomUUID(), shared);

        mockMvc.perform(post("/api/v1/tasks")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(taskPayload(
                                "run-冲突B-" + UUID.randomUUID(), shared))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("已被任务")));
    }

    @Test
    @DisplayName("提交失败：留下 FAILED run，且不阻塞重新提交")
    void failedSubmitLeavesFailedRunAndAllowsRetry() throws Exception {
        String taskId = createTask("run-失败-" + UUID.randomUUID(), null);
        when(engineClient.submit(any(Path.class), isNull()))
                .thenThrow(new EngineException("提交失败（退出码 1）：boom"));

        mockMvc.perform(post("/api/v1/tasks/" + taskId + "/submit"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.status").value("FAILED"))
                .andExpect(jsonPath("$.data.message").value(org.hamcrest.Matchers.containsString("提交失败")));

        when(engineClient.submit(any(Path.class), isNull()))
                .thenReturn(new CdcEngineClient.SubmittedJob(JOB_ID, "ok"));
        mockMvc.perform(post("/api/v1/tasks/" + taskId + "/submit"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.status").value("RUNNING"));
    }

    @Test
    @DisplayName("引擎未配置时提交被明确拒绝（409），不会产生假的 run")
    void rejectsWhenEngineUnconfigured() throws Exception {
        when(engineClient.configured()).thenReturn(false);
        String taskId = createTask("run-未配置-" + UUID.randomUUID(), null);

        mockMvc.perform(post("/api/v1/tasks/" + taskId + "/submit"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("引擎未配置")));

        mockMvc.perform(get("/api/v1/tasks/" + taskId + "/runs"))
                .andExpect(jsonPath("$.data.length()").value(0));
    }

    @Test
    @DisplayName("未知运行记录返回 404")
    void unknownRunIsNotFound() throws Exception {
        mockMvc.perform(get("/api/v1/runs/run_missing"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));
    }

    // ------------------------------------------------------------------ 工具

    @Test
    @DisplayName("checkpoint 接口：没采集过时 available=false，字段为 null 而不是 0")
    void checkpointUnavailableBeforeCollection() throws Exception {
        String taskId = createTask("run-ck-未采集-" + UUID.randomUUID(), null);
        String runId = submitAndGetRunId(taskId);

        mockMvc.perform(get("/api/v1/runs/" + runId + "/checkpoints"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.available").value(false))
                .andExpect(jsonPath("$.data.status").value("NONE"))
                .andExpect(jsonPath("$.data.completed").doesNotExist());

        // 任务维度同样返回占位，而不是 404
        mockMvc.perform(get("/api/v1/tasks/" + taskId + "/checkpoints"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.available").value(false));
    }

    @Test
    @DisplayName("checkpoint 接口：采集后返回计数、人话大小与健康状态")
    void checkpointAfterCollection() throws Exception {
        String taskId = createTask("run-ck-已采集-" + UUID.randomUUID(), null);
        String runId = submitAndGetRunId(taskId);

        when(engineClient.jobCheckpoints(JOB_ID)).thenReturn(new CheckpointStatus(
                4L, 1L, 1L, 0L, 5L, 4L, 1856L, 19L,
                Instant.ofEpochMilli(1796176720120L),
                "file:/data/dataark/checkpoints/abc/chk-4",
                Instant.now()));

        runService.collectCheckpoints();

        mockMvc.perform(get("/api/v1/runs/" + runId + "/checkpoints"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.available").value(true))
                .andExpect(jsonPath("$.data.status").value("HEALTHY"))
                .andExpect(jsonPath("$.data.completed").value(4))
                .andExpect(jsonPath("$.data.failed").value(1))
                .andExpect(jsonPath("$.data.restored").value(1))
                // 格式化在后端做，避免各前端各写一份
                .andExpect(jsonPath("$.data.lastSizeText").value("1.8 KB"))
                .andExpect(jsonPath("$.data.lastDurationText").value("19 ms"))
                .andExpect(jsonPath("$.data.externalPath").value("file:/data/dataark/checkpoints/abc/chk-4"));

        // 任务维度取最近一次
        mockMvc.perform(get("/api/v1/tasks/" + taskId + "/checkpoints"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.completed").value(4));
    }

    @Test
    @DisplayName("checkpoint 接口：只失败没成功 → FAILING（界面标红）")
    void checkpointFailingIsFlagged() throws Exception {
        String taskId = createTask("run-ck-失败-" + UUID.randomUUID(), null);
        String runId = submitAndGetRunId(taskId);

        when(engineClient.jobCheckpoints(JOB_ID)).thenReturn(new CheckpointStatus(
                0L, 3L, 0L, 0L, 3L, null, null, null, null, null, Instant.now()));
        runService.collectCheckpoints();

        mockMvc.perform(get("/api/v1/runs/" + runId + "/checkpoints"))
                .andExpect(jsonPath("$.data.status").value("FAILING"))
                .andExpect(jsonPath("$.data.failed").value(3));
    }

    @Test
    @DisplayName("checkpoint 采集：作业已被 Flink 遗忘(404) 时静默跳过，不影响其它运行")
    void checkpointCollectionIgnoresMissingJob() throws Exception {
        String taskId = createTask("run-ck-404-" + UUID.randomUUID(), null);
        submitAndGetRunId(taskId);

        when(engineClient.jobCheckpoints(JOB_ID)).thenThrow(new EngineException("Flink 返回 HTTP 404", 404, null));

        assertThat(runService.collectCheckpoints()).isZero();
    }

    @Test
    @DisplayName("任务指标：没有采样时 available=false，不拿 0 冒充")
    void taskMetricsUnavailableWithoutSamples() throws Exception {
        String taskId = createTask("metrics-无采样-" + UUID.randomUUID(), null);

        mockMvc.perform(get("/api/v1/tasks/" + taskId + "/metrics"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.available").value(false))
                .andExpect(jsonPath("$.data.window").value("24h"))
                .andExpect(jsonPath("$.data.processedRows").doesNotExist());
    }

    @Test
    @DisplayName("任务指标：有采样时给出窗口内处理量、延迟与 checkpoint 耗时")
    void taskMetricsFromSamples() throws Exception {
        String taskId = createTask("metrics-有采样-" + UUID.randomUUID(), null);
        String runId = submitAndGetRunId(taskId);

        java.time.Instant base = java.time.Instant.now().minus(java.time.Duration.ofMinutes(20));
        insertSample(runId, taskId, base, 100L, 90L, null, null);
        insertSample(runId, taskId, base.plusSeconds(600), 220L, 200L, 120L, 480L);
        insertSample(runId, taskId, base.plusSeconds(1200), 300L, 280L, 80L, 300L);

        mockMvc.perform(get("/api/v1/tasks/" + taskId + "/metrics").param("window", "24h"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.available").value(true))
                .andExpect(jsonPath("$.data.processedRows").value(200))
                // 延迟取"最近一次"，不是窗口内最大/平均
                .andExpect(jsonPath("$.data.cdcLagMs").value(300))
                .andExpect(jsonPath("$.data.throughput").isArray());
    }

    @Test
    @DisplayName("checkpoint 告警：只有持续失败的任务进列表，历史失败不影响")
    void checkpointAlertsOnlyForFailingTasks() throws Exception {
        String badTask = createTask("alerts-异常-" + UUID.randomUUID(), null);
        String okTask = createTask("alerts-正常-" + UUID.randomUUID(), null);
        String badRun = submitAndGetRunId(badTask);
        String okRun = submitAndGetRunId(okTask);

        // 异常任务：只失败没成功
        jdbcTemplate.update("""
                INSERT INTO sync_run_checkpoint (run_id, task_id, completed, failed, restored, in_progress,
                    total, collected_at) VALUES (?, ?, 0, 5, 0, 0, 5, ?)
                """, badRun, badTask, java.time.Instant.now().toString());
        // 正常任务：成功 10 次零失败
        jdbcTemplate.update("""
                INSERT INTO sync_run_checkpoint (run_id, task_id, completed, failed, restored, in_progress,
                    total, collected_at) VALUES (?, ?, 10, 0, 0, 0, 10, ?)
                """, okRun, okTask, java.time.Instant.now().toString());

        mockMvc.perform(get("/api/v1/tasks/checkpoint-alerts"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data", org.hamcrest.Matchers.hasItem(badTask)))
                .andExpect(jsonPath("$.data", org.hamcrest.Matchers.not(
                        org.hamcrest.Matchers.hasItem(okTask))));
    }

    /** 直接落一条采样：只测聚合口径，不走采集链路（那有专门的调度测试）。 */
    private void insertSample(String runId, String taskId, java.time.Instant at,
                              long reads, long writes, Long delta, Long lagMs) {
        jdbcTemplate.update("""
                INSERT INTO sync_run_metric_sample
                    (run_id, task_id, sampled_at, source_reads, sink_writes, rows_delta, cdc_lag_ms)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """, runId, taskId, at.toString(), reads, writes, delta, lagMs);
    }

    private String submitAndGetRunId(String taskId) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/tasks/" + taskId + "/submit"))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString())
                .path("data").path("id").asText();
    }

    /** 构造任务请求体（不提交），用于断言创建阶段的校验行为。 */
    private Map<String, Object> taskPayload(String name, String serverId) throws Exception {
        Map<String, Object> table = new LinkedHashMap<>();
        table.put("sourceTable", "demo.orders");
        table.put("sinkTable", "ods.orders");
        table.put("columns", List.of(Map.of("sourceColumn", "id", "sinkColumn", "id")));

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", name);
        payload.put("sourceDatasourceId", lastSourceId);
        payload.put("sinkDatasourceId", lastSinkId);
        payload.put("serverId", serverId != null ? serverId : nextServerId());
        payload.put("sharedTableWriteAcknowledged", true);
        payload.put("tables", List.of(table));
        return payload;
    }

    private String createTask(String name, String serverId) throws Exception {
        String sourceId = createDatasource("mysql", "MYSQL", "demo", null, "Run#Mysql-1");
        String sinkId = createDatasource("doris", "DORIS", "ods", 8030, "Run#Doris-1");

        Map<String, Object> table = new LinkedHashMap<>();
        table.put("sourceTable", "demo.orders");
        table.put("sinkTable", "ods.orders");
        table.put("columns", List.of(Map.of("sourceColumn", "id", "sinkColumn", "id")));

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", name);
        payload.put("sourceDatasourceId", sourceId);
        payload.put("sinkDatasourceId", sinkId);
        payload.put("sharedTableWriteAcknowledged", true);
        payload.put("tables", List.of(table));
        // 显式给唯一 server-id：哈希派生在「同类里创建几十个任务」时必然碰撞（台账 B06），
        // 会让用例偶发 409，属测试脆弱而非产品缺陷；派生逻辑由 T005 的用例覆盖。
        payload.put("serverId", serverId != null ? serverId : nextServerId());

        MvcResult result = mockMvc.perform(post("/api/v1/tasks")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload)))
                .andReturn();
        String body = result.getResponse().getContentAsString();
        assertThat(result.getResponse().getStatus()).as("创建任务失败: %s", body).isEqualTo(201);
        return objectMapper.readTree(body).path("data").path("id").asText();
    }

    private static final java.util.concurrent.atomic.AtomicInteger SERVER_ID_SEQ =
            new java.util.concurrent.atomic.AtomicInteger(22000);

    private static String nextServerId() {
        int base = SERVER_ID_SEQ.addAndGet(10);
        return base + "-" + (base + 4);
    }

    private String lastSourceId;
    private String lastSinkId;

    private String createDatasource(String prefix, String type, String database, Integer httpPort, String password)
            throws Exception {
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
        payload.put("password", password);

        MvcResult result = mockMvc.perform(post("/api/v1/datasources")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload)))
                .andExpect(status().isCreated())
                .andReturn();
        String id = objectMapper.readTree(result.getResponse().getContentAsString())
                .path("data").path("id").asText();
        if ("MYSQL".equals(type)) {
            lastSourceId = id;
        } else {
            lastSinkId = id;
        }
        return id;
    }
}
