package com.dataark.server.task;

import com.dataark.server.testsupport.TestServerIds;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.dataark.server.metadata.ColumnInfo;
import com.dataark.server.metadata.DorisKeyModel;
import com.dataark.server.metadata.MetadataReader;
import com.dataark.server.metadata.TableSchema;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * 同表「部分列写入」列重叠提示（ADR-0046）。
 *
 * <p>守的是"冲突要看得见"：部分列更新让一张目标表可能被多个任务分别写不同列，
 * 列不重叠是安全的，重叠则互相覆盖且运行后很难发现。这里验证提示**只在该出现时出现**，
 * 不制造噪音（不同表、不重叠列、只和自己重叠都不该提示）。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class SubsetConflictWarningTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @MockitoBean
    private MetadataReader metadataReader;

    @BeforeEach
    void stubSchemas() {
        TableSchema schema = new TableSchema("ods", "orders", "BASE TABLE", null, "OLAP",
                List.of(column("id"), column("user_name"), column("amount"), column("note")),
                List.of(), new DorisKeyModel("UNIQUE", List.of("id"), List.of("id"), 1, 1, true, false), "", false);
        when(metadataReader.readTable(any(), anyString())).thenReturn(schema);
    }

    private static ColumnInfo column(String name) {
        return new ColumnInfo(name, "varchar(64)", true, null, null, null, 1);
    }

    private String sourceId;
    private String sinkId;

    /**
     * 每个用例用独立表名。
     *
     * <p>本模块的测试共享一份 SQLite（Spring 上下文复用），其它用例创建的任务里也有
     * `ods.orders` 之类的路由；用固定表名会让"别人的任务"混进本次断言（实测报出 3/6 条警告）。
     */
    private static String uniqueTable() {
        return "t" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    }

    private void ensureDatasources() throws Exception {
        if (sourceId != null) {
            return;
        }
        sourceId = createDatasource("mysql", "MYSQL", "demo");
        sinkId = createDatasource("doris", "DORIS", "ods");
    }

    /** 默认带确认：本类多数用例验证"提示内容"，拦截行为由专门用例覆盖。 */
    private Map<String, Object> taskPayload(String table, boolean partial, List<String> columns) {
        return taskPayload(table, partial, columns, true);
    }

    private Map<String, Object> taskPayload(String table, boolean partial, List<String> columns,
                                            boolean acknowledged) {
        Map<String, Object> route = new LinkedHashMap<>();
        route.put("sourceTable", "demo." + table);
        route.put("sinkTable", "ods." + table);
        route.put("columns", columns.stream()
                .map(column -> Map.of("sourceColumn", column, "sinkColumn", column))
                .toList());

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", "conflict-" + UUID.randomUUID());
        payload.put("sourceDatasourceId", sourceId);
        payload.put("sinkDatasourceId", sinkId);
        payload.put("serverId", TestServerIds.next());
        payload.put("tables", List.of(route));
        if (partial) {
            payload.put("partialColumnUpdate", true);
            // 部分列更新本身不支持 DELETE（2026-12-11 实测）：这些用例验证的是"能不能提交"，
            // 因此显式接受该风险；护栏本身由 PartialColumnDeleteGuardTest 覆盖
            payload.put("partialColumnDeleteAccepted", true);
        }
        if (acknowledged) {
            payload.put("sharedTableWriteAcknowledged", true);
        }
        return payload;
    }

    private MvcResult create(Map<String, Object> payload) throws Exception {
        return mockMvc.perform(post("/api/v1/tasks")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload)))
                .andReturn();
    }

    @Test
    @DisplayName("第二个部分列任务与本任务有重叠列：保存成功但给出重叠提示")
    void warnsOnOverlappingColumns() throws Exception {
        ensureDatasources();
        String table = uniqueTable();

        MvcResult first = create(taskPayload(table, true, List.of("id", "user_name")));
        assertThat(first.getResponse().getStatus()).isEqualTo(201);
        assertThat(objectMapper.readTree(first.getResponse().getContentAsString())
                .path("data").path("warnings")).isEmpty();

        MvcResult second = mockMvc.perform(post("/api/v1/tasks")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                taskPayload(table, true, List.of("user_name", "amount")))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.warnings.length()").value(1))
                .andExpect(jsonPath("$.data.warnings[0]").value(
                        org.hamcrest.Matchers.containsString("重叠列：user_name")))
                .andReturn();

        // 提示里要能看出是"哪个任务"在写 —— 否则用户不知道去找谁
        String warning = objectMapper.readTree(second.getResponse().getContentAsString())
                .path("data").path("warnings").get(0).asText();
        assertThat(warning).contains("任务「").contains("ods." + table).contains("后到者赢");
    }

    @Test
    @DisplayName("有重叠但未确认：保存被拒，并指出要和谁确认")
    void blocksWhenNotAcknowledged() throws Exception {
        ensureDatasources();
        String table = uniqueTable();
        create(taskPayload(table, true, List.of("id", "user_name")));

        mockMvc.perform(post("/api/v1/tasks")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                taskPayload(table, true, List.of("user_name"), false))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("存在同表写入重叠")))
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("重叠列：user_name")));
    }

    @Test
    @DisplayName("确认后保存成功，且提示仍随响应返回（不是「确认了就没事了」）")
    void acknowledgedSaveKeepsWarning() throws Exception {
        ensureDatasources();
        String table = uniqueTable();
        create(taskPayload(table, true, List.of("id", "user_name")));

        mockMvc.perform(post("/api/v1/tasks")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                taskPayload(table, true, List.of("user_name"), true))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.sharedTableWriteAcknowledged").value(true))
                .andExpect(jsonPath("$.data.warnings.length()").value(1));
    }

    @Test
    @DisplayName("列不重叠：不提示（避免噪音）")
    void noWarningWhenColumnsDisjoint() throws Exception {
        ensureDatasources();
        String table = uniqueTable();
        create(taskPayload(table, true, List.of("id", "user_name")));

        mockMvc.perform(post("/api/v1/tasks")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                taskPayload(table, true, List.of("amount", "note")))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.warnings.length()").value(0));
    }

    @Test
    @DisplayName("不同目标表：不提示")
    void noWarningForDifferentTables() throws Exception {
        ensureDatasources();
        String table = uniqueTable();
        create(taskPayload(table, true, List.of("id", "user_name")));

        mockMvc.perform(post("/api/v1/tasks")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                taskPayload(uniqueTable(), true, List.of("id", "user_name")))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.warnings.length()").value(0));
    }

    @Test
    @DisplayName("全列任务与部分列任务同表：也算重叠（全列会写掉对方的列）")
    void warnsWhenOtherTaskWritesAllColumns() throws Exception {
        ensureDatasources();
        String table = uniqueTable();
        // 全列任务（columns 为空 = 全列直通）
        create(taskPayload(table, false, List.of()));

        mockMvc.perform(post("/api/v1/tasks")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                taskPayload(table, true, List.of("user_name")))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.warnings.length()").value(1))
                .andExpect(jsonPath("$.data.warnings[0]").value(
                        org.hamcrest.Matchers.containsString("重叠列：user_name")));
    }

    @Test
    @DisplayName("试校验接口也返回同一份提示（保存前就能看到）")
    void validationEndpointReturnsWarnings() throws Exception {
        ensureDatasources();
        String table = uniqueTable();
        create(taskPayload(table, true, List.of("id", "user_name")));

        mockMvc.perform(post("/api/v1/tasks/validate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                taskPayload(table, true, List.of("user_name")))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.valid").value(true))
                .andExpect(jsonPath("$.data.warnings.length()").value(1));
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
                .andReturn();
        String body = result.getResponse().getContentAsString();
        assertThat(result.getResponse().getStatus()).as("创建数据源失败: %s", body).isEqualTo(201);
        return objectMapper.readTree(body).path("data").path("id").asText();
    }
}
