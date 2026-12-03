package com.dataark.server.switchover;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.dataark.engine.flink.ClusterOverview;
import com.dataark.engine.flink.JobStatus;
import com.dataark.server.task.engine.CdcEngineClient;
import com.dataark.server.task.run.TaskRunService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * 配置升级「先起后停」切换（B04，ADR-0036）。
 *
 * <p>这个功能的价值全在**方向性**上，所以测试重点不是"顺利时能走完"，而是：
 * <ol>
 *   <li>新作业起来之前、之后，旧作业都**不许**被停（停了就是空窗）；</li>
 *   <li>新作业任何失败 → 中止切换，旧作业继续跑（宁可切换失败，不可断流）；</li>
 *   <li>只有"旧作业已经在停但停不干净"才是 FAILED（两个都在写，必须人工）；</li>
 *   <li>没有 sequence 列的任务直接拒绝——并发写没有版本保护会回退数据（ADR-0013/0014）。</li>
 * </ol>
 *
 * <p>巡检由测试**显式**调用 {@code service.tick()}，并关闭定时器，避免 10 秒定时任务插入造成不稳定；
 * settle 窗口与旧作业停止截止时间通过直接改库里的时间戳来推进（状态机本来就是按落库时间判定的）。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@MockitoSettings(strictness = Strictness.LENIENT)
@TestPropertySource(properties = {
        "dataark.switchover.enabled=false",
        "dataark.engine.status-poll-enabled=false"
})
class SwitchoverApiTest {

    private static final String OLD_JOB = "a".repeat(32);
    private static final String NEW_JOB = "b".repeat(32);
    private static final String SAVEPOINT = "file:///tmp/dataark-switchover/savepoint-1";

    private static final AtomicInteger SERVER_ID_SEQ = new AtomicInteger(26000);

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private SwitchoverService switchoverService;

    @Autowired
    private TaskRunService runService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @MockitoBean
    private CdcEngineClient engineClient;

    @BeforeEach
    void stubEngine() {
        when(engineClient.configured()).thenReturn(true);
        when(engineClient.clusterOverview()).thenReturn(new ClusterOverview(8, 16, 16, 0, "1.20.1"));
        // 第一次提交 = 旧作业；第二次 = 切换产生的新作业
        when(engineClient.submit(any(Path.class), nullable(String.class)))
                .thenReturn(new CdcEngineClient.SubmittedJob(OLD_JOB, "submitted old"))
                .thenReturn(new CdcEngineClient.SubmittedJob(NEW_JOB, "submitted new"));
        when(engineClient.status(anyString()))
                .thenReturn(new JobStatus(OLD_JOB, "订单同步", "RUNNING", Instant.now(), null));
        when(engineClient.stop(anyString()))
                .thenReturn(new CdcEngineClient.StopResult("9".repeat(32), SAVEPOINT, null, false));
    }

    // ------------------------------------------------------------------ 正常路径

    @Test
    @DisplayName("创建切换不启动任何作业（启动第二个写作业必须再确认一次）")
    void createIsSideEffectFree() throws Exception {
        String taskId = runningTaskWithNewVersion("b04-create");

        mockMvc.perform(post("/api/v1/tasks/" + taskId + "/switchovers")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"settleSeconds\":120}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.status").value("PENDING"))
                .andExpect(jsonPath("$.data.active").value(true))
                .andExpect(jsonPath("$.data.message").value(
                        org.hamcrest.Matchers.containsString("确认前不产生任何副作用")));

