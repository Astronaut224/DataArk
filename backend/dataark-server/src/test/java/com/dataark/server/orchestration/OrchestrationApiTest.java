package com.dataark.server.orchestration;

import com.dataark.server.testsupport.TestServerIds;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.dataark.engine.flink.ClusterOverview;
import com.dataark.engine.flink.JobStatus;
import com.dataark.server.backfill.BackfillJobRecord;
import com.dataark.server.backfill.BackfillMode;
import com.dataark.server.backfill.BackfillRepository;
import com.dataark.server.backfill.BackfillService;
import com.dataark.server.backfill.BackfillStatus;
import com.dataark.server.backfill.dto.BackfillJobView;
import com.dataark.server.task.engine.CdcEngineClient;
import com.dataark.server.task.run.TaskRunService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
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
 * 「暂停实时 → 补数 → 恢复」编排（B18，ADR-0031）。
 *
 * <p>这个功能的价值全在**失败路径**上，所以测试重点不是"顺利时能走完"，而是：
 * <ol>
 *   <li>补数失败时，**实时同步必须被恢复**（补数没跑成可以重跑，同步静默断流不行）；</li>
 *   <li>恢复失败是最严重状态，要明确要求人工介入，且可以重试；</li>
 *   <li>创建不等于执行（PENDING 不发任何请求），避免误触就停生产；</li>
 *   <li>推进幂等：反复巡检不能创建第二个补数。</li>
 * </ol>
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class OrchestrationApiTest {

    private static final String JOB_ID = "c".repeat(32);
    private static final String BACKFILL_ID = "bf_orc_1";
    private static final String SAVEPOINT = "hdfs://nn:8020/flink/sp/savepoint-orc";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private OrchestrationService orchestrationService;

    @Autowired
    private TaskRunService runService;

    @MockitoBean
    private CdcEngineClient engineClient;

    @MockitoBean
    private BackfillService backfillService;

    @MockitoBean
    private BackfillRepository backfillRepository;

    @BeforeEach
    void stubDefaults() {
        when(engineClient.configured()).thenReturn(true);
        when(engineClient.clusterOverview())
                .thenReturn(new ClusterOverview(8, 16, 16, 0, "1.20.1"));
        when(engineClient.submit(any(Path.class), any())).thenReturn(
                new CdcEngineClient.SubmittedJob(JOB_ID, "submitted"));
        when(engineClient.stop(JOB_ID)).thenReturn(
                new CdcEngineClient.StopResult("9".repeat(32), SAVEPOINT, null, false));
        when(backfillService.create(anyString(), any())).thenReturn(jobView(BACKFILL_ID));
        when(backfillService.start(anyString())).thenReturn(jobView(BACKFILL_ID));
        // 默认：补数成功
        when(backfillRepository.findJob(anyString())).thenReturn(
                Optional.of(backfillRecord(BackfillStatus.SUCCEEDED)));
    }

    @Test
    @DisplayName("创建后是 PENDING 且不发任何请求（停生产同步不能因为一次点击就发生）")
    void createIsSideEffectFree() throws Exception {
        String taskId = createTask();

        mockMvc.perform(post("/api/v1/tasks/" + taskId + "/orchestrations")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(backfillRequest())))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.status").value("PENDING"))
                // 前端 TaskRunsDialog 依赖 active 判断能否取消/是否进行中；
                // 它必须是 JSON 字段（record 的普通方法不会被序列化，见契约测试）
                .andExpect(jsonPath("$.data.active").value(true));

        verify(engineClient, never()).stop(anyString());
        verify(backfillService, never()).create(anyString(), any());
    }

    @Test
    @DisplayName("确认后停实时 → 补数启动，并记住保存点（恢复不必重做全量快照）")
    void pausesThenStartsBackfill() throws Exception {
        String taskId = createTask();
        String runId = submitTask(taskId);
        String orcId = createOrchestration(taskId);

        mockMvc.perform(post("/api/v1/orchestrations/" + orcId + "/confirm"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("PAUSING"))
                .andExpect(jsonPath("$.data.savepointPath").value(SAVEPOINT));
        verify(engineClient).stop(JOB_ID);

        // 实时还没停完：再推进不应启动补数（否则会与实时并发写，ADR-0014 实测会回退）
        orchestrationService.tick();
        verify(backfillService, never()).create(anyString(), any());

        // 实时收敛为 STOPPED（由 B02 巡检负责），再推进就应该开补数。
        // 补数置为 RUNNING：一切瞬时成功时编排会一路跑到 SUCCEEDED，
        // 这里要观察的是"补数已启动"这个中间态
        when(backfillRepository.findJob(anyString())).thenReturn(
                Optional.of(backfillRecord(BackfillStatus.RUNNING)));
        when(engineClient.status(JOB_ID))
                .thenReturn(new JobStatus(JOB_ID, "订单同步", "FINISHED", Instant.now(), Instant.now()));
        runService.reconcileActiveStates();
        clearInvocations(backfillService);
        orchestrationService.tick();

        verify(backfillService).create(eq(taskId), any());
        mockMvc.perform(get("/api/v1/orchestrations/" + orcId))
                .andExpect(jsonPath("$.data.status").value("BACKFILLING"))
                .andExpect(jsonPath("$.data.backfillJobId").value(BACKFILL_ID));
        assertThat(runId).isNotBlank();
    }

    @Test
    @DisplayName("补数成功后用保存点恢复实时，最终 SUCCEEDED")
    void resumesWithSavepoint() throws Exception {
        String taskId = createTask();
        submitTask(taskId);
        String orcId = createOrchestration(taskId);
        when(engineClient.submit(any(Path.class), eq(SAVEPOINT))).thenReturn(
                new CdcEngineClient.SubmittedJob(JOB_ID, "resumed"));

        confirmAndPause(taskId, orcId);
        // 补数先"跑着"，确认编排停在 BACKFILLING；再置成功，观察它走恢复
        when(backfillRepository.findJob(anyString())).thenReturn(
                Optional.of(backfillRecord(BackfillStatus.RUNNING)));
        orchestrationService.tick();
        when(backfillRepository.findJob(anyString())).thenReturn(
                Optional.of(backfillRecord(BackfillStatus.SUCCEEDED)));
        orchestrationService.tick();

        verify(engineClient).submit(any(Path.class), eq(SAVEPOINT));

        // 恢复出来的 run 跑起来后收敛为 SUCCEEDED
        when(engineClient.status(JOB_ID))
                .thenReturn(new JobStatus(JOB_ID, "订单同步", "RUNNING", Instant.now(), Instant.now()));
        runService.reconcileActiveStates();
        orchestrationService.tick();

        mockMvc.perform(get("/api/v1/orchestrations/" + orcId))
                .andExpect(jsonPath("$.data.status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.data.finishedAt").exists());
    }

    @Test
    @DisplayName("补数失败：**仍然恢复实时同步**，状态 FAILED_BACKFILL（不断流优先）")
    void backfillFailureStillRestoresRealtime() throws Exception {
        String taskId = createTask();
        submitTask(taskId);
        String orcId = createOrchestration(taskId);

        confirmAndPause(taskId, orcId);
        when(backfillRepository.findJob(anyString())).thenReturn(
                Optional.of(backfillRecord(BackfillStatus.RUNNING)));
        orchestrationService.tick();   // 启动补数，停在 BACKFILLING
        // 补数失败
        when(backfillRepository.findJob(anyString())).thenReturn(
                Optional.of(backfillRecord(BackfillStatus.FAILED)));
        clearInvocations(engineClient);
        orchestrationService.tick();   // 看到 FAILED → 补偿

        // 补偿：必须有一次 submit（没有保存点时才 submit；这里保存点存在，应走 resume）
        verify(engineClient).submit(any(Path.class), eq(SAVEPOINT));
        mockMvc.perform(get("/api/v1/orchestrations/" + orcId))
                .andExpect(jsonPath("$.data.status").value("FAILED_BACKFILL"))
                .andExpect(jsonPath("$.data.message").value(
                        org.hamcrest.Matchers.containsString("补偿恢复实时同步")));
    }

    @Test
    @DisplayName("恢复失败 → FAILED_RESUME，明确要求人工介入，且可重试")
    void resumeFailureIsLoudAndRetryable() throws Exception {
        String taskId = createTask();
        submitTask(taskId);
        String orcId = createOrchestration(taskId);

        confirmAndPause(taskId, orcId);
        when(backfillRepository.findJob(anyString())).thenReturn(
                Optional.of(backfillRecord(BackfillStatus.RUNNING)));
        orchestrationService.tick();   // 启动补数，停在 BACKFILLING
        // 补数成功，但恢复时抛错
        when(backfillRepository.findJob(anyString())).thenReturn(
                Optional.of(backfillRecord(BackfillStatus.SUCCEEDED)));
        when(engineClient.submit(any(Path.class), eq(SAVEPOINT)))
                .thenThrow(new IllegalStateException("Flink 集群不可达"));
        orchestrationService.tick();   // 补数成功 → resume 失败

        mockMvc.perform(get("/api/v1/orchestrations/" + orcId))
                .andExpect(jsonPath("$.data.status").value("FAILED_RESUME"))
                .andExpect(jsonPath("$.data.message").value(
                        org.hamcrest.Matchers.containsString("未运行")))
                .andExpect(jsonPath("$.data.message").value(
                        org.hamcrest.Matchers.containsString("retry-resume")));

        // 重试：这次集群恢复
        when(engineClient.submit(any(Path.class), eq(SAVEPOINT))).thenReturn(
                new CdcEngineClient.SubmittedJob(JOB_ID, "resumed"));
        mockMvc.perform(post("/api/v1/orchestrations/" + orcId + "/retry-resume"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("RESUMING"));
    }

    @Test
    @DisplayName("取消：取消补数并恢复实时（取消也不能留下停止的同步）")
    void cancelRestoresRealtime() throws Exception {
        String taskId = createTask();
        submitTask(taskId);
        String orcId = createOrchestration(taskId);

        confirmAndPause(taskId, orcId);
        when(backfillRepository.findJob(anyString())).thenReturn(
                Optional.of(backfillRecord(BackfillStatus.RUNNING)));
        orchestrationService.tick();   // 停在 BACKFILLING（运行中才能取消）
        clearInvocations(engineClient);

        mockMvc.perform(post("/api/v1/orchestrations/" + orcId + "/cancel"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("CANCELED"));
        // 仍要恢复实时
        verify(engineClient).submit(any(Path.class), eq(SAVEPOINT));
    }

    @Test
    @DisplayName("巡检幂等：反复推进不会创建第二个补数")
    void tickIsIdempotent() throws Exception {
        String taskId = createTask();
        submitTask(taskId);
        String orcId = createOrchestration(taskId);

        confirmAndPause(taskId, orcId);
        when(backfillRepository.findJob(anyString())).thenReturn(
                Optional.of(backfillRecord(BackfillStatus.RUNNING)));
        for (int i = 0; i < 4; i++) {
            orchestrationService.tick();
            orchestrationService.tick();
        }
        verify(backfillService, org.mockito.Mockito.times(1)).create(eq(taskId), any());
    }

    @Test
    @DisplayName("同一任务同时只允许一个进行中的编排")
    void rejectsConcurrentOrchestration() throws Exception {
        String taskId = createTask();
        createOrchestration(taskId);

        mockMvc.perform(post("/api/v1/tasks/" + taskId + "/orchestrations")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(backfillRequest())))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("已有进行中的编排")));
    }

    // ------------------------------------------------------------------ 工具

    /** 确认并把实时"停干净"，让编排停在 BACKFILLING 之前的状态。 */
    private void confirmAndPause(String taskId, String orcId) throws Exception {
        mockMvc.perform(post("/api/v1/orchestrations/" + orcId + "/confirm"))
                .andExpect(status().isOk());
        when(engineClient.status(JOB_ID))
                .thenReturn(new JobStatus(JOB_ID, "订单同步", "FINISHED", Instant.now(), Instant.now()));
        runService.reconcileActiveStates();
    }

    private String createOrchestration(String taskId) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/tasks/" + taskId + "/orchestrations")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(backfillRequest())))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString())
                .path("data").path("id").asText();
    }

    private static Map<String, Object> backfillRequest() {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("tableName", "orders");
        request.put("mode", "KEY");
        request.put("rangeColumn", "id");
        request.put("rangeStart", "1");
        request.put("rangeEnd", "1001");
        request.put("shardCount", 1);
        request.put("batchSize", 1000);
        return request;
    }

    private static BackfillJobView jobView(String id) {
        return new BackfillJobView(id, null, null, 1, null, null, null, null, null, null,
                null, 1, 1000, 3, BackfillStatus.RUNNING, false, 1, 0, 0, 0,
                null, Instant.now(), null, null, Instant.now());
    }

    private static BackfillJobRecord backfillRecord(BackfillStatus status) {
        return new BackfillJobRecord(BACKFILL_ID, null, 1, null, null, BackfillMode.KEY,
                null, null, null, null, null, 1, 1000, 3, status, false,
                1, status == BackfillStatus.SUCCEEDED ? 1 : 0,
                status == BackfillStatus.FAILED ? 1 : 0, 0,
                "补数" + status, Instant.now(), Instant.now(),
                status.terminal() ? Instant.now() : null, Instant.now());
    }

    private String submitTask(String taskId) throws Exception {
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
        payload.put("name", "编排-" + UUID.randomUUID());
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
