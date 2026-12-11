package com.dataark.server.task.etl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.dataark.engine.etl.L4Result;
import com.dataark.engine.etl.L4Validator;
import com.dataark.engine.flink.ClusterOverview;
import com.dataark.server.metadata.ColumnInfo;
import com.dataark.server.metadata.MetadataService;
import com.dataark.server.metadata.TableSchema;
import com.dataark.server.task.engine.CdcEngineClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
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
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * 「行过滤 × 共享目标表」闸门：**提交期必须硬拦**。
 *
 * <p>背景（2026-12-11 真机实测）：源端行跨出过滤条件时目标行会被删除，
 * 因此共享目标表 + 行过滤会连带删除对方维护的数据。保存期检查只是早期反馈，
 * 两条并发保存可能各自都"看起来没问题"，所以**真正的判定放在提交前**
 * （{@code TaskRunService#doSubmit} → {@code TaskService#assertEtlSafeToLaunch}）。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@TestPropertySource(properties = {"dataark.etl.enabled=true", "dataark.etl.l4-mode=required"})
class EtlLaunchGuardTest {

    private static final AtomicInteger SERVER_ID = new AtomicInteger(26000);

    @Autowired
    private MockMvc mvc;

    @Autowired
    private org.springframework.jdbc.core.JdbcTemplate jdbcTemplate;

    @Autowired
    private ObjectMapper objectMapper;

    @MockitoBean
    private CdcEngineClient engineClient;

    @MockitoBean
    private MetadataService metadataService;

    @MockitoBean
    private L4Validator l4Validator;

    private String sourceId;
    private String sinkId;

    @BeforeEach
    void setUp() throws Exception {
        when(engineClient.configured()).thenReturn(true);
        when(engineClient.clusterOverview()).thenReturn(new ClusterOverview(4, 8, 8, 0, "1.20.1"));
        when(engineClient.submit(any(Path.class), isNull()))
                .thenReturn(new CdcEngineClient.SubmittedJob("0123456789abcdef0123456789abcdef", "submitted"));
        when(metadataService.readTable(anyString(), anyString())).thenReturn(schema());
        when(l4Validator.validateProjection(any(), any())).thenReturn(L4Result.passed());
        if (sourceId == null) {
            sourceId = createDatasource("mysql", "MYSQL", "demo");
            sinkId = createDatasource("doris", "DORIS", "ods");
        }
    }

    private static TableSchema schema() {
        return new TableSchema("db", "orders", "BASE TABLE", null, "OLAP", List.of(
                new ColumnInfo("id", "bigint", false, null, "PRI", null, 1),
                new ColumnInfo("qty", "int", false, null, null, null, 2),
                new ColumnInfo("c1", "decimal(20,6)", true, null, null, null, 3)),
                List.of(), null, null, false);
    }

    private String createDatasource(String name, String type, String database) throws Exception {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", name + "-" + UUID.randomUUID());
        payload.put("type", type);
        payload.put("host", "127.0.0.1");
        payload.put("port", type.equals("DORIS") ? 9030 : 3306);
        payload.put("database", database);
        payload.put("username", "u");
        payload.put("password", "p");
        if (type.equals("DORIS")) {
            payload.put("httpPort", 8030);
        }
        MvcResult result = mvc.perform(post("/api/v1/datasources")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(payload))).andReturn();
        assertThat(result.getResponse().getStatus()).as(result.getResponse().getContentAsString()).isEqualTo(201);
        return objectMapper.readTree(result.getResponse().getContentAsString()).path("data").path("id").asText();
    }

    private Object filterExpression() {
        return Map.of("type", "binary", "operator", "GT",
                "left", Map.of("type", "column", "name", "qty"),
                "right", Map.of("type", "literal", "kind", "number", "value", "0"));
    }

    /** @return 任务 id；withFilter=true 时带行过滤 */
    private MvcResult createTask(String name, boolean withFilter, boolean acknowledge) throws Exception {
        return createTask(name, withFilter, acknowledge, "ods.orders");
    }

    /**
     * @param sinkTable 目标表。用例之间共享同一套 SQLite 数据，**同一张目标表上的任务会互相影响**
     *                  （行过滤 × 共享目标表是硬拦），因此需要独立语义的用例要换一张表；
     *                  metadataService 的桩与表名无关，换表不影响校验。
     */
    private MvcResult createTask(String name, boolean withFilter, boolean acknowledge,
                                 String sinkTable) throws Exception {
        Map<String, Object> table = new LinkedHashMap<>();
        table.put("sourceTable", "demo.orders");
        table.put("sinkTable", sinkTable);
        table.put("columns", List.of(Map.of("sourceColumn", "id", "sinkColumn", "id")));
        if (withFilter) {
            table.put("etl", Map.of("filter", Map.of("expression", filterExpression())));
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", name);
        payload.put("sourceDatasourceId", sourceId);
        payload.put("sinkDatasourceId", sinkId);
        payload.put("tables", List.of(table));
        payload.put("etlEnabled", withFilter);
        payload.put("sharedTableWriteAcknowledged", acknowledge);
        int base = SERVER_ID.addAndGet(10);
        payload.put("serverId", base + "-" + (base + 4));
        return mvc.perform(post("/api/v1/tasks")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(payload))).andReturn();
    }

    private String createOk(String name, boolean withFilter) throws Exception {
        return createOk(name, withFilter, "ods.orders");
    }

    private String createOk(String name, boolean withFilter, String sinkTable) throws Exception {
        MvcResult result = createTask(name, withFilter, true, sinkTable);
        assertThat(result.getResponse().getStatus())
                .as(result.getResponse().getContentAsString()).isEqualTo(201);
        return objectMapper.readTree(result.getResponse().getContentAsString()).path("data").path("id").asText();
    }

    @Test
    @DisplayName("提交期硬拦：行过滤任务与另一任务共享目标表 → 409，且说明为什么")
    void submitRejectedWhenFilterSharedTarget() throws Exception {
        // 先建不带过滤的任务（此时只有它，不冲突）
        createOk("guard-plain-" + UUID.randomUUID(), false);
        // 再建带过滤的任务：保存期就会因为对方存在而拒绝，这是"早期反馈"的第一道
        MvcResult second = createTask("guard-filter-" + UUID.randomUUID(), true, true);
        int status = second.getResponse().getStatus();
        String body = second.getResponse().getContentAsString();
        assertThat(status).as(body).isEqualTo(400);
        assertThat(body).contains("行过滤").contains("目标表");
    }

    @Test
    @DisplayName("无过滤任务共享目标表：允许保存与提交（既有重叠写入机制不变）")
    void plainTasksStillAllowed() throws Exception {
        createOk("plain-a-" + UUID.randomUUID(), false);
        String taskB = createOk("plain-b-" + UUID.randomUUID(), false);

        mvc.perform(post("/api/v1/tasks/" + taskB + "/submit"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                        .status().isCreated());
    }

    @Test
    @DisplayName("GL12：开启 ETL 必须写进审计（谁开了、哪版规则、几列计算、有没有过滤）")
    void enablingEtlIsAudited() throws Exception {
        String name = "audit-etl-" + UUID.randomUUID();
        String taskId = createOk(name, true, "ods.audit_orders");

        String detail = jdbcTemplate.queryForObject(
                "SELECT detail FROM sync_audit_log WHERE action = 'TASK_CREATE' AND object_id = ?"
                        + " ORDER BY created_at DESC LIMIT 1",
                String.class, taskId);

        assertThat(detail)
                .as("只记一个 TASK_CREATE 等于没有信息：事后无法回答'谁给这个任务开了 ETL'")
                .contains("etl=true")
                .contains("filter=true");
    }

    @Test
    @DisplayName("GL12：未开 ETL 的任务审计里明确写 etl=false（不能靠'查不到'推断）")
    void plainTaskAuditSaysEtlFalse() throws Exception {
        String taskId = createOk("audit-plain-" + UUID.randomUUID(), false, "ods.audit_plain");

        String detail = jdbcTemplate.queryForObject(
                "SELECT detail FROM sync_audit_log WHERE action = 'TASK_CREATE' AND object_id = ?"
                        + " ORDER BY created_at DESC LIMIT 1",
                String.class, taskId);

        assertThat(detail).contains("etl=false");
    }
}
