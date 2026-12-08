package com.dataark.server.recovery;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.dataark.engine.flink.ClusterOverview;
import com.dataark.engine.flink.EngineException;
import com.dataark.server.task.engine.CdcEngineClient;
import com.dataark.server.testsupport.TestServerIds;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.time.Instant;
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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * 作业恢复候选查询（ADR-0057 / B69 第一块）。
 *
 * <p>这块只做两件事：**把「作业被 Flink 弄丢」落成结构化事实**，以及**把候选与恢复源算出来**。
 * 所以测试重点不是接口能不能返回 200，而是那五个过滤条件各自真的挡住了什么：
 * <ol>
 *   <li>用户主动停止的（`STOPPING`）不能被救活；</li>
 *   <li>切换中的 run 交给切换状态机，不进批量；</li>
 *   <li>已经恢复过（有更新的 run）的旧丢失不重复出现；</li>
 *   <li>任务当前有活跃/排队 run 时不制造第二条；</li>
 *   <li>恢复源按 checkpoint → 同版本保存点 → 无 的顺序判定。</li>
 * </ol>
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class RecoveryCandidateApiTest {

    private static final String JOB_ID = "d".repeat(32);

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
    }

    @Test
    @DisplayName("巡检拿到 404 → 落 LOST 标记，并作为候选出现（无恢复源 → NEED_DECISION）")
    void marksLostAndListsCandidate() throws Exception {
        String taskId = createTask();
        String runId = submitRun(taskId);
        loseJob();

        mockMvc.perform(post("/api/v1/runs/" + runId + "/refresh")).andExpect(status().isOk());

        // 标记必须落库，且记录的是「丢之前是 RUNNING」
        Map<String, Object> lost = jdbcTemplate.queryForMap(
                "SELECT from_status FROM sync_run_lost WHERE run_id = ?", runId);
        assertThat(lost.get("from_status")).isEqualTo("RUNNING");

        JsonNode candidate = candidateOf(taskId);
        assertThat(candidate).as("丢了的 run 应该出现在候选里").isNotNull();
        assertThat(candidate.path("source").asText()).isEqualTo("NONE");
        assertThat(candidate.path("recommendedAction").asText()).isEqualTo("NEED_DECISION");
        assertThat(candidate.path("lostRunId").asText()).isEqualTo(runId);
        assertThat(candidate.path("lostFromStatus").asText()).isEqualTo("RUNNING");
    }

    @Test
    @DisplayName("有同版本保存点 → SAVEPOINT；版本不同则不用它（拿旧映射恢复是赌）")
    void usesSavepointOnlyForSameVersion() throws Exception {
        String taskId = createTask();
        String runId = submitRun(taskId);
        String path = "hdfs://nn:8020/flink/sp/savepoint-recover-1";
        insertSavepoint(taskId, runId, path, "ACTIVE");
        loseJob();
        mockMvc.perform(post("/api/v1/runs/" + runId + "/refresh")).andExpect(status().isOk());

        JsonNode candidate = candidateOf(taskId);
        assertThat(candidate.path("source").asText()).isEqualTo("SAVEPOINT");
        assertThat(candidate.path("sourcePath").asText()).isEqualTo(path);
        assertThat(candidate.path("recommendedAction").asText()).isEqualTo("RESUME_FROM_SOURCE");

        // 把任务升到 v2：保存点来自 v1，不能再拿来恢复
        jdbcTemplate.update("UPDATE sync_task SET current_version = current_version + 1 WHERE id = ?", taskId);
        JsonNode drifted = candidateOf(taskId);
        assertThat(drifted.path("source").asText()).as("版本不一致时不能用旧保存点").isEqualTo("NONE");
        assertThat(drifted.path("recommendedAction").asText()).isEqualTo("NEED_DECISION");
        assertThat(drifted.path("versionChanged").asBoolean()).isTrue();
    }

    @Test
    @DisplayName("checkpoint 与保存点都有时优先 checkpoint")
    void prefersCheckpoint() throws Exception {
        String taskId = createTask();
        String runId = submitRun(taskId);
        String checkpoint = "file:///data/dataark/checkpoints/" + JOB_ID + "/chk-7";
        insertSavepoint(taskId, runId, "hdfs://nn:8020/flink/sp/savepoint-x", "ACTIVE");
        insertCheckpoint(runId, taskId, checkpoint);
        loseJob();
        mockMvc.perform(post("/api/v1/runs/" + runId + "/refresh")).andExpect(status().isOk());

        JsonNode candidate = candidateOf(taskId);
        assertThat(candidate.path("source").asText()).isEqualTo("CHECKPOINT");
        assertThat(candidate.path("sourcePath").asText()).isEqualTo(checkpoint);
        assertThat(candidate.path("notes").toString()).contains("集群解析");
    }

    @Test
    @DisplayName("用户主动停止后作业才消失（STOPPING）→ 不出现，不能把「我要停」变成「帮你起」")
    void doesNotResurrectUserStoppedTask() throws Exception {
        String taskId = createTask();
        String runId = insertRun(taskId, 1, "FAILED", null);

        markLost(runId, taskId, "STOPPING");

        assertThat(candidateOf(taskId)).as("主动停止的不能进候选").isNull();
    }

    @Test
    @DisplayName("切换中的 run 不进候选（交给切换状态机，避免与「旧作业仍在跑」打架）")
    void excludesSwitchoverRuns() throws Exception {
        String taskId = createTask();
        String runId = insertRun(taskId, 1, "FAILED", "sw_" + UUID.randomUUID());

        markLost(runId, taskId, "RUNNING");

        assertThat(candidateOf(taskId)).isNull();
    }

    @Test
    @DisplayName("已经恢复过（有更新的 run）时，旧的丢失不再出现")
    void hidesOlderLostRunOnceNewerRunExists() throws Exception {
        String taskId = createTask();
        String older = insertRun(taskId, 1, "FAILED", null);
        markLost(older, taskId, "RUNNING");
        String newer = insertRun(taskId, 1, "RUNNING", null);

        assertThat(candidateOf(taskId)).as("更新的 run 顶掉旧候选，避免重复恢复").isNull();
        assertThat(older).isNotEqualTo(newer);
    }

    @Test
    @DisplayName("真正恢复过一次之后，候选自然消失（任务已有活跃 run）")
    void candidateDisappearsAfterResubmit() throws Exception {
        String taskId = createTask();
        String first = submitRun(taskId);
        loseJob();
        mockMvc.perform(post("/api/v1/runs/" + first + "/refresh")).andExpect(status().isOk());
        assertThat(candidateOf(taskId)).isNotNull();

        // 模拟人已经手工点了一次启动
        submitRun(taskId);

        assertThat(candidateOf(taskId)).as("已有活跃 run 时不应重复出现在候选").isNull();
    }

    @Test
    @DisplayName("标记幂等：同一 run 重复判定不报错，也不改写首次丢失时刻")
    void markingIsIdempotent() throws Exception {
        String taskId = createTask();
        String runId = insertRun(taskId, 1, "FAILED", null);
        markLost(runId, taskId, "RUNNING");

        String firstLostAt = jdbcTemplate.queryForObject(
                "SELECT lost_at FROM sync_run_lost WHERE run_id = ?", String.class, runId);
        // 再写一次（模拟巡检重复判定），不应覆盖
        jdbcTemplate.update(
                "INSERT OR IGNORE INTO sync_run_lost (run_id, task_id, from_status, lost_at) VALUES (?,?,?,?)",
                runId, taskId, "RUNNING", Instant.parse("2030-01-01T00:00:00Z").toString());

        String after = jdbcTemplate.queryForObject(
                "SELECT lost_at FROM sync_run_lost WHERE run_id = ?", String.class, runId);
        assertThat(after).isEqualTo(firstLostAt);
    }

    // ------------------------------------------------------------------ helpers

    /** 取该任务的候选；没有则返回 null（按 taskId 过滤，避免被别的用例数据干扰）。 */
    private JsonNode candidateOf(String taskId) throws Exception {
        MvcResult result = mockMvc.perform(get("/api/v1/recovery/candidates"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode data = objectMapper.readTree(
                result.getResponse().getContentAsString()).path("data");
        for (JsonNode node : data) {
            if (taskId.equals(node.path("taskId").asText())) {
                return node;
            }
        }
        return null;
    }

    private void loseJob() {
        when(engineClient.status(JOB_ID))
                .thenThrow(new EngineException("Flink 中找不到该作业", 404, null));
    }

    private String submitRun(String taskId) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/tasks/" + taskId + "/submit"))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString())
                .path("data").path("id").asText();
    }

    /** 直接插一条 run：用于精确构造「人工点过停止」「切换中」「已有更新 run」等边角场景。 */
    private String insertRun(String taskId, int version, String runStatus, String switchoverId) {
        String runId = "run_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        String now = Instant.now().toString();
        jdbcTemplate.update(
                """
                INSERT INTO sync_task_run (id, task_id, task_version, job_id, status, trigger,
                                           parallelism, queue_seq, savepoint_path, savepoint_trigger_id,
                                           message, created_at, started_at, ended_at, updated_at, switchover_id)
                VALUES (?, ?, ?, ?, ?, 'SUBMIT', 1, NULL, NULL, NULL, NULL, ?, ?, NULL, ?, ?)
                """,
                runId, taskId, version, JOB_ID, runStatus, now, now, now, switchoverId);
        return runId;
    }

    private void markLost(String runId, String taskId, String fromStatus) {
        jdbcTemplate.update(
                "INSERT OR IGNORE INTO sync_run_lost (run_id, task_id, from_status, lost_at) VALUES (?,?,?,?)",
                runId, taskId, fromStatus, Instant.now().toString());
    }

    private void insertSavepoint(String taskId, String runId, String path, String status) {
        jdbcTemplate.update(
                "INSERT INTO sync_task_savepoint (task_id, run_id, path, trigger_id, status, message, created_at) "
                        + "VALUES (?, ?, ?, NULL, ?, NULL, ?)",
                taskId, runId, path, status, Instant.now().toString());
    }

    private void insertCheckpoint(String runId, String taskId, String externalPath) {
        jdbcTemplate.update(
                "INSERT INTO sync_run_checkpoint (run_id, task_id, completed, failed, restored, "
                        + "in_progress, total, last_id, last_size_bytes, last_duration_ms, last_at, "
                        + "external_path, collected_at) "
                        + "VALUES (?, ?, 5, 0, 0, 0, 5, 7, 1024, 120, ?, ?, ?)",
                runId, taskId, Instant.now().toString(), externalPath, Instant.now().toString());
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
        payload.put("name", "恢复候选-" + UUID.randomUUID());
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
