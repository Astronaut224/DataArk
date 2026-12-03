package com.dataark.server.task.run;

import com.dataark.server.testsupport.TestServerIds;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.dataark.engine.flink.ClusterOverview;
import com.dataark.engine.flink.FlinkRestClient;
import com.dataark.engine.flink.JobStatus;
import com.dataark.server.task.engine.CdcEngineClient;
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
 * 运行状态自动收敛（B18，ADR-0027）。
 *
 * <p>要证明的核心是一句运维话：**作业在集群侧挂了，平台必须自己知道**。
 * 具体三类：
 * <ol>
 *   <li>Flink 侧失败/取消 → 平台状态跟上，且失败留痕（审计里有 TASK_RUN_FAILED）；</li>
 *   <li>终态运行不再查询 Flink（否则巡检会随历史记录增长越来越慢）；</li>
 *   <li>停止时没等到的保存点路径，巡检凭 triggerId 补回来（B14 的"稍后可见"落地）。</li>
 * </ol>
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class RunStatusConvergenceTest {

    private static final String JOB_ID = "a".repeat(32);

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private TaskRunService runService;

    @Autowired
    private RunStatusScheduler scheduler;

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
        jdbcTemplate.update("DELETE FROM sync_audit_log");
    }

    @Test
    @DisplayName("Flink 侧失败 → 平台自动收敛为 FAILED，并写一条失败审计")
    void convergesToFailedWithAudit() throws Exception {
        String runId = submit();
        // 平台以为在跑，Flink 说失败了（模拟半夜挂掉、没人点刷新）
        when(engineClient.status(JOB_ID))
                .thenReturn(new JobStatus(JOB_ID, "订单同步", "FAILED", Instant.now(), Instant.now()));

        // 库里可能还有其它测试遗留的活跃 run，所以只断言"至少收敛了一个"，
        // 真正关心的是**本次这个 run** 的状态与审计
        int changed = runService.reconcileActiveStates();
        assertThat(changed).as("应有运行状态发生变化").isGreaterThanOrEqualTo(1);

        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .get("/api/v1/runs/" + runId))
                .andExpect(jsonPath("$.data.status").value("FAILED"))
                .andExpect(jsonPath("$.data.message").value(
                        org.hamcrest.Matchers.containsString("Flink 状态")));

        Integer audited = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM sync_audit_log WHERE action='TASK_RUN_FAILED' AND object_id=?",
                Integer.class, runId);
        assertThat(audited).as("作业自己失败必须在审计里留痕").isEqualTo(1);
    }

    @Test
    @DisplayName("重复巡检不会重复写失败审计（只有状态变化那次才记）")
    void doesNotRepeatFailureAudit() throws Exception {
        submit();
        when(engineClient.status(JOB_ID))
                .thenReturn(new JobStatus(JOB_ID, "订单同步", "FAILED", Instant.now(), Instant.now()));

        runService.reconcileActiveStates();
        runService.reconcileActiveStates();
        runService.reconcileActiveStates();

        Integer audited = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM sync_audit_log WHERE action='TASK_RUN_FAILED'",
                Integer.class);
        assertThat(audited).isEqualTo(1);
    }

    @Test
    @DisplayName("终态运行不再查询 Flink（巡检成本不随历史记录增长）")
    void skipsTerminalRuns() throws Exception {
        submit();
        when(engineClient.status(JOB_ID))
                .thenReturn(new JobStatus(JOB_ID, "订单同步", "FINISHED", Instant.now(), Instant.now()));
        runService.reconcileActiveStates();

        // 已收敛为终态：再巡检不应**再查这个 job**。
        // 注意不能断言 never().status(anyString())：共享库里有其它测试遗留的活跃 run，
        // 它们被巡检是正常的（断言过宽会变成脆弱测试）
        org.mockito.Mockito.clearInvocations(engineClient);
        runService.reconcileActiveStates();
        verify(engineClient, never()).status(JOB_ID);
    }

    @Test
    @DisplayName("停止时只拿到 triggerId：巡检凭它把保存点路径补回来")
    void resolvesPendingSavepoint() throws Exception {
        String runId = submit();
        String triggerId = "d".repeat(32);
        String produced = "hdfs://nn:8020/flink/savepoints/savepoint-77aa";
        when(engineClient.stop(JOB_ID)).thenReturn(
                new CdcEngineClient.StopResult(triggerId, null, null, true));

        mockMvc.perform(post("/api/v1/runs/" + runId + "/stop"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.savepointTriggerId").value(triggerId))
                .andExpect(jsonPath("$.data.savepointPath").doesNotExist());

        // 下一轮巡检：Flink 报告保存点完成
        when(engineClient.savepointOperation(JOB_ID, triggerId)).thenReturn(
                new FlinkRestClient.SavepointOperation("COMPLETED", produced, null));
        when(engineClient.status(JOB_ID))
                .thenReturn(new JobStatus(JOB_ID, "订单同步", "FINISHED", Instant.now(), Instant.now()));

        runService.reconcileActiveStates();

        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .get("/api/v1/runs/" + runId))
                .andExpect(jsonPath("$.data.savepointPath").value(produced))
                .andExpect(jsonPath("$.data.message").value(
                        org.hamcrest.Matchers.containsString(produced)));
        Integer audited = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM sync_audit_log WHERE action='TASK_SAVEPOINT_READY'",
                Integer.class);
        assertThat(audited).isEqualTo(1);
    }

    @Test
    @DisplayName("保存点失败：原因写进消息并留痕，但不把 run 判死（作业是否停了由 Flink 决定）")
    void savepointFailureIsReportedNotFatal() throws Exception {
        String runId = submit();
        String triggerId = "e".repeat(32);
        when(engineClient.stop(JOB_ID)).thenReturn(
                new CdcEngineClient.StopResult(triggerId, null, null, true));
        mockMvc.perform(post("/api/v1/runs/" + runId + "/stop")).andExpect(status().isOk());

        when(engineClient.savepointOperation(JOB_ID, triggerId)).thenReturn(
                new FlinkRestClient.SavepointOperation("COMPLETED", null, "磁盘写满"));
        when(engineClient.status(JOB_ID))
                .thenReturn(new JobStatus(JOB_ID, "订单同步", "FINISHED", Instant.now(), Instant.now()));
        runService.reconcileActiveStates();

        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .get("/api/v1/runs/" + runId))
                .andExpect(jsonPath("$.data.message").value(
                        org.hamcrest.Matchers.containsString("保存点失败")))
                .andExpect(jsonPath("$.data.message").value(
                        org.hamcrest.Matchers.containsString("磁盘写满")));
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM sync_audit_log WHERE action='TASK_SAVEPOINT_FAILED'",
                Integer.class)).isEqualTo(1);
    }

    @Test
    @DisplayName("查询 Flink 抛异常：巡检不崩溃，状态保持不变（等下一轮）")
    void engineErrorDoesNotBreakPolling() throws Exception {
        String runId = submit();
        when(engineClient.status(JOB_ID)).thenThrow(new IllegalStateException("连接被拒绝"));

        int changed = runService.reconcileActiveStates();
        assertThat(changed).isZero();
        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .get("/api/v1/runs/" + runId))
                .andExpect(jsonPath("$.data.status").value("RUNNING"));
    }

    @Test
    @DisplayName("巡检开关关闭时不发任何 Flink 请求")
    void schedulerRespectsDisabledSwitch() {
        // 组件顺序：flinkCdcHome, flinkHome, flinkRestUrl, jars, clientOptions,
        // submitTimeoutSeconds, savepointDirectory, savepointWaitSeconds,
        // statusPollSeconds, statusPollEnabled, queueEnabled, queueIntervalSeconds,
        // slotBudget, maxParallelismPerTask
        RunStatusScheduler disabled = new RunStatusScheduler(runService, engineClient, false);
        disabled.tick();
        verify(engineClient, never()).status(anyString());
    }

    @Test
    @DisplayName("调度器 tick 正常推进并把状态收敛（真实入口，不只是直接调 service）")
    void schedulerConverges() throws Exception {
        String runId = submit();
        when(engineClient.status(JOB_ID))
                .thenReturn(new JobStatus(JOB_ID, "订单同步", "CANCELED", Instant.now(), Instant.now()));

        scheduler.tick();

        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .get("/api/v1/runs/" + runId))
                .andExpect(jsonPath("$.data.status").value("CANCELED"));
    }

    @Test
    @DisplayName("作业崩溃重启：status 仍是 RUNNING，但 flinkState=RESTARTING 且消息带异常根因（不用登服务器翻日志）")
    void restartingSurfacesRootCause() throws Exception {
        String runId = submit();
        when(engineClient.status(JOB_ID))
                .thenReturn(new JobStatus(JOB_ID, "订单同步", "RESTARTING", Instant.now(), Instant.now()));
        when(engineClient.jobRootCause(JOB_ID)).thenReturn(java.util.Optional.of(
                "java.sql.SQLSyntaxErrorException: Access denied; you need REPLICATION CLIENT"));

        runService.reconcileActiveStates();

        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .get("/api/v1/runs/" + runId))
                .andExpect(jsonPath("$.data.status").value("RUNNING"))
                .andExpect(jsonPath("$.data.flinkState").value("RESTARTING"))
                .andExpect(jsonPath("$.data.message").value(
                        org.hamcrest.Matchers.containsString("重启中")))
                .andExpect(jsonPath("$.data.message").value(
                        org.hamcrest.Matchers.containsString("REPLICATION CLIENT")));
    }

    // ------------------------------------------------------------------ 强制取消
    @Test
    @DisplayName("STOPPING 中：停止仍是 409（不重复要保存点），但强制取消可用且真正下发到 Flink")
    void forceCancelWorksWhileStopping() throws Exception {
        String runId = submit();
        // 模拟现场：保存点失败后停在 STOPPING
        jdbcTemplate.update("UPDATE sync_task_run SET status='STOPPING' WHERE id=?", runId);

        mockMvc.perform(post("/api/v1/runs/" + runId + "/stop"))
                .andExpect(status().isConflict());

        mockMvc.perform(post("/api/v1/runs/" + runId + "/cancel"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("STOPPING"));

        // 关键：没有再去要保存点，而是直接取消作业
        verify(engineClient).cancel(JOB_ID);
        verify(engineClient, never()).stop(anyString());

        when(engineClient.status(JOB_ID))
                .thenReturn(new JobStatus(JOB_ID, "订单同步", "CANCELED", Instant.now(), Instant.now()));
        runService.reconcileActiveStates();
        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .get("/api/v1/runs/" + runId))
                .andExpect(jsonPath("$.data.status").value("CANCELED"));
    }

    @Test
    @DisplayName("强制取消时作业已不在 Flink（404）→ 直接收敛为 CANCELED，不再干等超时")
    void forceCancelConvergesWhenJobGone() throws Exception {
        String runId = submit();
        jdbcTemplate.update("UPDATE sync_task_run SET status='STOPPING' WHERE id=?", runId);
        doThrow(new com.dataark.engine.flink.EngineException("Flink 返回 HTTP 404", 404, null))
                .when(engineClient).cancel(JOB_ID);

        mockMvc.perform(post("/api/v1/runs/" + runId + "/cancel"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("CANCELED"))
                .andExpect(jsonPath("$.data.message").value(
                        org.hamcrest.Matchers.containsString("已不存在")));
    }

    // ------------------------------------------------------------------ 工具

    private String submit() throws Exception {
        String taskId = createTask();
        MvcResult result = mockMvc.perform(post("/api/v1/tasks/" + taskId + "/submit"))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString())
                .path("data").path("id").asText();
    }

    @Test
    @DisplayName("作业在 Flink 中已不存在（404）→ 收敛为 FAILED，不能继续谎报 RUNNING")
    void convergesToFailedWhenJobIsGone() throws Exception {
        String runId = submit();
        // 模拟 JobManager 被重建：Flink 侧彻底没有这个作业，REST 返回 404
        when(engineClient.status(JOB_ID)).thenThrow(
                new com.dataark.engine.flink.EngineException("查询作业状态失败：Flink 返回 HTTP 404", 404, null));

        int changed = runService.reconcileActiveStates();
        assertThat(changed).as("作业不存在也应视为状态变化").isGreaterThanOrEqualTo(1);

        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .get("/api/v1/runs/" + runId))
                .andExpect(jsonPath("$.data.status").value("FAILED"))
                .andExpect(jsonPath("$.data.message").value(
                        org.hamcrest.Matchers.containsString("作业在 Flink 中已不存在")));

        Integer audited = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM sync_audit_log WHERE action='TASK_RUN_LOST' AND object_id=?",
                Integer.class, runId);
        assertThat(audited).as("作业丢失必须留痕").isEqualTo(1);
    }

    @Test
    @DisplayName("STOPPING 超过阈值仍未收敛 → 判为 FAILED，避免任务被永久锁死")
    void stoppingTimeoutConvergesToFailed() throws Exception {
        String runId = submit();

        // 把这条 run 手工改成"很久以前就在 STOPPING"，模拟保存点失败后的死锁状态
        // 直接写一条"很久以前发起的停止"审计：STOPPING 超时的判据是它，
        // 不能用 updated_at（每轮保存点解析都会刷新，超时永不成立）
        jdbcTemplate.update(
                "INSERT INTO sync_audit_log (actor, action, object_type, object_id, result, detail, created_at)"
                        + " VALUES ('tester', 'TASK_STOP', 'task_run', ?, 'SUCCESS', 'test', ?)",
                runId, Instant.now().minus(java.time.Duration.ofMinutes(30)).toString());
        jdbcTemplate.update("UPDATE sync_task_run SET status='STOPPING' WHERE id=?", runId);

        // Flink 侧作业也没了，巡检应当收敛
        when(engineClient.status(JOB_ID)).thenThrow(
                new com.dataark.engine.flink.EngineException("Flink 返回 HTTP 404", 404, null));
        runService.reconcileActiveStates();

        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .get("/api/v1/runs/" + runId))
                .andExpect(jsonPath("$.data.status").value("FAILED"));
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
        payload.put("name", "巡检-" + UUID.randomUUID());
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
