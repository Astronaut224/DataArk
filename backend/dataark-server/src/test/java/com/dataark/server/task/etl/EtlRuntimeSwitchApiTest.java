package com.dataark.server.task.etl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.dataark.engine.etl.L4Result;
import com.dataark.engine.etl.L4Validator;
import com.dataark.server.feature.FeatureKey;
import com.dataark.server.feature.FeatureSwitchService;
import com.dataark.server.metadata.ColumnInfo;
import com.dataark.server.metadata.MetadataService;
import com.dataark.server.metadata.TableSchema;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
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
 * ETL 运行时开关与“关闭时保护已有 ETL 任务”的 HTTP 验收（#25 / #27 / #29）。
 *
 * <p>默认上下文（dataark.etl.enabled=false）下通过 PUT /api/v1/features/etl 打开能力，
 * 再验证关闭时不能通过修改任务静默去掉 ETL、非 ETL 任务与读取/删除不受影响。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class EtlRuntimeSwitchApiTest {

    private static final AtomicInteger SERVER_ID = new AtomicInteger(28000);

    @Autowired
    private MockMvc mvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private FeatureSwitchService featureSwitchService;

    @MockitoBean
    private MetadataService metadataService;

    @MockitoBean
    private L4Validator l4Validator;

    private String sourceId;
    private String sinkId;

    @BeforeEach
    void setUp() throws Exception {
        jdbcTemplate.update("DELETE FROM feature_switch");
        when(l4Validator.validateProjection(any(), any())).thenReturn(L4Result.passed());
        when(metadataService.readTable(anyString(), anyString())).thenReturn(schema());
        sourceId = createDatasource("mysql", "MYSQL", "demo");
        sinkId = createDatasource("doris", "DORIS", "ods");
    }

    @AfterEach
    void clearFeatureOverride() {
        jdbcTemplate.update("DELETE FROM feature_switch");
    }

    private static TableSchema schema() {
        return new TableSchema("demo", "orders", "BASE TABLE", null, "OLAP", List.of(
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
                        .content(objectMapper.writeValueAsString(payload)))
                .andReturn();
        assertThat(result.getResponse().getStatus()).as(result.getResponse().getContentAsString()).isEqualTo(201);
        return objectMapper.readTree(result.getResponse().getContentAsString()).path("data").path("id").asText();
    }

    private Map<String, Object> taskPayload(String name, boolean withEtl) {
        Map<String, Object> table = new LinkedHashMap<>();
        table.put("sourceTable", "demo.orders");
        table.put("sinkTable", "ods.orders");
        table.put("columns", List.of(Map.of("sourceColumn", "id", "sinkColumn", "id")));
        if (withEtl) {
            table.put("etl", Map.of("computedColumns", List.of(Map.of(
                    "sinkColumn", "c1",
                    "expression", Map.of("type", "column", "name", "qty")))));
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", name);
        payload.put("sourceDatasourceId", sourceId);
        payload.put("sinkDatasourceId", sinkId);
        payload.put("tables", List.of(table));
        payload.put("etlEnabled", withEtl);
        payload.put("sharedTableWriteAcknowledged", true);
        int base = SERVER_ID.addAndGet(10);
        payload.put("serverId", base + "-" + (base + 4));
        return payload;
    }

    private MvcResult createTask(String name, boolean withEtl) throws Exception {
        return mvc.perform(post("/api/v1/tasks")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(taskPayload(name, withEtl))))
                .andReturn();
    }

    private MvcResult updateTask(String id, String name, boolean withEtl) throws Exception {
        return mvc.perform(put("/api/v1/tasks/" + id)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(taskPayload(name, withEtl))))
                .andReturn();
    }

    private void setEtl(boolean enabled) throws Exception {
        // PUT /api/v1/features/etl 的 HTTP 行为与鉴权由 FeatureSwitchApiTest 覆盖；
        // 这里直接走同一个服务，聚焦任务保护语义（本测试上下文关闭了鉴权）。
        assertThat(featureSwitchService.update(FeatureKey.ETL, enabled, "test").enabled())
                .isEqualTo(enabled);
    }

    @Test
    @DisplayName("默认关闭：非 ETL 任务可创建/编辑；带 ETL 配置的任务 403")
    void disabledAllowsPlainTasksButRejectsEtlTasks() throws Exception {
        mvc.perform(get("/api/v1/features"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[1].key").value("etl"))
                .andExpect(jsonPath("$.data[1].enabled").value(false));
        mvc.perform(get("/api/v1/etl/capabilities"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ETL_DISABLED"))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("运维中心")));

        MvcResult plain = createTask("plain-" + UUID.randomUUID(), false);
        assertThat(plain.getResponse().getStatus()).as(plain.getResponse().getContentAsString()).isEqualTo(201);
        String plainId = objectMapper.readTree(plain.getResponse().getContentAsString()).path("data").path("id").asText();

        MvcResult addEtl = updateTask(plainId, "add-etl-" + UUID.randomUUID(), true);
        assertThat(addEtl.getResponse().getStatus()).as(addEtl.getResponse().getContentAsString()).isEqualTo(403);
        assertThat(addEtl.getResponse().getContentAsString()).contains("ETL_DISABLED");

        MvcResult edited = updateTask(plainId, "plain-renamed-" + UUID.randomUUID(), false);
        assertThat(edited.getResponse().getStatus()).as(edited.getResponse().getContentAsString()).isEqualTo(200);
        mvc.perform(get("/api/v1/tasks/" + plainId))
                .andExpect(jsonPath("$.data.currentVersion").value(2));

        MvcResult etl = createTask("etl-" + UUID.randomUUID(), true);
        assertThat(etl.getResponse().getStatus()).as(etl.getResponse().getContentAsString()).isEqualTo(403);
        assertThat(etl.getResponse().getContentAsString()).contains("ETL_DISABLED");

        mvc.perform(get("/api/v1/tasks")).andExpect(status().isOk());
    }

    @Test
    @DisplayName("运行时开启后可创建 ETL；关闭后不能改成去 ETL 版本；重新开启可再编辑；读取与删除不受影响")
    void closeProtectsExistingEtlTaskAndReopenRestoresEditing() throws Exception {
        setEtl(true);
        MvcResult created = createTask("etl-" + UUID.randomUUID(), true);
        assertThat(created.getResponse().getStatus()).as(created.getResponse().getContentAsString()).isEqualTo(201);
        String id = objectMapper.readTree(created.getResponse().getContentAsString()).path("data").path("id").asText();

        setEtl(false);
        mvc.perform(get("/api/v1/tasks/" + id))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.currentVersion").value(1))
                .andExpect(jsonPath("$.data.tables[0].etl.computedColumns[0].sinkColumn").value("c1"));
        mvc.perform(get("/api/v1/tasks/" + id + "/versions"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1));
        mvc.perform(get("/api/v1/tasks/" + id + "/runs")).andExpect(status().isOk());

        MvcResult stripped = updateTask(id, "stripped-" + UUID.randomUUID(), false);
        assertThat(stripped.getResponse().getStatus()).as(stripped.getResponse().getContentAsString()).isEqualTo(403);
        assertThat(stripped.getResponse().getContentAsString())
                .contains("ETL_DISABLED").contains("运维中心");
        mvc.perform(get("/api/v1/tasks/" + id))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.currentVersion").value(1))
                .andExpect(jsonPath("$.data.tables[0].etl.computedColumns[0].sinkColumn").value("c1"));

        setEtl(true);
        MvcResult reopened = updateTask(id, "reopened-" + UUID.randomUUID(), true);
        assertThat(reopened.getResponse().getStatus()).as(reopened.getResponse().getContentAsString()).isEqualTo(200);
        mvc.perform(get("/api/v1/tasks/" + id))
                .andExpect(jsonPath("$.data.currentVersion").value(2))
                .andExpect(jsonPath("$.data.tables[0].etl.computedColumns[0].sinkColumn").value("c1"));

        setEtl(false);
        mvc.perform(delete("/api/v1/tasks/" + id)).andExpect(status().isOk());
        mvc.perform(get("/api/v1/tasks/" + id)).andExpect(status().isNotFound());
    }
}
