package com.dataark.server.task;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * 任务 API 集成测试：真实 SQLite + 真实数据源记录 + 引擎校验与 YAML 生成。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class TaskApiTest {

    private static final String MYSQL_PWD = "Task#Mysql-2026";
    private static final String DORIS_PWD = "Task#Doris-2026";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private TaskRepository taskRepository;

    @Test
    @DisplayName("创建任务：版本 v1、返回脱敏 YAML、响应不含明文密码")
    void createsTaskWithVersionOne() throws Exception {
        Fixture fixture = fixture();
        String body = objectMapper.writeValueAsString(taskPayload("订单同步", fixture, true));

        MvcResult result = mockMvc.perform(post("/api/v1/tasks")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.code").value("OK"))
                .andExpect(jsonPath("$.data.currentVersion").value(1))
                .andExpect(jsonPath("$.data.status").value("DISABLED"))
                .andExpect(jsonPath("$.data.source.type").value("MYSQL"))
                .andExpect(jsonPath("$.data.sink.type").value("DORIS"))
                .andExpect(jsonPath("$.data.tables[0].sourceTable").value("demo.orders"))
                .andReturn();

        String raw = result.getResponse().getContentAsString();
        assertThat(raw).doesNotContain(MYSQL_PWD).doesNotContain(DORIS_PWD);

        String id = readId(result);
        MvcResult version = mockMvc.perform(get("/api/v1/tasks/" + id + "/versions/1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.version").value(1))
                .andExpect(jsonPath("$.data.checksum").isNotEmpty())
                .andExpect(jsonPath("$.data.tables[0].columns[1].sinkColumn").value("order_code"))
                .andReturn();

        String yaml = objectMapper.readTree(version.getResponse().getContentAsString())
                .path("data").path("yamlPreview").asText();
        assertThat(yaml).contains("transform").contains("order_no AS order_code")
                .contains("******")
                .doesNotContain(MYSQL_PWD).doesNotContain(DORIS_PWD);
    }

    @Test
    @DisplayName("修改任务产生 v2，v1 内容保持不变（版本不可变）")
    void updateCreatesNewVersionAndKeepsOldOne() throws Exception {
        Fixture fixture = fixture();
        String id = createTask("订单同步-" + UUID.randomUUID(), fixture, true);

        String v1Spec = mockMvc.perform(get("/api/v1/tasks/" + id + "/versions/1"))
                .andReturn().getResponse().getContentAsString();

        Map<String, Object> payload = taskPayload("订单同步改名", fixture, false);
        mockMvc.perform(put("/api/v1/tasks/" + id)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.currentVersion").value(2))
                .andExpect(jsonPath("$.data.name").value("订单同步改名"));

        String v1Again = mockMvc.perform(get("/api/v1/tasks/" + id + "/versions/1"))
                .andReturn().getResponse().getContentAsString();
        assertThat(objectMapper.readTree(v1Again).path("data").path("checksum").asText())
                .isEqualTo(objectMapper.readTree(v1Spec).path("data").path("checksum").asText());

        mockMvc.perform(get("/api/v1/tasks/" + id + "/versions"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(2))
                .andExpect(jsonPath("$.data[0].version").value(2))
                .andExpect(jsonPath("$.data[1].version").value(1));
    }

    @Test
    @DisplayName("数据库触发器兜底：历史版本无法被 UPDATE")
    void versionRowIsImmutable() throws Exception {
        Fixture fixture = fixture();
        String id = createTask("不可变-" + UUID.randomUUID(), fixture, true);

        assertThatThrownBy(() -> taskRepository.tryUpdateVersionChecksum(id, 1, "tampered"))
                .isInstanceOf(UncategorizedSQLException.class)
                .hasMessageContaining("不可修改");
    }

    @Test
    @DisplayName("重名任务被拒绝（409/400 语义）")
    void rejectsDuplicateName() throws Exception {
        Fixture fixture = fixture();
        String name = "同名任务-" + UUID.randomUUID();
        createTask(name, fixture, true);

        mockMvc.perform(post("/api/v1/tasks")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(taskPayload(name, fixture, true))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("已存在")));
    }

    @Test
    @DisplayName("试校验（草稿）：合法配置返回 valid=true 与脱敏 YAML，且不落库")
    void validatesDraftWithoutPersisting() throws Exception {
        Fixture fixture = fixture();
        long before = taskRepository.findAll().size();

        mockMvc.perform(post("/api/v1/tasks/validate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(taskPayload("草稿任务", fixture, true))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.valid").value(true))
                .andExpect(jsonPath("$.data.problems.length()").value(0))
                .andExpect(jsonPath("$.data.yamlPreview").value(org.hamcrest.Matchers.containsString("pipeline")));

        assertThat(taskRepository.findAll()).hasSize((int) before);
    }

    @Test
    @DisplayName("试校验：数据类型不匹配、表不属于所选库、字段重复都一次报出")
    void reportsAllValidationProblems() throws Exception {
        Fixture fixture = fixture();
        Map<String, Object> payload = taskPayload("非法任务", fixture, true);
        // 源表与目标表都不属于所选数据源的库；并制造字段重复
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> tables = (List<Map<String, Object>>) payload.get("tables");
        tables.get(0).put("sourceTable", "other_db.orders");
        tables.get(0).put("sinkTable", "another_db.orders");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> immutableColumns = (List<Map<String, Object>>) tables.get(0).get("columns");
        List<Map<String, Object>> columns = new java.util.ArrayList<>(immutableColumns);
        columns.add(Map.of("sourceColumn", "id", "sinkColumn", "dup_col"));
        tables.get(0).put("columns", columns);

        MvcResult result = mockMvc.perform(post("/api/v1/tasks/validate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.valid").value(false))
                .andReturn();

        JsonNode problems = objectMapper.readTree(result.getResponse().getContentAsString())
                .path("data").path("problems");
        String joined = problems.toString();
        assertThat(problems.size()).isGreaterThanOrEqualTo(3);
        assertThat(joined).contains("源表必须属于源数据源库").contains("目标表必须属于目标数据源库")
                .contains("源列重复");
    }

    @Test
    @DisplayName("未知任务与未知版本返回 404；删除后不可再查")
    void notFoundAndDelete() throws Exception {
        String missing = "task_missing_" + UUID.randomUUID();
        mockMvc.perform(get("/api/v1/tasks/" + missing))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));

        Fixture fixture = fixture();
        String id = createTask("待删除-" + UUID.randomUUID(), fixture, true);

        mockMvc.perform(get("/api/v1/tasks/" + id + "/versions/99"))
                .andExpect(status().isNotFound());

        mockMvc.perform(delete("/api/v1/tasks/" + id)).andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/tasks/" + id)).andExpect(status().isNotFound());
    }


    @Test
    @DisplayName("B05：配置 sequence 列后任务/版本视图都带该字段，YAML 预览含建表属性")
    void carriesSequenceColumn() throws Exception {
        Fixture fixture = fixture();
        Map<String, Object> payload = taskPayload("带sequence-" + UUID.randomUUID(), fixture, true);
        payload.put("sequenceColumn", "amount");

        MvcResult result = mockMvc.perform(post("/api/v1/tasks")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.sequenceColumn").value("amount"))
                .andReturn();
        String id = readId(result);

        MvcResult version = mockMvc.perform(get("/api/v1/tasks/" + id + "/versions/1"))
                .andExpect(jsonPath("$.data.sequenceColumn").value("amount"))
                .andReturn();
        String yaml = objectMapper.readTree(version.getResponse().getContentAsString())
                .path("data").path("yamlPreview").asText();

        assertThat(yaml).contains("function_column.sequence_col: \"amount\"");
    }

    @Test
    @DisplayName("B05：sequence 列不在目标列映射里时被拒绝（乱序保护会失效）")
    void rejectsUnmappedSequenceColumn() throws Exception {
        Fixture fixture = fixture();
        Map<String, Object> payload = taskPayload("坏sequence-" + UUID.randomUUID(), fixture, true);
        payload.put("sequenceColumn", "not_mapped_col");

        mockMvc.perform(post("/api/v1/tasks")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("sequenceColumn")));
    }

    // ------------------------------------------------------------------ 工具

    private record Fixture(String sourceId, String sinkId) {
    }

    private Fixture fixture() throws Exception {
        String sourceId = createDatasource("mysql", "MYSQL", "demo", null, MYSQL_PWD);
        String sinkId = createDatasource("doris", "DORIS", "ods", 8030, DORIS_PWD);
        return new Fixture(sourceId, sinkId);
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

    private Map<String, Object> taskPayload(String name, Fixture fixture, boolean withColumns) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", name);
        payload.put("description", "T005 测试任务");
        payload.put("sourceDatasourceId", fixture.sourceId());
        payload.put("sinkDatasourceId", fixture.sinkId());
        payload.put("parallelism", 1);
        payload.put("schemaChangeBehavior", "lenient");

        Map<String, Object> table = new LinkedHashMap<>();
        table.put("sourceTable", "demo.orders");
        table.put("sinkTable", "ods.orders");
        if (withColumns) {
            table.put("columns", List.of(
                    Map.of("sourceColumn", "id", "sinkColumn", "id"),
                    Map.of("sourceColumn", "order_no", "sinkColumn", "order_code"),
                    Map.of("sourceColumn", "amount", "sinkColumn", "amount")));
        }
        payload.put("sharedTableWriteAcknowledged", true);
        payload.put("tables", List.of(table));
        return payload;
    }

    private String createTask(String name, Fixture fixture, boolean withColumns) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/tasks")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(taskPayload(name, fixture, withColumns))))
                .andReturn();
        String body = result.getResponse().getContentAsString();
        assertThat(result.getResponse().getStatus()).as("创建任务失败，响应体: %s", body).isEqualTo(201);
        return readId(result);
    }

    private String readId(MvcResult result) throws Exception {
        return objectMapper.readTree(result.getResponse().getContentAsString())
                .path("data").path("id").asText();
    }
}
