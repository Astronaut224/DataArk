package com.dataark.server.backfill;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * 补数 API 集成测试：真实 SQLite + 真实任务/凭据，源读取与 Stream Load 用假实现，
 * 执行器换成就地执行（同步），因此断言的是「真实编排逻辑」而不是异步时序。
 */
@SpringBootTest(properties = "spring.main.allow-bean-definition-overriding=true")
@AutoConfigureMockMvc
@ActiveProfiles("test")
class BackfillApiTest {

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

    @MockitoBean
    private BackfillSourceReader sourceReader;

    @MockitoBean
    private DorisStreamLoadClient loadClient;

    @Autowired
    private BackfillRepository repository;

    @BeforeEach
    void stub() {
        // 每片读 2 行，分两批（batchSize=100 时实际一批）
        when(sourceReader.read(any(BackfillSourceReader.ShardReadRequest.class), any()))
                .thenAnswer(invocation -> {
                    BackfillSourceReader.RowBatchConsumer consumer = invocation.getArgument(1);
                    consumer.accept(List.of(Map.of("id", 1, "order_no", "A-1"), Map.of("id", 2, "order_no", "A-2")));
                    return 2L;
                });
        when(loadClient.load(any(DorisStreamLoadClient.LoadRequest.class)))
                .thenReturn(new LoadResult(2, false, "Success"));
    }

