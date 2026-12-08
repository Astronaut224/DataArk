package com.dataark.server.recovery;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.dataark.engine.flink.ClusterOverview;
import com.dataark.server.task.engine.CdcEngineClient;
import com.dataark.server.testsupport.TestServerIds;
import com.fasterxml.jackson.databind.JsonNode;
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
import org.mockito.ArgumentCaptor;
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
 * 恢复会话（ADR-0057 / B69 A2）。
 *
 * <p>要守住的三条（对应 ADR 决策 1、2、4）：
 * <ol>
 *   <li><b>创建不提交</b>：{@code POST /jobs} 之后 {@code engineClient.submit} 一次都不能被调用——
 *       误点一下不该等于把几十个作业同时拉起来；</li>
 *   <li><b>没有恢复源就不提交</b>：明细停在 NEED_DECISION，必须人确认（且要写原因）；</li>
 *   <li><b>提交走既有入口</b>：容量不足会排队（不算失败），已有活跃 run 会跳过（不双提交）。</li>
 * </ol>
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class RecoveryJobApiTest {

    private static final String JOB_ID = "e".repeat(32);

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private RecoveryService recoveryService;

    @MockitoBean
    private CdcEngineClient engineClient;

    @BeforeEach
    void setUp() {
        // 隔离：恢复相关的三张表由本类独占，其他用例不会写它们
        jdbcTemplate.update("DELETE FROM sync_recovery_item");
        jdbcTemplate.update("DELETE FROM sync_recovery_job");
        jdbcTemplate.update("DELETE FROM sync_run_lost");

        when(engineClient.configured()).thenReturn(true);
        when(engineClient.clusterOverview())
                .thenReturn(new ClusterOverview(8, 16, 16, 0, "1.20.1"));
        when(engineClient.submit(any(Path.class), any())).thenReturn(
                new CdcEngineClient.SubmittedJob(JOB_ID, "submitted"));
    }

    @Test
    @DisplayName("创建会话：只落计划，一次都不提交作业")
    void createDoesNotSubmitAnything() throws Exception {
        String taskId = createTask();
        markLost(taskId, 1, "hdfs://nn:8020/flink/sp/recover-a");

        JsonNode job = createJob();
        assertThat(job.path("status").asText()).isEqualTo("PENDING");
        assertThat(job.path("total").asInt()).isEqualTo(1);
        assertThat(job.path("items").get(0).path("status").asText()).isEqualTo("PENDING");
        assertThat(job.path("items").get(0).path("source").asText()).isEqualTo("SAVEPOINT");

        verify(engineClient, never()).submit(any(Path.class), any());
        // 也没有任何 run 被创建
        Integer runs = jdbcTemplate.queryForObject(
                "SELECT COUNT(1) FROM sync_task_run WHERE task_id = ? AND trigger = 'RESUME'",
                Integer.class, taskId);
        assertThat(runs).isZero();
    }

    @Test
    @DisplayName("启动会话：按计划提交，带的是保存点路径，明细回填 runId")
    void startSubmitsWithPlannedSource() throws Exception {
        String taskId = createTask();
        String path = "hdfs://nn:8020/flink/sp/recover-b";
        markLost(taskId, 1, path);

        String jobId = createJob().path("id").asText();
        mockMvc.perform(post("/api/v1/recovery/jobs/" + jobId + "/start"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("RUNNING"));

        JsonNode settled = awaitSettled(jobId);
        assertThat(settled.path("status").asText()).isEqualTo("COMPLETED");
        assertThat(settled.path("succeeded").asInt()).isEqualTo(1);

        JsonNode item = settled.path("items").get(0);
        assertThat(item.path("status").asText()).isEqualTo("SUBMITTED");
        assertThat(item.path("runAfter").asText()).startsWith("run_");

        // 交给引擎的必须是计划里的那个路径（不是 null，也不是别的）
        ArgumentCaptor<String> savepoint = ArgumentCaptor.forClass(String.class);
        verify(engineClient, times(1)).submit(any(Path.class), savepoint.capture());
        assertThat(savepoint.getValue()).isEqualTo(path);
    }

    @Test
    @DisplayName("没有恢复源：明细停在 NEED_DECISION，一行都不提交")
    void needDecisionIsNotSubmitted() throws Exception {
        String taskId = createTask();
        markLost(taskId, 1, null);

        String jobId = createJob().path("id").asText();
        mockMvc.perform(post("/api/v1/recovery/jobs/" + jobId + "/start")).andExpect(status().isOk());

        JsonNode settled = awaitSettled(jobId);
        JsonNode item = settled.path("items").get(0);
        assertThat(item.path("status").asText()).isEqualTo("NEED_DECISION");
        // 没有提交 → 没有 runAfter。注意：接口配置了 non_null，null 字段直接不出现，
        // 所以断言"字段不存在"而不是"值是 null"
        assertThat(item.hasNonNull("runAfter")).as("未提交的明细不应带 runAfter").isFalse();
        verify(engineClient, never()).submit(any(Path.class), any());
        assertThat(settled.path("message").asText()).contains("需人工决定");
    }

    @Test
    @DisplayName("确认全量重扫：必须写原因，提交时不带保存点")
    void confirmFullRestartRequiresReasonAndSubmitsWithoutSavepoint() throws Exception {
        String taskId = createTask();
        markLost(taskId, 1, null);
        String jobId = createJob().path("id").asText();
        mockMvc.perform(post("/api/v1/recovery/jobs/" + jobId + "/start")).andExpect(status().isOk());
        JsonNode settled = awaitSettled(jobId);
        long itemId = settled.path("items").get(0).path("id").asLong();

        // 不写原因 → 400（审计要回答"为什么选择全量重扫"）
        mockMvc.perform(post("/api/v1/recovery/jobs/" + jobId + "/items/" + itemId + "/confirm")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest());

        mockMvc.perform(post("/api/v1/recovery/jobs/" + jobId + "/items/" + itemId + "/confirm")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("reason", "表数据已全乱，接受全量重扫"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].status").value("SUBMITTED"))
                // 来源必须改成 FULL_RESTART：否则历史里看是"用 NONE 提交的"，说不清到底做了什么
                .andExpect(jsonPath("$.data.items[0].source").value("FULL_RESTART"));

        // 全量重扫 = 不带 -s
        ArgumentCaptor<String> savepoint = ArgumentCaptor.forClass(String.class);
        verify(engineClient).submit(any(Path.class), savepoint.capture());
        assertThat(savepoint.getValue()).isNull();
    }

    @Test
    @DisplayName("同一时刻只允许一个未结束会话（第二个直接 409，不当成两个都赢）")
    void refusesSecondUnfinishedSession() throws Exception {
        String taskId = createTask();
        markLost(taskId, 1, "hdfs://nn:8020/flink/sp/recover-c");
        createJob();

        mockMvc.perform(post("/api/v1/recovery/jobs"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("已有未结束的恢复会话")));
    }

    @Test
    @DisplayName("取消会话：未执行的条目不提交，状态回填 SKIPPED")
    void cancelSkipsPendingItems() throws Exception {
        String taskId = createTask();
        markLost(taskId, 1, "hdfs://nn:8020/flink/sp/recover-d");
        String jobId = createJob().path("id").asText();

        mockMvc.perform(post("/api/v1/recovery/jobs/" + jobId + "/cancel"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("CANCELED"))
                .andExpect(jsonPath("$.data.items[0].status").value("SKIPPED"));

        verify(engineClient, never()).submit(any(Path.class), any());
    }

    @Test
    @DisplayName("计划后任务被编辑：版本不一致则不提交（旧恢复源对应旧映射）")
    void skipsWhenVersionChangedAfterPlanning() throws Exception {
        String taskId = createTask();
        markLost(taskId, 1, "hdfs://nn:8020/flink/sp/recover-e");
        String jobId = createJob().path("id").asText();

        jdbcTemplate.update("UPDATE sync_task SET current_version = current_version + 1 WHERE id = ?", taskId);
        mockMvc.perform(post("/api/v1/recovery/jobs/" + jobId + "/start")).andExpect(status().isOk());

        JsonNode settled = awaitSettled(jobId);
        JsonNode item = settled.path("items").get(0);
        assertThat(item.path("status").asText()).isEqualTo("SKIPPED");
        assertThat(item.path("message").asText()).contains("计划后从 v1 变为 v2");
        verify(engineClient, never()).submit(any(Path.class), any());
    }

    @Test
    @DisplayName("B69 决策 5：任务在等待恢复时不允许建补数（否则会与全量重扫抢同一张表）")
    void blocksBackfillWhileRecoveryPending() throws Exception {
        String taskId = createTask();
        markLost(taskId, 1, "hdfs://nn:8020/flink/sp/recover-f");
        createJob();

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("tableName", "orders");
        payload.put("mode", "TIME");
        payload.put("rangeColumn", "updated_at");
        payload.put("rangeStart", "2026-01-01T00:00:00Z");
        payload.put("rangeEnd", "2026-01-02T00:00:00Z");

        mockMvc.perform(post("/api/v1/tasks/" + taskId + "/backfills")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("等待作业恢复")));
    }

    @Test
    @DisplayName("平台重启：遗留的 RUNNING 会话收敛为 INTERRUPTED，可再次启动继续")
    void startupMarksRunningSessionInterrupted() throws Exception {
        String taskId = createTask();
        markLost(taskId, 1, "hdfs://nn:8020/flink/sp/recover-g");
        String jobId = createJob().path("id").asText();
        // 模拟"上次进程里跑到一半"
        jdbcTemplate.update("UPDATE sync_recovery_job SET status = 'RUNNING' WHERE id = ?", jobId);

        assertThat(recoveryService.markInterruptedOnStartup()).isEqualTo(1);
        JsonNode job = job(jobId);
        assertThat(job.path("status").asText()).isEqualTo("INTERRUPTED");
        assertThat(job.path("items").get(0).path("status").asText())
                .as("明细保留，可继续").isEqualTo("PENDING");

        // INTERRUPTED 可以再次启动
        mockMvc.perform(post("/api/v1/recovery/jobs/" + jobId + "/start")).andExpect(status().isOk());
        assertThat(awaitSettled(jobId).path("status").asText()).isEqualTo("COMPLETED");
        verify(engineClient, times(1)).submit(any(Path.class), eq("hdfs://nn:8020/flink/sp/recover-g"));
    }

    @Test
    @DisplayName("B2 降级：checkpoint 路径失效（目录不存在）→ 退到同版本保存点，来源改写为 SAVEPOINT")
    void fallsBackToSavepointWhenCheckpointIsGone() throws Exception {
        String taskId = createTask();
        String savepointPath = "hdfs://nn:8020/flink/sp/b2-fallback";
        markLost(taskId, 1, savepointPath, "file:///data/dataark/checkpoints/gone/chk-9");

        String jobId = createJob().path("id").asText();
        mockMvc.perform(post("/api/v1/recovery/jobs/" + jobId + "/start")).andExpect(status().isOk());

        JsonNode item = awaitSettled(jobId).path("items").get(0);
        assertThat(item.path("status").asText()).isEqualTo("SUBMITTED");
        // 实际用的是保存点，明细的 source 必须跟着改（否则审计看不出来）
        assertThat(item.path("source").asText()).isEqualTo("SAVEPOINT");
        assertThat(item.path("message").asText()).contains("checkpoint 已失效");

        ArgumentCaptor<String> used = ArgumentCaptor.forClass(String.class);
        verify(engineClient).submit(any(Path.class), used.capture());
        assertThat(used.getValue()).isEqualTo(savepointPath);
    }

    @Test
    @DisplayName("B2 降级：checkpoint 失效且没有保存点 → 需人工决定，且一行都不提交")
    void degradesToNeedDecisionWhenNoStateLeft() throws Exception {
        String taskId = createTask();
        markLost(taskId, 1, null, "file:///data/dataark/checkpoints/gone/chk-10");

        String jobId = createJob().path("id").asText();
        mockMvc.perform(post("/api/v1/recovery/jobs/" + jobId + "/start")).andExpect(status().isOk());

        JsonNode item = awaitSettled(jobId).path("items").get(0);
        assertThat(item.path("status").asText()).as("不能直接判 FAILED，要留给人工决定").isEqualTo("NEED_DECISION");
        assertThat(item.path("message").asText()).contains("恢复源已失效").contains("全量重扫");
        verify(engineClient, never()).submit(any(Path.class), any());
    }

    @Test
    @DisplayName("B2：保存点自己也失效时不再降级（没有更下一级可用）")
    void doesNotDegradeFromSavepoint() throws Exception {
        String taskId = createTask();
        markLost(taskId, 1, "file:///data/dataark/savepoints/gone/sp-1", null);

        String jobId = createJob().path("id").asText();
        mockMvc.perform(post("/api/v1/recovery/jobs/" + jobId + "/start")).andExpect(status().isOk());

        JsonNode item = awaitSettled(jobId).path("items").get(0);
        assertThat(item.path("status").asText()).isEqualTo("NEED_DECISION");
        assertThat(item.path("message").asText()).contains("恢复源已失效");
        verify(engineClient, never()).submit(any(Path.class), any());
    }

    @Test
    @DisplayName("B2：本地路径真的存在时不误判（预检通过 → 正常提交）")
    void doesNotBlockValidLocalPath(@TempDir Path tempDir) throws Exception {
        Path checkpointDir = Files.createDirectory(tempDir.resolve("chk-1"));
        Files.writeString(checkpointDir.resolve("_metadata"), "{}");
        String taskId = createTask();
        markLost(taskId, 1, null, checkpointDir.toUri().toString());

        String jobId = createJob().path("id").asText();
        mockMvc.perform(post("/api/v1/recovery/jobs/" + jobId + "/start")).andExpect(status().isOk());

        JsonNode item = awaitSettled(jobId).path("items").get(0);
        assertThat(item.path("status").asText()).isEqualTo("SUBMITTED");
        assertThat(item.path("source").asText()).isEqualTo("CHECKPOINT");

        ArgumentCaptor<String> used = ArgumentCaptor.forClass(String.class);
        verify(engineClient).submit(any(Path.class), used.capture());
        assertThat(used.getValue()).isEqualTo(checkpointDir.toUri().toString());
    }

    @Test
    @DisplayName("B2：checkpoint 与保存点同时失效 → 直接需人工决定，不再白提交一次")
    void degradesDirectlyWhenBothPathsAreGone() throws Exception {
        String taskId = createTask();
        markLost(taskId, 1,
                "file:///data/dataark/savepoints/gone/sp-2",
                "file:///data/dataark/checkpoints/gone/chk-11");

        String jobId = createJob().path("id").asText();
        mockMvc.perform(post("/api/v1/recovery/jobs/" + jobId + "/start")).andExpect(status().isOk());

        JsonNode item = awaitSettled(jobId).path("items").get(0);
        assertThat(item.path("status").asText()).isEqualTo("NEED_DECISION");
        assertThat(item.path("message").asText())
                .contains("checkpoint 与保存点都已失效")
                .contains("全量重扫");
        // 两个都失效时不该再尝试提交
        verify(engineClient, never()).submit(any(Path.class), any());
    }

    // ------------------------------------------------------------------ helpers

    /** 轮询到会话离开 RUNNING（执行在后台单线程里）。 */
    private JsonNode awaitSettled(String jobId) throws Exception {
        long deadline = System.currentTimeMillis() + 15_000;
        while (System.currentTimeMillis() < deadline) {
            JsonNode job = job(jobId);
            String status = job.path("status").asText();
            if (!"RUNNING".equals(status) && !"PENDING".equals(status)) {
                return job;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("恢复会话 15 秒内没有收敛：" + job(jobId));
    }

    private JsonNode job(String jobId) throws Exception {
        MvcResult result = mockMvc.perform(get("/api/v1/recovery/jobs/" + jobId))
                .andExpect(status().isOk()).andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString()).path("data");
    }

    private JsonNode createJob() throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/recovery/jobs"))
                .andExpect(status().isCreated()).andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString()).path("data");
    }

    /** 造一条「作业丢了」的记录；savepointPath 为 null 表示没有可用保存点。 */
    private void markLost(String taskId, int version, String savepointPath) {
        markLost(taskId, version, savepointPath, null);
    }

    /** 同上，并可选地挂一条 checkpoint（`external_path`）记录。 */
    private void markLost(String taskId, int version, String savepointPath, String checkpointPath) {
        String runId = "run_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        String now = Instant.now().toString();
        jdbcTemplate.update(
                """
                INSERT INTO sync_task_run (id, task_id, task_version, job_id, status, trigger,
                                           parallelism, queue_seq, savepoint_path, savepoint_trigger_id,
                                           message, created_at, started_at, ended_at, updated_at, switchover_id)
                VALUES (?, ?, ?, ?, 'FAILED', 'SUBMIT', 1, NULL, NULL, NULL, NULL, ?, ?, ?, ?, NULL)
                """,
                runId, taskId, version, JOB_ID, now, now, now, now);
        jdbcTemplate.update(
                "INSERT OR IGNORE INTO sync_run_lost (run_id, task_id, from_status, lost_at) VALUES (?,?,?,?)",
                runId, taskId, "RUNNING", now);
        if (savepointPath != null) {
            jdbcTemplate.update(
                    "INSERT INTO sync_task_savepoint (task_id, run_id, path, trigger_id, status, message, created_at) "
                            + "VALUES (?, ?, ?, NULL, 'ACTIVE', NULL, ?)",
                    taskId, runId, savepointPath, now);
        }
        if (checkpointPath != null) {
            jdbcTemplate.update(
                    "INSERT INTO sync_run_checkpoint (run_id, task_id, completed, failed, restored, "
                            + "in_progress, total, last_id, last_size_bytes, last_duration_ms, last_at, "
                            + "external_path, collected_at) VALUES (?, ?, 5, 0, 0, 0, 5, 7, 1024, 120, ?, ?, ?)",
                    runId, taskId, now, checkpointPath, now);
        }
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
        payload.put("name", "恢复会话-" + UUID.randomUUID());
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
