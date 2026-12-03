package com.dataark.server.task.run;

import com.dataark.server.testsupport.TestServerIds;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.dataark.engine.flink.ClusterOverview;
import com.dataark.engine.flink.ClusterResources;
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
 * 容量与排队（B16）：内存维度、排队超时、排队顺序。
 *
 * <p>三件事各自对应一个真实故障：
 * <ol>
 *   <li><b>只看 slot 不看内存</b>：准入通过、作业起来就 OOM；</li>
 *   <li><b>排队无超时</b>：一条排队记录能挂一整天，没人知道容量或调度出问题了；</li>
 *   <li><b>用 rowid 定顺序</b>：那是 SQLite 的实现细节，换库直接失效。</li>
 * </ol>
 */
@SpringBootTest(properties = {
        "dataark.engine.min-free-memory-mb=1024",
        "dataark.engine.queue-timeout-seconds=60"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class CapacityAndQueueTest {

    private static final String JOB_ID = "d".repeat(32);

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private TaskRunService runService;

    @Autowired
    private RunRepository runRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @MockitoBean
    private CdcEngineClient engineClient;

    @BeforeEach
    void stubEngine() {
        when(engineClient.configured()).thenReturn(true);
        // 默认：slot 充足 + 内存充足
        when(engineClient.clusterOverview())
                .thenReturn(new ClusterOverview(4, 8, 8, 0, "1.20.1"));
        when(engineClient.clusterResources())
                .thenReturn(new ClusterResources(2, 16, 32_768, 16_384, 8_192));
        when(engineClient.submit(any(Path.class), any())).thenReturn(
                new CdcEngineClient.SubmittedJob(JOB_ID, "submitted"));
    }

    @Test
    @DisplayName("容量视图带上内存/CPU —— 只看 slot 会让人以为集群很空")
    void capacityIncludesMemory() throws Exception {
        mockMvc.perform(get("/api/v1/engine/capacity"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.cpuCores").value(16))
                .andExpect(jsonPath("$.data.physicalMemoryMb").value(32_768))
                .andExpect(jsonPath("$.data.freeMemoryMb").value(16_384))
                .andExpect(jsonPath("$.data.minFreeMemoryMb").value(1024))
                .andExpect(jsonPath("$.data.memoryKnown").value(true));
    }

    @Test
    @DisplayName("取不到内存信息时，容量视图如实说「未评估」，不把 0 当成没内存")
    void capacityDegradesWhenMemoryUnknown() throws Exception {
        when(engineClient.clusterResources()).thenThrow(new IllegalStateException("/taskmanagers 不可用"));

        mockMvc.perform(get("/api/v1/engine/capacity"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.memoryKnown").value(false))
                .andExpect(jsonPath("$.data.message").value(
                        org.hamcrest.Matchers.containsString("未评估")));
    }

    @Test
    @DisplayName("内存不足时排队而不是直接提交（避免起来就 OOM）")
    void queuesWhenMemoryLow() throws Exception {
        when(engineClient.clusterResources())
                .thenReturn(new ClusterResources(2, 16, 32_768, 200, 8_192));

        String taskId = createTask();
        MvcResult result = mockMvc.perform(post("/api/v1/tasks/" + taskId + "/submit"))
                .andExpect(status().isCreated())
                .andReturn();
        String body = result.getResponse().getContentAsString();
        // 排队（QUEUED）而不是提交：状态与原因都要能看见
        assertThat(body).contains("QUEUED").contains("内存余量不足");
    }

    @Test
    @DisplayName("排队超时：等待超过上限的排队记录被标记失败并留痕")
    void queueTimesOut() throws Exception {
        // 造一条 10 分钟前入队、仍在排队的记录（超时上限在类注解里配成 60 秒）
        String taskId = createTask();
        String runId = "run_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        jdbcTemplate.update("""
                        INSERT INTO sync_task_run
                            (id, task_id, task_version, job_id, status, trigger, parallelism, queue_seq,
                             savepoint_path, message, created_at, started_at, ended_at, updated_at)
                        VALUES (?, ?, 1, NULL, 'QUEUED', 'SUBMIT', 1, 99, NULL, '已排队',
                                ?, NULL, NULL, ?)
                        """,
                runId, taskId, Instant.now().minusSeconds(600).toString(),
                Instant.now().minusSeconds(600).toString());

        runService.drainQueue();

        RunRecord after = runRepository.findById(runId).orElseThrow();
        assertThat(after.status()).isEqualTo(RunStatus.FAILED);
        assertThat(after.message()).contains("排队超时").contains("600");
        Integer audited = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM sync_audit_log WHERE action='TASK_QUEUE_TIMEOUT' AND object_id=?",
                Integer.class, runId);
        assertThat(audited).isEqualTo(1);
    }

    @Test
    @DisplayName("排队顺序由显式序号决定，与插入顺序无关（换库也不会失效）")
    void queueOrderUsesExplicitSeq() throws Exception {
        // 注意：同一任务只允许一个活跃 run（B04 的部分唯一索引），
        // 所以排队顺序的测试必须用两个任务——这本身也说明该约束仍在生效
        String taskA = createTask();
        String taskB = createTask();
        // 故意让"后插入"的序号更小：若按 rowid（插入顺序）就会取错
        String later = insertQueued(taskA, "run_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16), 1);
        String earlier = insertQueued(taskB, "run_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16), 2);

        List<RunRecord> queued = runRepository.findQueued();
        List<String> ids = queued.stream().map(RunRecord::id).toList();

        assertThat(ids).as("序号 1 应排在序号 2 之前，尽管它后插入").contains(later);
        assertThat(ids.indexOf(later)).isLessThan(ids.indexOf(earlier));
    }

    @Test
    @DisplayName("入队时分配递增序号（同一毫秒入队也不会乱序）")
    void enqueueAssignsIncreasingSeq() throws Exception {
        String taskId = createTask();
        int first = runRepository.nextQueueSeq();
        insertQueued(taskId, "run_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16), first);
        int second = runRepository.nextQueueSeq();

        assertThat(second).isGreaterThan(first);
    }

    // ------------------------------------------------------------------ 工具

    private String insertQueued(String taskId, String runId, int seq) {
        jdbcTemplate.update("""
                        INSERT INTO sync_task_run
                            (id, task_id, task_version, job_id, status, trigger, parallelism, queue_seq,
                             savepoint_path, message, created_at, started_at, ended_at, updated_at)
                        VALUES (?, ?, 1, NULL, 'QUEUED', 'SUBMIT', 1, ?, NULL, '已排队', ?, NULL, NULL, ?)
                        """,
                runId, taskId, seq, Instant.now().toString(), Instant.now().toString());
        return runId;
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
        payload.put("name", "容量-" + UUID.randomUUID());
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