    @Test
    @DisplayName("创建补数：规划分片并落库（PLANNED）")
    void createsPlan() throws Exception {
        String taskId = createTask("bf-创建-" + UUID.randomUUID());

        mockMvc.perform(post("/api/v1/tasks/" + taskId + "/backfills")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body("orders", "KEY", "id", "1", "101", 5)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.status").value("PLANNED"))
                .andExpect(jsonPath("$.data.totalShards").value(5))
                .andExpect(jsonPath("$.data.sinkTable").value("ods.orders"));
    }

    @Test
    @DisplayName("启动补数：同步执行完所有分片，状态 SUCCEEDED、行数与进度正确")
    void startsAndCompletesAllShards() throws Exception {
        String taskId = createTask("bf-执行-" + UUID.randomUUID());
        String jobId = createBackfill(taskId, body("orders", "KEY", "id", "1", "101", 3));

        mockMvc.perform(post("/api/v1/backfills/" + jobId + "/start"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.data.succeededShards").value(3))
                .andExpect(jsonPath("$.data.failedShards").value(0))
                .andExpect(jsonPath("$.data.rowsLoaded").value(6));

        mockMvc.perform(get("/api/v1/backfills/" + jobId + "/shards"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(3))
                .andExpect(jsonPath("$.data[0].status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.data[0].predicate").value("id >= 1 AND id < 34"));
    }

    @Test
    @DisplayName("部分分片失败 → PARTIAL；只重试失败分片后变为 SUCCEEDED（断点续跑）")
    void retriesOnlyFailedShards() throws Exception {
        String taskId = createTask("bf-重试-" + UUID.randomUUID());
        String jobId = createBackfill(taskId, body("orders", "KEY", "id", "1", "101", 3));

        // 第 1 片（label 以 _1 结尾）第一次失败，其余成功
        when(loadClient.load(any(DorisStreamLoadClient.LoadRequest.class)))
                .thenAnswer(invocation -> {
                    DorisStreamLoadClient.LoadRequest request = invocation.getArgument(0);
                    if (request.label().endsWith("_1_0")) { // label = dataark_bf_{job}_{shard}_{batch}
                        throw new IllegalStateException("模拟 Stream Load 失败");
                    }
                    return new LoadResult(2, false, "Success");
                });

        mockMvc.perform(post("/api/v1/backfills/" + jobId + "/start"))
                .andExpect(jsonPath("$.data.status").value("PARTIAL"))
                .andExpect(jsonPath("$.data.succeededShards").value(2))
                .andExpect(jsonPath("$.data.failedShards").value(1));

        // 恢复正常后重试失败分片
        when(loadClient.load(any(DorisStreamLoadClient.LoadRequest.class)))
                .thenReturn(new LoadResult(2, false, "Success"));
        mockMvc.perform(post("/api/v1/backfills/" + jobId + "/retry-failed"))
                .andExpect(jsonPath("$.data.status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.data.succeededShards").value(3))
                .andExpect(jsonPath("$.data.failedShards").value(0));

        // 已成功分片不会被重复导入：label 只出现一次/片（这里用读取次数间接验证：仍读 3 次总量）
        mockMvc.perform(get("/api/v1/backfills/" + jobId))
                .andExpect(jsonPath("$.data.rowsLoaded").value(6));
    }

    @Test
    @DisplayName("取消：未开始执行的分片标记 SKIPPED，作业 CANCELED")
    void cancelsBeforeStart() throws Exception {
        String taskId = createTask("bf-取消-" + UUID.randomUUID());
        String jobId = createBackfill(taskId, body("orders", "KEY", "id", "1", "101", 4));

        mockMvc.perform(post("/api/v1/backfills/" + jobId + "/cancel"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("CANCELED"));

        mockMvc.perform(get("/api/v1/backfills/" + jobId + "/shards"))
                .andExpect(jsonPath("$.data[0].status").value("SKIPPED"));
    }

    @Test
    @DisplayName("同一张表已有未结束补数作业时拒绝再建（409）；不同表才排队")
    void rejectsDuplicateActiveJob() throws Exception {
        String taskId = createTask("bf-重复-" + UUID.randomUUID());
        createBackfill(taskId, body("orders", "KEY", "id", "1", "101", 2));

        mockMvc.perform(post("/api/v1/tasks/" + taskId + "/backfills")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body("orders", "KEY", "id", "1", "101", 2)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("该表已有未结束的补数作业")));
    }

    @Test
    @DisplayName("表不在任务里、时间格式非法都返回 400；未知作业 404")
    void validatesInputs() throws Exception {
        String taskId = createTask("bf-校验-" + UUID.randomUUID());

        mockMvc.perform(post("/api/v1/tasks/" + taskId + "/backfills")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body("other_table", "KEY", "id", "1", "101", 2)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("不在任务配置")));

        mockMvc.perform(post("/api/v1/tasks/" + taskId + "/backfills")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body("orders", "TIME", "created_at", "2026/01/01", "2026-01-02T00:00:00", 2)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("ISO")));

        mockMvc.perform(get("/api/v1/backfills/bf_missing")).andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("响应不含密码（凭据只在执行时解密）")
    void responseHasNoPassword() throws Exception {
        String taskId = createTask("bf-脱敏-" + UUID.randomUUID());
        String jobId = createBackfill(taskId, body("orders", "KEY", "id", "1", "101", 2));

        MvcResult result = mockMvc.perform(post("/api/v1/backfills/" + jobId + "/start")).andReturn();
        String raw = result.getResponse().getContentAsString();
        assertThat(raw).doesNotContain("Bf#Mysql-1").doesNotContain("Bf#Doris-1");
    }


    @Test
    @DisplayName("多批次分片：每批用独立 label，行数累加（回归：曾因 label 复用静默丢数据）")
    void usesDistinctLabelPerBatch() throws Exception {
        // 每片读 3 批，每批 2 行
        when(sourceReader.read(any(BackfillSourceReader.ShardReadRequest.class), any()))
                .thenAnswer(invocation -> {
                    BackfillSourceReader.RowBatchConsumer consumer = invocation.getArgument(1);
                    for (int batch = 0; batch < 3; batch++) {
                        consumer.accept(List.of(
                                Map.of("id", batch * 2 + 1, "order_no", "A-" + batch + "-1"),
                                Map.of("id", batch * 2 + 2, "order_no", "A-" + batch + "-2")));
                    }
                    return 6L;
                });

        List<String> labels = new java.util.concurrent.CopyOnWriteArrayList<>();
        when(loadClient.load(any(DorisStreamLoadClient.LoadRequest.class)))
                .thenAnswer(invocation -> {
                    DorisStreamLoadClient.LoadRequest request = invocation.getArgument(0);
                    labels.add(request.label());
                    return new LoadResult(2, false, "Success");
                });

        String taskId = createTask("bf-多批次-" + UUID.randomUUID());
        String jobId = createBackfill(taskId, body("orders", "KEY", "id", "1", "101", 2));

        mockMvc.perform(post("/api/v1/backfills/" + jobId + "/start"))
                .andExpect(jsonPath("$.data.status").value("SUCCEEDED"))
                // 2 片 × 3 批 = 6 次导入，总行数 12（而不是每片只算第一批的 4）
                .andExpect(jsonPath("$.data.rowsLoaded").value(12));

        assertThat(labels).hasSize(6);
        assertThat(labels).as("每批 label 必须互不相同，否则 Doris 会去重丢弃")
                .doesNotHaveDuplicates();
        // 同一分片内批次序号从 0 递增
        assertThat(labels.stream().filter(label -> label.endsWith("_0_0")).count()).isEqualTo(1);
        assertThat(labels.stream().filter(label -> label.endsWith("_0_2")).count()).isEqualTo(1);
    }

    // ------------------------------------------------------------------ 工具

    /**
     * B65 附带修的真问题：进度写入**不能把取消标记冲掉**。
     *
     * <p>`updateJob` 的 SQL 会连 `cancel_requested` 一起写回，而执行器手里是**分片开始前**的
     * 作业快照（cancel=false）。原先每片写一次进度，窗口很小；改成每 2 秒写一次后，
     * 用户在执行中途点的「取消」几乎必然被下一次进度写入擦掉，最终还会被标成 SUCCEEDED。
     *
     * <p>用例：2 个分片，在第 1 个分片的第 10 批（进度落库点）请求取消，
     * 断言作业最终是 CANCELED、且第 2 个分片没有执行。
     */
    @Test
    @DisplayName("B65：执行中途取消不会被进度写入吞掉（最终 CANCELED）")
    void cancelSurvivesProgressWrites() throws Exception {
        String taskId = createTask("bf-取消-" + UUID.randomUUID());
        String jobId = createBackfill(taskId, body("orders", "KEY", "id", "1", "101", 2));

        AtomicInteger batches = new AtomicInteger();
        when(sourceReader.read(any(BackfillSourceReader.ShardReadRequest.class), any()))
                .thenAnswer(invocation -> {
                    BackfillSourceReader.RowBatchConsumer consumer = invocation.getArgument(1);
                    for (int i = 0; i < 25; i++) {
                        consumer.accept(List.of(Map.of("id", i + 1, "order_no", "C-" + i)));
                    }
                    return 25L;
                });
        when(loadClient.load(any(DorisStreamLoadClient.LoadRequest.class)))
                .thenAnswer(invocation -> {
                    if (batches.incrementAndGet() == 10) {
                        // 模拟用户在长分片执行中点「取消」
                        repository.requestCancel(jobId);
                    }
                    return new LoadResult(1, false, "Success");
                });

        mockMvc.perform(post("/api/v1/backfills/" + jobId + "/start"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("CANCELED"));

        var shards = repository.findShards(jobId);
        assertThat(shards.get(0).status().name()).isEqualTo("SUCCEEDED");
        assertThat(shards.get(1).status().name()).as("取消后不应再执行后续分片").isEqualTo("PENDING");
        assertThat(repository.findJob(jobId).orElseThrow().cancelRequested())
                .as("取消标记必须仍然保存着").isTrue();
    }

    /**
     * B65：分片**执行中**就必须能看到 RUNNING 与已加载行数。
     *
     * <p>原实现只在分片结束时写一次 rows_loaded，于是慢分片全程显示 PENDING/0 行。
     * 2026-11-26 的 B34 压测就是这样：Doris 已写入 275,001 行，接口仍报 rowsLoaded=0，
     * 运维无法区分"在推进"和"卡死"，很可能误判后重跑（浪费数小时）。
     *
     * <p>用例在 Stream Load 的第 10 批（进度节流阈值）处**直接查库**，断言那一刻状态已是
     * RUNNING 且行数已累加——而不是等到跑完。
     */
    @Test
    @DisplayName("B65：分片执行中可见 RUNNING 与已加载行数，不再全程 PENDING/0")
    void reportsProgressWhileShardIsRunning() throws Exception {
        String taskId = createTask("bf-进度-" + UUID.randomUUID());
        String jobId = createBackfill(taskId, body("orders", "KEY", "id", "1", "101", 1));

        AtomicReference<String> midStatus = new AtomicReference<>();
        AtomicReference<Long> midRows = new AtomicReference<>();
        AtomicReference<Long> midJobRows = new AtomicReference<>();
        AtomicInteger batches = new AtomicInteger();

        // 25 批 × 2 行；每 10 批触发一次进度落库 → 第 10 批时库中应已有进度
        when(sourceReader.read(any(BackfillSourceReader.ShardReadRequest.class), any()))
                .thenAnswer(invocation -> {
                    BackfillSourceReader.RowBatchConsumer consumer = invocation.getArgument(1);
                    for (int i = 0; i < 25; i++) {
                        consumer.accept(List.of(
                                Map.of("id", i * 2 + 1, "order_no", "P-" + i),
                                Map.of("id", i * 2 + 2, "order_no", "P-" + i)));
                    }
                    return 50L;
                });
        when(loadClient.load(any(DorisStreamLoadClient.LoadRequest.class)))
                .thenAnswer(invocation -> {
                    int nth = batches.incrementAndGet();
                    if (nth == 10 || nth == 20) {
                        var shard = repository.findShards(jobId).get(0);
                        midStatus.set(shard.status().name());
                        midRows.set(shard.rowsLoaded());
                        midJobRows.set(repository.findJob(jobId).orElseThrow().rowsLoaded());
                    }
                    return new LoadResult(2, false, "Success");
                });

        mockMvc.perform(post("/api/v1/backfills/" + jobId + "/start"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.data.rowsLoaded").value(50));

        assertThat(midStatus.get()).as("执行中的分片状态").isEqualTo("RUNNING");
        assertThat(midRows.get()).as("执行中已加载行数应已累加").isPositive();
        assertThat(midJobRows.get()).as("作业级行数也应同步推进").isPositive();
    }

    private String body(String table, String mode, String column, String start, String end, int shards)
            throws Exception {        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("tableName", table);
        payload.put("mode", mode);
        payload.put("rangeColumn", column);
        payload.put("rangeStart", start);
        payload.put("rangeEnd", end);
        payload.put("shardCount", shards);
        payload.put("batchSize", 500);
        payload.put("maxAttempts", 2);
        return objectMapper.writeValueAsString(payload);
    }

    private String createBackfill(String taskId, String body) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/tasks/" + taskId + "/backfills")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString())
                .path("data").path("id").asText();
    }

    private String createTask(String name) throws Exception {
        String sourceId = createDatasource("mysql", "MYSQL", "demo", null, "Bf#Mysql-1");
        String sinkId = createDatasource("doris", "DORIS", "ods", 8030, "Bf#Doris-1");

        Map<String, Object> table = new LinkedHashMap<>();
        table.put("sourceTable", "demo.orders");
        table.put("sinkTable", "ods.orders");
        table.put("columns", List.of(
                Map.of("sourceColumn", "id", "sinkColumn", "id"),
                Map.of("sourceColumn", "order_no", "sinkColumn", "order_no")));

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", name);
        payload.put("sourceDatasourceId", sourceId);
        payload.put("sinkDatasourceId", sinkId);
        payload.put("sharedTableWriteAcknowledged", true);
        payload.put("tables", List.of(table));

        MvcResult result = mockMvc.perform(post("/api/v1/tasks")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload)))
                .andReturn();
        String responseBody = result.getResponse().getContentAsString();
        assertThat(result.getResponse().getStatus()).as("创建任务失败: %s", responseBody).isEqualTo(201);
        return objectMapper.readTree(responseBody).path("data").path("id").asText();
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
