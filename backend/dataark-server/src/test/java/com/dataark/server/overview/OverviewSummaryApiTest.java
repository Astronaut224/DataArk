package com.dataark.server.overview;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.dataark.engine.flink.EngineException;
import com.dataark.server.task.engine.CdcEngineClient;
import com.fasterxml.jackson.databind.ObjectMapper;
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
 * 运行总览聚合接口（V0.3.0）。
 *
 * <p>重点不是"能返回 200"，而是**不造数**：
 * 没有来源的指标必须是 {@code null + NOT_AVAILABLE}；任务/异常/核对计数必须能从元数据推出。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class OverviewSummaryApiTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @MockitoBean
    private CdcEngineClient engineClient;

    @BeforeEach
    void cleanRuns() {
        // 同一测试库跨用例共享：先清运行记录，避免前序用例的失败运行污染计数
        jdbcTemplate.update("DELETE FROM sync_task_run");
        jdbcTemplate.update("DELETE FROM sync_run_metric_sample");
        when(engineClient.configured()).thenReturn(true);
    }

    @Test
    @DisplayName("没有运行记录时：指标显示未接入，不用 0 或任务数冒充")
    void reportsNotAvailableInsteadOfFakeNumbers() throws Exception {
        mockMvc.perform(get("/api/v1/overview/summary").param("window", "24h"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.metrics.processedRows.state").value("NOT_AVAILABLE"))
                .andExpect(jsonPath("$.data.metrics.processedRows.value").doesNotExist())
                .andExpect(jsonPath("$.data.metrics.cdcLagSeconds.state").value("NOT_AVAILABLE"))
                .andExpect(jsonPath("$.data.metrics.throughputTrend.state").value("NOT_AVAILABLE"))
                .andExpect(jsonPath("$.data.metrics.throughputTrend.points").isEmpty())
                // 未接入的指标必须给原因，界面上才能解释"为什么没有"
                .andExpect(jsonPath("$.data.metrics.processedRows.reason").isNotEmpty())
                .andExpect(jsonPath("$.data.collectedAt").isNotEmpty())
                // 没有任何采样时不能编一个"数据时间"出来，否则界面会显示"数据很新"
                .andExpect(jsonPath("$.data.dataAsOf").doesNotExist())
                .andExpect(jsonPath("$.data.window").value("24h"));
    }

    @Test
    @DisplayName("最近一次运行失败的任务被计入异常，且与 tasks.failed 同口径")
    void countsAbnormalTasksFromLatestRun() throws Exception {
        String taskId = createTask("overview-fail-" + UUID.randomUUID());

        Map<String, Object> stats = summary();
        int failed = stats.get("tasks") instanceof Map<?, ?> t ? (Integer) ((Map<?, ?>) t).get("failed") : -1;
        int abnormal = (Integer) stats.get("abnormalTaskCount");

        // 先断言这个任务确实产生了失败运行，再看计数是否一致（避免"接口不变但数据没造出来"的假绿）
        insertRun(taskId, "FAILED", "提交失败：模拟错误");
        Map<String, Object> after = summary();
        Map<?, ?> tasks = (Map<?, ?>) after.get("tasks");
        assertThat(((Number) tasks.get("failed")).intValue()).isEqualTo(failed + 1);
        assertThat(((Number) after.get("abnormalTaskCount")).intValue()).isEqualTo(abnormal + 1);

        mockMvc.perform(get("/api/v1/overview/summary"))
                .andExpect(jsonPath("$.data.abnormalTasks[0].taskId").value(taskId))
                .andExpect(jsonPath("$.data.abnormalTasks[0].lastRunStatus").value("FAILED"))
                // 错误原文要能直接看到（首页异常项点击前就能判断严重程度）
                .andExpect(jsonPath("$.data.abnormalTasks[0].message").value("提交失败：模拟错误"));
    }

    @Test
    @DisplayName("有采样时：处理量、延迟、趋势都给出真实值，且趋势不补零")
    void metricsComeFromSamples() throws Exception {
        String taskId = createTask("overview-metrics-" + UUID.randomUUID());
        jdbcTemplate.update("DELETE FROM sync_run_metric_sample");

        String runId = insertRun(taskId, "RUNNING", "运行中");
        // 采样时间必须**相对当前时间**：这里查的是 window=24h，
        // 写死绝对日期会随时间推移滑出窗口，测试便莫名其妙地变绿→变红
        //（2026-11-30 写死的日期在 12-02 就跑不进了，实测就是这么坏的）。
        // 三条都落在同一个小时内，趋势才只有一个桶（断言 points[0].rows=200）。
        // 起点刻意取「当前小时的整点 + 1 分钟」：三条都落在**同一个**小时桶里，
        // 否则趋势会被拆成多个桶，points[0].rows 就不是 200 了（跨桶时实测只剩 120）。
        java.time.Instant base = java.time.Instant.now().truncatedTo(java.time.temporal.ChronoUnit.HOURS)
                .plusSeconds(60);
        // 两次采样：增量 120 + 80 = 200 行；延迟 480ms → 0.5s
        insertSample(runId, taskId, base.toString(), 100L, 90L, null, null);
        insertSample(runId, taskId, base.plusSeconds(120).toString(), 220L, 200L, 120L, 480L);
        insertSample(runId, taskId, base.plusSeconds(240).toString(), 300L, 280L, 80L, 480L);

        mockMvc.perform(get("/api/v1/overview/summary").param("window", "24h"))
                .andExpect(jsonPath("$.data.metrics.processedRows.state").value("OK"))
                .andExpect(jsonPath("$.data.metrics.processedRows.value").value(200))
                // 480ms 四舍五入到 0.5 秒，不能直接截断成 0
                .andExpect(jsonPath("$.data.metrics.cdcLagSeconds.state").value("OK"))
                .andExpect(jsonPath("$.data.metrics.cdcLagSeconds.value").value(0.5))
                .andExpect(jsonPath("$.data.metrics.throughputTrend.state").value("OK"))
                .andExpect(jsonPath("$.data.metrics.throughputTrend.points[0].rows").value(200));

        // dataAsOf 必须是**最后一条采样**的时间，而不是"现在"。
        // 这条断言是"自动刷新不要把停止采集的页面显示成活的"的地基：
        // 若这里退化成 Instant.now()，界面就再也看不出数据停更。
        MvcResult summaryResult = mockMvc.perform(get("/api/v1/overview/summary").param("window", "24h"))
                .andReturn();
        String asOf = objectMapper.readTree(summaryResult.getResponse().getContentAsString())
                .path("data").path("dataAsOf").asText();
        assertThat(java.time.Instant.parse(asOf)).isEqualTo(base.plusSeconds(240));
    }

    @Test
    @DisplayName("引擎未配置时容量状态是 NOT_CONFIGURED，而不是伪造 0 slot")
    void capacityNotConfiguredIsExplicit() throws Exception {
        when(engineClient.configured()).thenReturn(false);

        mockMvc.perform(get("/api/v1/overview/summary"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.capacityState").value("NOT_CONFIGURED"));
    }

    @Test
    @DisplayName("运行列表按时间倒序、limit 生效，并带上任务名")
    void runsListIsNewestFirstAndLimited() throws Exception {
        String taskId = createTask("overview-runs-" + UUID.randomUUID());
        insertRun(taskId, "FAILED", "older");
        Thread.sleep(15);
        insertRun(taskId, "STOPPED", "newer");

        MvcResult result = mockMvc.perform(get("/api/v1/runs").param("limit", "1"))
                .andExpect(status().isOk())
                .andReturn();
        var items = objectMapper.readTree(result.getResponse().getContentAsString())
                .path("data").path("items");
        assertThat(items.size()).isEqualTo(1);
        assertThat(items.get(0).path("message").asText()).isEqualTo("newer");
        assertThat(items.get(0).path("taskName").asText()).isNotEmpty();

        mockMvc.perform(get("/api/v1/runs").param("limit", "50").param("status", "FAILED"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].status").value("FAILED"));
    }

    // ---------------------------------------------------------------- helpers

    @SuppressWarnings("unchecked")
    private Map<String, Object> summary() throws Exception {
        MvcResult result = mockMvc.perform(get("/api/v1/overview/summary")).andExpect(status().isOk()).andReturn();
        return objectMapper.readValue(result.getResponse().getContentAsString(), Map.class).get("data") instanceof Map<?, ?> d
                ? (Map<String, Object>) d
                : Map.of();
    }

    /** 直接落一条采样：只测聚合口径。 */
    private void insertSample(String runId, String taskId, String at, long reads, long writes,
                              Long delta, Long lagMs) {
        jdbcTemplate.update("""
                INSERT INTO sync_run_metric_sample
                    (run_id, task_id, sampled_at, source_reads, sink_writes, rows_delta, cdc_lag_ms)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """, runId, taskId, at, reads, writes, delta, lagMs);
    }

    /** 直接落一条运行记录：只测聚合口径，不测提交链路（那有专门的队列测试）。 */
    private String insertRun(String taskId, String runStatus, String message) {
        String now = java.time.Instant.now().toString();
        jdbcTemplate.update("""
                INSERT INTO sync_task_run
                    (id, task_id, task_version, job_id, status, trigger, parallelism, queue_seq,
                     savepoint_path, savepoint_trigger_id, message, created_at, started_at, ended_at, updated_at)
                VALUES (?, ?, 1, NULL, ?, 'SUBMIT', 1, NULL, NULL, NULL, ?, ?, ?, ?, ?)
                """,
                "run_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16),
                taskId, runStatus, message, now, now, now, now);
        return jdbcTemplate.queryForObject(
                "SELECT id FROM sync_task_run WHERE task_id = ? ORDER BY rowid DESC LIMIT 1",
                String.class, taskId);
    }

    private String createTask(String name) throws Exception {
        String sourceId = createDatasource("mysql", "MYSQL", "demo");
        String sinkId = createDatasource("doris", "DORIS", "ods");

        Map<String, Object> table = new LinkedHashMap<>();
        table.put("sourceTable", "demo.orders");
        table.put("sinkTable", "ods.orders");
        table.put("columns", List.of(Map.of("sourceColumn", "id", "sinkColumn", "id")));

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", name);
        payload.put("sourceDatasourceId", sourceId);
        payload.put("sinkDatasourceId", sinkId);
        payload.put("parallelism", 1);
        payload.put("serverId", String.valueOf(5300 + (Math.abs(name.hashCode()) % 400)));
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

    private String createDatasource(String prefix, String type, String database) throws Exception {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", prefix + "-" + UUID.randomUUID());
        payload.put("type", type);
        payload.put("host", "127.0.0.1");
        payload.put("port", type.equals("MYSQL") ? 3306 : 9030);
        payload.put("username", "tester");
        payload.put("password", "P#test-1");
        payload.put("database", database);
        MvcResult result = mockMvc.perform(post("/api/v1/datasources")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload)))
                .andReturn();
        String body = result.getResponse().getContentAsString();
        assertThat(result.getResponse().getStatus()).as("创建数据源失败: %s", body).isEqualTo(201);
        return objectMapper.readTree(body).path("data").path("id").asText();
    }

    /** 引擎异常路径的占位实现：保证未配置时不抛未捕获异常。 */
    @SuppressWarnings("unused")
    private EngineException unusedEngineException() {
        return new EngineException("not configured");
    }
}
