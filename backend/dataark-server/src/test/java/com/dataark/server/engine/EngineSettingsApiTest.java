package com.dataark.server.engine;

import com.dataark.server.testsupport.TestServerIds;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.dataark.engine.flink.ClusterOverview;
import com.dataark.server.task.engine.CdcEngineClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * 引擎准入策略界面化配置的接口验收（ADR-0041）。
 *
 * <p>要守住的是四条判断，而不是"能存取"：
 * <ol>
 *   <li><b>默认值可见</b>：没改过任何项时，生效值必须等于 application.yml 的默认值，
 *       否则用户不知道自己调的是"相对什么"；</li>
 *   <li><b>改完立即生效且留审计</b>：不能只是存进表里好看；</li>
 *   <li><b>改回默认值 = 删除覆盖</b>：否则运维以后改 yml 会被历史覆盖悄悄挡住；</li>
 *   <li><b>写仅 ADMIN</b>：改大 slot/并行度上限等于放开集群闸门，影响所有人。</li>
 * </ol>
 *
 * <p>本类显式开启鉴权（其它接口测试用 {@code auth-disabled=true}），因为权限判定是本轮要验的核心之一。
 */
@SpringBootTest(properties = {
        "dataark.security.auth-disabled=false",
        "dataark.security.admin-username=admin",
        "dataark.security.admin-password=Test-Admin-Pass-1"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class EngineSettingsApiTest {

    private static final String ADMIN = "admin";
    private static final String ADMIN_PASSWORD = "Test-Admin-Pass-1";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @MockitoBean
    private CdcEngineClient engineClient;

    @BeforeEach
    void resetState() {
        // 同一 Spring 上下文内多个用例共用一份 SQLite：不清掉覆盖行，用例之间会互相污染
        // （曾出现「上一个用例把并行度上限改成 1，下一个用例看到默认值 64 断言失败」）
        jdbcTemplate.update("DELETE FROM engine_setting");
        when(engineClient.configured()).thenReturn(true);
        when(engineClient.clusterOverview()).thenReturn(new ClusterOverview(4, 8, 8, 0, "1.20.1"));
        when(engineClient.submit(any(Path.class), isNull()))
                .thenReturn(new CdcEngineClient.SubmittedJob("0123456789abcdef0123456789abcdef", "submitted"));
    }

    @Test
    @DisplayName("未覆盖时：生效值等于 yml 默认值，overridden 为空")
    void defaultsAreVisible() throws Exception {
        String token = login(ADMIN, ADMIN_PASSWORD);
        mockMvc.perform(auth(get("/api/v1/engine/settings"), token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.slotBudget").doesNotExist())
                .andExpect(jsonPath("$.data.minFreeMemoryMb").value(512))
                .andExpect(jsonPath("$.data.queueEnabled").value(true))
                .andExpect(jsonPath("$.data.queueIntervalSeconds").value(20))
                .andExpect(jsonPath("$.data.queueTimeoutSeconds").value(3600))
                .andExpect(jsonPath("$.data.maxParallelismPerTask").value(64))
                .andExpect(jsonPath("$.data.overridden.length()").value(0))
                .andExpect(jsonPath("$.data.defaults.minFreeMemoryMb").value(512));
    }

    @Test
    @DisplayName("修改后立即生效、写入审计，且只存与默认值不同的项")
    void updateTakesEffectAndIsAudited() throws Exception {
        String token = login(ADMIN, ADMIN_PASSWORD);
        int auditsBefore = audits();

        mockMvc.perform(auth(put("/api/v1/engine/settings"), token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(settings(4, 1024, 10, 600, 32))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.slotBudget").value(4))
                .andExpect(jsonPath("$.data.minFreeMemoryMb").value(1024))
                .andExpect(jsonPath("$.data.queueIntervalSeconds").value(10))
                .andExpect(jsonPath("$.data.maxParallelismPerTask").value(32))
                .andExpect(jsonPath("$.data.overridden.length()").value(5));

        // 再读一次：值来自库而不是内存缓存
        mockMvc.perform(auth(get("/api/v1/engine/settings"), token))
                .andExpect(jsonPath("$.data.slotBudget").value(4))
                .andExpect(jsonPath("$.data.queueTimeoutSeconds").value(600));

        assertThat(audits()).as("修改引擎设置必须留一条审计").isEqualTo(auditsBefore + 1);
    }

    @Test
    @DisplayName("改回默认值：删除覆盖行，overridden 回到空（以后改 yml 仍生效）")
    void resetToDefaultRemovesOverride() throws Exception {
        String token = login(ADMIN, ADMIN_PASSWORD);
        mockMvc.perform(auth(put("/api/v1/engine/settings"), token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(settings(4, 512, 20, 3600, 64))))
                .andExpect(status().isOk());
        assertThat(rows()).as("只有 slot-budget 与默认值不同").isEqualTo(1);

        // slotBudget = null 表示"不限"，正好与默认值一致 ⇒ 覆盖行应被删除
        mockMvc.perform(auth(put("/api/v1/engine/settings"), token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(settings(null, 512, 20, 3600, 64))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.overridden.length()").value(0));
        assertThat(rows()).isZero();
    }

    @Test
    @DisplayName("非法值被拒：排队间隔 0 秒、并行度上限 0、slot 上限为负")
    void rejectsInvalidValues() throws Exception {
        String token = login(ADMIN, ADMIN_PASSWORD);

        mockMvc.perform(auth(put("/api/v1/engine/settings"), token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(settings(null, 512, 0, 3600, 64))))
                .andExpect(status().isBadRequest());

        mockMvc.perform(auth(put("/api/v1/engine/settings"), token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(settings(null, 512, 20, 3600, 0))))
                .andExpect(status().isBadRequest());

        mockMvc.perform(auth(put("/api/v1/engine/settings"), token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(settings(-1, 512, 20, 3600, 64))))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("权限：OPERATOR 可读不可写（403）")
    void operatorCanReadButNotWrite() throws Exception {
        String adminToken = login(ADMIN, ADMIN_PASSWORD);
        String username = "op-" + UUID.randomUUID().toString().substring(0, 8);
        Map<String, Object> user = new LinkedHashMap<>();
        user.put("username", username);
        user.put("displayName", "只读运营");
        user.put("password", "Operator-Pass-9");
        user.put("role", "OPERATOR");
        mockMvc.perform(auth(post("/api/v1/auth/users"), adminToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(user)))
                .andExpect(status().isCreated());

        String operatorToken = login(username, "Operator-Pass-9");
        mockMvc.perform(auth(get("/api/v1/engine/settings"), operatorToken))
                .andExpect(status().isOk());
        mockMvc.perform(auth(put("/api/v1/engine/settings"), operatorToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(settings(8, 512, 20, 3600, 64))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("只有 ADMIN")));
    }

    @Test
    @DisplayName("设置真的进了准入判定：并行度上限调到 1 后，并行度 2 的任务提交被拒")
    void settingsTakeEffectOnAdmission() throws Exception {
        String token = login(ADMIN, ADMIN_PASSWORD);
        mockMvc.perform(auth(put("/api/v1/engine/settings"), token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(settings(null, 512, 20, 3600, 1))))
                .andExpect(status().isOk());

        String taskId = createTask(2);
        mockMvc.perform(auth(post("/api/v1/tasks/" + taskId + "/submit"), token))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("超过平台单任务上限")));
    }

    // ------------------------------------------------------------------ 辅助

    private Map<String, Object> settings(Integer slotBudget, int minFreeMemoryMb, int queueIntervalSeconds,
                                        int queueTimeoutSeconds, int maxParallelismPerTask) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("slotBudget", slotBudget);
        payload.put("minFreeMemoryMb", minFreeMemoryMb);
        payload.put("queueEnabled", true);
        payload.put("queueIntervalSeconds", queueIntervalSeconds);
        payload.put("queueTimeoutSeconds", queueTimeoutSeconds);
        payload.put("maxParallelismPerTask", maxParallelismPerTask);
        return payload;
    }

    private int rows() {
        Integer count = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM engine_setting", Integer.class);
        return count == null ? 0 : count;
    }

    private int audits() {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM sync_audit_log WHERE action = 'ENGINE_SETTINGS_UPDATE'", Integer.class);
        return count == null ? 0 : count;
    }

    private MockHttpServletRequestBuilder auth(MockHttpServletRequestBuilder builder, String token) {
        return builder.header("Authorization", "Bearer " + token);
    }

    private String login(String username, String password) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("username", username, "password", password))))
                .andReturn();
        String body = result.getResponse().getContentAsString();
        assertThat(result.getResponse().getStatus()).as("登录失败: %s", body).isEqualTo(200);
        return objectMapper.readTree(body).path("data").path("token").asText();
    }

    private String createTask(int parallelism) throws Exception {
        String token = login(ADMIN, ADMIN_PASSWORD);
        String sourceId = createDatasource(token, "mysql", "MYSQL", "demo");
        String sinkId = createDatasource(token, "doris", "DORIS", "ods");

        Map<String, Object> table = new LinkedHashMap<>();
        table.put("sourceTable", "demo.orders");
        table.put("sinkTable", "ods.orders");
        table.put("columns", List.of(Map.of("sourceColumn", "id", "sinkColumn", "id")));

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", "引擎设置-" + UUID.randomUUID());
        payload.put("sourceDatasourceId", sourceId);
        payload.put("sinkDatasourceId", sinkId);
        payload.put("parallelism", parallelism);
        payload.put("serverId", TestServerIds.next());
        payload.put("sharedTableWriteAcknowledged", true);
        payload.put("tables", List.of(table));

        MvcResult result = mockMvc.perform(auth(post("/api/v1/tasks"), token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload)))
                .andReturn();
        String body = result.getResponse().getContentAsString();
        assertThat(result.getResponse().getStatus()).as("创建任务失败: %s", body).isEqualTo(201);
        return objectMapper.readTree(body).path("data").path("id").asText();
    }

    private String createDatasource(String token, String name, String type, String database) throws Exception {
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
        MvcResult result = mockMvc.perform(auth(post("/api/v1/datasources"), token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(payload)))
                .andReturn();
        String body = result.getResponse().getContentAsString();
        assertThat(result.getResponse().getStatus()).as("创建数据源失败: %s", body).isEqualTo(201);
        return objectMapper.readTree(body).path("data").path("id").asText();
    }
}
