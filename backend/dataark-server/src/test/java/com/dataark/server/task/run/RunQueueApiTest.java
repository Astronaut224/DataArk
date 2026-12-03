package com.dataark.server.task.run;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.dataark.engine.flink.ClusterOverview;
import com.dataark.engine.flink.EngineException;
import com.dataark.engine.flink.JobStatus;
import com.dataark.server.task.engine.CdcEngineClient;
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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * B01 集成测试：单 slot 集群下「排队 → 推进 → 运行」。
 *
 * <p>引擎用假实现，但 slot 状态是**可变的**：每提交一个作业就扣掉并行度个 slot，
 * 模拟 Flink 的行为。这样能在不搭真集群的前提下验证准入与排队推进的真实逻辑。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class RunQueueApiTest {

    private static final int TOTAL_SLOTS = 1;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private TaskRunService runService;

    @Autowired
    private org.springframework.jdbc.core.JdbcTemplate jdbcTemplate;

    @MockitoBean
    private CdcEngineClient engineClient;

    /** 已占用 slot：提交成功即增加，模拟集群真实状态。 */
    private final AtomicInteger usedSlots = new AtomicInteger();

    @BeforeEach
    void stubEngine() {
        // 同一测试库在用例间共享：先清掉历史 run，否则前序用例遗留的 QUEUED 会被先推进（FIFO 基于插入顺序）
        jdbcTemplate.update("DELETE FROM sync_task_run");
        usedSlots.set(0);
        when(engineClient.configured()).thenReturn(true);
        when(engineClient.clusterOverview()).thenAnswer(invocation -> new ClusterOverview(
                1, TOTAL_SLOTS, Math.max(0, TOTAL_SLOTS - usedSlots.get()), usedSlots.get(), "1.20.1"));
        when(engineClient.submit(any(Path.class), isNull())).thenAnswer(invocation -> {
            usedSlots.incrementAndGet();
            return new CdcEngineClient.SubmittedJob(randomJobId(), "Pipeline has been submitted");
        });
        when(engineClient.status(any())).thenReturn(
                new JobStatus("x", "x", "RUNNING", Instant.now(), null));
    }

    @Test
    @DisplayName("单 slot：第一个任务 RUNNING，后两个任务排队（不再直接失败）")
    void queuesWhenSingleSlotExhausted() throws Exception {
        String first = createTask("queue-A-" + UUID.randomUUID());
        String second = createTask("queue-B-" + UUID.randomUUID());
        String third = createTask("queue-C-" + UUID.randomUUID());

        mockMvc.perform(post("/api/v1/tasks/" + first + "/submit"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.status").value("RUNNING"));

        mockMvc.perform(post("/api/v1/tasks/" + second + "/submit"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.status").value("QUEUED"))
                .andExpect(jsonPath("$.data.jobId").doesNotExist())
                .andExpect(jsonPath("$.data.message").value(org.hamcrest.Matchers.containsString("已排队")));

        mockMvc.perform(post("/api/v1/tasks/" + third + "/submit"))
                .andExpect(jsonPath("$.data.status").value("QUEUED"));

        // 容量视图能解释「为什么排队」
        mockMvc.perform(get("/api/v1/engine/capacity"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.slotsTotal").value(TOTAL_SLOTS))
                .andExpect(jsonPath("$.data.slotsAvailable").value(0))
                .andExpect(jsonPath("$.data.slotsInUse").value(1))
                .andExpect(jsonPath("$.data.queuedRuns").value(2));
    }

    @Test
    @DisplayName("资源释放后按先来先服务推进：队首提交，后面的继续排队")
    void drainsQueueInFifoOrder() throws Exception {
        String first = createTask("fifo-A-" + UUID.randomUUID());
        String second = createTask("queue-B-" + UUID.randomUUID());
        String third = createTask("queue-C-" + UUID.randomUUID());

        String firstRunId = submitAndGetRunId(first);
        String secondRunId = submitAndGetRunId(second, "QUEUED");
        String thirdRunId = submitAndGetRunId(third, "QUEUED");

        // 模拟第一个作业结束：释放 slot
        mockMvc.perform(post("/api/v1/runs/" + firstRunId + "/stop"))
                .andExpect(jsonPath("$.data.status").value("STOPPING"));
        when(engineClient.status(any())).thenReturn(new JobStatus("x", "x", "FINISHED", Instant.now(), Instant.now()));
        mockMvc.perform(post("/api/v1/runs/" + firstRunId + "/refresh"))
                .andExpect(jsonPath("$.data.status").value("STOPPED"));
        usedSlots.set(0);

        // 推进队列：B 拿到 slot 开始运行，C 仍在排队（按 runId 精确断言，避免列表排序歧义）
        Integer promoted = drain();
        assertThat(promoted).isEqualTo(1);

        mockMvc.perform(get("/api/v1/runs/" + secondRunId))
                .andExpect(jsonPath("$.data.status").value("RUNNING"))
                .andExpect(jsonPath("$.data.jobId").isNotEmpty());
        mockMvc.perform(get("/api/v1/runs/" + thirdRunId))
                .andExpect(jsonPath("$.data.status").value("QUEUED"));

        // 再推进：没有空 slot，不会提交
        assertThat(drain()).isZero();
    }

    @Test
    @DisplayName("排队中可取消（不涉及集群操作）")
    void cancelsQueuedRun() throws Exception {
        String first = createTask("cancel-A-" + UUID.randomUUID());
        String second = createTask("cancel-B-" + UUID.randomUUID());
        submitAndGetRunId(first);
        String queuedRunId = submitAndGetRunId(second, "QUEUED");

        mockMvc.perform(post("/api/v1/runs/" + queuedRunId + "/stop"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("CANCELED"));
    }

    @Test
    @DisplayName("排队中手动重试：容量仍不足时保持排队并更新原因")
    void retryQueuedStaysQueuedWithoutCapacity() throws Exception {
        String first = createTask("retry-A-" + UUID.randomUUID());
        String second = createTask("retry-B-" + UUID.randomUUID());
        submitAndGetRunId(first);
        String queuedRunId = submitAndGetRunId(second, "QUEUED");

        mockMvc.perform(post("/api/v1/runs/" + queuedRunId + "/retry"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("QUEUED"))
                .andExpect(jsonPath("$.data.message").value(org.hamcrest.Matchers.containsString("仍在排队")));
    }

    @Test
    @DisplayName("提交时集群报资源不足：回队列而不是记成 FAILED")
    void requeuesWhenSubmitHitsCapacityError() throws Exception {
        String taskId = createTask("requeue-" + UUID.randomUUID());
        when(engineClient.submit(any(Path.class), isNull())).thenThrow(new EngineException(
                "提交失败（退出码 1）：org.apache.flink.runtime.jobmanager.scheduler.NoResourceAvailableException: "
                        + "Could not acquire the minimum required resources."));

        mockMvc.perform(post("/api/v1/tasks/" + taskId + "/submit"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.status").value("QUEUED"))
                .andExpect(jsonPath("$.data.message").value(org.hamcrest.Matchers.containsString("资源不足")));
    }

    // ------------------------------------------------------------------ 工具

    private Integer drain() throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/engine/queue/drain"))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString()).path("data").asInt();
    }

    private String submitAndGetRunId(String taskId) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/tasks/" + taskId + "/submit"))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString())
                .path("data").path("id").asText();
    }

    private String submitAndGetRunId(String taskId, String expectedStatus) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/tasks/" + taskId + "/submit"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.status").value(expectedStatus))
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString())
                .path("data").path("id").asText();
    }

    private String createTask(String name) throws Exception {
        String sourceId = createDatasource("mysql", "MYSQL", "demo", "Q#Mysql-1");
        String sinkId = createDatasource("doris", "DORIS", "ods", "Q#Doris-1");

        Map<String, Object> table = new LinkedHashMap<>();
        table.put("sourceTable", "demo.orders");
        table.put("sinkTable", "ods.orders");
        table.put("columns", List.of(Map.of("sourceColumn", "id", "sinkColumn", "id")));

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", name);
        payload.put("sourceDatasourceId", sourceId);
        payload.put("sinkDatasourceId", sinkId);
        payload.put("parallelism", 1);
        payload.put("serverId", nextServerId());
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

    private String createDatasource(String prefix, String type, String database, String password) throws Exception {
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
        payload.put("password", password);

        MvcResult result = mockMvc.perform(post("/api/v1/datasources")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload)))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString())
                .path("data").path("id").asText();
    }

    private static final AtomicInteger SERVER_ID_SEQ = new AtomicInteger(23000);

    /** 显式唯一 server-id：哈希派生在批量建任务时会碰撞（台账 B06），会造成偶发 409。 */
    private static String nextServerId() {
        int base = SERVER_ID_SEQ.addAndGet(10);
        return base + "-" + (base + 4);
    }

    private static String randomJobId() {
        return UUID.randomUUID().toString().replace("-", "");
    }
}
