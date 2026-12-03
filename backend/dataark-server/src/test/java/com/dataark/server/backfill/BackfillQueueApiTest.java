package com.dataark.server.backfill;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.dataark.server.backfill.load.DorisStreamLoadClient;
import com.dataark.server.backfill.load.LoadResult;
import com.dataark.server.backfill.source.BackfillSourceReader;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * 补数排队：同一任务下多张表可以一次排好，前一个结束后自动跑下一个。
 *
 * <p>改这里的原因（现场 2026-12-03）：以前一条任务只允许一条进行中的补数，
 * 多张表只能"跑完一张、再建下一张"，人得一直盯着。
 *
 * <p>测试用「直接改库状态」模拟"前一个还在跑"，避免依赖真实耗时与并发时序。
 */
@SpringBootTest(properties = "spring.main.allow-bean-definition-overriding=true")
@AutoConfigureMockMvc
@ActiveProfiles("test")
class BackfillQueueApiTest {

    @TestConfiguration
    static class SyncExecutorConfig {
        @Bean(name = "backfillRunnableExecutor")
        Executor syncBackfillExecutor() {
            return Runnable::run;
        }
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private BackfillRepository repository;

    @Autowired
    private BackfillService backfillService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @MockitoBean
    private BackfillSourceReader sourceReader;

    @MockitoBean
    private DorisStreamLoadClient loadClient;

    @BeforeEach
    void stub() {
        when(sourceReader.read(any(BackfillSourceReader.ShardReadRequest.class), any()))
                .thenAnswer(invocation -> {
                    BackfillSourceReader.RowBatchConsumer consumer = invocation.getArgument(1);
                    consumer.accept(List.of(Map.of("id", 1, "order_no", "Q-1")));
                    return 1L;
                });
        when(loadClient.load(any(DorisStreamLoadClient.LoadRequest.class)))
                .thenReturn(new LoadResult(1, false, "Success"));
    }

    @Test
    @DisplayName("前一个还在跑时，第二个作业进入排队（PLANNED）并说明排在谁后面")
    void secondJobQueuesInsteadOfFailing() throws Exception {
        String taskId = createTask();
        String first = createBackfill(taskId, "orders");
        markRunning(first);

        MvcResult created = mockMvc.perform(post("/api/v1/tasks/" + taskId + "/backfills")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body("orders2")))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.status").value("PLANNED"))
                .andExpect(jsonPath("$.data.notes").value(
                        org.hamcrest.Matchers.containsString("已排队")))
                .andReturn();
        String second = objectMapper.readTree(created.getResponse().getContentAsString())
                .path("data").path("id").asText();

        assertThat(repository.countPlanned(taskId)).isEqualTo(1);
        // 有 RUNNING 时队列不推进
        assertThat(backfillService.drainQueue()).isZero();
        assertThat(repository.findJob(second).orElseThrow().status()).isEqualTo(BackfillStatus.PLANNED);
    }

    @Test
    @DisplayName("前一个结束后 drainQueue 自动拉起排队的下一个")
    void drainQueueStartsNextAfterPreviousFinishes() throws Exception {
        String taskId = createTask();
        String first = createBackfill(taskId, "orders");
        markRunning(first);
        String second = createBackfill(taskId, "orders2");

        // 第一个结束（成功）
        jdbcTemplate.update("UPDATE sync_backfill_job SET status='SUCCEEDED' WHERE id=?", first);

        assertThat(backfillService.drainQueue()).isEqualTo(1);
        assertThat(repository.findJob(second).orElseThrow().status())
                .as("同步执行器会就地跑完")
                .isEqualTo(BackfillStatus.SUCCEEDED);

        mockMvc.perform(get("/api/v1/backfills/" + second))
                .andExpect(jsonPath("$.data.status").value("SUCCEEDED"));
    }

    @Test
    @DisplayName("前一个失败后，后面的仍然继续（每张表独立，失败的留在 FAILED 等重试）")
    void drainQueueContinuesAfterFailure() throws Exception {
        String taskId = createTask();
        String first = createBackfill(taskId, "orders");
        markRunning(first);
        String second = createBackfill(taskId, "orders2");

        jdbcTemplate.update("UPDATE sync_backfill_job SET status='FAILED' WHERE id=?", first);

        assertThat(backfillService.drainQueue()).isEqualTo(1);
        assertThat(repository.findJob(second).orElseThrow().status()).isEqualTo(BackfillStatus.SUCCEEDED);
        assertThat(repository.findJob(first).orElseThrow().status()).isEqualTo(BackfillStatus.FAILED);
    }

    @Test
    @DisplayName("手动启动排队中的作业：409 并说明会自动开始，而不是抢跑造成两条 RUNNING")
    void startingQueuedJobIsRejected() throws Exception {
        String taskId = createTask();
        String first = createBackfill(taskId, "orders");
        markRunning(first);
        String second = createBackfill(taskId, "orders2");

        mockMvc.perform(post("/api/v1/backfills/" + second + "/start"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("排队")));
    }

    // ------------------------------------------------------------------ 工具

    private void markRunning(String jobId) {
        jdbcTemplate.update("UPDATE sync_backfill_job SET status='RUNNING' WHERE id=?", jobId);
    }

    private String body(String table) throws Exception {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("tableName", table);
        payload.put("mode", "KEY");
        payload.put("rangeColumn", "id");
        payload.put("rangeStart", "1");
        payload.put("rangeEnd", "101");
        payload.put("shardCount", 2);
        payload.put("batchSize", 500);
        payload.put("maxAttempts", 1);
        return objectMapper.writeValueAsString(payload);
    }

    private String createBackfill(String taskId, String table) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/tasks/" + taskId + "/backfills")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(table)))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString())
                .path("data").path("id").asText();
    }

    private String createTask() throws Exception {
        String sourceId = createDatasource("mysql", "MYSQL", "demo", null, "Bq#Mysql-1");
        String sinkId = createDatasource("doris", "DORIS", "ods", 8030, "Bq#Doris-1");

        Map<String, Object> first = table("demo.orders", "ods.orders");
        Map<String, Object> second = table("demo.orders2", "ods.orders2");

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", "bf队列-" + UUID.randomUUID());
        payload.put("sourceDatasourceId", sourceId);
        payload.put("sinkDatasourceId", sinkId);
        payload.put("sharedTableWriteAcknowledged", true);
        payload.put("tables", List.of(first, second));

        MvcResult result = mockMvc.perform(post("/api/v1/tasks")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload)))
                .andReturn();
        String responseBody = result.getResponse().getContentAsString();
        assertThat(result.getResponse().getStatus()).as("创建任务失败: %s", responseBody).isEqualTo(201);
        return objectMapper.readTree(responseBody).path("data").path("id").asText();
    }

    private Map<String, Object> table(String source, String sink) {
        Map<String, Object> table = new LinkedHashMap<>();
        table.put("sourceTable", source);
        table.put("sinkTable", sink);
        table.put("columns", List.of(
                Map.of("sourceColumn", "id", "sinkColumn", "id"),
                Map.of("sourceColumn", "order_no", "sinkColumn", "order_no")));
        return table;
    }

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
        return objectMapper.readTree(result.getResponse().getContentAsString())
                .path("data").path("id").asText();
    }
}
