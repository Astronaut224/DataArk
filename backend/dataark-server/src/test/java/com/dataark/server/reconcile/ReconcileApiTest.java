package com.dataark.server.reconcile;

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
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * 数据核对 API 测试（T008）。
 *
 * <p>源端/目标端读取用假实现（返回构造好的行），执行器换成就地执行，
 * 因此断言的是**真实比对逻辑**：四类差异分开统计、样本可复现、截断必须标注。
 */
@SpringBootTest(properties = "spring.main.allow-bean-definition-overriding=true")
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ReconcileApiTest {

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

    @BeforeEach
    void stub() {
        // 默认两侧一致：id=1, name=a
        when(sourceReader.scan(any())).thenReturn(new ReconcileRowSource.ScanResult(
                List.of(row("1=1", "1", "a")), false));
        when(sinkReader.scan(any())).thenReturn(new ReconcileRowSource.ScanResult(
                List.of(row("1=1", "1", "a")), false));
    }

    @Test
    @DisplayName("两侧完全一致：SUCCEEDED，四类差异均为 0")
    void reportsSuccessWhenIdentical() throws Exception {
        String taskId = createTask("核对一致-" + UUID.randomUUID(), null);
        String jobId = createAndStart(taskId);

        mockMvc.perform(get("/api/v1/reconciliations/" + jobId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.data.missingKeys").value(0))
                .andExpect(jsonPath("$.data.extraKeys").value(0))
                .andExpect(jsonPath("$.data.fieldDiffs").value(0))
                .andExpect(jsonPath("$.data.truncated").value(false))
                .andExpect(jsonPath("$.data.taskVersion").value(1))
                .andExpect(jsonPath("$.data.message").value(org.hamcrest.Matchers.containsString("未发现差异")));
    }

    @Test
    @DisplayName("四类差异分开报告：缺失键、多余键、字段差异（含可复现样本）")
    void reportsAllDiffKinds() throws Exception {
        when(sourceReader.scan(any())).thenReturn(new ReconcileRowSource.ScanResult(List.of(
                row("1=1", "1", "a"),        // 两侧一致
                row("1=2", "2", "src-only"), // 目标端没有 → MISSING
                row("1=3", "3", "src-new")   // 目标端是旧值 → FIELD
        ), false));
        when(sinkReader.scan(any())).thenReturn(new ReconcileRowSource.ScanResult(List.of(
                row("1=1", "1", "a"),
                row("1=3", "3", "sink-old"),
                row("1=4", "4", "sink-only")  // 源端没有 → EXTRA
        ), false));

        String taskId = createTask("核对差异-" + UUID.randomUUID(), null);
        String jobId = createAndStart(taskId);

        mockMvc.perform(get("/api/v1/reconciliations/" + jobId))
                .andExpect(jsonPath("$.data.status").value("DIFF_FOUND"))
                .andExpect(jsonPath("$.data.missingKeys").value(1))
                .andExpect(jsonPath("$.data.extraKeys").value(1))
                .andExpect(jsonPath("$.data.fieldDiffs").value(1))
                .andExpect(jsonPath("$.data.sourceKeys").value(3))
                .andExpect(jsonPath("$.data.sinkKeys").value(3));

        // 缺失键样本
        mockMvc.perform(get("/api/v1/reconciliations/" + jobId + "/diffs").param("kind", "MISSING"))
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].keyValue").value("1=2"))
                .andExpect(jsonPath("$.data[0].sourceValue").value(org.hamcrest.Matchers.containsString("src-only")));

        // 多余键样本
        mockMvc.perform(get("/api/v1/reconciliations/" + jobId + "/diffs").param("kind", "EXTRA"))
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].keyValue").value("1=4"));

        // 字段差异要指到具体列
        mockMvc.perform(get("/api/v1/reconciliations/" + jobId + "/diffs").param("kind", "FIELD"))
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].keyValue").value("1=3"))
                .andExpect(jsonPath("$.data[0].columnName").value("name"))
                .andExpect(jsonPath("$.data[0].sourceValue").value("src-new"))
                .andExpect(jsonPath("$.data[0].sinkValue").value("sink-old"));
    }

    @Test
    @DisplayName("超过扫描上限：truncated=true，文案明确写「未完整核对」（不能假装一致）")
    void flagsTruncation() throws Exception {
        when(sourceReader.scan(any())).thenReturn(new ReconcileRowSource.ScanResult(
                List.of(row("1=1", "1", "a")), true));
        when(sinkReader.scan(any())).thenReturn(new ReconcileRowSource.ScanResult(
                List.of(row("1=1", "1", "a")), true));

        String taskId = createTask("核对截断-" + UUID.randomUUID(), null);
        String jobId = createAndStart(taskId);

        mockMvc.perform(get("/api/v1/reconciliations/" + jobId))
                .andExpect(jsonPath("$.data.truncated").value(true))
                .andExpect(jsonPath("$.data.message").value(
                        org.hamcrest.Matchers.containsString("未完整核对")));
    }

    @Test
    @DisplayName("未配置 sequence 列时，结论附带乱序/并发写入提示")
    void warnsWithoutSequenceProtection() throws Exception {
        String taskId = createTask("核对无保护-" + UUID.randomUUID(), null);
        String jobId = createAndStart(taskId);

        mockMvc.perform(get("/api/v1/reconciliations/" + jobId))
                .andExpect(jsonPath("$.data.sequenceProtected").value(false))
                .andExpect(jsonPath("$.data.message").value(
                        org.hamcrest.Matchers.containsString("sequence 列")));
    }

    @Test
    @DisplayName("配置 sequence 列时不追加该提示")
    void noWarningWithSequenceProtection() throws Exception {
        String taskId = createTask("核对有保护-" + UUID.randomUUID(), "ver");
        String jobId = createAndStart(taskId);

        mockMvc.perform(get("/api/v1/reconciliations/" + jobId))
                .andExpect(jsonPath("$.data.sequenceProtected").value(true))
                .andExpect(jsonPath("$.data.message").value(
                        org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("未配置 sequence"))));
    }

    @Test
    @DisplayName("时间范围核对：谓词传给两侧读取器（月/日计数口径）")
    void passesRangePredicate() throws Exception {
        List<String> predicates = new ArrayList<>();
        when(sourceReader.scan(any())).thenAnswer(invocation -> {
            ReconcileRowSource.ScanRequest request = invocation.getArgument(0);
            predicates.add(request.predicate());
            return new ReconcileRowSource.ScanResult(List.of(row("1=1", "1", "a")), false);
        });

        String taskId = createTask("核对范围-" + UUID.randomUUID(), null);
        Map<String, Object> payload = reconcileBody(taskId, "orders");
        payload.put("rangeMode", "TIME");
        payload.put("rangeColumn", "created_at");
        payload.put("rangeStart", "2026-11-01T00:00:00");
        payload.put("rangeEnd", "2026-12-01T00:00:00");

        String jobId = createAndStart(taskId, payload);

        assertThat(predicates).hasSize(1);
        assertThat(predicates.get(0))
                .isEqualTo("created_at >= '2026-11-01T00:00:00' AND created_at < '2026-12-01T00:00:00'");

        mockMvc.perform(get("/api/v1/reconciliations/" + jobId))
                .andExpect(jsonPath("$.data.rangeMode").value("TIME"))
                .andExpect(jsonPath("$.data.rangeColumn").value("created_at"));
    }

    @Test
    @DisplayName("参数校验：表不在任务里、键列不在映射里、键列未包含在比对列里、kind 非法")
    void validatesInputs() throws Exception {
        String taskId = createTask("核对校验-" + UUID.randomUUID(), null);

        // 表不在任务配置里
        mockMvc.perform(post("/api/v1/tasks/" + taskId + "/reconciliations")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(reconcileBody(taskId, "other_table"))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("不在任务配置")));

        // 键列不在字段映射里
        Map<String, Object> badKey = reconcileBody(taskId, "orders");
        badKey.put("keyColumns", List.of("not_mapped"));
        mockMvc.perform(post("/api/v1/tasks/" + taskId + "/reconciliations")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(badKey)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("字段映射")));

        // 键列必须在比对列里（否则「同键不同内容」永远发现不了）
        Map<String, Object> keyNotCompared = reconcileBody(taskId, "orders");
        keyNotCompared.put("keyColumns", List.of("id"));
        keyNotCompared.put("comparedColumns", List.of("name"));
        mockMvc.perform(post("/api/v1/tasks/" + taskId + "/reconciliations")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(keyNotCompared)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("必须包含在比对列里")));

        // 未知 job → 404；kind 非法 → 400
        mockMvc.perform(get("/api/v1/reconciliations/rec_missing")).andExpect(status().isNotFound());
        String jobId = createAndStart(taskId);
        mockMvc.perform(get("/api/v1/reconciliations/" + jobId + "/diffs").param("kind", "WRONG"))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("执行失败时状态 FAILED 且原因可读（不静默吞掉）")
    void marksFailedWhenReaderThrows() throws Exception {
        when(sourceReader.scan(any())).thenThrow(new IllegalStateException("源库连接失败"));
        String taskId = createTask("核对失败-" + UUID.randomUUID(), null);
        String jobId = createAndStart(taskId);

        mockMvc.perform(get("/api/v1/reconciliations/" + jobId))
                .andExpect(jsonPath("$.data.status").value("FAILED"))
                .andExpect(jsonPath("$.data.message").value(
                        org.hamcrest.Matchers.containsString("源库连接失败")));
    }

    @Test
    @DisplayName("列表按任务返回历次核对（倒序）")
    void listsJobs() throws Exception {
        String taskId = createTask("核对列表-" + UUID.randomUUID(), null);
        createAndStart(taskId);
        createAndStart(taskId);

        mockMvc.perform(get("/api/v1/tasks/" + taskId + "/reconciliations"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(2));
    }

    // ------------------------------------------------------------------ 工具

    private static ReconcileRowSource.ScannedRow row(String keyText, String... values) {
        List<String> list = List.of(values);
        return new ReconcileRowSource.ScannedRow(keyText, ValueNormalizer.hashOf(list), list);
    }

    private Map<String, Object> reconcileBody(String taskId, String table) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("tableName", table);
        payload.put("keyColumns", List.of("id"));
        payload.put("comparedColumns", List.of("id", "name"));
        payload.put("maxKeys", 1000);
        payload.put("sampleLimit", 50);
        return payload;
    }

    private String createAndStart(String taskId) throws Exception {
        return createAndStart(taskId, reconcileBody(taskId, "orders"));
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

    private String createTask(String name, String sequenceColumn) throws Exception {
        String sourceId = createDatasource("mysql", "MYSQL", "demo");
        String sinkId = createDatasource("doris", "DORIS", "ods");

        List<Map<String, Object>> columns = sequenceColumn == null
                ? List.of(Map.of("sourceColumn", "id", "sinkColumn", "id"),
                        Map.of("sourceColumn", "order_no", "sinkColumn", "name"))
                : List.of(Map.of("sourceColumn", "id", "sinkColumn", "id"),
                        Map.of("sourceColumn", "order_no", "sinkColumn", "name"),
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
        payload.put("port", type.equals("DORIS") ? 9030 : 3306);
        if (type.equals("DORIS")) {
            payload.put("httpPort", 8030);
        }
        payload.put("database", database);
        payload.put("username", "reader");
        payload.put("password", "Rec#Test-1");

        MvcResult result = mockMvc.perform(post("/api/v1/datasources")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload)))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString())
                .path("data").path("id").asText();
    }

    private static final java.util.concurrent.atomic.AtomicInteger SERVER_ID_SEQ =
            new java.util.concurrent.atomic.AtomicInteger(25000);

    private static String nextServerId() {
        int base = SERVER_ID_SEQ.addAndGet(10);
        return base + "-" + (base + 4);
    }

    @Test
    @DisplayName("P4 全表残留扫描：不带分片/范围谓词，能看见边界外的残留键")
    void residualScanIgnoresShardPredicate() throws Exception {
        // 目标端有一条源端没有的键（边界外残留）
        when(sourceReader.scan(any())).thenReturn(new ReconcileRowSource.ScanResult(
                List.of(row("1=1", "1", "a")), false));
        when(sinkReader.scan(any())).thenReturn(new ReconcileRowSource.ScanResult(
                List.of(row("1=1", "1", "a"), row("1=99", "99", "residual")), false));

        String taskId = createTask("残留扫描-" + UUID.randomUUID(), null);
        String jobId = createAndStart(taskId);

        org.mockito.ArgumentCaptor<ReconcileRowSource.ScanRequest> captor =
                org.mockito.ArgumentCaptor.forClass(ReconcileRowSource.ScanRequest.class);
        org.mockito.Mockito.clearInvocations(sourceReader, sinkReader);

        mockMvc.perform(get("/api/v1/reconciliations/" + jobId + "/residual-scan?limit=100"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.extras.length()").value(1))
                .andExpect(jsonPath("$.data.extras[0].keyText").value("1=99"))
                .andExpect(jsonPath("$.data.truncated").value(false));

        org.mockito.Mockito.verify(sourceReader).scan(captor.capture());
        // 关键：全表扫描不能带任何范围谓词（否则边界外的残留永远看不见）
        assertThat(captor.getValue().predicate()).isNull();
        org.mockito.Mockito.verify(sinkReader).scan(captor.capture());
        assertThat(captor.getValue().predicate()).isNull();
    }
}
