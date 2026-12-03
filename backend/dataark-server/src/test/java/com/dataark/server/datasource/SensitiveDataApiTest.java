package com.dataark.server.datasource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * 脱敏验收（T011）：密码不得出现在**任何**出口。
 *
 * <p>逐个出口验证，而不是「看一眼代码觉得没问题」：
 * <ol>
 *   <li>API 响应（创建/列表/详情/更新/连接测试失败信息）；</li>
 *   <li>审计日志（{@code sync_audit_log} 是给人看与合规查的，最容易漏）；</li>
 *   <li>数据库存储（只应是密文，不能是明文）；</li>
 *   <li>错误信息（连接失败时 JDBC 异常文本可能带连接串）。</li>
 * </ol>
 *
 * <p>用**唯一标记密码**做断言目标：只要任何一个出口回显它，测试就会红。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class SensitiveDataApiTest {

    /** 唯一标记：出现在任何响应/日志/库里都说明泄漏。 */
    private static final String MARKER = "Sk-9f3a-Leak-Marker-2026";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private Map<String, Object> payload(String name) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", name);
        body.put("type", "MYSQL");
        body.put("host", "127.0.0.1");
        body.put("port", 3306);
        body.put("database", "demo");
        body.put("username", "reader");
        body.put("password", MARKER);
        return body;
    }

    private static void assertNoLeak(String where, String content) {
        assertThat(content).as("%s 中出现了明文密码", where).doesNotContain(MARKER);
    }

    @Test
    @DisplayName("API 出口全部脱敏：创建/列表/详情/更新/连接测试都不回显密码")
    void apiResponsesNeverEchoPassword() throws Exception {
        String name = "leak-check-" + UUID.randomUUID();

        MvcResult created = mockMvc.perform(post("/api/v1/datasources")
                        .contentType("application/json")
                        .content(objectMapper.writeValueAsString(payload(name))))
                .andExpect(status().isCreated())
                .andReturn();
        String createdBody = created.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertNoLeak("创建响应", createdBody);
        String id = objectMapper.readTree(createdBody).path("data").path("id").asText();

        assertNoLeak("列表响应", mockMvc.perform(get("/api/v1/datasources"))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertNoLeak("详情响应", mockMvc.perform(get("/api/v1/datasources/" + id))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));

        // 更新：只改名字，密码留空表示不变
        Map<String, Object> update = new LinkedHashMap<>();
        update.put("name", name + "-v2");
        update.put("host", "127.0.0.1");
        update.put("port", 3306);
        update.put("database", "demo");
        update.put("username", "reader");
        assertNoLeak("更新响应", mockMvc.perform(put("/api/v1/datasources/" + id)
                        .contentType("application/json")
                        .content(objectMapper.writeValueAsString(update)))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));

        // 连接测试：127.0.0.1:3306 上没有 MySQL，一定会失败 —— 失败信息是最容易带出密码的地方
        MvcResult tested = mockMvc.perform(post("/api/v1/datasources/" + id + "/test")).andReturn();
        assertNoLeak("连接测试响应", tested.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("审计日志不含明文密码（合规最容易漏的一处）")
    void auditLogNeverContainsPassword() throws Exception {
        String name = "audit-leak-" + UUID.randomUUID();
        MvcResult created = mockMvc.perform(post("/api/v1/datasources")
                        .contentType("application/json")
                        .content(objectMapper.writeValueAsString(payload(name))))
                .andExpect(status().isCreated())
                .andReturn();
        String id = objectMapper.readTree(created.getResponse().getContentAsString())
                .path("data").path("id").asText();
        mockMvc.perform(post("/api/v1/datasources/" + id + "/test")).andReturn();

        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT actor, action, object_type, object_id, result, detail"
                        + " FROM sync_audit_log WHERE object_id = ?", id);
        assertThat(rows).as("应当留下审计记录").isNotEmpty();
        for (Map<String, Object> row : rows) {
            assertNoLeak("审计日志 " + row.get("action"), String.valueOf(row));
        }
    }

    @Test
    @DisplayName("数据库只存密文：明文密码不得出现在密文表与数据源表")
    void databaseStoresCiphertextOnly() throws Exception {
        String name = "db-leak-" + UUID.randomUUID();
        MvcResult created = mockMvc.perform(post("/api/v1/datasources")
                        .contentType("application/json")
                        .content(objectMapper.writeValueAsString(payload(name))))
                .andExpect(status().isCreated())
                .andReturn();
        String id = objectMapper.readTree(created.getResponse().getContentAsString())
                .path("data").path("id").asText();

        List<Map<String, Object>> secrets = jdbcTemplate.queryForList(
                "SELECT * FROM sync_datasource_secret WHERE datasource_id = ?", id);
        assertThat(secrets).hasSize(1);
        assertNoLeak("密文表", String.valueOf(secrets.get(0)));
        assertNoLeak("数据源表", String.valueOf(jdbcTemplate.queryForList(
                "SELECT * FROM sync_datasource WHERE id = ?", id)));

        // 反向确认：密文里确实没有明文（上面断言已覆盖），且密文长度合理（非空、非明文）
        Object ciphertext = secrets.get(0).get("ciphertext");
        assertThat(String.valueOf(ciphertext)).isNotBlank().hasSizeGreaterThan(MARKER.length());
    }
}
