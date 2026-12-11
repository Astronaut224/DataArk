package com.dataark.server.task.etl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import com.dataark.server.task.engine.CdcEngineClient;
import com.dataark.engine.etl.L4Validator;
import com.dataark.server.metadata.ColumnInfo;
import com.dataark.server.metadata.MetadataService;
import com.dataark.server.metadata.TableSchema;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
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
 * ETL 规则发布（GL7 §6.3）。
 *
 * <p>守三条底线：
 * <ol>
 *   <li><b>默认不改数据</b>：不传策略等价于"暂不发布"，绝不能默认采用会改数据的策略；</li>
 *   <li><b>高风险必须显式确认</b>：过滤条件/sequence 变更会改变目标端"哪些行存在"，未确认 400；</li>
 *   <li><b>混合口径必须可见</b>：选"仅增量生效"后任务进入混合口径，界面要常驻提示，
 *       直到全量重算。</li>
 * </ol>
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@TestPropertySource(properties = {"dataark.etl.enabled=true", "dataark.etl.l4-mode=required"})
class EtlPublishApiTest {

    private static final AtomicInteger SERVER_ID = new AtomicInteger(27000);

    @Autowired
    private MockMvc mvc;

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

    private void setUpDatasources() throws Exception {
        when(metadataService.readTable(anyString(), anyString())).thenReturn(schema());
        // L4 校验器是 mock：不打桩会返回 null，保存路径解引用就 500
        when(l4Validator.validateProjection(any(), any()))
                .thenReturn(com.dataark.engine.etl.L4Result.passed());
        if (sourceId != null) {
            return;
        }
        sourceId = createDatasource("mysql", "MYSQL", "demo");
        sinkId = createDatasource("doris", "DORIS", "ods");
    }

    private static TableSchema schema() {
        return new TableSchema("db", "orders", "BASE TABLE", null, "OLAP", List.of(
                new ColumnInfo("id", "bigint", false, null, "PRI", null, 1),
                new ColumnInfo("qty", "int", false, null, null, null, 2)), List.of(), null, null, false);
    }

