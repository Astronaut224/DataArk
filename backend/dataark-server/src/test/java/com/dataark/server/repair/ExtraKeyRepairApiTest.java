package com.dataark.server.repair;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.dataark.server.reconcile.ReconcileJobRecord;
import com.dataark.server.reconcile.ReconcileRepository;
import com.dataark.server.reconcile.ReconcileRowSource;
import com.dataark.server.reconcile.ReconcileStatus;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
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
 * 多余键修复（B29，ADR-0037）。
 *
 * <p>这是本仓库唯一会**删除生产数据**的功能，所以测试重点不是"能删掉"，而是这些安全属性：
 * <ol>
 *   <li>计划阶段**一行都不删**（删除必须显式确认）；</li>
 *   <li>必须带 `reason` 与 `acknowledgeDestructive=true`——"批准"要落在请求里，而不是口头；</li>
 *   <li>核对被截断 / 复核被截断 / 键非整数 → 拒绝删除（宁可不修，不可误删）；</li>
 *   <li>确认时**再复核一次**：源端已经补回来的键绝不删（只删"计划时多余且此刻仍多余"）；</li>
 *   <li>删完留快照与审计，失败如实标 FAILED 且不重试。</li>
 * </ol>
 *
 * <p>只 mock 了两侧「读行」与「删行」——`ReconcileService#scanExtraKeys`（重新计算多余键）
 * 是真实执行的，因为"删除依据算错"是这条链路上最危险的一环。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@MockitoSettings(strictness = Strictness.LENIENT)
class ExtraKeyRepairApiTest {

    private static final AtomicInteger SERVER_ID_SEQ = new AtomicInteger(28000);

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private ReconcileRepository reconcileRepository;

    @MockitoBean(name = "reconcileSourceReader")
    private ReconcileRowSource sourceReader;

    @MockitoBean(name = "reconcileSinkReader")
    private ReconcileRowSource sinkReader;

    /** 真正的删除动作被替换掉：测试断言"提交了哪些键"，而不是真的连 Doris。 */
    @MockitoBean
    private DorisRowDeleter deleter;

    @BeforeEach
    void stubScans() {
        // 默认：源端有 1，目标端有 1/2/3 → 多余键 = 2、3
        stubSides(List.of("1"), List.of("1", "2", "3"), false);
        // 假删除器按"提交了几个键就删几行"回报，贴近真实影响行数
        when(deleter.deleteByKeys(any(), anyString(), anyString(), anyList(), anyList(), anyInt()))
                .thenAnswer(invocation -> ((List<?>) invocation.getArgument(4)).size());
    }

    // ------------------------------------------------------------------ 批准闸门

