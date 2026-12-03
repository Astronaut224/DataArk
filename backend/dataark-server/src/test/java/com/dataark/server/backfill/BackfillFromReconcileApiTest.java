package com.dataark.server.backfill;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.dataark.server.backfill.load.DorisStreamLoadClient;
import com.dataark.server.backfill.load.LoadResult;
import com.dataark.server.backfill.source.BackfillSourceReader;
import com.dataark.server.reconcile.ReconcileRowSource;
import com.dataark.server.reconcile.ValueNormalizer;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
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
 * 补数联动（B20）API 测试。
 *
 * <p>三条刻意保留的诚实边界都要有测试：
 * <ol>
 *   <li>EXTRA（多余键）补不了 —— 必须明确拒绝或说明，不能假装能修；</li>
 *   <li>截断的核对不能用于补数 —— 否则只修了「已扫描前缀」里的差异；</li>
 *   <li>抽样覆盖不完整时，返回的 message 必须写清楚还剩多少未覆盖。</li>
 * </ol>
 */
@SpringBootTest(properties = "spring.main.allow-bean-definition-overriding=true")
@AutoConfigureMockMvc
@ActiveProfiles("test")
class BackfillFromReconcileApiTest {

    @TestConfiguration
    static class SyncConfig {
        @Bean(name = "backfillRunnableExecutor")
        Executor syncBackfillExecutor() {
            return Runnable::run;
        }

        @Bean(name = "reconcileExecutor")
        Executor syncReconcileExecutor() {
            return Runnable::run;
        }
    }

    private static final AtomicInteger SERVER_ID_SEQ = new AtomicInteger(26000);

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @MockitoBean(name = "reconcileSourceReader")
    private ReconcileRowSource reconcileSource;

    @MockitoBean(name = "reconcileSinkReader")
    private ReconcileRowSource reconcileSink;

    @MockitoBean
    private BackfillSourceReader backfillSource;

    @MockitoBean
    private DorisStreamLoadClient loadClient;

    @BeforeEach
    void stub() {
        // 补数：每片读 1 行、加载 1 行
        when(backfillSource.read(any(BackfillSourceReader.ShardReadRequest.class), any()))
                .thenAnswer(invocation -> {
                    BackfillSourceReader.RowBatchConsumer consumer = invocation.getArgument(1);
                    consumer.accept(List.of(Map.of("id", 1, "order_no", "NO-1")));
                    return 1L;
                });
        when(loadClient.load(any(DorisStreamLoadClient.LoadRequest.class)))
                .thenReturn(new LoadResult(1, false, "Success"));
    }

    private static ReconcileRowSource.ScannedRow row(String keyText, String... values) {
        List<String> list = List.of(values);
        return new ReconcileRowSource.ScannedRow(keyText, ValueNormalizer.hashOf(list), list);
    }

    @Test
    @DisplayName("缺失键 + 字段差异：按差异键发起补数，KEYS 模式跑成功并说明覆盖情况")
    void createsBackfillFromDiffs() throws Exception {
        // 源端 1、2、3；目标端缺 2、3 内容不同、4 多余
        when(reconcileSource.scan(any())).thenReturn(new ReconcileRowSource.ScanResult(List.of(
                row("1=1", "1", "a"), row("1=2", "2", "src-2"), row("1=3", "3", "src-3-new")), false));
        when(reconcileSink.scan(any())).thenReturn(new ReconcileRowSource.ScanResult(List.of(
                row("1=1", "1", "a"), row("1=3", "3", "src-3-old"), row("1=4", "4", "sink-4")), false));

        String taskId = createTask("联动-" + UUID.randomUUID());
        String reconcileId = runReconcile(taskId);

        MvcResult result = mockMvc.perform(post("/api/v1/tasks/" + taskId + "/backfills/from-reconcile")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("reconcileJobId", reconcileId))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.mode").value("KEYS"))
                .andExpect(jsonPath("$.data.status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.data.rangeColumn").value("id"))
                .andExpect(jsonPath("$.data.notes").value(
                        org.hamcrest.Matchers.containsString("已按核对差异发起补数")))
                .andExpect(jsonPath("$.data.notes").value(
                        org.hamcrest.Matchers.containsString("多余键")))
                .andReturn();

        // 只补「缺失键 + 字段差异」两个键（多余键 4 不在其中）
        String body = result.getResponse().getContentAsString();
        assertThat(body).contains("覆盖 2 个键");
        assertThat(body).doesNotContain("覆盖 3 个键");
    }