    private String createDatasource(String type, String kind, String database) throws Exception {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", type + "-" + UUID.randomUUID());
        payload.put("type", kind);
        payload.put("host", "127.0.0.1");
        payload.put("port", kind.equals("MYSQL") ? 3306 : 9030);
        payload.put("database", database);
        payload.put("username", "u");
        payload.put("password", "p");
        if (kind.equals("DORIS")) {
            payload.put("httpPort", 8030);
        }
        MvcResult result = mvc.perform(post("/api/v1/datasources")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(payload))).andReturn();
        assertThat(result.getResponse().getStatus()).as(result.getResponse().getContentAsString())
                .isEqualTo(201);
        return objectMapper.readTree(result.getResponse().getContentAsString())
                .path("data").path("id").asText();
    }

    /** 建一个 ETL 任务；withFilter 控制是否带行过滤（用于制造高风险变更）。 */
    private String createTask(String name, String sinkTable, boolean withFilter) throws Exception {
        setUpDatasources();
        Map<String, Object> table = new LinkedHashMap<>();
        table.put("sourceTable", "demo.orders");
        table.put("sinkTable", sinkTable);
        table.put("columns", List.of(Map.of("sourceColumn", "id", "sinkColumn", "id"),
                Map.of("sourceColumn", "qty", "sinkColumn", "qty")));
        if (withFilter) {
            table.put("etl", Map.of("filter", Map.of("expression", filterAst())));
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", name);
        payload.put("sourceDatasourceId", sourceId);
        payload.put("sinkDatasourceId", sinkId);
        payload.put("tables", List.of(table));
        // 这些用例验证的是"发布决策"，不依赖任务本身是否已开 ETL；
        // 而且开了 ETL 却没有任何配置会被保存期拒绝（合理），所以基础任务不开
        payload.put("sharedTableWriteAcknowledged", true);
        int base = SERVER_ID.addAndGet(10);
        payload.put("serverId", base + "-" + (base + 4));
        MvcResult result = mvc.perform(post("/api/v1/tasks")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(payload))).andReturn();
        assertThat(result.getResponse().getStatus())
                .as(result.getResponse().getContentAsString()).isEqualTo(201);
        return objectMapper.readTree(result.getResponse().getContentAsString())
                .path("data").path("id").asText();
    }

    /** 一份**完整合法**的过滤 AST（缺 left/right 会被引擎判"表达式节点必须是对象"）。 */
    private JsonNode filterAst() throws Exception {
        return objectMapper.readTree("""
                {"type":"binary","operator":"GT",
                 "left":{"type":"column","name":"qty"},
                 "right":{"type":"literal","kind":"number","value":"0"}}
                """);
    }

    private MvcResult publish(String taskId, Map<String, Object> body) throws Exception {
        return mvc.perform(post("/api/v1/etl/tasks/" + taskId + "/publish")
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(body))).andReturn();
    }

    @Test
    @DisplayName("不传策略 = 暂不发布（默认绝不选会改数据的策略）")
    void defaultsToHold() throws Exception {
        String taskId = createTask("pub-hold-" + UUID.randomUUID(), "ods.pub_hold", false);

        MvcResult result = publish(taskId, Map.of());

        assertThat(result.getResponse().getStatus())
                .as(result.getResponse().getContentAsString()).isEqualTo(200);
        JsonNode data = objectMapper.readTree(result.getResponse().getContentAsString()).path("data");
        assertThat(data.path("record").path("strategy").asText()).isEqualTo("HOLD");
        // HOLD 不改运行口径 → 不应该把任务标成混合口径
        assertThat(data.path("mixed").asBoolean()).isFalse();
    }

    @Test
    @DisplayName("仅增量生效 = 进入混合口径，且理由写明「整任务级近似」")
    void incrementalOnlyMarksMixed() throws Exception {
        String taskId = createTask("pub-inc-" + UUID.randomUUID(), "ods.pub_inc", false);

        MvcResult result = publish(taskId, Map.of("strategy", "INCREMENTAL_ONLY"));

        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        JsonNode data = objectMapper.readTree(result.getResponse().getContentAsString()).path("data");
        assertThat(data.path("mixed").asBoolean()).isTrue();
        assertThat(data.path("mixedReason").asText())
                .as("必须说清这是近似判断，不能让人以为平台知道每行的口径")
                .contains("近似");

        mvc.perform(get("/api/v1/etl/tasks/" + taskId + "/publish-state"))
                .andExpect(status -> assertThat(status.getResponse().getStatus()).isEqualTo(200));
    }

    @Test
    @DisplayName("全量重算清除混合口径标记")
    void fullRecomputeClearsMixed() throws Exception {
        String taskId = createTask("pub-full-" + UUID.randomUUID(), "ods.pub_full", false);
        publish(taskId, Map.of("strategy", "INCREMENTAL_ONLY"));

        MvcResult result = publish(taskId, Map.of("strategy", "FULL_RECOMPUTE"));

        assertThat(result.getResponse().getStatus())
                .as(result.getResponse().getContentAsString()).isEqualTo(200);
        JsonNode data = objectMapper.readTree(result.getResponse().getContentAsString()).path("data");
        assertThat(data.path("mixed").asBoolean()).isFalse();
    }

    @Test
    @DisplayName("高风险变更未确认 → 400，并逐项说明风险")
    void highRiskRequiresAcknowledgement() throws Exception {
        String taskId = createTask("pub-risk-" + UUID.randomUUID(), "ods.pub_risk", false);

        // 改成"带行过滤"：新增过滤属于高风险（会把不满足条件的既有目标行删掉）
        Map<String, Object> table = new LinkedHashMap<>();
        table.put("sourceTable", "demo.orders");
        table.put("sinkTable", "ods.pub_risk");
        table.put("columns", List.of(Map.of("sourceColumn", "id", "sinkColumn", "id"),
                Map.of("sourceColumn", "qty", "sinkColumn", "qty")));
        table.put("etl", Map.of("filter", Map.of("expression", filterAst())));
        // 用任务自己的 name/serverId 回写，避免"改 serverId 撞占用"或"改名"干扰本用例的判定
        JsonNode current = objectMapper.readTree(
                mvc.perform(get("/api/v1/tasks/" + taskId)).andReturn()
                        .getResponse().getContentAsString()).path("data");
        Map<String, Object> update = new LinkedHashMap<>();
        update.put("name", current.path("name").asText());
        update.put("sourceDatasourceId", sourceId);
        update.put("sinkDatasourceId", sinkId);
        update.put("tables", List.of(table));
        update.put("etlEnabled", true);
        update.put("sharedTableWriteAcknowledged", true);
        update.put("serverId", current.path("serverId").asText());
        MvcResult updated = mvc.perform(put("/api/v1/tasks/" + taskId)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(update))).andReturn();
        assertThat(updated.getResponse().getStatus())
                .as("改配置失败就没法验证高风险判定：%s", updated.getResponse().getContentAsString())
                .isEqualTo(200);

        MvcResult rejected = publish(taskId, Map.of("strategy", "INCREMENTAL_ONLY"));
        assertThat(rejected.getResponse().getStatus()).isEqualTo(400);
        assertThat(rejected.getResponse().getContentAsString()).contains("高风险");

        MvcResult accepted = publish(taskId, Map.of("strategy", "INCREMENTAL_ONLY",
                "acknowledgeHighRisk", true));
        assertThat(accepted.getResponse().getStatus())
                .as(accepted.getResponse().getContentAsString()).isEqualTo(200);
    }

    @Test
    @DisplayName("范围重算必须给范围（范围外仍是旧口径，不能含糊）")
    void rangeRecomputeRequiresRange() throws Exception {
        String taskId = createTask("pub-range-" + UUID.randomUUID(), "ods.pub_range", false);

        MvcResult missing = publish(taskId, Map.of("strategy", "RANGE_RECOMPUTE"));
        assertThat(missing.getResponse().getStatus()).isEqualTo(400);
        assertThat(missing.getResponse().getContentAsString()).contains("rangeColumn");

        MvcResult ok = publish(taskId, Map.of("strategy", "RANGE_RECOMPUTE",
                "rangeColumn", "id", "rangeStart", "1", "rangeEnd", "1000"));
        assertThat(ok.getResponse().getStatus()).isEqualTo(200);
        JsonNode data = objectMapper.readTree(ok.getResponse().getContentAsString()).path("data");
        // 范围重算的"范围外仍是旧口径"必须体现为混合口径未清除
        assertThat(data.path("mixed").asBoolean()).isTrue();
    }
}
