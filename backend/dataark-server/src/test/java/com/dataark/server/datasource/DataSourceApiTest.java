package com.dataark.server.datasource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.ServerSocket;
import java.util.ArrayList;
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
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * 数据源 API 集成测试：真实 Spring 上下文 + SQLite + 真实 TCP 探测（127.0.0.1 上已关闭端口）。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class DataSourceApiTest {

    private static final String PASSWORD = "ApiTest#Pwd-2026";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    // ---------------------------------------------------------------- 创建与读取

    @Test
    @DisplayName("创建 MySQL 数据源：返回 201 与视图，响应中不出现密码")
    void createReturnsViewWithoutPassword() throws Exception {
        String name = uniqueName();

        MvcResult result = mockMvc.perform(post("/api/v1/datasources")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(mysqlPayload(name, 3306))))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.code").value("OK"))
                .andExpect(jsonPath("$.data.name").value(name))
                .andExpect(jsonPath("$.data.type").value("MYSQL"))
                .andExpect(jsonPath("$.data.status").value("UNKNOWN"))
                .andExpect(jsonPath("$.data.secretConfigured").value(true))
                .andExpect(jsonPath("$.data.password").doesNotExist())
                .andReturn();

        String raw = result.getResponse().getContentAsString();
        assertThat(raw).doesNotContain(PASSWORD).doesNotContain("ciphertext").doesNotContain("nonce");
    }

    @Test
    @DisplayName("源库时区：创建时保存、响应可见；编辑时清空表示回退自动探测")
    void storesAndClearsTimeZone() throws Exception {
        Map<String, Object> payload = mysqlPayload(uniqueName(), 3306);
        payload.put("timeZone", "GMT+08:00");

        MvcResult created = mockMvc.perform(post("/api/v1/datasources")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(payload)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.timeZone").value("GMT+08:00"))
                .andReturn();
        String id = objectMapper.readTree(created.getResponse().getContentAsString())
                .path("data").path("id").asText();

        Map<String, Object> update = mysqlPayload(uniqueName(), 3306);
        update.put("timeZone", "");
        mockMvc.perform(put("/api/v1/datasources/" + id)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(update)))
                .andExpect(status().isOk())
                // 全局 Jackson 配置是 non_null：清空后该字段直接不出现
                .andExpect(jsonPath("$.data.timeZone").doesNotExist());
    }

    @Test
    @DisplayName("源库时区：拒绝 CST 这类有歧义的缩写（保存时就 400，而不是提交后才崩）")
    void rejectsAmbiguousTimeZone() throws Exception {
        Map<String, Object> payload = mysqlPayload(uniqueName(), 3306);
        payload.put("timeZone", "CST");

        mockMvc.perform(post("/api/v1/datasources")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(payload)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("时区")));
    }

    @Test
    @DisplayName("快照不加锁：NONE 保存并在视图回显（现场免 RELOAD 的开关）")
    void storesSnapshotLockingMode() throws Exception {
        Map<String, Object> payload = mysqlPayload(uniqueName(), 3306);
        payload.put("snapshotLockingMode", "NONE");

        MvcResult created = mockMvc.perform(post("/api/v1/datasources")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(payload)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.snapshotLockingMode").value("NONE"))
                .andReturn();
        String id = objectMapper.readTree(created.getResponse().getContentAsString())
                .path("data").path("id").asText();

        mockMvc.perform(get("/api/v1/datasources/" + id))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.snapshotLockingMode").value("NONE"));
    }

    @Test
    @DisplayName("快照不加锁：只接受 NONE；Doris 目标库不接受该字段")
    void rejectsInvalidSnapshotLockingMode() throws Exception {
        Map<String, Object> unsupported = mysqlPayload(uniqueName(), 3306);
        unsupported.put("snapshotLockingMode", "MINIMAL");
        mockMvc.perform(post("/api/v1/datasources")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(unsupported)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("snapshotLockingMode")));

        Map<String, Object> doris = new LinkedHashMap<>();
        doris.put("name", uniqueName());
        doris.put("type", "DORIS");
        doris.put("host", "127.0.0.1");
        doris.put("username", "writer");
        doris.put("password", PASSWORD);
        doris.put("database", "analysis");
        doris.put("snapshotLockingMode", "NONE");
        mockMvc.perform(post("/api/v1/datasources")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(doris)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(
                        org.hamcrest.Matchers.containsString("MySQL")));
    }

    @Test
    @DisplayName("列表接口不返回任何密码或密文字段")
    void listNeverExposesSecrets() throws Exception {
        createMysql(uniqueName(), 3306);

        MvcResult result = mockMvc.perform(get("/api/v1/datasources"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("OK"))
                .andReturn();

        String raw = result.getResponse().getContentAsString();
        assertThat(raw).doesNotContain(PASSWORD).doesNotContain("ciphertext");
        assertThat(objectMapper.readTree(raw).get("data").isArray()).isTrue();
    }

    @Test
    @DisplayName("未指定端口时 MySQL 使用 3306；Doris 使用 9030 且 HTTP 端口默认 8030")
    void appliesDefaultPorts() throws Exception {
        Map<String, Object> mysql = mysqlPayload(uniqueName(), 3306);
        mysql.remove("port");
        mockMvc.perform(post("/api/v1/datasources")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(mysql)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.port").value(3306))
                .andExpect(jsonPath("$.data.httpPort").doesNotExist());

        Map<String, Object> doris = new LinkedHashMap<>();
        doris.put("name", uniqueName());
        doris.put("type", "DORIS");
        doris.put("host", "127.0.0.1");
        doris.put("username", "writer");
        doris.put("password", PASSWORD);
        doris.put("database", "analysis");
        mockMvc.perform(post("/api/v1/datasources")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(doris)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.port").value(9030))
                .andExpect(jsonPath("$.data.httpPort").value(8030));
    }

    // ---------------------------------------------------------------- 校验与冲突

    @Test
    @DisplayName("缺少名称时返回 400 与字段级错误")
    void rejectsMissingName() throws Exception {
        Map<String, Object> payload = mysqlPayload(uniqueName(), 3306);
        payload.remove("name");

        mockMvc.perform(post("/api/v1/datasources")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(payload)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.errors.name").exists());
    }

    @Test
    @DisplayName("重名返回 409，错误信息可读")
    void rejectsDuplicateName() throws Exception {
        String name = uniqueName();
        createMysql(name, 3306);

        mockMvc.perform(post("/api/v1/datasources")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(mysqlPayload(name, 3306))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CONFLICT"))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("已存在")));
    }

    @Test
    @DisplayName("主机带协议时返回 400（SSRF 收敛）")
    void rejectsHostWithScheme() throws Exception {
        Map<String, Object> payload = mysqlPayload(uniqueName(), 3306);
        payload.put("host", "http://169.254.169.254");

        mockMvc.perform(post("/api/v1/datasources")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(payload)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BAD_REQUEST"));
    }

    @Test
    @DisplayName("MySQL 携带 HTTP 端口时被拒绝")
    void rejectsHttpPortForMysql() throws Exception {
        Map<String, Object> payload = mysqlPayload(uniqueName(), 3306);
        payload.put("httpPort", 8030);

        mockMvc.perform(post("/api/v1/datasources")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(payload)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("MySQL 数据源不应配置 HTTP 端口")));
    }

    // ---------------------------------------------------------------- 连接测试

    @Test
    @DisplayName("保存前试连：端口不可达时返回失败步骤，且不回显密码")
    void inlineTestReportsUnreachablePort() throws Exception {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("type", "MYSQL");
        payload.put("host", "127.0.0.1");
        payload.put("port", closedPort());
        payload.put("database", "demo");
        payload.put("username", "reader");
        payload.put("password", PASSWORD);

        MvcResult result = mockMvc.perform(post("/api/v1/datasources/test")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(payload)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.success").value(false))
                .andExpect(jsonPath("$.data.steps[0].name").value("TCP 连通性"))
                .andExpect(jsonPath("$.data.steps[0].status").value("FAIL"))
                .andExpect(jsonPath("$.data.steps[1].status").value("SKIPPED"))
                .andReturn();

        assertThat(result.getResponse().getContentAsString()).doesNotContain(PASSWORD);
    }

    @Test
    @DisplayName("对已保存数据源测试会刷新状态为 DOWN 并记录时间")
    void storedTestUpdatesStatus() throws Exception {
        JsonNode created = createMysql(uniqueName(), closedPort());
        String id = created.get("data").get("id").asText();

        mockMvc.perform(post("/api/v1/datasources/" + id + "/test")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.success").value(false));

        mockMvc.perform(get("/api/v1/datasources/" + id))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("DOWN"))
                .andExpect(jsonPath("$.data.lastCheckedAt").exists());
    }

    // ---------------------------------------------------------------- 更新与删除

    @Test
    @DisplayName("更新时密码留空表示保持原密码（仍可解密用于连接测试）")
    void updateWithoutPasswordKeepsSecret() throws Exception {
        String name = uniqueName();
        JsonNode created = createMysql(name, closedPort());
        String id = created.get("data").get("id").asText();

        Map<String, Object> update = mysqlPayload(name, closedPort());
        update.put("description", "只改备注");
        update.remove("password");

        mockMvc.perform(put("/api/v1/datasources/" + id)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(update)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.secretConfigured").value(true))
                .andExpect(jsonPath("$.data.configVersion").value(2))
                .andExpect(jsonPath("$.data.description").value("只改备注"));

        // 能走到 TCP 步骤说明已成功解密并构造连接，证明密码未被清空
        mockMvc.perform(post("/api/v1/datasources/" + id + "/test")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.steps[0].name").value("TCP 连通性"));
    }

    @Test
    @DisplayName("更新连接信息会重置状态为 UNKNOWN（避免旧测试结论误导）")
    void changingConnectionResetsStatus() throws Exception {
        String name = uniqueName();
        JsonNode created = createMysql(name, closedPort());
        String id = created.get("data").get("id").asText();
        mockMvc.perform(post("/api/v1/datasources/" + id + "/test")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"));

        Map<String, Object> update = mysqlPayload(name, 3306);
        update.put("host", "db.internal");
        update.remove("password");
        mockMvc.perform(put("/api/v1/datasources/" + id)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(update)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("UNKNOWN"))
                .andExpect(jsonPath("$.data.lastCheckedAt").doesNotExist());
    }

    @Test
    @DisplayName("未知 ID 返回 404，删除后再次读取同样 404")
    void notFoundAndDelete() throws Exception {
        String missing = "ds_missing_" + UUID.randomUUID();
        mockMvc.perform(get("/api/v1/datasources/" + missing))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));

        JsonNode created = createMysql(uniqueName(), 3306);
        String id = created.get("data").get("id").asText();

        mockMvc.perform(delete("/api/v1/datasources/" + id)).andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/datasources/" + id)).andExpect(status().isNotFound());
    }

    // ---------------------------------------------------------------- 工具方法

    private JsonNode createMysql(String name, int port) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/v1/datasources")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(mysqlPayload(name, port))))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString());
    }

    private Map<String, Object> mysqlPayload(String name, int port) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("name", name);
        payload.put("type", "MYSQL");
        payload.put("host", "127.0.0.1");
        payload.put("port", port);
        payload.put("database", "demo");
        payload.put("username", "reader");
        payload.put("password", PASSWORD);
        return payload;
    }

    private String json(Map<String, Object> payload) throws Exception {
        return objectMapper.writeValueAsString(payload);
    }

    private static String uniqueName() {
        return "api-" + UUID.randomUUID();
    }

    /** 取一个当前一定没有人监听的本地端口，用于构造“端口不可达”。 */
    private static int closedPort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