        verify(engineClient, never()).stop(anyString());
        // 只有旧作业那一次提交
        assertThat(activeRuns(taskId)).isEqualTo(1);
    }

    @Test
    @DisplayName("确认后启动新版本，旧作业继续运行（此刻不许停它）")
    void confirmStartsNewWhileOldKeepsRunning() throws Exception {
        String taskId = runningTaskWithNewVersion("b04-both");
        String switchoverId = createSwitchover(taskId, 120);

        mockMvc.perform(post("/api/v1/switchovers/" + switchoverId + "/confirm"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("RUNNING_BOTH"))
                .andExpect(jsonPath("$.data.newRunId").isNotEmpty());

        assertThat(activeRuns(taskId)).as("切换期间应有两个活跃 run").isEqualTo(2);
        // 顺序保证：新作业已 RUNNING，但仍未停旧作业
        verify(engineClient, never()).stop(anyString());
    }

    @Test
    @DisplayName("settle 到点才停旧作业；旧作业收敛后切换成功并清掉标记")
    void settleElapsedStopsOldThenSucceeds() throws Exception {
        String taskId = runningTaskWithNewVersion("b04-settle");
        String switchoverId = createSwitchover(taskId, 120);
        String newRunId = confirm(switchoverId);

        // 未到 settle：tick 不动旧作业
        switchoverService.tick();
        verify(engineClient, never()).stop(anyString());

        // 把 settle 时间推到过去（状态机按落库时间判定）
        jdbcTemplate.update("UPDATE sync_task_switchover SET settle_until = ? WHERE id = ?",
                Instant.now().minusSeconds(5).toString(), switchoverId);
        switchoverService.tick();

        verify(engineClient).stop(OLD_JOB);
        mockMvc.perform(get("/api/v1/switchovers/" + switchoverId))
                .andExpect(jsonPath("$.data.status").value("DRAINING_OLD"));

        // 旧作业收敛为 STOPPED（B02 的巡检做这件事，这里显式调用）
        when(engineClient.status(OLD_JOB))
                .thenReturn(new JobStatus(OLD_JOB, "订单同步", "FINISHED", Instant.now(), Instant.now()));
        runService.reconcileActiveStates();
        switchoverService.tick();

        mockMvc.perform(get("/api/v1/switchovers/" + switchoverId))
                .andExpect(jsonPath("$.data.status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.data.active").value(false));
        assertThat(markerOf(newRunId)).as("切换完成后新 run 应变成普通活跃 run").isNull();
        assertThat(activeRuns(taskId)).isEqualTo(1);
    }

    // ------------------------------------------------------------------ 失败必须回到旧作业

    @Test
    @DisplayName("新作业提交失败 → 中止切换，旧作业继续跑（不许断流）")
    void newSubmitFailureAbortsAndKeepsOldRunning() throws Exception {
        String taskId = runningTaskWithNewVersion("b04-newfail");
        // 旧作业已经提交过了，这里让**后续**提交直接失败（新作业起不来）
        when(engineClient.submit(any(Path.class), nullable(String.class)))
                .thenThrow(new RuntimeException("提交被拒绝：boom"));

        String switchoverId = createSwitchover(taskId, 120);
        mockMvc.perform(post("/api/v1/switchovers/" + switchoverId + "/confirm"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("ABORTED"))
                .andExpect(jsonPath("$.data.message").value(
                        org.hamcrest.Matchers.containsString("旧作业未受影响")));

        verify(engineClient, never()).stop(anyString());
        assertThat(activeRuns(taskId)).as("旧作业必须还在运行").isEqualTo(1);
    }

    @Test
    @DisplayName("取消切换：停新作业、旧作业继续同步")
    void cancelBeforeSettleStopsNewAndKeepsOld() throws Exception {
        String taskId = runningTaskWithNewVersion("b04-cancel");
        String switchoverId = createSwitchover(taskId, 120);
        String newRunId = confirm(switchoverId);

        mockMvc.perform(post("/api/v1/switchovers/" + switchoverId + "/cancel"))
                .andExpect(status().isOk());
        verify(engineClient).cancel(NEW_JOB);
        verify(engineClient, never()).stop(anyString());

        // 新作业收敛为 CANCELED，切换才能判定中止
        when(engineClient.status(NEW_JOB))
                .thenReturn(new JobStatus(NEW_JOB, "订单同步", "CANCELED", Instant.now(), Instant.now()));
        runService.reconcileActiveStates();
        switchoverService.tick();

        mockMvc.perform(get("/api/v1/switchovers/" + switchoverId))
                .andExpect(jsonPath("$.data.status").value("ABORTED"))
                .andExpect(jsonPath("$.data.message").value(
                        org.hamcrest.Matchers.containsString("旧作业继续同步")));
        assertThat(markerOf(newRunId)).isNull();
        assertThat(activeRuns(taskId)).isEqualTo(1);
    }

    @Test
    @DisplayName("旧作业已在停止中时拒绝取消（否则两个作业都停 = 断流）")
    void cancelRefusedWhileDrainingOld() throws Exception {
        String taskId = runningTaskWithNewVersion("b04-refuse-cancel");
        String switchoverId = createSwitchover(taskId, 120);
        confirm(switchoverId);
        jdbcTemplate.update("UPDATE sync_task_switchover SET settle_until = ? WHERE id = ?",
                Instant.now().minusSeconds(5).toString(), switchoverId);
        switchoverService.tick();

        mockMvc.perform(post("/api/v1/switchovers/" + switchoverId + "/cancel"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("两个作业都停下")));
    }

    @Test
    @DisplayName("旧作业超时未停净 → FAILED 并明确要求人工（两个作业同时在跑）")
    void oldStopTimeoutFailsLoudly() throws Exception {
        String taskId = runningTaskWithNewVersion("b04-timeout");
        String switchoverId = createSwitchover(taskId, 120);
        confirm(switchoverId);
        jdbcTemplate.update("UPDATE sync_task_switchover SET settle_until = ? WHERE id = ?",
                Instant.now().minusSeconds(5).toString(), switchoverId);
        switchoverService.tick();

        // 旧作业还没停：把截止时间推到过去
        jdbcTemplate.update("UPDATE sync_task_switchover SET old_stop_deadline = ? WHERE id = ?",
                Instant.now().minusSeconds(5).toString(), switchoverId);
        switchoverService.tick();

        mockMvc.perform(get("/api/v1/switchovers/" + switchoverId))
                .andExpect(jsonPath("$.data.status").value("FAILED"))
                .andExpect(jsonPath("$.data.message").value(
                        org.hamcrest.Matchers.containsString("请人工处理")));
        assertThat(activeRuns(taskId)).isEqualTo(2);
    }

    // ------------------------------------------------------------------ 前置校验

    @Test
    @DisplayName("未配置 sequence 列 → 拒绝，并给出「配 sequence」或「仍用先停再起」两条出路")
    void rejectsTaskWithoutSequence() throws Exception {
        String taskId = taskWithRun("b04-no-seq", null);
        updateTask(taskId, "b04-no-seq-v2");

        mockMvc.perform(post("/api/v1/tasks/" + taskId + "/switchovers")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.allOf(
                        org.hamcrest.Matchers.containsString("sequence 列"),
                        org.hamcrest.Matchers.containsString("先停再起"))));
    }

    @Test
    @DisplayName("当前版本不高于运行中的版本 → 拒绝（切换没有意义）")
    void rejectsWhenCurrentVersionNotNewer() throws Exception {
        String taskId = taskWithRun("b04-same-version", "ver");

        mockMvc.perform(post("/api/v1/tasks/" + taskId + "/switchovers")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("先修改任务配置")));
    }

    @Test
    @DisplayName("没有运行中的作业 → 拒绝并提示直接提交（不需要切换）")
    void rejectsWhenNoActiveRun() throws Exception {
        String taskId = taskWithRun("b04-no-run", "ver");
        // 停掉旧作业，制造「没有活跃 run」的状态
        String runId = onlyRunId(taskId);
        mockMvc.perform(post("/api/v1/runs/" + runId + "/cancel")).andExpect(status().isOk());
        when(engineClient.status(OLD_JOB))
                .thenReturn(new JobStatus(OLD_JOB, "订单同步", "CANCELED", Instant.now(), Instant.now()));
        runService.reconcileActiveStates();
        updateTask(taskId, "b04-no-run-v2");

        mockMvc.perform(post("/api/v1/tasks/" + taskId + "/switchovers")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("没有运行中的作业")));
    }

    @Test
    @DisplayName("同一任务同时只允许一条进行中的切换")
    void rejectsSecondActiveSwitchover() throws Exception {
        String taskId = runningTaskWithNewVersion("b04-second");
        createSwitchover(taskId, 120);

        mockMvc.perform(post("/api/v1/tasks/" + taskId + "/switchovers")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("已有进行中的切换")));
    }

    @Test
    @DisplayName("数据库层不变量：普通活跃 run 仍每任务唯一；切换标记才是并存例外")
    void databaseStillEnforcesOneNormalActiveRun() throws Exception {
        String taskId = taskWithRun("b04-db-unique", "ver");
        String now = Instant.now().toString();

        // 再插一条「普通」活跃 run：原约束仍生效（服务层之外的兜底）。
        // 注意：SQLite 的唯一冲突没有 SQL state，Spring 会包成 UncategorizedSQLException，
        // 所以断言消息而不是异常子类（这正是 B06 要把 "唯一冲突→409" 单独翻译的原因）。
        assertThatThrownBy(() -> jdbcTemplate.update("""
                        INSERT INTO sync_task_run
                            (id, task_id, task_version, status, trigger, parallelism, created_at, updated_at)
                        VALUES (?, ?, ?, 'RUNNING', 'SUBMIT', 1, ?, ?)
                        """, "run_dup_normal", taskId, 1, now, now))
                .as("两个普通活跃 run 必须被唯一索引拦住")
                .isInstanceOf(org.springframework.dao.DataAccessException.class)
                .hasMessageContaining("UNIQUE constraint failed");

        // 带切换标记的 run 才允许并存（这正是 V019 打开的「例外开关」）
        jdbcTemplate.update("""
                INSERT INTO sync_task_run
                    (id, task_id, task_version, status, trigger, parallelism, created_at, updated_at,
                     switchover_id)
                VALUES (?, ?, ?, 'RUNNING', 'SUBMIT', 1, ?, ?, ?)
                """, "run_marked", taskId, 2, now, now, "sw_manual_test");

        assertThat(activeRuns(taskId)).isEqualTo(2);
        jdbcTemplate.update("DELETE FROM sync_task_run WHERE id = 'run_marked'");
    }

    // ------------------------------------------------------------------ 工具

    /** 建任务 → 跑起旧作业（v1）→ 改成 v2。 */
    private String runningTaskWithNewVersion(String prefix) throws Exception {
        String taskId = taskWithRun(prefix, "ver");
        updateTask(taskId, prefix + "-v2");
        clearInvocations(engineClient);
        return taskId;
    }

    private String taskWithRun(String prefix, String sequenceColumn) throws Exception {
        String taskId = createTask(prefix + "-" + UUID.randomUUID(), sequenceColumn);
        mockMvc.perform(post("/api/v1/tasks/" + taskId + "/submit"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.status").value("RUNNING"));
        return taskId;
    }

    private String createSwitchover(String taskId, int settleSeconds) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/tasks/" + taskId + "/switchovers")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"settleSeconds\":" + settleSeconds + "}"))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString())
                .path("data").path("id").asText();
    }

    private String confirm(String switchoverId) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/switchovers/" + switchoverId + "/confirm"))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString())
                .path("data").path("newRunId").asText();
    }

    private int activeRuns(String taskId) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM sync_task_run WHERE task_id = ? AND status IN"
                        + " ('QUEUED','SUBMITTING','RUNNING','STOPPING')", Integer.class, taskId);
        return count == null ? 0 : count;
    }

    private String onlyRunId(String taskId) {
        return jdbcTemplate.queryForObject(
                "SELECT id FROM sync_task_run WHERE task_id = ? ORDER BY created_at DESC LIMIT 1",
                String.class, taskId);
    }

    private String markerOf(String runId) {
        return jdbcTemplate.queryForObject(
                "SELECT switchover_id FROM sync_task_run WHERE id = ?", String.class, runId);
    }

    private String createTask(String name, String sequenceColumn) throws Exception {
        String sourceId = createDatasource("mysql", "MYSQL", "demo");
        String sinkId = createDatasource("doris", "DORIS", "ods");
        MvcResult result = mockMvc.perform(post("/api/v1/tasks")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                taskPayload(name, sourceId, sinkId, sequenceColumn))))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString())
                .path("data").path("id").asText();
    }

    private void updateTask(String taskId, String newName) throws Exception {
        var task = objectMapper.readTree(
                mockMvc.perform(get("/api/v1/tasks/" + taskId)).andReturn()
                        .getResponse().getContentAsString()).path("data");
        // 任务视图把数据源嵌成 source/sink 对象，flat 字段只在请求体里
        Map<String, Object> payload = taskPayload(newName,
                task.path("source").path("id").asText(), task.path("sink").path("id").asText(),
                task.path("sequenceColumn").isMissingNode() || task.path("sequenceColumn").isNull()
                        ? null : task.path("sequenceColumn").asText());
        payload.put("serverId", task.path("serverId").asText());
        mockMvc.perform(put("/api/v1/tasks/" + taskId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.currentVersion").value(2));
    }

    private Map<String, Object> taskPayload(String name, String sourceId, String sinkId,
                                            String sequenceColumn) {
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
        return payload;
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
        payload.put("password", "B04#Test-1");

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
