package com.dataark.server.task;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.dataark.server.datasource.DataSourceRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * B06：server-id 唯一性测试。
 *
 * <p>背景：哈希派生在 1000 个桶里装几十个任务必然碰撞（实测触发 409）。
 * 现在 server-id 落到 {@code sync_task.server_id} 并由唯一索引保证不重复。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ServerIdApiTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private TaskRepository taskRepository;

    @Autowired
    private DataSourceRepository datasourceRepository;

    @Test
    @DisplayName("显式指定相同的 server-id：第二个任务被拒绝并指出占用者")
    void rejectsDuplicateExplicitServerId() throws Exception {
        Fixture fixture = fixture();
        String first = createTask("占用者-" + UUID.randomUUID(), fixture, "20100-20104");

        mockMvc.perform(post("/api/v1/tasks")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload("抢占者-" + UUID.randomUUID(), fixture, "20100-20104")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.allOf(
                                org.hamcrest.Matchers.containsString("20100-20104"),
                                org.hamcrest.Matchers.containsString("已被任务"))));

        // 第一个任务仍然是唯一占用者
        assertThat(taskRepository.findByServerId("20100-20104"))
                .get().extracting(TaskRecord::id).isEqualTo(first);
    }

    @Test
    @DisplayName("自动分配：多个任务各自拿到不同 server-id（不再依赖哈希碰撞概率）")
    void autoAllocatesUniqueServerIds() throws Exception {
        Fixture fixture = fixture();
        Set<String> assigned = new HashSet<>();
        for (int i = 0; i < 8; i++) {
            MvcResult result = mockMvc.perform(post("/api/v1/tasks")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(payload("批量任务-" + i + "-" + UUID.randomUUID(), fixture, null)))
                    .andExpect(status().isCreated())
                    .andReturn();
            String serverId = objectMapper.readTree(result.getResponse().getContentAsString())
                    .path("data").path("serverId").asText();
            assertThat(serverId).isNotBlank();
            assigned.add(serverId);
        }
        assertThat(assigned).as("8 个任务必须各自拿到不同区间").hasSize(8);
    }

    @Test
    @DisplayName("自动分配会避开已被占用的派生区间")
    void autoAllocationSkipsTakenRange() throws Exception {
        Fixture fixture = fixture();
        String name = "避让测试-" + UUID.randomUUID();
        String derived = TaskService.deriveServerId(name);

        // 先用另一个任务显式占住这个名字会派生到的区间
        createTask("占位-" + UUID.randomUUID(), fixture, derived);

        MvcResult result = mockMvc.perform(post("/api/v1/tasks")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload(name, fixture, null)))
                .andExpect(status().isCreated())
                .andReturn();
        String actual = objectMapper.readTree(result.getResponse().getContentAsString())
                .path("data").path("serverId").asText();

        assertThat(actual).isNotEqualTo(derived);
        assertThat(taskRepository.findByServerId(actual)).isPresent();
    }

    @Test
    @DisplayName("格式非法与区间倒置被拒绝")
    void rejectsInvalidFormat() throws Exception {
        Fixture fixture = fixture();
        for (String bad : List.of("abc", "5400-", "-5400", "5404-5400", "0", "9999999999")) {
            mockMvc.perform(post("/api/v1/tasks")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(payload("非法-" + bad + "-" + UUID.randomUUID(), fixture, bad)))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.message").value(
                            org.hamcrest.Matchers.containsString("serverId")));
        }
    }

    @Test
    @DisplayName("更新任务时改成别人的 server-id 被拒绝；留空则保持不变")
    void updateHandlesServerId() throws Exception {
        Fixture fixture = fixture();
        String first = createTask("A-" + UUID.randomUUID(), fixture, "20210-20214");
        String second = createTask("B-" + UUID.randomUUID(), fixture, "20220-20224");

        // 改成 first 的区间 → 拒绝
        mockMvc.perform(put("/api/v1/tasks/" + second)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload("B2-" + UUID.randomUUID(), fixture, "20210-20214")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("已被任务")));

        // 留空 → 保持原值，并且产生新版本
        mockMvc.perform(put("/api/v1/tasks/" + second)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload("B3-" + UUID.randomUUID(), fixture, null)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.serverId").value("20220-20224"))
                .andExpect(jsonPath("$.data.currentVersion").value(2));

        assertThat(taskRepository.findById(first)).get()
                .extracting(TaskRecord::serverId).isEqualTo("20210-20214");
    }

    @Test
    @DisplayName("占用清单接口列出已分配的 server-id 与任务名")
    void listsAssignments() throws Exception {
        Fixture fixture = fixture();
        String name = "清单-" + UUID.randomUUID();
        createTask(name, fixture, "20330-20334");

        MvcResult result = mockMvc.perform(get("/api/v1/tasks/server-ids"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode data = objectMapper.readTree(result.getResponse().getContentAsString()).path("data");
        boolean found = false;
        for (JsonNode item : data) {
            if ("20330-20334".equals(item.path("serverId").asText())) {
                found = true;
                assertThat(item.path("taskName").asText()).isEqualTo(name);
            }
        }
        assertThat(found).as("清单应包含刚创建的占用").isTrue();
    }

    /**
     * 注意：这些显式区间刻意放在 20000 以上。
     *
     * <p>自动分配只在 5400–15390 里按 10 递增探测，若测试用落在该区间的固定值，
     * 其他用例的自动分配可能先把它占掉（已实际发生过）。区间取在空间之外才稳定。
     */
    @Test
    @DisplayName("数据库唯一索引兜底：绕过服务层直接插入重复值会被拒绝")
    void databaseRejectsDuplicate() throws Exception {
        Fixture fixture = fixture();
        String taskId = createTask("兜底-" + UUID.randomUUID(), fixture, "20440-20444");

        // 同一行写回自身值不算冲突
        taskRepository.updateServerId(taskId, "20440-20444");

        String other = createTask("兜底2-" + UUID.randomUUID(), fixture, "20550-20554");
        // 直接把另一行改成已被占用的值：唯一索引必须拦住（服务层被绕过的情况）
        assertThatThrownBy(() -> taskRepository.updateServerId(other, "20440-20444"))
                .isInstanceOfAny(DataIntegrityViolationException.class,
                        org.springframework.jdbc.UncategorizedSQLException.class);
    }

    // ------------------------------------------------------------------ 工具

    private record Fixture(String sourceId, String sinkId) {
    }

    private Fixture fixture() throws Exception {
        return new Fixture(
                createDatasource("mysql", "MYSQL", "demo"),
                createDatasource("doris", "DORIS", "ods"));
    }

    private String payload(String name, Fixture fixture, String serverId) throws Exception {
        Map<String, Object> table = new LinkedHashMap<>();
        table.put("sourceTable", "demo.orders");
        table.put("sinkTable", "ods.orders");
        table.put("columns", List.of(Map.of("sourceColumn", "id", "sinkColumn", "id")));

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", name);
        payload.put("sourceDatasourceId", fixture.sourceId());
        payload.put("sinkDatasourceId", fixture.sinkId());
        payload.put("sharedTableWriteAcknowledged", true);
        payload.put("tables", List.of(table));
        if (serverId != null) {
            payload.put("serverId", serverId);
        }
        return objectMapper.writeValueAsString(payload);
    }

    private String createTask(String name, Fixture fixture, String serverId) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/tasks")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload(name, fixture, serverId)))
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
        payload.put("password", "Sid#Test-1");

        MvcResult result = mockMvc.perform(post("/api/v1/datasources")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload)))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString())
                .path("data").path("id").asText();
    }
}