    @Test
    @DisplayName("未显式确认删除风险 → 400（批准必须落在请求里）")
    void rejectsWithoutAcknowledgement() throws Exception {
        String taskId = taskWithReconcile("b29-no-ack");
        String jobId = reconcileJobOf(taskId);

        mockMvc.perform(post("/api/v1/tasks/" + taskId + "/repairs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "reconcileJobId", jobId, "reason", "清理历史残留"))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("acknowledgeDestructive")));
        verify(deleter, never()).deleteByKeys(any(), anyString(), anyString(), anyList(), anyList(), anyInt());
    }

    @Test
    @DisplayName("没有删除原因 → 400（审计要能回答为什么删）")
    void rejectsWithoutReason() throws Exception {
        String taskId = taskWithReconcile("b29-no-reason");
        String jobId = reconcileJobOf(taskId);

        mockMvc.perform(post("/api/v1/tasks/" + taskId + "/repairs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "reconcileJobId", jobId, "acknowledgeDestructive", true))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("删除原因")));
    }

    // ------------------------------------------------------------------ 依据必须可靠

    @Test
    @DisplayName("核对被截断（未完整）→ 409：只修一部分等于假装修完")
    void rejectsTruncatedReconcile() throws Exception {
        String taskId = taskWithReconcile("b29-truncated");
        String jobId = reconcileJobOf(taskId);
        jdbcTemplate.update("UPDATE sync_reconcile_job SET truncated = 1 WHERE id = ?", jobId);

        mockMvc.perform(post("/api/v1/tasks/" + taskId + "/repairs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(planBody(jobId)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("未完整核对")));
    }

    @Test
    @DisplayName("核对没发现多余键 → 409")
    void rejectsReconcileWithoutExtraKeys() throws Exception {
        String taskId = taskWithReconcile("b29-no-extra");
        String jobId = reconcileJobOf(taskId);
        jdbcTemplate.update("UPDATE sync_reconcile_job SET extra_keys = 0, status = 'SUCCEEDED' WHERE id = ?", jobId);

        mockMvc.perform(post("/api/v1/tasks/" + taskId + "/repairs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(planBody(jobId)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("没有发现多余键")));
    }

    @Test
    @DisplayName("复核时扫描触顶 → 409：集合不完整就不删")
    void rejectsWhenRescanTruncated() throws Exception {
        String taskId = taskWithReconcile("b29-rescan-truncated");
        String jobId = reconcileJobOf(taskId);
        stubSides(List.of("1"), List.of("1", "2", "3"), true);

        mockMvc.perform(post("/api/v1/tasks/" + taskId + "/repairs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(planBody(jobId)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("扫描达到上限")));
    }

    @Test
    @DisplayName("多余键超过单次删除上限 → 409（扫描面可以大，但一次不许删太多）")
    void rejectsWhenExtrasExceedDeleteLimit() throws Exception {
        String taskId = taskWithReconcile("b29-too-many-extras");
        String jobId = reconcileJobOf(taskId);
        List<String> sinkKeys = new ArrayList<>();
        for (int i = 1; i <= 1001; i++) {
            sinkKeys.add(String.valueOf(i));
        }
        stubSides(List.of(), sinkKeys, false);

        mockMvc.perform(post("/api/v1/tasks/" + taskId + "/repairs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(planBody(jobId)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("超过单次修复上限")));

        assertThat(auditCount("REPAIR_CREATE", taskId)).isZero();
    }

    @Test
    @DisplayName("非整数主键 → 409（字面量转义规则属 B28，未关闭前不删）")
    void rejectsNonIntegerKeys() throws Exception {
        String taskId = taskWithReconcile("b29-string-key");
        String jobId = reconcileJobOf(taskId);
        stubSides(List.of(), List.of("abc"), false);

        mockMvc.perform(post("/api/v1/tasks/" + taskId + "/repairs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(planBody(jobId)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("不是整数")));
    }

    // ------------------------------------------------------------------ 计划

    @Test
    @DisplayName("计划阶段一行都不删：返回 PENDING + 快照，等人工确认")
    void planIsSideEffectFree() throws Exception {
        String taskId = taskWithReconcile("b29-plan");
        String jobId = reconcileJobOf(taskId);

        mockMvc.perform(post("/api/v1/tasks/" + taskId + "/repairs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(planBody(jobId)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.status").value("PENDING"))
                .andExpect(jsonPath("$.data.plannedKeys").value(2))
                .andExpect(jsonPath("$.data.deletedRows").value(0))
                .andExpect(jsonPath("$.data.canConfirm").value(true))
                .andExpect(jsonPath("$.data.snapshotSample.length()").value(2))
                .andExpect(jsonPath("$.data.snapshotSample[0].key").value("2"));

        verify(deleter, never()).deleteByKeys(any(), anyString(), anyString(), anyList(), anyList(), anyInt());
        assertThat(auditCount("REPAIR_CREATE", taskId)).isEqualTo(1);
    }

    @Test
    @DisplayName("重复提交同一核对作业的计划 → 幂等复用已有 PENDING（200，不重复复核、不重复落库）")
    void repeatedPlanForSameReconcileIsIdempotent() throws Exception {
        String taskId = taskWithReconcile("b29-idempotent");
        String jobId = reconcileJobOf(taskId);
        String firstId = plan(taskId, jobId);

        // 现场 2026-12-04：前端 8 秒超时后重试，后端其实已经算完并落了 PENDING；
        // 旧实现回 409「该任务已有待确认的修复」，而界面上看不到那份计划 → 走不下去。
        clearInvocations(sourceReader, sinkReader);
        mockMvc.perform(post("/api/v1/tasks/" + taskId + "/repairs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(planBody(jobId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(firstId))
                .andExpect(jsonPath("$.data.status").value("PENDING"))
                .andExpect(jsonPath("$.data.plannedKeys").value(2));

        // 复用不是"再算一遍"：复核扫描一次都不该发生（大表一次要几十秒到几分钟）
        verify(sourceReader, never()).scan(any());
        verify(sinkReader, never()).scan(any());
        verify(deleter, never()).deleteByKeys(any(), anyString(), anyString(), anyList(), anyList(), anyInt());
        assertThat(auditCount("REPAIR_CREATE", taskId)).isEqualTo(1);
        assertThat(repairCount(taskId)).isEqualTo(1);
    }

    @Test
    @DisplayName("已有别的核对作业发起的待确认计划 → 仍 409，且说清是哪一份")
    void rejectsPendingPlanFromAnotherReconcile() throws Exception {
        String taskId = createTask("b29-other-plan-" + UUID.randomUUID());
        String firstJob = insertReconcileJob(taskId);
        String secondJob = insertReconcileJob(taskId);
        plan(taskId, firstJob);

        mockMvc.perform(post("/api/v1/tasks/" + taskId + "/repairs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(planBody(secondJob)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("待确认的修复")))
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString(firstJob)));

        assertThat(repairCount(taskId)).isEqualTo(1);
    }

    // ------------------------------------------------------------------ 执行

    @Test
    @DisplayName("确认后按复核结果删除，只提交仍多余的键")
    void confirmDeletesVerifiedKeys() throws Exception {
        String taskId = taskWithReconcile("b29-confirm");
        String jobId = reconcileJobOf(taskId);
        String repairId = plan(taskId, jobId);

        mockMvc.perform(post("/api/v1/repairs/" + repairId + "/confirm"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.data.deletedRows").value(2))
                .andExpect(jsonPath("$.data.skippedKeys").value(0));

        ArgumentCaptor<List<List<String>>> captured = ArgumentCaptor.forClass(List.class);
        verify(deleter).deleteByKeys(any(), anyString(), anyString(), anyList(), captured.capture(), anyInt());
        assertThat(captured.getValue()).containsExactly(List.of("2"), List.of("3"));
        assertThat(auditCount("REPAIR_DONE", taskId)).isEqualTo(1);
    }

    @Test
    @DisplayName("执行前复核：源端又补回来的键绝不删（只删仍多余的）")
    void confirmSkipsKeysThatReappearedInSource() throws Exception {
        String taskId = taskWithReconcile("b29-restale");
        String jobId = reconcileJobOf(taskId);
        String repairId = plan(taskId, jobId);

        // 计划之后，源端补回了 2：现在只有 3 还是多余的
        stubSides(List.of("1", "2"), List.of("1", "2", "3"), false);

        mockMvc.perform(post("/api/v1/repairs/" + repairId + "/confirm"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.data.deletedRows").value(1))
                .andExpect(jsonPath("$.data.skippedKeys").value(1))
                .andExpect(jsonPath("$.data.message").value(
                        org.hamcrest.Matchers.containsString("跳过 1 个")));

        ArgumentCaptor<List<List<String>>> captured = ArgumentCaptor.forClass(List.class);
        verify(deleter).deleteByKeys(any(), anyString(), anyString(), anyList(), captured.capture(), anyInt());
        assertThat(captured.getValue()).containsExactly(List.of("3"));
    }

    @Test
    @DisplayName("执行前复核发现全部已不多余 → 成功但删 0 行，且不调用删除")
    void confirmDeletesNothingWhenNothingLeft() throws Exception {
        String taskId = taskWithReconcile("b29-nothing-left");
        String jobId = reconcileJobOf(taskId);
        String repairId = plan(taskId, jobId);

        stubSides(List.of("1", "2", "3"), List.of("1", "2", "3"), false);

        mockMvc.perform(post("/api/v1/repairs/" + repairId + "/confirm"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.data.deletedRows").value(0))
                .andExpect(jsonPath("$.data.message").value(
                        org.hamcrest.Matchers.containsString("未删除任何数据")));

        verify(deleter, never()).deleteByKeys(any(), anyString(), anyString(), anyList(), anyList(), anyInt());
    }

    @Test
    @DisplayName("重复确认 → 409（一次计划只执行一次）")
    void confirmIsOneShot() throws Exception {
        String taskId = taskWithReconcile("b29-one-shot");
        String jobId = reconcileJobOf(taskId);
        String repairId = plan(taskId, jobId);

        mockMvc.perform(post("/api/v1/repairs/" + repairId + "/confirm")).andExpect(status().isOk());
        mockMvc.perform(post("/api/v1/repairs/" + repairId + "/confirm"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("只有待确认")));
    }

    @Test
    @DisplayName("删除失败 → FAILED 且如实记录（不谎报成功、不自动重试）")
    void deleteFailureIsReportedAsFailed() throws Exception {
        String taskId = taskWithReconcile("b29-delete-fail");
        String jobId = reconcileJobOf(taskId);
        String repairId = plan(taskId, jobId);
        when(deleter.deleteByKeys(any(), anyString(), anyString(), anyList(), anyList(), anyInt()))
                .thenThrow(new IllegalStateException("Doris 拒绝：DELETE is not allowed on this table"));

        mockMvc.perform(post("/api/v1/repairs/" + repairId + "/confirm"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("FAILED"))
                .andExpect(jsonPath("$.data.deletedRows").value(0))
                .andExpect(jsonPath("$.data.message").value(
                        org.hamcrest.Matchers.containsString("删除失败")));

        assertThat(auditCount("REPAIR_FAILED", taskId)).isEqualTo(1);
    }

    @Test
    @DisplayName("取消待确认的计划：一行不删")
    void cancelPendingDeletesNothing() throws Exception {
        String taskId = taskWithReconcile("b29-cancel");
        String jobId = reconcileJobOf(taskId);
        String repairId = plan(taskId, jobId);

        mockMvc.perform(post("/api/v1/repairs/" + repairId + "/cancel"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("CANCELED"))
                .andExpect(jsonPath("$.data.deletedRows").value(0));

        verify(deleter, never()).deleteByKeys(any(), anyString(), anyString(), anyList(), anyList(), anyInt());
    }

    // ------------------------------------------------------------------ 工具

    private String taskWithReconcile(String prefix) throws Exception {
        String taskId = createTask(prefix + "-" + UUID.randomUUID());
        insertReconcileJob(taskId);
        return taskId;
    }

    /** 造一条「已发现 2 个多余键」的核对记录（修复计划的依据）；返回作业 id。 */
    private String insertReconcileJob(String taskId) {
        String jobId = "rec_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        Instant now = Instant.now();
        reconcileRepository.insert(new ReconcileJobRecord(
                jobId,
                taskId, "b29-task", 1, "demo.orders", "ods.orders",
                "id", "name", null, null, null, null,
                1000, 100, 1, ReconcileStatus.DIFF_FOUND,
                3, 3, 1, 3, 0, 2, 0, false, false, false, 0, 0,
                "发现 2 个多余键", now, now, now, now));
        return jobId;
    }

    private String reconcileJobOf(String taskId) {
        return jdbcTemplate.queryForObject(
                "SELECT id FROM sync_reconcile_job WHERE task_id = ? ORDER BY created_at DESC LIMIT 1",
                String.class, taskId);
    }

    private String plan(String taskId, String jobId) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/tasks/" + taskId + "/repairs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(planBody(jobId)))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString())
                .path("data").path("id").asText();
    }

    private String planBody(String jobId) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("reconcileJobId", jobId);
        body.put("reason", "B29 测试：清理目标端多余键");
        body.put("acknowledgeDestructive", true);
        // 测试上下文里 SQLite 数据在用例之间保留，多个用例的任务都写 ods.orders，
        // 于是 P4 的「共享目标表删除默认禁止」会命中——这些用例关注的是 B29 本身，
        // 所以统一显式确认共享表；护栏自身的行为由 sharedSinkTableRequiresExplicitAcknowledgement 覆盖。
        body.put("acknowledgeSharedTable", true);
        return objectMapper.writeValueAsString(body);
    }

    /** 两侧扫描结果（keyText + 行值：键列在前）。 */
    private void stubSides(List<String> sourceKeys, List<String> sinkKeys, boolean truncated) {
        when(sourceReader.scan(any())).thenReturn(
                new ReconcileRowSource.ScanResult(rows(sourceKeys), truncated));
        when(sinkReader.scan(any())).thenReturn(
                new ReconcileRowSource.ScanResult(rows(sinkKeys), truncated));
    }

    private static List<ReconcileRowSource.ScannedRow> rows(List<String> keys) {
        List<ReconcileRowSource.ScannedRow> rows = new ArrayList<>();
        for (String key : keys) {
            rows.add(new ReconcileRowSource.ScannedRow(key, "h" + key, List.of(key, "name-" + key)));
        }
        return rows;
    }

    private int auditCount(String action, String taskId) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(1) FROM sync_audit_log WHERE action = ? AND object_id = ?",
                Integer.class, action, taskId);
        return count == null ? 0 : count;
    }

    private int repairCount(String taskId) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(1) FROM sync_repair_job WHERE task_id = ?", Integer.class, taskId);
        return count == null ? 0 : count;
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
        payload.put("serverId", nextServerId());
        payload.put("sharedTableWriteAcknowledged", true);
        payload.put("tables", List.of(table));

        MvcResult result = mockMvc.perform(post("/api/v1/tasks")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload)))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString())
                .path("data").path("id").asText();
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
        payload.put("password", "B29#Test-1");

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

    @Test
    @DisplayName("P4 归属范围：目标表被别的任务共享写入时，删除式修复默认拒绝，显式确认才放行")
    void sharedSinkTableRequiresExplicitAcknowledgement() throws Exception {
        String taskId = taskWithReconcile("b29-shared");
        // 另一个任务写**同一张目标表**（ADR-0047 允许共享写入，但删除必须显式确认）
        createTask("b29-shared-other-" + UUID.randomUUID());
        String jobId = reconcileJobOf(taskId);

        // 不带 acknowledgeSharedTable：必须被拦
        Map<String, Object> withoutAck = new LinkedHashMap<>();
        withoutAck.put("reconcileJobId", jobId);
        withoutAck.put("reason", "未确认共享表：应被拒绝");
        withoutAck.put("acknowledgeDestructive", true);
        mockMvc.perform(post("/api/v1/tasks/" + taskId + "/repairs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(withoutAck)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message")
                        .value(org.hamcrest.Matchers.containsString("还被其它任务写入")))
                .andExpect(jsonPath("$.message")
                        .value(org.hamcrest.Matchers.containsString("acknowledgeSharedTable")));

        Map<String, Object> withAck = new LinkedHashMap<>();
        withAck.put("reconcileJobId", jobId);
        withAck.put("reason", "确认共享表：按本任务差集清理");
        withAck.put("acknowledgeDestructive", true);
        withAck.put("acknowledgeSharedTable", true);
        mockMvc.perform(post("/api/v1/tasks/" + taskId + "/repairs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(withAck)))
                .andExpect(status().isCreated());
    }
}