    @Test
    @DisplayName("只有多余键：明确拒绝并说明补数无法删除目标端多出的行")
    void rejectsExtraOnlyDifferences() throws Exception {
        when(reconcileSource.scan(any())).thenReturn(new ReconcileRowSource.ScanResult(
                List.of(row("1=1", "1", "a")), false));
        when(reconcileSink.scan(any())).thenReturn(new ReconcileRowSource.ScanResult(List.of(
                row("1=1", "1", "a"), row("1=9", "9", "ghost")), false));

        String taskId = createTask("仅多余-" + UUID.randomUUID());
        String reconcileId = runReconcile(taskId);

        mockMvc.perform(post("/api/v1/tasks/" + taskId + "/backfills/from-reconcile")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                Map.of("reconcileJobId", reconcileId, "kinds", List.of("EXTRA")))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("无法通过补数修复")));
    }

    @Test
    @DisplayName("截断的核对不能用于补数（差异只覆盖已扫描前缀）")
    void rejectsTruncatedReconcile() throws Exception {
        when(reconcileSource.scan(any())).thenReturn(new ReconcileRowSource.ScanResult(
                List.of(row("1=1", "1", "a")), true));
        when(reconcileSink.scan(any())).thenReturn(new ReconcileRowSource.ScanResult(
                List.of(row("1=2", "2", "b")), true));

        String taskId = createTask("截断-" + UUID.randomUUID());
        String reconcileId = runReconcile(taskId);

        mockMvc.perform(post("/api/v1/tasks/" + taskId + "/backfills/from-reconcile")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("reconcileJobId", reconcileId))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("未完整")));
    }

    @Test
    @DisplayName("核对一致时无需补数")
    void rejectsReconcileWithoutDiff() throws Exception {
        when(reconcileSource.scan(any())).thenReturn(new ReconcileRowSource.ScanResult(
                List.of(row("1=1", "1", "a")), false));
        when(reconcileSink.scan(any())).thenReturn(new ReconcileRowSource.ScanResult(
                List.of(row("1=1", "1", "a")), false));

        String taskId = createTask("一致-" + UUID.randomUUID());
        String reconcileId = runReconcile(taskId);

        mockMvc.perform(post("/api/v1/tasks/" + taskId + "/backfills/from-reconcile")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("reconcileJobId", reconcileId))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("没有发现差异")));
    }

    @Test
    @DisplayName("跨任务使用核对记录被拒绝")
    void rejectsCrossTaskReconcile() throws Exception {
        when(reconcileSource.scan(any())).thenReturn(new ReconcileRowSource.ScanResult(
                List.of(row("1=1", "1", "a")), false));
        when(reconcileSink.scan(any())).thenReturn(new ReconcileRowSource.ScanResult(
                List.of(row("1=2", "2", "b")), false));

        String taskA = createTask("任务A-" + UUID.randomUUID());
        String taskB = createTask("任务B-" + UUID.randomUUID());
        String reconcileId = runReconcile(taskA);

        mockMvc.perform(post("/api/v1/tasks/" + taskB + "/backfills/from-reconcile")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("reconcileJobId", reconcileId))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("不属于当前任务")));
    }

    @Test
    @DisplayName("不存在的核对记录：404")
    void rejectsUnknownReconcile() throws Exception {
        String taskId = createTask("未知-" + UUID.randomUUID());

        mockMvc.perform(post("/api/v1/tasks/" + taskId + "/backfills/from-reconcile")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("reconcileJobId", "rec_missing"))))
                .andExpect(status().isNotFound());
    }

    // ------------------------------------------------------------------ 工具

    private String runReconcile(String taskId) throws Exception {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("tableName", "orders");
        payload.put("keyColumns", List.of("id"));
        payload.put("comparedColumns", List.of("id", "order_no"));
        payload.put("maxKeys", 1000);
        payload.put("sampleLimit", 50);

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

    private String createTask(String name) throws Exception {
        String sourceId = createDatasource("mysql");
        String sinkId = createDatasource("doris");

        List<Map<String, Object>> columns = new ArrayList<>();
        columns.add(Map.of("sourceColumn", "id", "sinkColumn", "id"));
        columns.add(Map.of("sourceColumn", "order_no", "sinkColumn", "order_no"));

        Map<String, Object> table = new LinkedHashMap<>();
        table.put("sourceTable", "demo.orders");
        table.put("sinkTable", "demo.orders");
        table.put("columns", columns);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", name);
        payload.put("sourceDatasourceId", sourceId);
        payload.put("sinkDatasourceId", sinkId);
        payload.put("serverId", nextServerId());
        payload.put("sharedTableWriteAcknowledged", true);
        payload.put("tables", List.of(table));

        MvcResult result = mockMvc.perform(post("/api/v1/tasks")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload)))
                .andReturn();
        String body = result.getResponse().getContentAsString();
        assertThat(result.getResponse().getStatus()).as("建任务失败: %s", body).isEqualTo(201);
        return objectMapper.readTree(body).path("data").path("id").asText();
    }

    private String createDatasource(String type) throws Exception {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", type + "-" + UUID.randomUUID());
        payload.put("type", type.equals("mysql") ? "MYSQL" : "DORIS");
        payload.put("host", "127.0.0.1");
        payload.put("port", type.equals("mysql") ? 3306 : 9030);
        if (type.equals("doris")) {
            payload.put("httpPort", 8030);
        }
        payload.put("database", "demo");
        payload.put("username", "reader");
        payload.put("password", "Link#Test-1");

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
