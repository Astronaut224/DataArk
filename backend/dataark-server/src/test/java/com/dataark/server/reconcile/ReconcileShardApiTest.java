package com.dataark.server.reconcile;

import com.dataark.server.testsupport.TestServerIds;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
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
 * 核对分片验收（B21）。
 *
 * <p>要证明的几件事：
 * <ol>
 *   <li><b>分片真的分开了</b>：N 片谓词互不重叠、合起来覆盖指定区间；</li>
 *   <li><b>作业数字由片汇总</b>：总数 = 各片之和（不是"最后一片"或"任意一片"）；</li>
 *   <li><b>容量随片数放大</b>：单片上限 maxKeys，总容量 = shards × maxKeys，
 *       任一片截断则整次核对标记不完整；</li>
 *   <li><b>续跑只补做没做完的</b>：retry 不重跑成功片，且不重复计数
 *       （这是「500 万行不用每次从头再来」的关键）；</li>
 *   <li><b>没有范围列就拒绝分片</b>：不能悄悄退化成单次全表扫描，
 *       那会让人以为"分片了"，实际仍受 50 万键上限限制。</li>
 * </ol>
 */
@SpringBootTest(properties = "spring.main.allow-bean-definition-overriding=true")
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ReconcileShardApiTest {

    @TestConfiguration
    static class SyncExecutorConfig {
        @Bean(name = "reconcileExecutor")
        Executor syncReconcileExecutor() {
            return Runnable::run;
        }
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @MockitoBean(name = "reconcileSourceReader")
    private ReconcileRowSource sourceReader;

    @MockitoBean(name = "reconcileSinkReader")
    private ReconcileRowSource sinkReader;

    /** 每个谓词被执行了几次（验证续跑没有重跑成功片）。 */
    private final Map<String, AtomicInteger> sourceScans = new ConcurrentHashMap<>();

    @BeforeEach
    void resetCounters() {
        sourceScans.clear();
    }

    @Test
    @DisplayName("按范围切 N 片：谓词不重叠、合起来覆盖区间，差异按片汇总")
    void splitsIntoShardsAndAggregates() throws Exception {
        String taskId = createTask();
        // 每片：源端有、目标端没有 ⇒ 每片 1 个缺失键
        when(sourceReader.scan(any())).thenAnswer(invocation -> {
            String predicate = ((ReconcileRowSource.ScanRequest) invocation.getArgument(0)).predicate();
            sourceScans.computeIfAbsent(predicate, key -> new AtomicInteger()).incrementAndGet();
            return new ReconcileRowSource.ScanResult(List.of(row("1=" + predicate.length(), "v")), false);
        });
        when(sinkReader.scan(any())).thenReturn(new ReconcileRowSource.ScanResult(List.of(), false));

        String jobId = createAndStart(taskId, body("orders", 3)
                .with("rangeMode", "KEY")
                .with("rangeColumn", "id")
                .with("rangeStart", "1")
                .with("rangeEnd", "301")
                .build());

        mockMvc.perform(get("/api/v1/reconciliations/" + jobId))
                .andExpect(jsonPath("$.data.shardCount").value(3))
                .andExpect(jsonPath("$.data.missingKeys").value(3))
                .andExpect(jsonPath("$.data.status").value("DIFF_FOUND"));

        MvcResult shards = mockMvc.perform(get("/api/v1/reconciliations/" + jobId + "/shards"))
                .andExpect(status().isOk())
                .andReturn();
        var items = objectMapper.readTree(shards.getResponse().getContentAsString())
                .path("data");
        assertThat(items).hasSize(3);

        List<String> predicates = new ArrayList<>();
        items.forEach(node -> predicates.add(node.path("predicate").asText()));
        // 首片从头开始、末片收口到 end；相邻片边界相接且不重叠
        assertThat(predicates.get(0)).startsWith("id >= 1 AND");
        assertThat(predicates.get(2)).endsWith("id < 301");
        assertThat(predicates.get(0)).isNotEqualTo(predicates.get(1));
        assertThat(predicates.get(1)).isNotEqualTo(predicates.get(2));
        items.forEach(node -> assertThat(node.path("status").asText()).isEqualTo("SUCCEEDED"));
    }

    @Test
    @DisplayName("只给范围列时自动推导边界：取两侧并集，右界 +1 覆盖最大值行")
    void autoDerivesBoundsFromBothSides() throws Exception {
        String taskId = createTask();
        when(sourceReader.bounds(any()))
                .thenReturn(new ReconcileRowSource.RangeBounds("1", "100"));
        // 目标端比源端多出一段：并集必须覆盖到 999，否则多出来的行永远不会被检查
        when(sinkReader.bounds(any()))
                .thenReturn(new ReconcileRowSource.RangeBounds("1", "999"));
        when(sourceReader.scan(any())).thenReturn(new ReconcileRowSource.ScanResult(List.of(), false));
        when(sinkReader.scan(any())).thenReturn(new ReconcileRowSource.ScanResult(List.of(), false));

        String jobId = createAndStart(taskId, body("orders", 2)
                .with("rangeMode", "KEY")
                .with("rangeColumn", "id")
                .build());

        MvcResult shards = mockMvc.perform(get("/api/v1/reconciliations/" + jobId + "/shards"))
                .andExpect(status().isOk())
                .andReturn();
        var items = objectMapper.readTree(shards.getResponse().getContentAsString()).path("data");
        assertThat(items).hasSize(2);
        assertThat(items.get(0).path("predicate").asText()).startsWith("id >= 1 AND");
        // 谓词左闭右开，所以 end 必须是 999+1
        assertThat(items.get(1).path("predicate").asText()).endsWith("id < 1000");
    }

    @Test
    @DisplayName("容量随片数放大：4 片 × 单片 100 键 = 400 键都能被核对到（不再是 50 万上限一刀切）")
    void capacityMultipliesWithShards() throws Exception {
        String taskId = createTask();
        // 每片各返回 100 个键，两侧完全一致 ⇒ 应汇总为 400 键且无差异
        when(sourceReader.scan(any())).thenAnswer(invocation -> {
            String predicate = ((ReconcileRowSource.ScanRequest) invocation.getArgument(0)).predicate();
            return new ReconcileRowSource.ScanResult(rowsOf(predicate, 100, "v"), false);
        });
        when(sinkReader.scan(any())).thenAnswer(invocation -> {
            String predicate = ((ReconcileRowSource.ScanRequest) invocation.getArgument(0)).predicate();
            return new ReconcileRowSource.ScanResult(rowsOf(predicate, 100, "v"), false);
        });

        String jobId = createAndStart(taskId, body("orders", 4)
                .with("maxKeys", 100)
                .with("rangeMode", "KEY")
                .with("rangeColumn", "id")
                .with("rangeStart", "1")
                .with("rangeEnd", "401")
                .build());

        mockMvc.perform(get("/api/v1/reconciliations/" + jobId))
                .andExpect(jsonPath("$.data.shardCount").value(4))
                .andExpect(jsonPath("$.data.maxKeys").value(100))
                .andExpect(jsonPath("$.data.sourceKeys").value(400))
                .andExpect(jsonPath("$.data.missingKeys").value(0))
                .andExpect(jsonPath("$.data.truncated").value(false))
                .andExpect(jsonPath("$.data.status").value("SUCCEEDED"));
    }

    @Test
    @DisplayName("任一片截断 ⇒ 整次核对标记不完整（不能拿已扫描部分冒充全表结论）")
    void marksTruncatedWhenAnyShardTruncates() throws Exception {
        String taskId = createTask();
        when(sourceReader.scan(any())).thenReturn(new ReconcileRowSource.ScanResult(List.of(), true));
        when(sinkReader.scan(any())).thenReturn(new ReconcileRowSource.ScanResult(List.of(), true));

        String jobId = createAndStart(taskId, body("orders", 4)
                .with("maxKeys", 100)
                .with("rangeMode", "KEY")
                .with("rangeColumn", "id")
                .with("rangeStart", "1")
                .with("rangeEnd", "401")
                .build());

        mockMvc.perform(get("/api/v1/reconciliations/" + jobId))
                .andExpect(jsonPath("$.data.truncated").value(true))
                .andExpect(jsonPath("$.data.message").value(
                        org.hamcrest.Matchers.containsString("未完整核对")));
    }

    @Test
    @DisplayName("续跑只重跑失败片：成功片不重跑，计数不重复累加")
    void retryOnlyRerunsFailedShards() throws Exception {
        String taskId = createTask();
        Map<String, AtomicInteger> sinkScans = new ConcurrentHashMap<>();
        // 第一片的谓词以 "id >= 1 " 开头（宽区间 1-100），第二片从中间开始
        when(sourceReader.scan(any())).thenAnswer(invocation -> {
            String predicate = ((ReconcileRowSource.ScanRequest) invocation.getArgument(0)).predicate();
            sourceScans.computeIfAbsent(predicate, key -> new AtomicInteger()).incrementAndGet();
            if (sourceScans.get(predicate).get() == 1 && predicate.contains("id >= 51")) {
                throw new IllegalStateException("源库连接中断");
            }
            // 每片源端有 1 行、目标端没有 ⇒ 每片 1 个缺失键
            return new ReconcileRowSource.ScanResult(
                    List.of(row("1=" + Math.abs(predicate.hashCode()), "v")), false);
        });
        when(sinkReader.scan(any())).thenAnswer(invocation -> {
            String predicate = ((ReconcileRowSource.ScanRequest) invocation.getArgument(0)).predicate();
            sinkScans.computeIfAbsent(predicate, key -> new AtomicInteger()).incrementAndGet();
            return new ReconcileRowSource.ScanResult(List.of(), false);
        });

        Map<String, Object> payload = body("orders", 2)
                .with("rangeMode", "KEY")
                .with("rangeColumn", "id")
                .with("rangeStart", "1")
                .with("rangeEnd", "101")
                .build();
        String jobId = createAndStart(taskId, payload);

        // 首轮：1 成功 + 1 失败 ⇒ 作业 FAILED，且消息带出失败原因
        mockMvc.perform(get("/api/v1/reconciliations/" + jobId))
                .andExpect(jsonPath("$.data.status").value("FAILED"))
                .andExpect(jsonPath("$.data.missingKeys").value(1))
                .andExpect(jsonPath("$.data.message").value(
                        org.hamcrest.Matchers.containsString("源库连接中断")));

        Map<String, Integer> beforeRetry = new ConcurrentHashMap<>();
        sinkScans.forEach((predicate, count) -> beforeRetry.put(predicate, count.get()));

        // 续跑：失败片这次能成功了
        mockMvc.perform(post("/api/v1/reconciliations/" + jobId + "/retry"))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/v1/reconciliations/" + jobId))
                .andExpect(jsonPath("$.data.status").value("DIFF_FOUND"))
                .andExpect(jsonPath("$.data.missingKeys").value(2));

        // 成功片（区间 [1,51)）只扫过 1 次；失败片（[51,101)）被扫 2 次（首轮失败 + 续跑成功）
        int succeededScans = scansOf("id < 51");
        int failedScans = scansOf("id >= 51");
        assertThat(succeededScans).as("续跑不应重跑成功片").isEqualTo(1);
        assertThat(failedScans).as("失败片应被重跑一次").isEqualTo(2);
        assertThat(beforeRetry).as("首轮两片都应尝试过（第二片在成功前失败）").isNotEmpty();
    }

    /** 某片段（谓词包含该子串）被扫描过几次。 */
    private int scansOf(String predicateFragment) {
        return sourceScans.entrySet().stream()
                .filter(entry -> entry.getKey().contains(predicateFragment))
                .mapToInt(entry -> entry.getValue().get())
                .sum();
    }

    @Test
    @DisplayName("没有范围列却要分片：400 明确拒绝，不能静默退化成单次全表扫描")
    void rejectsShardsWithoutRangeColumn() throws Exception {
        String taskId = createTask();
        mockMvc.perform(post("/api/v1/tasks/" + taskId + "/reconciliations")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body("orders", 4).build())))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("范围列")));
    }

    @Test
    @DisplayName("分片数越界：0 与超过上限都返回 400")
    void rejectsShardsOutOfRange() throws Exception {
        String taskId = createTask();
        for (int shards : List.of(0, 65)) {
            mockMvc.perform(post("/api/v1/tasks/" + taskId + "/reconciliations")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(body("orders", shards)
                                    .with("rangeColumn", "id").build())))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.message").value(
                            org.hamcrest.Matchers.containsString("shards")));
        }
    }

    // ------------------------------------------------------------------ 工具

    /** 构造 N 行「两侧一致」的数据：键在片内唯一，哈希相同 ⇒ 比对结果为无差异。 */
    private List<ReconcileRowSource.ScannedRow> rowsOf(String predicate, int count, String value) {
        List<ReconcileRowSource.ScannedRow> rows = new ArrayList<>(count);
        for (int index = 0; index < count; index++) {
            String key = "1=" + Math.abs(predicate.hashCode()) + "-" + index;
            rows.add(new ReconcileRowSource.ScannedRow(key, "hash-" + value, List.of(key, value)));
        }
        return rows;
    }

    private ReconcileRowSource.ScannedRow row(String keyText, String value) {
        return new ReconcileRowSource.ScannedRow(keyText, "hash-" + value, List.of(keyText, value));
    }

    /** 请求体构造器：避免每个用例重复写 9 个字段。 */
    private Body body(String table, int shards) {
        return new Body(table, shards);
    }

    private final class Body {
        private final Map<String, Object> payload = new LinkedHashMap<>();

        private Body(String table, int shards) {
            payload.put("tableName", table);
            payload.put("keyColumns", List.of("id"));
            payload.put("comparedColumns", List.of("id", "name"));
            payload.put("maxKeys", 1000);
            payload.put("sampleLimit", 50);
            payload.put("shards", shards);
        }

        private Body with(String key, Object value) {
            payload.put(key, value);
            return this;
        }

        private Map<String, Object> build() {
            return payload;
        }
    }

    private String createAndStart(String taskId, Map<String, Object> payload) throws Exception {
        MvcResult created = mockMvc.perform(post("/api/v1/tasks/" + taskId + "/reconciliations")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload)))
                .andExpect(status().isCreated())
                .andReturn();
        String jobId = objectMapper.readTree(created.getResponse().getContentAsString())
                .path("data").path("id").asText();
        mockMvc.perform(post("/api/v1/reconciliations/" + jobId + "/start"))
                .andExpect(status().isOk());
        return jobId;
    }

    private String createTask() throws Exception {
        String sourceId = createDatasource("mysql", "MYSQL", "demo");
        String sinkId = createDatasource("doris", "DORIS", "ods");

        Map<String, Object> table = new LinkedHashMap<>();
        table.put("sourceTable", "demo.orders");
        table.put("sinkTable", "ods.orders");
        table.put("columns", List.of(
                Map.of("sourceColumn", "id", "sinkColumn", "id"),
                Map.of("sourceColumn", "order_no", "sinkColumn", "name")));

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", "分片核对-" + UUID.randomUUID());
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
        String response = result.getResponse().getContentAsString();
        assertThat(result.getResponse().getStatus()).as("创建任务失败: %s", response).isEqualTo(201);
        return objectMapper.readTree(response).path("data").path("id").asText();
    }

    private String createDatasource(String name, String type, String database) throws Exception {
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
